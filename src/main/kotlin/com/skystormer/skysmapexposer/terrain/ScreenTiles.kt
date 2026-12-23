package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.lruMap

/**
 * Flat tiles the map on screen downloaded, for live sync to use without downloading them again. They wait in line here, up
 * to [mostWaiting], but only the last [mostHeld] are kept in memory: live sync downloads the others itself when it gets to
 * them. Any thread.
 */
internal class ScreenTiles<T : Any>(mostHeld: Int, private val mostWaiting: Int) {
    private val held = lruMap<Pair<Int, Int>, T>(mostHeld)
    private val waiting = LinkedHashSet<Pair<Int, Int>>()

    /** Taken since they came, so live sync has the newest of them already. */
    private val taken = HashSet<Pair<Int, Int>>()

    /** A tile whose turn it is. [isNew]: what live sync kept of it from before is out of date. */
    class Next(val tile: Pair<Int, Int>, val isNew: Boolean)

    @Synchronized
    fun add(tile: Pair<Int, Int>, value: T) {
        held[tile] = value
        taken.remove(tile)
        if (waiting.size < mostWaiting) waiting.add(tile)
    }

    /** What came of [tile], once, or null if it is not kept any more. */
    @Synchronized
    fun take(tile: Pair<Int, Int>): T? = held.remove(tile)?.also { if (tile in waiting) taken.add(tile) }

    @Synchronized
    fun next(): Next? {
        val tile = waiting.firstOrNull() ?: return null
        waiting.remove(tile)
        return Next(tile, isNew = !taken.remove(tile))
    }

    /** Lets the tiles themselves go, but not their place in line. */
    @Synchronized
    fun freeMemory() = held.clear()
}
