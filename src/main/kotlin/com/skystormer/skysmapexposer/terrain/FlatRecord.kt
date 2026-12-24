package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.packXZ
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * What BlueMap's flat tiles looked like when the 3D ground Voxy has under them was last known to be up to
 * date, as one hash for each square of [CELL] blocks. Live sync's check ([LiveSync]) compares the
 * flat tiles with this and downloads 3D tiles only where they differ: BlueMap's own web server sends a
 * tile whole each time, never "unchanged", and there are hundreds of 3D tiles under each flat one.
 *
 * A square's hash is always from before its 3D tiles were downloaded, so a change in between is looked
 * at once too often, never missed. A change that cannot be seen from above is not found this way; those
 * come with BlueMap's live updates. [UNKNOWN] squares count as changed.
 *
 * Each square also has the time it was last known to look like that. BlueMap's own web server gives its
 * tiles no date, so this is what tells a change made since you were there from one you have seen
 * ([VoxySyncPolicy.isNewer]). While BlueMap says itself what changes, silence keeps a square known
 * ([heard]); so what you explored just before you left the server is still told apart when you come back.
 *
 * Bobby and Distant Horizons have a record each under another [prefix], for the ground filled in there ([CopySync]).
 */
class FlatRecord(private val folder: Path, private val io: Executor, private val prefix: String = "voxy-flat") {

    private val byDimension = HashMap<String, Long2ObjectOpenHashMap<IntArray>>()
    private val times = HashMap<String, Long2ObjectOpenHashMap<LongArray>>()
    private val changed = HashSet<String>()

    /** Flat tiles BlueMap said it changed and when, until they are looked at again. */
    private val stale = HashMap<String, Long2LongOpenHashMap>()

    /** Squares found to differ and not dealt with yet: their hash is no longer what BlueMap has. */
    private val open = HashSet<Triple<String, Long, Int>>()

    /** How many blocks a side a flat tile of each dimension has, once it was looked for. */
    private val sizes = HashMap<String, Int>()

    /** When live sync last checked each dimension, this session. */
    val checkedAt = ConcurrentHashMap<String, Long>()

    /** Whether flat tile ([tileX], [tileZ]), of [size] blocks a side, is on record. */
    @Synchronized
    fun has(dimension: String, tileX: Int, tileZ: Int, size: Int): Boolean {
        sizes[dimension] = size
        return stored(dimension, tileX, tileZ, cells(size)) != null
    }

    /** Puts a flat tile on record; the squares [had] says Voxy already has 3D ground in stay [UNKNOWN], as that may be older. */
    @Synchronized
    fun start(dimension: String, tileX: Int, tileZ: Int, hashes: IntArray, at: Long, had: (Int) -> Boolean) {
        if (stored(dimension, tileX, tileZ, hashes.size) != null) return
        val key = packXZ(tileX, tileZ)
        tilesIn(dimension).put(key, IntArray(hashes.size) { if (had(it)) UNKNOWN else hashes[it] })
        timesIn(dimension).put(key, LongArray(hashes.size) { if (had(it)) 0L else at })
        lookedAt(dimension, key, at)
        changed.add(dimension)
    }

    /**
     * New ground is about to be filled from 3D tiles still to be downloaded, or from this flat tile itself. Its squares go on
     * record as they are now, so a change from here on stands out; those that [had] older ground changed since are to be looked at again.
     */
    @Synchronized
    fun beforeFill(dimension: String, tileX: Int, tileZ: Int, hashes: IntArray, at: Long, had: (Int) -> Boolean) {
        val old = stored(dimension, tileX, tileZ, hashes.size) ?: return start(dimension, tileX, tileZ, hashes, at, had)
        for (cell in hashes.indices) {
            if (old[cell] == hashes[cell] || old[cell] == UNKNOWN) continue
            if (had(cell)) {
                old[cell] = AGAIN
                changed.add(dimension)
            } else set(dimension, tileX, tileZ, hashes.size, cell, hashes[cell], at)
        }
    }

    /**
     * The squares of a flat tile downloaded at [at] that are not as recorded, given its [hashes], each with
     * when it was last known to be as recorded, 0 if never. The others are known to be so at [at].
     */
    @Synchronized
    fun compare(dimension: String, tileX: Int, tileZ: Int, hashes: IntArray, at: Long): Map<Int, Long> {
        val differing = differing(dimension, tileX, tileZ, hashes)
        val old = stored(dimension, tileX, tileZ, hashes.size) ?: return differing.associateWith { 0L }
        val key = packXZ(tileX, tileZ)
        val known = timesIn(dimension).get(key) ?: return differing.associateWith { 0L }
        for (cell in old.indices) {
            if (old[cell] == hashes[cell]) {
                known[cell] = maxOf(known[cell], at)
                open.remove(Triple(dimension, key, cell))
            } else open.add(Triple(dimension, key, cell))
        }
        lookedAt(dimension, key, at)
        changed.add(dimension)
        return differing.associateWith { if (old[it] == UNKNOWN) 0L else known[it] }
    }

    /**
     * BlueMap was listened to without a gap from [since] to [until]: what was known in that time and not
     * said to have changed is still so.
     */
    @Synchronized
    fun heard(dimension: String, since: Long, until: Long) {
        if (since <= 0L || until <= since) return
        for (entry in timesIn(dimension).long2ObjectEntrySet()) hearTile(dimension, entry.longKey, entry.value, since, until)
    }

    /** BlueMap said at [at] that it changed a flat tile, having been listened to from [since]. */
    @Synchronized
    fun markChanged(dimension: String, tileX: Int, tileZ: Int, since: Long, at: Long) {
        val key = packXZ(tileX, tileZ)
        timesIn(dimension).get(key)?.let { if (since in 1L until at) hearTile(dimension, key, it, since, at) }
        stale.getOrPut(dimension) { Long2LongOpenHashMap() }.put(key, at)
    }

    private fun hearTile(dimension: String, key: Long, known: LongArray, since: Long, until: Long) {
        if (stale[dimension]?.containsKey(key) == true) return
        for (cell in known.indices) {
            if (known[cell] !in since until until || Triple(dimension, key, cell) in open) continue
            known[cell] = until
            changed.add(dimension)
        }
    }

    /**
     * BlueMap changed the blocks [x], [z] after [at], and that is not in the ground yet: the squares over them, in flat tiles of
     * [size] blocks, count as changed until they are [set]. The change may be one that cannot be seen from above. Returns those flat tiles.
     */
    @Synchronized
    fun lookAgain(dimension: String, x: IntRange, z: IntRange, size: Int, at: Long): Set<Pair<Int, Int>> {
        val tiles = HashSet<Pair<Int, Int>>()
        for (tileX in Math.floorDiv(x.first, size)..Math.floorDiv(x.last, size)) for (tileZ in Math.floorDiv(z.first, size)..Math.floorDiv(z.last, size)) {
            tiles += tileX to tileZ
            val hashes = stored(dimension, tileX, tileZ, cells(size)) ?: continue
            val key = packXZ(tileX, tileZ)
            val known = timesIn(dimension).get(key)
            for (cell in hashes.indices) {
                val (xs, zs) = blocks(tileX, tileZ, size, cell)
                if (xs.last < x.first || xs.first > x.last || zs.last < z.first || zs.first > z.last || hashes[cell] == UNKNOWN) continue
                known[cell] = if (hashes[cell] == AGAIN) maxOf(known[cell], at) else at
                hashes[cell] = AGAIN
                open.add(Triple(dimension, key, cell))
                changed.add(dimension)
            }
        }
        return tiles
    }

    /** As [lookAgain], in flat tiles of the size last looked for ([has]); nothing if none was. */
    @Synchronized
    fun lookAgain(dimension: String, x: IntRange, z: IntRange, at: Long) {
        lookAgain(dimension, x, z, sizes[dimension] ?: return, at)
    }

    private fun lookedAt(dimension: String, key: Long, at: Long) {
        stale[dimension]?.let { if (it.containsKey(key) && it.get(key) < at) it.remove(key) }
    }

    /** The squares of a flat tile that are not as recorded, given its [hashes] now. */
    @Synchronized
    fun differing(dimension: String, tileX: Int, tileZ: Int, hashes: IntArray): List<Int> {
        val old = stored(dimension, tileX, tileZ, hashes.size) ?: return hashes.indices.toList()
        return hashes.indices.filter { old[it] != hashes[it] }
    }

    /** Square [cell] of [cells] in a flat tile is up to date with one downloaded at [at] whose hash there is [hash]. */
    @Synchronized
    fun set(dimension: String, tileX: Int, tileZ: Int, cells: Int, cell: Int, hash: Int, at: Long) {
        val key = packXZ(tileX, tileZ)
        val tile = stored(dimension, tileX, tileZ, cells) ?: IntArray(cells).also {
            tilesIn(dimension).put(key, it)
            timesIn(dimension).put(key, LongArray(cells))
        }
        tile[cell] = hash
        timesIn(dimension).get(key)[cell] = at
        open.remove(Triple(dimension, key, cell))
        changed.add(dimension)
    }

    @Synchronized
    fun save() {
        for (dimension in changed.toList()) {
            val known = timesIn(dimension)
            val copy = tilesIn(dimension).long2ObjectEntrySet().map { Triple(it.longKey, it.value.clone(), known.get(it.longKey).clone()) }
            val path = fileFor(dimension)
            changed.remove(dimension)
            try {
                io.execute { if (!write(path, copy)) synchronized(this) { changed.add(dimension) } } // a full drive: still to be written
            } catch (_: RejectedExecutionException) {
                changed.add(dimension)
                return // the session has ended: still to be written, if by another thread
            }
        }
    }

    /** The tile's hashes, or null when it is not on record or was recorded for another tile size. */
    private fun stored(dimension: String, tileX: Int, tileZ: Int, cells: Int): IntArray? =
        tilesIn(dimension).get(packXZ(tileX, tileZ))?.takeIf { it.size == cells }

    private fun tilesIn(dimension: String): Long2ObjectOpenHashMap<IntArray> {
        byDimension[dimension]?.let { return it }
        val known = Long2ObjectOpenHashMap<LongArray>()
        times[dimension] = known
        return read(fileFor(dimension), known).also { byDimension[dimension] = it }
    }

    private fun timesIn(dimension: String): Long2ObjectOpenHashMap<LongArray> {
        tilesIn(dimension)
        return times.getValue(dimension)
    }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, prefix, dimension)

    private fun read(path: Path, known: Long2ObjectOpenHashMap<LongArray>): Long2ObjectOpenHashMap<IntArray> {
        val tiles = Long2ObjectOpenHashMap<IntArray>()
        SafeFiles.readRecord(path, MAGIC, "flat tile") { input ->
            repeat(input.readInt()) {
                val key = input.readLong()
                val cells = input.readInt()
                check(cells in 1..MAX_CELLS) { "bad size $cells" }
                val hashes = IntArray(cells) { input.readInt() }
                known.put(key, LongArray(cells) { input.readLong() })
                tiles.put(key, hashes)
            }
        }
        return tiles
    }

    private fun write(path: Path, tiles: List<Triple<Long, IntArray, LongArray>>) = SafeFiles.writeRecord(path, MAGIC) { output ->
        output.writeInt(tiles.size)
        for ((key, hashes, known) in tiles) {
            output.writeLong(key)
            output.writeInt(hashes.size)
            hashes.forEach(output::writeInt)
            known.forEach(output::writeLong)
        }
    }

    companion object {
        /** Blocks along a square's side: about a 3D tile. */
        const val CELL = 32
        const val UNKNOWN = 0

        /** The hash of a square known to have changed ([lookAgain]). */
        private const val AGAIN = 2
        private const val MAGIC = 0x56464C32 // "VFL2"
        private const val MAX_CELLS = 1 shl 16

        private fun side(size: Int): Int = (size + CELL - 1) / CELL

        /** How many squares a flat tile of [size] blocks has; those at its far edges may be cut short. */
        fun cells(size: Int): Int = side(size) * side(size)

        /** The world blocks (x, then z) square [cell] of flat tile ([tileX], [tileZ]) covers. */
        fun blocks(tileX: Int, tileZ: Int, size: Int, cell: Int): Pair<IntRange, IntRange> {
            val x = cell % side(size) * CELL
            val z = cell / side(size) * CELL
            return (tileX * size + x until tileX * size + minOf(x + CELL, size)) to
                (tileZ * size + z until tileZ * size + minOf(z + CELL, size))
        }

        /** Each square's hash of [tile]'s colours, heights and light; never one that stands for something else. */
        fun hashes(tile: BlueMapPicture.Tile): IntArray {
            val side = side(tile.size)
            val hashes = IntArray(side * side) { 0x811C9DC5.toInt() }
            for (z in 0 until tile.size) for (x in 0 until tile.size) {
                val i = z * tile.size + x
                val cell = z / CELL * side + x / CELL
                var hash = hashes[cell]
                hash = (hash xor tile.colour[i]) * 0x01000193
                hash = (hash xor tile.height[i].toInt()) * 0x01000193
                hashes[cell] = (hash xor tile.light[i].toInt()) * 0x01000193
            }
            for (i in hashes.indices) if (hashes[i] == UNKNOWN || hashes[i] == AGAIN) hashes[i] = 1
            return hashes
        }

        /** The 3D tiles over the blocks [x], [z]. */
        fun hiresOver(x: IntRange, z: IntRange, layout: BlueMap.HiresLayout): List<Pair<Int, Int>> = buildList {
            for (tx in layout.tileX(x.first)..layout.tileX(x.last)) for (tz in layout.tileZ(z.first)..layout.tileZ(z.last)) add(tx to tz)
        }

        /**
         * Whether live sync should check all its ground again, [sinceMs] after it last finished (or
         * started). After [missed] live updates, though not more often than [MISSED_WAIT_MS]. Else once,
         * for what changed while you were away, and then again and again only while BlueMap is not
         * [listening], as it otherwise says itself what changed, and once live sync has [caughtUp].
         */
        fun checkDue(sinceMs: Long, missed: Boolean, caughtUp: Boolean, checkedOnce: Boolean, listening: Boolean): Boolean =
            (missed && sinceMs >= MISSED_WAIT_MS) || (sinceMs >= CHECK_WAIT_MS && (!checkedOnce || (caughtUp && !listening)))

        /**
         * When live sync starting at [now] counts its last check from: so that the next is due
         * [MISSED_WAIT_MS] after [checkedAt] this session, as it did not listen in between, and the first in [FIRST_WAIT_MS], when BlueMap's live updates are normally connected.
         */
        fun countFrom(now: Long, checkedAt: Long?): Long = maxOf((checkedAt ?: 0L) - (CHECK_WAIT_MS - MISSED_WAIT_MS), now - CHECK_WAIT_MS + FIRST_WAIT_MS)

        const val MISSED_WAIT_MS = 5 * 60_000L
        const val FIRST_WAIT_MS = 10_000L
        const val CHECK_WAIT_MS = 15 * 60_000L
    }
}
