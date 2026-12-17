package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** JourneyMap's biome tint keeps the regions on screen however many others were read ([trimTo]). */
class BiomeTintCacheTest {

    @Test
    fun `trimming lets go of the longest kept first and never of one on screen`() {
        val map = LinkedHashMap<Int, String>()
        for (i in 1..10) map[i] = "r$i"
        map.trimTo(6, listOf(setOf(1, 2), setOf(3)))
        assertEquals(listOf(1, 2, 3, 8, 9, 10), map.keys.toList())
    }

    @Test
    fun `more on screen than the limit are all kept`() {
        val map = LinkedHashMap<Int, String>()
        for (i in 1..10) map[i] = "r$i"
        map.trimTo(3, listOf((1..8).toSet()))
        assertEquals((1..8).toList(), map.keys.toList())
    }

    @Test
    fun `zoomed out over the limit, a square's lookups no longer push the regions on screen out`() {
        // Regions 0..999 on screen; 1000..1999 read earlier while panning. Before, an access-ordered
        // map of 1024 let go of on-screen ones whenever off-screen ones were looked up after them.
        val grids = LinkedHashMap<Int, String>()
        val onScreen = (0 until 1000).toSet()
        for (r in 1000 until 2000) { grids[r] = "old"; grids.trimTo(1024, listOf(onScreen)) }
        for (r in onScreen) { grids[r] = "new"; grids.trimTo(1024, listOf(onScreen)) }
        // Looking up off-screen regions changes nothing now.
        for (r in 1000 until 2000) grids[r]
        assertTrue(grids.keys.containsAll(onScreen))
        assertEquals(1024, grids.size)
    }
}
