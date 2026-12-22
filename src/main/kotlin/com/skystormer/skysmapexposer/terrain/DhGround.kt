package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.chunkKey
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * The chunks this mod gave Distant Horizons, each with DH's own hash of it. DH keeps no note of where its
 * terrain came from, but it does keep a hash of the last chunk it was given at each place, to skip ones
 * it has already. While that is still ours, so is the ground; once you go there, with or without this mod
 * installed, it is the hash of the real chunk.
 *
 * DH takes a chunk in later than it is given one, so the hash it had just before is kept too.
 */
class DhGround(private val folder: Path, private val io: Executor) {

    private val byDimension = HashMap<String, Long2LongOpenHashMap>()
    private val changed = HashSet<String>()

    /** Notes a chunk given to DH, whose hash is [hash], where DH's own was [before] until then. */
    @Synchronized
    fun gave(dimension: String, chunkX: Int, chunkZ: Int, hash: Int, before: Int) {
        entriesIn(dimension).put(chunkKey(chunkX, chunkZ), pack(hash, before))
        changed.add(dimension)
    }

    /** Whether the chunk is still ours, given DH's hash of it [now]. */
    @Synchronized
    fun isOurs(dimension: String, chunkX: Int, chunkZ: Int, now: Int): Boolean {
        val entry = entry(dimension, chunkX, chunkZ) ?: return false
        return now == hashOf(entry) || now == beforeOf(entry)
    }

    /** Whether DH has taken in what it was last given, given its hash of the chunk [now]. */
    @Synchronized
    fun hasLanded(dimension: String, chunkX: Int, chunkZ: Int, now: Int): Boolean =
        entry(dimension, chunkX, chunkZ)?.let { hashOf(it) == now } ?: false

    @Synchronized
    fun forget(dimension: String, chunkX: Int, chunkZ: Int) {
        val entries = entriesIn(dimension)
        val key = chunkKey(chunkX, chunkZ)
        if (!entries.containsKey(key)) return
        entries.remove(key)
        changed.add(dimension)
    }

    @Synchronized
    fun save() {
        for (dimension in changed) {
            val copy = Long2LongOpenHashMap(entriesIn(dimension))
            val path = fileFor(dimension)
            try {
                io.execute { write(path, copy) }
            } catch (_: RejectedExecutionException) {
                break
            }
        }
        changed.clear()
    }

    private fun entry(dimension: String, chunkX: Int, chunkZ: Int): Long? {
        val entries = entriesIn(dimension)
        val key = chunkKey(chunkX, chunkZ)
        return if (entries.containsKey(key)) entries.get(key) else null
    }

    private fun entriesIn(dimension: String): Long2LongOpenHashMap = byDimension.getOrPut(dimension) {
        val entries = Long2LongOpenHashMap()
        SafeFiles.readRecord(fileFor(dimension), MAGIC, "Distant Horizons ground") { input ->
            repeat(input.readInt()) { entries.put(input.readLong(), input.readLong()) }
        }
        entries
    }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, "dh-ground", dimension)

    private fun write(path: Path, entries: Long2LongOpenHashMap) = SafeFiles.writeRecord(path, MAGIC) { output ->
        output.writeInt(entries.size)
        val all = entries.long2LongEntrySet().fastIterator()
        while (all.hasNext()) {
            val entry = all.next()
            output.writeLong(entry.longKey)
            output.writeLong(entry.longValue)
        }
    }

    private companion object {
        const val MAGIC = 0x44484731 // "DHG1"

        fun pack(hash: Int, before: Int): Long = (hash.toLong() shl 32) or (before.toLong() and 0xFFFFFFFFL)
        fun hashOf(entry: Long): Int = (entry ushr 32).toInt()
        fun beforeOf(entry: Long): Int = entry.toInt()
    }
}
