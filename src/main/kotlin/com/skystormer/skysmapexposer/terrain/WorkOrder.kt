package com.skystormer.skysmapexposer.terrain

import kotlin.math.abs

/** Things that failed and are tried again later: after each of [waitsMs] in turn, then given up. Any thread. */
internal class RetryLater<T>(private val waitsMs: List<Long>) {
    private val dueAt = HashMap<T, Long>()
    private val tries = HashMap<T, Int>()

    /** [item] failed at [now]: true when it will be tried again, false when it has had all its tries. */
    @Synchronized
    fun failed(item: T, now: Long): Boolean {
        if (item in dueAt) return true
        val had = tries[item] ?: 0
        if (had >= waitsMs.size) {
            tries.remove(item)
            return false
        }
        tries[item] = had + 1
        dueAt[item] = now + waitsMs[had]
        return true
    }

    /** [item] worked, or is no longer wanted. */
    @Synchronized
    fun done(item: T) {
        tries.remove(item)
        dueAt.remove(item)
    }

    /** The one that has waited longest past its time, taken off the wait; null when none is due. */
    @Synchronized
    fun next(now: Long): T? {
        val due = dueAt.entries.filter { it.value <= now }.minByOrNull { it.value }?.key ?: return null
        dueAt.remove(due)
        return due
    }

    /** Whether [item] has failed before. */
    @Synchronized
    fun again(item: T): Boolean = item in tries

    /** Whether the try [item] is on is its last. */
    @Synchronized
    fun lastTry(item: T): Boolean = (tries[item] ?: 0) >= waitsMs.size

    val waiting: Int @Synchronized get() = dueAt.size

    /** All that are waiting for another try. */
    @Synchronized
    fun rest(): Set<T> = dueAt.keys.toSet()
}

/**
 * The pieces of a fill still to do, nearest to you first: put in [order] again around where you are
 * each time you have moved [REORDER_CHUNKS] or more, so it keeps working outward from you. One thread.
 */
internal class PiecesLeft(
    pieces: List<Pair<Int, Int>>,
    private var aroundX: Int,
    private var aroundZ: Int,
    private val order: (List<Pair<Int, Int>>, Int, Int) -> List<Pair<Int, Int>>,
) {
    private var left = ArrayDeque(order(pieces, aroundX, aroundZ))

    /** The next piece with you in chunk ([x], [z]); null when none is left. */
    fun next(x: Int, z: Int): Pair<Int, Int>? {
        if (left.size > 1 && (abs(x - aroundX) >= REORDER_CHUNKS || abs(z - aroundZ) >= REORDER_CHUNKS)) {
            aroundX = x
            aroundZ = z
            left = ArrayDeque(order(left, x, z))
        }
        return left.removeFirstOrNull()
    }

    /** All that are left. */
    fun rest(): List<Pair<Int, Int>> = left.toList()

    companion object {
        const val REORDER_CHUNKS = 8
    }
}

/** [pieces] of [batch] × [batch] chunks by how far their middles are from chunk ([x], [z]): a circle growing outward. */
internal fun orderPiecesByDistance(pieces: List<Pair<Int, Int>>, x: Int, z: Int, batch: Int = 4): List<Pair<Int, Int>> =
    pieces.sortedBy { (bx, bz) ->
        val dx = (bx * batch + batch / 2 - x).toLong()
        val dz = (bz * batch + batch / 2 - z).toLong()
        dx * dx + dz * dz
    }

/** The fill and Worldmap live sync taking turns, so they never hold their tiles in memory side by side for long. */
internal object WorkTurns {
    const val FILL_MS = 60_000L
    const val SYNC_MS = 20_000L

    /** Whether it is the fill's turn, [sinceStartMs] after it started. */
    fun fills(sinceStartMs: Long): Boolean = Math.floorMod(sinceStartMs, FILL_MS + SYNC_MS) < FILL_MS
}
