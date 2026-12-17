package com.skystormer.skysmapexposer

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import java.nio.file.Path
import java.util.concurrent.Executor

/**
 * When you last had each chunk loaded, per dimension, for one server.
 *
 * This is what "my map data is old" means. Xaero redraws a chunk whenever the server sends it to
 * you, so the last time a chunk was loaded is the date of what your map shows there. Xaero does not
 * keep that date itself, so this does, from the moment the mod is installed; anything older falls
 * back to the date on Xaero's region file (see [RegionAges]).
 *
 * Written on the client thread; also read off it (Map Sync's readers, through [MapAge]), so every
 * use is under this object's lock, which the client thread almost always has to itself.
 */
class VisitLog(private val folder: Path, private val io: Executor) {

    private val byDimension = HashMap<String, Long2IntOpenHashMap>()
    private val changed = HashSet<String>()

    @Synchronized
    fun record(dimension: String, chunkX: Int, chunkZ: Int, minute: Int) {
        val visits = visitsIn(dimension)
        if (visits.put(chunkKey(chunkX, chunkZ), minute) != minute) changed.add(dimension)
    }

    /** The minute the chunk was last loaded, or 0 if this mod has never seen it. */
    @Synchronized
    fun lastSeen(dimension: String, chunkX: Int, chunkZ: Int): Int =
        visitsIn(dimension).get(chunkKey(chunkX, chunkZ))

    @Synchronized
    fun count(dimension: String): Int = visitsIn(dimension).size

    /**
     * The chunks of [dimension] you loaded yourself, by region (`chunkKey(regionX, regionZ)`): 16
     * longs of bits (chunk `z * 32 + x` within the region), then the newest minute in it. For Sky's
     * Map Sync ([com.skystormer.skysmapexposer.xaero.GroupMapShare]).
     */
    fun regions(dimension: String): Map<Long, LongArray> {
        // A copy taken under the lock (one array copy), walked outside it: the game thread records
        // visits under the same lock, and walking a long log would hold it up.
        val visits = synchronized(this) { visitsIn(dimension).clone() }
        val out = HashMap<Long, LongArray>()
        val entries = visits.long2IntEntrySet().fastIterator()
        while (entries.hasNext()) {
            val e = entries.next()
            val cx = e.longKey.toInt()
            val cz = (e.longKey shr 32).toInt()
            val bits = out.getOrPut(chunkKey(cx shr 5, cz shr 5)) { LongArray(17) }
            val i = (cz and 31) * 32 + (cx and 31)
            bits[i shr 6] = bits[i shr 6] or (1L shl (i and 63))
            if (e.intValue > bits[16]) bits[16] = e.intValue.toLong()
        }
        return out
    }

    /** Writes every dimension that has changed, off the client thread. */
    @Synchronized
    fun save() {
        for (dimension in changed) {
            val copy = Long2IntOpenHashMap(visitsIn(dimension))
            val path = fileFor(dimension)
            io.execute { write(path, copy) }
        }
        changed.clear()
    }

    private fun visitsIn(dimension: String): Long2IntOpenHashMap =
        byDimension.getOrPut(dimension) { read(fileFor(dimension)) }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, "visits", dimension)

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
