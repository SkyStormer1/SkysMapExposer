package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.ChunkRecord
import com.skystormer.skysmapexposer.chunkKey
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import java.nio.file.Path
import java.util.concurrent.Executor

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
    folder: Path, io: Executor, prefix: String = "visits", private val startFrom: VisitLog? = null, named: (String) -> String = { it },
) : ChunkRecord(folder, io, prefix, MAGIC, "visit", named) {

    private val recentMillis = HashMap<String, Long2LongOpenHashMap>()

    @Synchronized
    fun record(dimension: String, chunkX: Int, chunkZ: Int, minute: Int, nowMs: Long = System.currentTimeMillis()) {
        val key = chunkKey(chunkX, chunkZ)
        val visits = valuesIn(dimension)
        if (visits.put(key, minute) != minute) changed(dimension, key, minute)
        recentMillis.getOrPut(dimension) { Long2LongOpenHashMap().also { it.defaultReturnValue(0L) } }.put(key, nowMs)
    }

    /** Only notes [value] for the chunk, for a record whose numbers are not the minute something happened just now. */
    @Synchronized
    fun note(dimension: String, chunkX: Int, chunkZ: Int, value: Int) {
        val key = chunkKey(chunkX, chunkZ)
        if (valuesIn(dimension).put(key, value) != value) changed(dimension, key, value)
    }

    /** [note], or [forget] where [value] is 0. */
    fun set(dimension: String, chunkX: Int, chunkZ: Int, value: Int) =
        if (value == 0) forget(dimension, chunkX, chunkZ) else note(dimension, chunkX, chunkZ, value)

    /** Exact millisecond timestamp if seen this session, else `lastSeen * 60_000L`, else `0L`. */
    @Synchronized
    fun lastSeenMillis(dimension: String, chunkX: Int, chunkZ: Int): Long {
        val key = chunkKey(chunkX, chunkZ)
        val exact = recentMillis[dimension]?.get(key) ?: 0L
        if (exact > 0L) return exact
        val minute = valuesIn(dimension).get(key)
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
        if (valuesIn(dimension).remove(key) != 0) changed(dimension, key, 0)
    }

    /** The minute the chunk was last loaded, or 0 if this mod has never seen it. */
    @Synchronized
    fun lastSeen(dimension: String, chunkX: Int, chunkZ: Int): Int =
        valuesIn(dimension).get(chunkKey(chunkX, chunkZ))

    /** The regions (x, z) with a chunk whose value [fits]. */
    fun regionsWith(dimension: String, fits: (chunkX: Int, chunkZ: Int, value: Int) -> Boolean): Set<Pair<Int, Int>> {
        val found = HashSet<Pair<Int, Int>>()
        forEach(dimension) { x, z, value -> if (fits(x, z, value)) found += (x shr 5) to (z shr 5) }
        return found
    }

    /** Every chunk on the record, as it is now. */
    fun forEach(dimension: String, what: (chunkX: Int, chunkZ: Int, value: Int) -> Unit) {
        for ((key, value) in synchronized(this) { Long2IntOpenHashMap(valuesIn(dimension)) }) what(key.toInt(), (key shr 32).toInt(), value)
    }

    @Synchronized
    fun count(dimension: String): Int = valuesIn(dimension).size

    override fun startOf(dimension: String): Long2IntOpenHashMap? = startFrom?.copyOf(dimension)

    @Synchronized
    private fun copyOf(dimension: String): Long2IntOpenHashMap = Long2IntOpenHashMap(valuesIn(dimension))

    private companion object {
        const val MAGIC = 0x4D425631 // "MBV1"
    }
}
