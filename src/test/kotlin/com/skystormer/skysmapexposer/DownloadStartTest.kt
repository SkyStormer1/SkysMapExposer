package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.download.DownloadStart
import com.skystormer.skysmapexposer.sharing.ShareFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Which chunks a download of only unexplored ones fills is one rule for Xaero's map and JourneyMap. */
class DownloadStartTest {

    private fun gaps(area: BlockArea?, old: Set<Int> = emptySet(), empty: Set<Int>) =
        DownloadStart.gapsIn(-1, 2, area, isOld = { i, _, _ -> i in old }) { it in empty }.stream().toArray().toList()

    @Test
    fun `chunks with nothing and those from before the season are filled, the rest left`() {
        assertEquals(listOf(0, 33, 1023), gaps(null, old = setOf(33), empty = setOf(0, 1023)))
        assertEquals(emptyList<Int>(), gaps(null, empty = emptySet()))
    }

    @Test
    fun `none outside the area, old or empty`() {
        // Region -1, 2 is chunks -32 to -1 and 64 to 95: its first two chunks of the first row.
        val area = BlockArea.ofChunks(ShareFormat.Area(-32, 64, -31, 64))
        assertEquals(listOf(0, 1), gaps(area, old = setOf(1, 2, 32), empty = setOf(0, 1023)))
    }

    @Test
    fun `the chunk's own place is what its date is asked for`() {
        val asked = ArrayList<Pair<Int, Int>>()
        DownloadStart.gapsIn(-1, 2, null, isOld = { _, x, z -> asked.add(x to z) && false }) { false }
        assertEquals(-32 to 64, asked.first())
        assertEquals(-1 to 95, asked.last())
    }
}
