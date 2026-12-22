package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.DrawnMaps
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Which of JourneyMap's other maps a downloaded chunk is still to be drawn on ([DrawnMaps]). */
class DrawnMapsTest {

    private val topo = 2
    private val biome = 4
    private val both = topo or biome

    @Test
    fun `a chunk is drawn once on each map`() {
        val none: Byte = 0
        assertEquals(both, DrawnMaps.toDraw(none, both))
        val drawn = DrawnMaps.drawn(none, topo)
        assertTrue(DrawnMaps.isDrawn(drawn, topo))
        assertFalse(DrawnMaps.isDrawn(drawn, biome))
        assertEquals(biome, DrawnMaps.toDraw(drawn, both))
    }

    @Test
    fun `land downloaded again is drawn again, only where it was drawn before`() {
        val again = DrawnMaps.outdated(DrawnMaps.drawn(0, topo))
        // Still this mod's own drawing, so an undo wipes it.
        assertTrue(DrawnMaps.isDrawn(again, topo))
        assertTrue(DrawnMaps.isOutdated(again, topo))
        assertFalse(DrawnMaps.isOutdated(again, biome))
        assertEquals(both, DrawnMaps.toDraw(again, both))
        val redrawn = DrawnMaps.drawn(again, topo)
        assertFalse(DrawnMaps.isOutdated(redrawn, both))
        assertEquals(biome, DrawnMaps.toDraw(redrawn, both))
    }

    @Test
    fun `files kept before land could be out of date read the same`() {
        assertEquals(0, DrawnMaps.toDraw(7, 7))
        assertFalse(DrawnMaps.isOutdated(7, 7))
        assertEquals(DrawnMaps.outdated(7), DrawnMaps.outdated(DrawnMaps.outdated(7)))
    }

    @Test
    fun `land never drawn has nothing out of date`() = assertEquals(0.toByte(), DrawnMaps.outdated(0))
}
