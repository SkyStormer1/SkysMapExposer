package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.RecordJournal
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.SavedRecord
import com.skystormer.skysmapexposer.chunkKey
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * When you last had each chunk loaded, per dimension, for one server. The same record, under
 * another [prefix], keeps when a download last wrote a guessed biome into each chunk
 * ([com.skystormer.skysmapexposer.biomes.DownloadedGuesses]).
 *
 * This is what "my map data is old" means. Xaero redraws a chunk whenever the server sends it to
 * you, so the last time a chunk was loaded is the date of what your map shows there. Xaero does not
 * keep that date itself, so this does, from the moment the mod is installed; anything older falls
 * back to the date on Xaero's region file (see [RegionAges]).
 *
 * Written on the client thread; also read off it (map readers and writers, through [MapAge]), so every
 * use is under this object's lock, which the client thread almost always has to itself.
 *
 * A dimension with no file of its own yet starts as a copy of what [startFrom] has of it, once.
 */
class VisitLog(
    private val folder: Path, private val io: Executor, private val prefix: String = "visits", private val startFrom: VisitLog? = null,
) : SavedRecord {

    private val byDimension = HashMap<String, Long2IntOpenHashMap>()
    private val recentMillis = HashMap<String, Long2LongOpenHashMap>()
    private val changed = HashSet<String>()
    private val journal = RecordJournal(::fileFor)

    @Synchronized
    fun record(dimension: String, chunkX: Int, chunkZ: Int, minute: Int, nowMs: Long = System.currentTimeMillis()) {
        val key = chunkKey(chunkX, chunkZ)
        val visits = visitsIn(dimension)
        if (visits.put(key, minute) != minute) changed(dimension, key, minute)
        recentMillis.getOrPut(dimension) { Long2LongOpenHashMap().also { it.defaultReturnValue(0L) } }.put(key, nowMs)
    }

    /** Only notes [value] for the chunk, for a record whose numbers are not the minute something happened just now. */
    @Synchronized
    fun note(dimension: String, chunkX: Int, chunkZ: Int, value: Int) {
        val key = chunkKey(chunkX, chunkZ)
        if (visitsIn(dimension).put(key, value) != value) changed(dimension, key, value)
    }

    /** [note], or [forget] where [value] is 0. */
    fun set(dimension: String, chunkX: Int, chunkZ: Int, value: Int) =
        if (value == 0) forget(dimension, chunkX, chunkZ) else note(dimension, chunkX, chunkZ, value)

    private fun changed(dimension: String, key: Long, value: Int) {
        changed.add(dimension)
        journal.changed(dimension, key, value)
    }

    /** Exact millisecond timestamp if seen this session, else `lastSeen * 60_000L`, else `0L`. */
    @Synchronized
    fun lastSeenMillis(dimension: String, chunkX: Int, chunkZ: Int): Long {
        val key = chunkKey(chunkX, chunkZ)
        val exact = recentMillis[dimension]?.get(key) ?: 0L
        if (exact > 0L) return exact
        val minute = visitsIn(dimension).get(key)
        return if (minute > 0) minute.toLong() * 60_000L else 0L
    }

    /** Whether you were there within [VoxySyncPolicy.SELF_VOXEL_GRACE_MS]: other mods may still be saving the real chunk. */
    fun seenJustNow(dimension: String, chunkX: Int, chunkZ: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        val seen = lastSeenMillis(dimension, chunkX, chunkZ)
        return seen > 0L && nowMs - seen <= VoxySyncPolicy.SELF_VOXEL_GRACE_MS
    }

    /** Whether you were there after [atMs], or so shortly before it that other mods may not have had the real chunk saved by then. */
    fun seenSince(dimension: String, chunkX: Int, chunkZ: Int, atMs: Long): Boolean =
        lastSeenMillis(dimension, chunkX, chunkZ) > atMs - VoxySyncPolicy.SELF_VOXEL_GRACE_MS

    /** Takes the chunk off the record, as if never seen. */
    @Synchronized
    fun forget(dimension: String, chunkX: Int, chunkZ: Int) {
        val key = chunkKey(chunkX, chunkZ)
        if (visitsIn(dimension).remove(key) != 0) changed(dimension, key, 0)
    }

    /** The minute the chunk was last loaded, or 0 if this mod has never seen it. */
    @Synchronized
    fun lastSeen(dimension: String, chunkX: Int, chunkZ: Int): Int =
        visitsIn(dimension).get(chunkKey(chunkX, chunkZ))

    /** The regions (x, z) with a chunk whose value [fits]. */
    fun regionsWith(dimension: String, fits: (chunkX: Int, chunkZ: Int, value: Int) -> Boolean): Set<Pair<Int, Int>> {
        val found = HashSet<Pair<Int, Int>>()
        forEach(dimension) { x, z, value -> if (fits(x, z, value)) found += (x shr 5) to (z shr 5) }
        return found
    }

    /** Every chunk on the record, as it is now. */
    fun forEach(dimension: String, what: (chunkX: Int, chunkZ: Int, value: Int) -> Unit) {
        for ((key, value) in synchronized(this) { Long2IntOpenHashMap(visitsIn(dimension)) }) what(key.toInt(), (key shr 32).toInt(), value)
    }

    @Synchronized
    fun count(dimension: String): Int = visitsIn(dimension).size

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
        val copy = Long2IntOpenHashMap(visitsIn(dimension));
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

    private fun visitsIn(dimension: String): Long2IntOpenHashMap =
        byDimension.getOrPut(dimension) {
            val file = fileFor(dimension)
            val visits = if (startFrom == null || Files.exists(file)) read(file)
            // Saved even if empty, so it is never started from the other again.
            else startFrom.copyOf(dimension).also { changed.add(dimension) }
            // The game closed before these were in the whole file.
            if (journal.read(dimension) { key, value -> if (value == 0) visits.remove(key) else visits.put(key, value) }) changed.add(dimension)
            visits
        }

    @Synchronized
    private fun copyOf(dimension: String): Long2IntOpenHashMap = Long2IntOpenHashMap(visitsIn(dimension)).also { it.defaultReturnValue(0) }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, prefix, dimension)

    private fun read(path: Path): Long2IntOpenHashMap {
        val visits = Long2IntOpenHashMap()
        visits.defaultReturnValue(0)
        SafeFiles.readRecord(path, MAGIC, "visit") { input -> repeat(input.readInt()) { visits.put(input.readLong(), input.readInt()) } }
        return visits
    }

    private fun write(path: Path, visits: Long2IntOpenHashMap) = SafeFiles.writeRecord(path, MAGIC) { output ->
        output.writeInt(visits.size)
        val entries = visits.long2IntEntrySet().fastIterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            output.writeLong(entry.longKey)
            output.writeInt(entry.intValue)
        }
    }

    private companion object {
        const val MAGIC = 0x4D425631 // "MBV1"
    }
}
