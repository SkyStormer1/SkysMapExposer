package com.skystormer.skysmapexposer.terrain

import net.minecraft.world.level.ChunkPos

/**
 * What was given to Distant Horizons, by a fill or live sync, and is not known yet to be taken in: as [VoxyInLine] for Voxy.
 * DH takes chunks in some time after it is given them, and may throw away what waits. The records say a chunk is there as soon
 * as it is given, so one DH never took is put in doubt and looked at again. DH's own hash of a chunk tells. Any thread.
 */
class DhInLine {
    /** A chunk DH was given: the [hash] it will have for it, the sync [record] noted, and when. */
    class Given(val hash: Int, val record: Int, val at: Long)

    /** By dimension: DH only says something of the one you are in. */
    private val waiting = HashMap<String, HashMap<ChunkPos, Given>>()

    @Synchronized
    fun gave(dimension: String, pos: ChunkPos, hash: Int, record: Int, at: Long = System.currentTimeMillis()) {
        waiting.getOrPut(dimension) { HashMap() }[pos] = Given(hash, record, at)
    }

    @Synchronized
    fun isWaiting(dimension: String, pos: ChunkPos): Boolean = waiting[dimension]?.containsKey(pos) ?: false

    /**
     * Lets go of the chunks of [dimension] DH has taken in, and returns those it did not. [inLine] says whether DH still has one
     * waiting, [hashNow] what hash it has for a place. Not on the client thread: DH may read its files for that.
     */
    fun look(dimension: String, inLine: (ChunkPos) -> Boolean, hashNow: (ChunkPos) -> Int?, now: Long = System.currentTimeMillis()): Map<ChunkPos, Given> {
        val given = synchronized(this) { waiting[dimension]?.toMap() } ?: return emptyMap()
        val lost = HashMap<ChunkPos, Given>()
        for ((pos, chunk) in given) {
            if (inLine(pos)) continue
            val taken = hashNow(pos) == chunk.hash
            // Below 0 the clock was set back: not waited for until it has caught up.
            if (!taken && now - chunk.at in 0 until DhGround.TAKING_IN_MS) continue
            // Not if it was given another one meanwhile.
            val gone = synchronized(this) { waiting[dimension]?.remove(pos, chunk) ?: false }
            if (gone && !taken) lost[pos] = chunk
        }
        return lost
    }

    /** You left, and DH lets go of what waits: what may still have been in it, by dimension, which is not waited for any more. */
    @Synchronized
    fun leave(): Map<String, Map<ChunkPos, Given>> = waiting.mapValues { it.value.toMap() }.also { waiting.clear() }
}
