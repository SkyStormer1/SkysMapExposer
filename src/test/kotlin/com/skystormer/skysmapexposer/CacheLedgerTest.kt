package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The chunks a job wrote into JourneyMap's chunk cache, listed for its undo ([JourneyMapCacheWrites]). */
class CacheLedgerTest {

    @Test
    fun `chunks are listed by region, west and north of the middle too, and written back the same`() {
        val lines = listOf("0 0", "31 31", "32 0", "-1 -1", "-32 5")
        val listed = JourneyMapCacheWrites.listed(lines)
        assertEquals(setOf(0 to 0, 1 to 0, -1 to -1, -1 to 0), listed.keys)
        assertEquals(listOf(0, 31 * 32 + 31), listed[0 to 0]!!.stream().toArray().toList())
        assertEquals(listOf(31 * 32 + 31), listed[-1 to -1]!!.stream().toArray().toList())
        val back = listed.entries.joinToString("") { (region, chunks) -> JourneyMapCacheWrites.lines(region, chunks) }
        assertEquals(lines.toSet(), back.trim().lines().toSet())
    }

    @Test
    fun `a line that does not read is passed over`() =
        assertEquals(setOf(0 to 0), JourneyMapCacheWrites.listed(listOf("", "x 1", "1 2 3", "4 5")).keys)
}
