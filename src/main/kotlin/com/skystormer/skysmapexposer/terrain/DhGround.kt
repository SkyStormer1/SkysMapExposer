package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.chunkKey
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * The chunks this mod gave Distant Horizons, each with DH's own hash of it. DH keeps no note of where its
 * terrain came from, but it does keep a hash of the last chunk it took in at each place, to skip ones
 * it has already. While that is one of ours, so is the ground; once you go there, with or without this mod
 * installed, it is the hash of the real chunk.
 *
 * Being given a chunk is not taking it in: DH does that later, and may drop it. So until DH has its hash, or
 * for [TAKING_IN_MS], what DH had just before counts as ours too, and the hashes of the chunks given before it stay.
 */
class DhGround(private val folder: Path, private val io: Executor) {

    /** For each chunk: when it was last given one, in seconds, DH's hash just before, and the hashes given, the last one first. */
    private val byDimension = HashMap<String, Long2ObjectOpenHashMap<IntArray>>()
    private val changed = HashSet<String>()

    /** Notes a chunk given to DH at [at], whose hash is [hash], where DH's own was [before] until then. */
    @Synchronized
    fun gave(dimension: String, chunkX: Int, chunkZ: Int, hash: Int, before: Int, at: Long = System.currentTimeMillis()) {
        val entries = entriesIn(dimension)
        val key = chunkKey(chunkX, chunkZ)
        val earlier = entries.get(key)?.drop(GIVEN).orEmpty().filter { it != hash }.take(KEPT_HASHES - 1)
        entries.put(key, intArrayOf((at / 1000).toInt(), before, hash) + earlier)
        changed.add(dimension)
    }

    /** Whether the chunk was ever given and not forgotten since: without that, DH need not be asked for its hash. */
    @Synchronized
    fun knows(dimension: String, chunkX: Int, chunkZ: Int): Boolean = entriesIn(dimension).containsKey(chunkKey(chunkX, chunkZ))

    /** Whether the chunk is still ours, given DH's hash of it [now]. */
    @Synchronized
    fun isOurs(dimension: String, chunkX: Int, chunkZ: Int, now: Int, at: Long = System.currentTimeMillis()): Boolean {
        val entry = entriesIn(dimension).get(chunkKey(chunkX, chunkZ)) ?: return false
        return (now != NONE && (GIVEN until entry.size).any { entry[it] == now }) || (now == entry[BEFORE] && takingIn(entry, now, at))
    }

    /** Whether DH may still take in the chunk it was last given, given its hash [now]: it drops another for the same place meanwhile. */
    @Synchronized
    fun isTakingIn(dimension: String, chunkX: Int, chunkZ: Int, now: Int, at: Long = System.currentTimeMillis()): Boolean =
        entriesIn(dimension).get(chunkKey(chunkX, chunkZ))?.let { takingIn(it, now, at) } ?: false

    private fun takingIn(entry: IntArray, now: Int, at: Long): Boolean = now != entry[GIVEN] && at / 1000 - entry[SINCE] in 0 until TAKING_IN_MS / 1000

    /** Forgets the whole dimension: DH's hashes no longer say whose its ground is. */
    @Synchronized
    fun forgetAll(dimension: String) {
        val entries = entriesIn(dimension)
        if (entries.isEmpty()) return
        entries.clear()
        changed.add(dimension)
    }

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
        for (dimension in changed.toList()) {
            val copy = Long2ObjectOpenHashMap(entriesIn(dimension))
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

    private fun entriesIn(dimension: String): Long2ObjectOpenHashMap<IntArray> = byDimension.getOrPut(dimension) {
        val entries = Long2ObjectOpenHashMap<IntArray>()
        SafeFiles.readRecord(fileFor(dimension), MAGIC, "Distant Horizons ground") { input ->
            repeat(input.readInt()) {
                val key = input.readLong()
                val size = input.readByte().toInt()
                check(size in GIVEN + 1..GIVEN + KEPT_HASHES) { "bad size $size" }
                entries.put(key, IntArray(size) { input.readInt() })
            }
        }
        entries
    }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, "dh-ground", dimension)

    /** An entry is replaced, never changed, so [entries] can be a copy of the map alone. */
    private fun write(path: Path, entries: Long2ObjectOpenHashMap<IntArray>) = SafeFiles.writeRecord(path, MAGIC) { output ->
        output.writeInt(entries.size)
        for (entry in entries.long2ObjectEntrySet()) {
            output.writeLong(entry.longKey)
            output.writeByte(entry.value.size)
            entry.value.forEach(output::writeInt)
        }
    }

    companion object {
        /** How long DH is given to take a chunk in before it counts as dropped. */
        const val TAKING_IN_MS = 2 * 60_000L
        private const val MAGIC = 0x44484732 // "DHG2"

        /** DH's answer for a chunk it has no hash of. */
        private const val NONE = 0

        private const val SINCE = 0
        private const val BEFORE = 1
        private const val GIVEN = 2
        private const val KEPT_HASHES = 3
    }
}
