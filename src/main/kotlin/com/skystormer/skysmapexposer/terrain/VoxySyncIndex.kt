package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.RecordJournal
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.SavedRecord
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.chunkKey
import com.skystormer.skysmapexposer.overlay.VisitLog
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import net.minecraft.world.level.ChunkPos
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Compact per-dimension index of chunks synced into Voxy (or worldmap) from BlueMap, storing a
 * 24-bit surface or combined 3D-tile content hash, quality flag (Surface vs 3D PRBM), and highest
 * occupied section offset per chunk (4 bytes per chunk in memory).
 *
 * Entries in memory:
 *  - `0`: unknown / not synced yet;
 *  - `-1` ([EXTERNAL]): Voxy already holds real/external terrain here (kept in memory only, never saved);
 *  - `> 0`: synced from BlueMap (`bit 30` set, `bit 29` = 3D PRBM quality, bits `24..28` = max occupied section offset, bits `0..23` = hash).
 */
class VoxySyncIndex(
    private val folder: Path,
    private val io: Executor,
    private val prefix: String = "voxy-sync",
) : SavedRecord {

    private val byDimension = HashMap<String, Long2IntOpenHashMap>()
    private val syncedCounts = ConcurrentHashMap<String, Int>()
    private val hires3dCounts = ConcurrentHashMap<String, Int>()
    private val changed = HashSet<String>()
    private val journal = RecordJournal(::fileFor)

    @Synchronized
    fun get(dimension: String, chunkX: Int, chunkZ: Int): Int =
        entriesIn(dimension).get(chunkKey(chunkX, chunkZ))

    @Synchronized
    fun isExternal(dimension: String, chunkX: Int, chunkZ: Int): Boolean =
        get(dimension, chunkX, chunkZ) == EXTERNAL

    @Synchronized
    fun markExternal(dimension: String, chunkX: Int, chunkZ: Int) {
        val map = entriesIn(dimension)
        val key = chunkKey(chunkX, chunkZ)
        val prev = map.put(key, EXTERNAL)
        if (prev > 0) {
            changed(dimension, key, 0)
            syncedCounts[dimension] = ((syncedCounts[dimension] ?: 1) - 1).coerceAtLeast(0)
        }
        if (isHires3d(prev)) hires3dCounts[dimension] = ((hires3dCounts[dimension] ?: 1) - 1).coerceAtLeast(0)
    }

    @Synchronized
    fun put(dimension: String, chunkX: Int, chunkZ: Int, hash24: Int, maxSectionOffset: Int, hires3d: Boolean = false) {
        val packed = pack(hash24, maxSectionOffset, hires3d)
        val map = entriesIn(dimension)
        val key = chunkKey(chunkX, chunkZ)
        val prev = map.put(key, packed)
        if (prev != packed) {
            changed(dimension, key, packed)
            if (prev <= 0) {
                syncedCounts[dimension] = (syncedCounts[dimension] ?: 0) + 1
            }
            val prev3d = isHires3d(prev)
            if (prev3d != hires3d) {
                val delta = if (hires3d) 1 else -1
                hires3dCounts[dimension] = ((hires3dCounts[dimension] ?: 0) + delta).coerceAtLeast(0)
            }
        }
    }

    @Synchronized
    fun remove(dimension: String, chunkX: Int, chunkZ: Int) {
        val key = chunkKey(chunkX, chunkZ)
        val removed = entriesIn(dimension).remove(key)
        if (removed > 0) {
            changed(dimension, key, 0)
            syncedCounts[dimension] = ((syncedCounts[dimension] ?: 1) - 1).coerceAtLeast(0)
            if (isHires3d(removed)) {
                hires3dCounts[dimension] = ((hires3dCounts[dimension] ?: 1) - 1).coerceAtLeast(0)
            }
        }
    }

    /** Notes [record] as [get] gave it before, or takes the chunk off where it says nothing. */
    @Synchronized
    fun set(dimension: String, chunkX: Int, chunkZ: Int, record: Int) =
        if (record <= 0) remove(dimension, chunkX, chunkZ)
        else put(dimension, chunkX, chunkZ, hashOf(record), maxSectionOffsetOf(record), isHires3d(record))

    /**
     * [record] was noted for a chunk that Voxy may never have taken in: it stays BlueMap's, but as nothing BlueMap has now, so
     * it is given again. Not if something else was noted since.
     */
    @Synchronized
    fun doubt(dimension: String, chunkX: Int, chunkZ: Int, record: Int): Boolean {
        if (record <= 0 || get(dimension, chunkX, chunkZ) != record) return false
        put(dimension, chunkX, chunkZ, hashOf(record) xor 1, maxSectionOffsetOf(record), isHires3d(record))
        return true
    }

    /** Coordinate the final ingest with real chunk visits and sync ownership changes. */
    internal fun ingestIfCurrent(
        visits: VisitLog,
        dimension: String,
        chunk: BuiltChunk,
        expected: Int,
        seenAtPlanning: Long,
        hash24: Int,
        hires3d: Boolean,
        canIngest: () -> Boolean,
        ingest: () -> Boolean,
    ): Boolean = synchronized(visits) {
        synchronized(this) {
            if (!isCurrent(visits, dimension, chunk.pos, expected, seenAtPlanning) || !canIngest() || !ingest()) false
            else {
                put(dimension, chunk.pos.x(), chunk.pos.z(), hash24, chunk.maxOccupiedSection, hires3d)
                true
            }
        }
    }

    /** Whether the chunk is still as it was planned: not visited since (nor just now), and its record unchanged. */
    internal fun isCurrent(visits: VisitLog, dimension: String, pos: ChunkPos, expected: Int, seenAtPlanning: Long): Boolean {
        val seen = visits.lastSeenMillis(dimension, pos.x(), pos.z())
        if (seen > seenAtPlanning || (seen > 0L && System.currentTimeMillis() - seen <= VoxySyncPolicy.SELF_VOXEL_GRACE_MS)) return false
        return get(dimension, pos.x(), pos.z()) == expected
    }

    /** O(1) count of synced chunks in [dimension] (maintained incrementally; lock-free once loaded). */
    fun count(dimension: String): Int = syncedCounts[dimension] ?: synchronized(this) {
        entriesIn(dimension)
        syncedCounts[dimension] ?: 0
    }

    /** O(1) count of 3D PRBM-synced chunks in [dimension] (maintained incrementally; lock-free once loaded). */
    fun countHires3d(dimension: String): Int = hires3dCounts[dimension] ?: synchronized(this) {
        entriesIn(dimension)
        hires3dCounts[dimension] ?: 0
    }

    private fun changed(dimension: String, key: Long, value: Int) {
        changed.add(dimension)
        journal.changed(dimension, key, value)
    }

    /** What is new since the last save, to be written down by whoever saves. */
    @Synchronized
    override fun takeNew(): List<() -> Unit> = journal.dimensions().map { dimension ->
        val new = checkNotNull(journal.take(dimension));
        { if (!journal.add(dimension, new)) synchronized(this) { journal.giveBack(dimension, new) } }
    }

    @Synchronized
    override fun takeAll(): List<() -> Unit> = changed.toList().map { dimension ->
        changed.remove(dimension)
        val new = journal.take(dimension)
        val copy = Long2IntOpenHashMap(entriesIn(dimension));
        {
            // What is new first. If the game closes before the small file is gone, it still ends with how things are now.
            val added = new == null || journal.add(dimension, new)
            if (write(fileFor(dimension), copy)) journal.done(dimension)
            else synchronized(this) {
                changed.add(dimension)
                if (!added) journal.giveBack(dimension, checkNotNull(new))
            }
        }
    }

    /**
     * Writes every dimension that has changed, [by] a thread that is not the client's. What cannot be
     * written now is still to be.
     */
    fun save(by: Executor = io) {
        if (synchronized(this) { changed.isEmpty() }) return
        try {
            by.execute { takeAll().forEach { it() } }
        } catch (_: RejectedExecutionException) {
            // The session has ended: still to be written, if by another thread.
        }
    }

    private fun entriesIn(dimension: String): Long2IntOpenHashMap =
        byDimension.getOrPut(dimension) {
            read(fileFor(dimension)).also { map ->
                // The game closed before these were in the whole file.
                if (journal.read(dimension) { key, value -> if (value == 0) map.remove(key) else map.put(key, value) }) changed.add(dimension)
                var synced = 0
                var hires = 0
                val iter = map.long2IntEntrySet().fastIterator()
                while (iter.hasNext()) {
                    val value = iter.next().intValue
                    if (value > 0) synced++
                    if (isHires3d(value)) hires++
                }
                syncedCounts[dimension] = synced
                hires3dCounts[dimension] = hires
            }
        }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, prefix, dimension)

    private fun read(path: Path): Long2IntOpenHashMap {
        val map = Long2IntOpenHashMap()
        map.defaultReturnValue(0)
        SafeFiles.readRecord(path, MAGIC, "Voxy sync") { input ->
            repeat(input.readInt()) { map.put(input.readLong(), input.readInt()) }
        }
        return map
    }

    private fun write(path: Path, map: Long2IntOpenHashMap) = SafeFiles.writeRecord(path, MAGIC) { output ->
        var synced = 0
        val countIter = map.long2IntEntrySet().fastIterator()
        while (countIter.hasNext()) if (countIter.next().intValue > 0) synced++
        output.writeInt(synced)
        val iter = map.long2IntEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.intValue > 0) {
                output.writeLong(entry.longKey)
                output.writeInt(entry.intValue)
            }
        }
    }

    /** Coalesces rapid live SSE tile notifications per tile with debounce + max-wait bounds. */
    class DebounceQueue {
        private class Pending(val firstSeenAt: Long, var lastSeenAt: Long, var saidAt: Long)

        private val entries = LinkedHashMap<Pair<Int, Int>, Pending>()
        @Volatile private var count = 0

        @Synchronized
        fun mark(tileX: Int, tileZ: Int, nowMs: Long) {
            val key = tileX to tileZ
            val existing = entries[key]
            if (existing == null) entries[key] = Pending(nowMs, nowMs, nowMs)
            else {
                existing.lastSeenAt = nowMs
                existing.saidAt = nowMs
            }
            count = entries.size
        }

        /** Tried again no sooner than [atMs], for the change BlueMap told of at [saidAt]: a try is no news of its own. */
        @Synchronized
        fun again(tileX: Int, tileZ: Int, saidAt: Long, atMs: Long) {
            val existing = entries[tileX to tileZ]
            if (existing == null) entries[tileX to tileZ] = Pending(atMs, atMs, saidAt)
            else existing.saidAt = maxOf(existing.saidAt, saidAt)
            count = entries.size
        }

        /** When BlueMap last told of the tile [pollReady] gave last. */
        @Volatile var polledSaidAt = 0L
            private set

        @Synchronized
        fun pollReady(nowMs: Long, debounceMs: Long, maxWaitMs: Long): Pair<Int, Int>? {
            val iter = entries.entries.iterator()
            while (iter.hasNext()) {
                val (key, pending) = iter.next()
                if (nowMs - pending.lastSeenAt >= debounceMs || nowMs - pending.firstSeenAt >= maxWaitMs) {
                    iter.remove()
                    polledSaidAt = pending.saidAt
                    count = entries.size
                    return key
                }
            }
            return null
        }

        /** The tiles still waiting, each with when BlueMap last told of it. */
        @Synchronized
        fun waiting(): Map<Pair<Int, Int>, Long> = entries.mapValues { it.value.saidAt }

        @Synchronized
        fun contains(tile: Pair<Int, Int>): Boolean = tile in entries

        fun size(): Int = count

        @Synchronized
        fun clear() {
            entries.clear()
            count = 0
        }
    }

    companion object {
        private const val MAGIC = 0x56585331 // "VXS1"
        private const val EXTERNAL = -1
        private const val SYNCED_BIT = 1 shl 30
        private const val HIRES_BIT = 1 shl 29

        fun pack(hash24: Int, maxSectionOffset: Int, hires3d: Boolean = false): Int =
            SYNCED_BIT or
                (if (hires3d) HIRES_BIT else 0) or
                ((maxSectionOffset.coerceIn(0, 31)) shl 24) or
                (hash24 and 0xFFFFFF)

        fun hashOf(packed: Int): Int = packed and 0xFFFFFF

        fun maxSectionOffsetOf(packed: Int): Int = (packed ushr 24) and 0x1F

        fun isHires3d(packed: Int): Boolean = packed > 0 && (packed and HIRES_BIT) != 0

        /** Fast 24-bit FNV-1a hash of a `.prbm` payload (or any raw tile byte array). */
        fun bytesHash24(bytes: ByteArray): Int {
            var hash = 0x811C9DC5.toInt()
            for (b in bytes) {
                hash = (hash xor (b.toInt() and 0xFF)) * 0x01000193
            }
            return (hash xor (hash ushr 24)) and 0xFFFFFF
        }

        /**
         * Deterministically combines the 24-bit hashes of all overlapping hires tiles covering a
         * chunk (pass them in sorted `(tx, tz)` order) so the chunk's hash never depends on which
         * tile triggered the rebuild.
         */
        fun combineHashes24(hashes: IntArray): Int {
            if (hashes.isEmpty()) return 0
            if (hashes.size == 1) return hashes[0] and 0xFFFFFF
            val sorted = IntArray(hashes.size) { hashes[it] and 0xFFFFFF }
            sorted.sort()
            var hash = 0x811C9DC5.toInt()
            for (h in sorted) {
                hash = (hash xor h) * 0x01000193
            }
            return (hash xor (hash ushr 24)) and 0xFFFFFF
        }

        /** Fast 24-bit FNV-1a surface hash of chunk ([chunkX], [chunkZ]) inside [tile]. */
        fun chunkHash24(tile: BlueMapPicture.Tile, chunkX: Int, chunkZ: Int): Int =
            chunkHash24(listOf(tile), chunkX, chunkZ)

        /** Hashes pixels in world order, including chunks straddling a BlueMap tile boundary. */
        fun chunkHash24(tiles: Collection<BlueMapPicture.Tile>, chunkX: Int, chunkZ: Int): Int {
            var hash = 0x811C9DC5.toInt()
            for (z in 0 until 16) {
                for (x in 0 until 16) {
                    val bx = chunkX * 16 + x
                    val bz = chunkZ * 16 + z
                    val tile = tiles.firstOrNull { bx - it.originX in 0 until it.size && bz - it.originZ in 0 until it.size } ?: continue
                    val i = (bz - tile.originZ) * tile.size + bx - tile.originX
                    val c = tile.colour[i]
                    val h = tile.height[i].toInt()
                    val l = tile.light[i].toInt()
                    hash = (hash xor c) * 0x01000193
                    hash = (hash xor h) * 0x01000193
                    hash = (hash xor l) * 0x01000193
                }
            }
            return (hash xor (hash ushr 24)) and 0xFFFFFF
        }

        /** A partial BlueMap picture must never clear a previously populated Voxy chunk. */
        fun hasCompleteSurface(tiles: Collection<BlueMapPicture.Tile>, chunkX: Int, chunkZ: Int): Boolean {
            for (z in chunkZ * 16 until chunkZ * 16 + 16) for (x in chunkX * 16 until chunkX * 16 + 16) {
                val tile = tiles.firstOrNull { x - it.originX in 0 until it.size && z - it.originZ in 0 until it.size } ?: return false
                if (tile.colour[(z - tile.originZ) * tile.size + x - tile.originX] == 0) return false
            }
            return true
        }
    }
}

/**
 * Pure decision rules for Voxy chunk priority (self-generated vs BlueMap voxels) and immediate
 * quality upgrades/downgrades. Kept free of Minecraft classes so it can be unit-tested directly.
 */
object VoxySyncPolicy {

    /**
     * Grace window after a player visits a chunk so delayed BlueMap tile renders flushed after
     * mining never overwrite freshly generated player voxels.
     */
    const val SELF_VOXEL_GRACE_MS = 2 * 60_000L
    private const val IMS_SAFETY_MS = 60_000L

    /**
     * How long after a visit a tile without a date is first believed. BlueMap draws what the server has
     * saved, up to five minutes behind (its autosave), and takes a while to draw it.
     */
    const val UNDATED_GRACE_MS = 10 * 60_000L

    /**
     * How long you may have been there after a square was last known to be as recorded: BlueMap only says
     * every 30 seconds that nothing changed, and that may be up to a minute before you left.
     */
    const val KNOWN_SLACK_MS = 90_000L

    enum class ChunkAction {
        SKIP,
        FILL_EMPTY,
        REPLACE,
        REPLACE_IF_TILE_NEWER,
    }

    /**
     * Stage 1 (pre-fetch) decision for a single chunk in Voxy:
     * - Currently loaded chunks are never touched (`SKIP`).
     * - BlueMap-owned chunks (`syncedPacked > 0`) immediately upgrade or downgrade when target
     *   quality changes (downgrades only when [allowQualityDowngrade] is true).
     * - Empty Voxy chunks are filled (`FILL_EMPTY`).
     * - Self-generated / external chunks stay protected while recent (`visitSeenMs` within
     *   [SELF_VOXEL_GRACE_MS]), and otherwise only get replaced if the BlueMap tile is proven newer
     *   (`REPLACE_IF_TILE_NEWER`).
     */
    fun planChunk(
        isLoadedNow: Boolean,
        emptyInVoxy: Boolean,
        syncedPacked: Int,
        visitSeenMs: Long,
        coverBeforeMs: Long,
        targetHires3d: Boolean,
        allowQualityDowngrade: Boolean,
        isLiveSse: Boolean,
        checkContentHash: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): ChunkAction {
        if (isLoadedNow) return ChunkAction.SKIP
        if (emptyInVoxy) return ChunkAction.FILL_EMPTY
        if (syncedPacked > 0) {
            val existing3d = VoxySyncIndex.isHires3d(syncedPacked)
            if (!existing3d && targetHires3d) return ChunkAction.REPLACE
            if (existing3d && !targetHires3d) return if (allowQualityDowngrade) ChunkAction.REPLACE else ChunkAction.SKIP
            return if (isLiveSse || checkContentHash) ChunkAction.REPLACE else ChunkAction.SKIP
        }
        if (coverBeforeMs > 0L && (visitSeenMs == 0L || visitSeenMs < coverBeforeMs)) return ChunkAction.REPLACE
        if (visitSeenMs > 0L) {
            if (nowMs - visitSeenMs <= SELF_VOXEL_GRACE_MS) return ChunkAction.SKIP
            return ChunkAction.REPLACE_IF_TILE_NEWER
        }
        return if (isLiveSse) ChunkAction.REPLACE_IF_TILE_NEWER else ChunkAction.SKIP
    }

    /**
     * Stage 2 (post-fetch) check once the BlueMap tile's [tileModifiedMs] and [tileHash24] are known.
     * Never fabricates a `nowMs` timestamp for player-visited chunks (`visitSeenMs > 0L`) when the
     * server omits `Last-Modified`, as that would write old land over yours: those need [isNewer]'s proof.
     */
    fun shouldApplyTile(
        action: ChunkAction,
        syncedPacked: Int,
        targetHires3d: Boolean,
        visitSeenMs: Long,
        tileModifiedMs: Long,
        tileHash24: Int,
        isLiveSse: Boolean,
        changedAfterMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = when (action) {
        ChunkAction.SKIP -> false
        ChunkAction.FILL_EMPTY -> true
        ChunkAction.REPLACE -> {
            if (syncedPacked > 0) {
                val existing3d = VoxySyncIndex.isHires3d(syncedPacked)
                if (existing3d != targetHires3d) true
                else VoxySyncIndex.hashOf(syncedPacked) != tileHash24
            } else {
                true
            }
        }
        ChunkAction.REPLACE_IF_TILE_NEWER -> {
            if (visitSeenMs > 0L) isNewer(visitSeenMs, tileModifiedMs, changedAfterMs, nowMs) else tileModifiedMs > 0L || isLiveSse
        }
    }

    /**
     * Whether tiles downloaded at [nowMs] show newer ground than you saw at [visitSeenMs]. By the latest
     * date they have; or, for one without a date, by [changedAfterMs], a time after which BlueMap is known to have drawn it again: when
     * it said so, or when it last looked as recorded ([FlatRecord]); 0 if there is none, and then
     * what you saw stays.
     */
    fun isNewer(visitSeenMs: Long, tileModifiedMs: Long, changedAfterMs: Long, nowMs: Long): Boolean =
        tileModifiedMs > visitSeenMs + SELF_VOXEL_GRACE_MS ||
            changedAfterMs > 0L && visitSeenMs <= changedAfterMs && nowMs >= visitSeenMs + UNDATED_GRACE_MS

    /** When a tile without a date is worth another look, as only [UNDATED_GRACE_MS] speaks against it now; 0 if it is not. */
    fun lookAgainAt(visitSeenMs: Long, changedAfterMs: Long, nowMs: Long): Long =
        if (visitSeenMs in 1L..changedAfterMs && nowMs < visitSeenMs + UNDATED_GRACE_MS) visitSeenMs + UNDATED_GRACE_MS else 0L

    /**
     * Conservative `If-Modified-Since` header when every wanted chunk under a tile is
     * [ChunkAction.REPLACE_IF_TILE_NEWER] with a known visit timestamp.
     */
    fun ifModifiedSinceHeader(minVisitSeenMs: Long, serverClockOffsetMs: Long?): String? {
        if (minVisitSeenMs <= 0L || serverClockOffsetMs == null) return null
        val threshold = (minVisitSeenMs + SELF_VOXEL_GRACE_MS + serverClockOffsetMs - IMS_SAFETY_MS).coerceAtLeast(1_000L)
        return BlueMap.formatHttpDate(threshold)
    }
}
