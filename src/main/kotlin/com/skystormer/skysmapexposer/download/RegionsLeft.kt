package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.bluemap.BlueMap
import java.io.IOException

/** The [regions] a download still has to fetch, in order; one that failed comes again after the others, a few times. */
internal class RegionsLeft(regions: Collection<Pair<Int, Int>>) {
    private val left = ArrayDeque(regions)
    private val tries = HashMap<Pair<Int, Int>, Int>()

    /** Failures since the last one that worked, and whether any did. */
    private var inARow = 0
    private val tilesInARow = HashSet<Pair<Int, Int>>()
    private var anyWorked = false

    fun next(): Pair<Int, Int>? = left.removeFirstOrNull()

    fun worked() {
        inARow = 0
        tilesInARow.clear()
        anyWorked = true
    }

    /** How long to wait after a failure: longer the more there were in a row, for a BlueMap that is starting again. */
    val waitMs: Long get() = minOf(WAIT_MS * inARow, LONGEST_WAIT_MS)

    /**
     * [region] failed with [e], from [tile]: true if it is given up on, else it comes again. Throws [e] if BlueMap itself has
     * gone, as then none would work: too many in a row, of several tiles, as one tile lies under up to four regions; or the
     * last of them with none that worked.
     */
    fun failed(region: Pair<Int, Int>, tile: Pair<Int, Int>?, e: IOException): Boolean {
        inARow++
        tile?.let(tilesInARow::add)
        // Refused, or too big: an answer, and the same the next time.
        val again = e !is BlueMap.ReplyTooBig && (e as? BlueMap.HttpStatus)?.let { it.status < 500 } != true
        if (again && inARow >= MOST_IN_A_ROW && tilesInARow.size >= TILES_IN_A_ROW) throw e
        val count = (tries[region] ?: 0) + 1
        tries[region] = count
        if (again && count < TRIES) {
            left.addLast(region)
            return false
        }
        if (left.isEmpty() && !anyWorked) throw e
        return true
    }

    companion object {
        const val TRIES = 3
        const val MOST_IN_A_ROW = 8
        const val TILES_IN_A_ROW = 3
        const val WAIT_MS = 2_000L
        const val LONGEST_WAIT_MS = 10_000L
    }
}
