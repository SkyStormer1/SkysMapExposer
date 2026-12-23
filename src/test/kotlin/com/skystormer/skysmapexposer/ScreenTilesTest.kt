package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.ScreenTiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The flat tiles live sync takes over from the map on screen ([ScreenTiles]). */
class ScreenTilesTest {

    @Test
    fun `a tile not kept any more still has its turn`() {
        val shared = ScreenTiles<String>(mostHeld = 2, mostWaiting = 4)
        for (x in 1..5) shared.add(x to 0, "$x")
        assertNull(shared.take(1 to 0))
        val turns = generateSequence { shared.next() }.toList()
        assertEquals(listOf(1, 2, 3, 4), turns.map { it.tile.first })
        assertTrue(turns.all { it.isNew }, "so an older one is not used in its place")
        assertEquals("5", shared.take(5 to 0))
        assertNull(shared.take(5 to 0), "once")
    }

    @Test
    fun `one that was taken already is not downloaded again, unless it came anew`() {
        val shared = ScreenTiles<String>(mostHeld = 4, mostWaiting = 4)
        shared.add(1 to 0, "old")
        shared.add(2 to 0, "old")
        shared.take(1 to 0)
        shared.take(2 to 0)
        shared.add(2 to 0, "new")
        assertFalse(shared.next()!!.isNew)
        assertTrue(shared.next()!!.isNew)
        assertNull(shared.next())
    }
}
