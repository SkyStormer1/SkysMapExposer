package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.InRegion
import kotlin.math.abs

/**
 * Chunks on their way to your map, gathered by map region (32 x 32 chunks). Opening, copying and saving a region is what
 * takes the time, so one is only handed out once nothing more came for it for a moment, and then with everything there is.
 * The nearest goes first. Any thread.
 */
internal class MapQueue<T : Any>(private val most: Int) {

    /** What is waiting for one region, by chunk (`z * 32 + x`). */
    class Batch<T : Any>(val regionX: Int, val regionZ: Int, val since: Long) {
        internal val chunks = arrayOfNulls<Any>(CHUNKS)
        var count = 0
            internal set
        internal var last = since
        internal var tries = 0
        internal var notBefore = 0L

        @Suppress("UNCHECKED_CAST")
        operator fun get(index: Int): T? = chunks[index] as T?

        /** False if it had one there already, which is gone now. */
        internal fun put(index: Int, value: T): Boolean {
            val isNew = chunks[index] == null
            chunks[index] = value
            if (isNew) count++
            return isNew
        }
    }

    private val waiting = HashMap<Long, Batch<T>>()

    /** Handed out, and not done yet. */
    private val out = HashMap<Long, Batch<T>>()

    /** When each region was last written. */
    private val doneAt = HashMap<Long, Long>()
    private val dropped = ArrayList<Long>()

    /** How many chunks are waiting or handed out. */
    @Volatile var size = 0
        private set

    /** When a region was last handed out or done. */
    @Volatile var movedAt = 0L
        private set

    val isFull: Boolean get() = size >= most

    /** Takes in a chunk, over an older copy of it. False if there is no room. */
    @Synchronized
    fun add(chunkX: Int, chunkZ: Int, value: T, now: Long): Boolean {
        val key = Protocol.pack(chunkX shr 5, chunkZ shr 5)
        val index = indexOf(chunkX, chunkZ)
        if (isFull && waiting[key]?.get(index) == null) return false
        val batch = waiting.getOrPut(key) { Batch(chunkX shr 5, chunkZ shr 5, now) }
        if (size == 0) movedAt = now
        if (batch.put(index, value)) size++
        batch.last = now
        return true
    }

    /** What is on its way for a chunk, or null. */
    @Synchronized
    fun find(chunkX: Int, chunkZ: Int): T? {
        val key = Protocol.pack(chunkX shr 5, chunkZ shr 5)
        val index = indexOf(chunkX, chunkZ)
        return waiting[key]?.get(index) ?: out[key]?.get(index)
    }

    /** The region to write now, the nearest to a chunk that is ready. It counts as handed out until [done] or [putBack]. */
    @Synchronized
    fun next(chunkX: Int, chunkZ: Int, now: Long): Batch<T>? {
        val crowded = size >= most / 4 * 3
        val (key, batch) = waiting.entries
            .filter { (key, batch) -> key !in out && isReady(batch, doneAt[key], crowded, now) }
            .minByOrNull { (_, batch) -> maxOf(abs(batch.regionX - (chunkX shr 5)), abs(batch.regionZ - (chunkZ shr 5))) } ?: return null
        waiting.remove(key)
        out[key] = batch
        movedAt = now
        return batch
    }

    private fun isReady(batch: Batch<T>, doneAt: Long?, crowded: Boolean, now: Long): Boolean = when {
        now < batch.notBefore -> false
        batch.count == CHUNKS -> true
        // Room is needed, and this one makes some.
        crowded && batch.count >= WORTH_IT -> true
        doneAt != null && now - doneAt < REST_MS -> false
        else -> now - batch.last >= QUIET_MS || now - batch.since >= LONGEST_MS
    }

    /** [batch] is written, all but the chunks of [left], which are tried again. */
    @Synchronized
    fun done(batch: Batch<T>, now: Long, left: Collection<Int> = emptyList()) {
        val key = Protocol.pack(batch.regionX, batch.regionZ)
        if (out[key] !== batch) return
        out.remove(key)
        movedAt = now
        doneAt.values.removeIf { now - it > REST_MS }
        doneAt[key] = now
        size -= batch.count
        if (left.isEmpty()) return
        val rest = Batch<T>(batch.regionX, batch.regionZ, now)
        rest.tries = batch.tries
        left.forEach { index -> batch[index]?.let { rest.put(index, it) } }
        size += rest.count
        again(key, rest, now, failed = true)
    }

    /** [batch] could not be written now. After it [failed] too often its chunks are [takeDropped]. */
    @Synchronized
    fun putBack(batch: Batch<T>, now: Long, failed: Boolean) {
        val key = Protocol.pack(batch.regionX, batch.regionZ)
        if (out[key] !== batch) return
        out.remove(key)
        again(key, batch, now, failed)
    }

    private fun again(key: Long, batch: Batch<T>, now: Long, failed: Boolean) {
        val newer = waiting.remove(key)
        if (failed) {
            batch.tries++
            batch.notBefore = now + TRY_AGAIN_MS * batch.tries
        }
        if (batch.tries >= MAX_TRIES) {
            for (index in 0 until CHUNKS) if (batch[index] != null) dropped += Protocol.pack(InRegion.x(batch.regionX, index), InRegion.z(batch.regionZ, index))
            size -= batch.count
            newer?.let { waiting[key] = it }
            return
        }
        // What came in the meantime is newer.
        if (newer != null) for (index in 0 until CHUNKS) newer[index]?.let { if (!batch.put(index, it)) size-- }
        if (newer != null) batch.last = newer.last
        waiting[key] = batch
    }

    /** The chunks given up on since the last call. */
    @Synchronized
    fun takeDropped(): List<Long> = dropped.toList().also { dropped.clear() }

    @Synchronized
    fun clear() {
        waiting.clear()
        out.clear()
        dropped.clear()
        size = 0
    }

    companion object {
        const val CHUNKS = 1024

        /** A region with less in it waits for more, as long as more keeps coming. */
        const val QUIET_MS = 4_000L
        const val LONGEST_MS = 30_000L

        /** A region that was just written is left alone for this long, so a farm that never stops does not have it saved all day. */
        const val REST_MS = 60_000L
        const val WORTH_IT = 128
        const val MAX_TRIES = 4
        const val TRY_AGAIN_MS = 10_000L

        fun indexOf(chunkX: Int, chunkZ: Int): Int = InRegion.index(chunkX, chunkZ)
    }
}
