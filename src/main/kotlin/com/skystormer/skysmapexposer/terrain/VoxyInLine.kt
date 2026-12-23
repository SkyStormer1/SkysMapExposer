package com.skystormer.skysmapexposer.terrain

/**
 * What was given to Voxy and may still be in its queue. Voxy takes chunks in one after another, some time after
 * it is given them, and throws away what still waits when you leave. The records say a chunk is there as soon as it is
 * given, so on leaving, those that may not have made it are put in doubt ([leave]) and looked at again next time.
 *
 * Voxy only says how many sections wait, its own and other mods' among them, so a chunk counts as taken in once no
 * more wait than this mod gave after it: sometimes later than it was, never earlier. Any thread.
 */
class VoxyInLine {
    class Given(val dimension: String, val chunkX: Int, val chunkZ: Int, val record: Int, val upTo: Long)

    private val waiting = ArrayDeque<Given>()
    private var sections = 0L

    /** A section was put in Voxy's queue. */
    @Synchronized
    fun gaveSection() {
        sections++
    }

    /** All of a chunk is in the queue now, and [record] is what the sync record has for it. */
    @Synchronized
    fun gave(dimension: String, chunkX: Int, chunkZ: Int, record: Int) {
        waiting += Given(dimension, chunkX, chunkZ, record, sections)
    }

    /** While you are in a world, now and then: lets go of the chunks Voxy has taken in. [queued] asks how many sections wait. */
    @Synchronized
    fun look(queued: () -> Int) {
        if (waiting.isEmpty()) return
        // Counted before asking: what is given in between only makes this wait longer.
        val given = sections
        val left = queued()
        while (waiting.isNotEmpty() && given - waiting.first().upTo >= left) waiting.removeFirst()
    }

    /** You left, and Voxy lets go of its queue: what may still have been in it, which is not waited for any more. */
    @Synchronized
    fun leave(): List<Given> = waiting.toList().also { waiting.clear() }

    companion object {
        val game = VoxyInLine()
    }
}
