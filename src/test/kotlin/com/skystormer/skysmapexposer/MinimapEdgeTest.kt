package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.pins.journeymap.JourneyMapEdge.within
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** Where a head off JourneyMap's minimap is kept at its edge. */
class MinimapEdgeTest {

    private val far = listOf(500.0 to 0.0, -300.0 to 10.0, 70.0 to -900.0, -4000.0 to -4000.0, 61.0 to 61.0)

    @Test
    fun `on the map it stays where it is`() {
        for (round in listOf(true, false)) for (at in listOf(0.0 to 0.0, 30.0 to -40.0)) assertEquals(at, within(at.first, at.second, 80.0, 80.0, round, 8.0))
    }

    @Test
    fun `off a round one it is at the edge, whole, the same way`() {
        for ((dx, dy) in far) {
            val (x, y) = within(dx, dy, 80.0, 80.0, true, 8.0)
            assertEquals(atan2(dy, dx), atan2(y, x), 1e-9)
            assertTrue(hypot(x, y) in 68.0..80.0 - 8.0, "$dx $dy")
        }
    }

    @Test
    fun `off a square one too, up to its corners`() {
        for ((dx, dy) in far) {
            val (x, y) = within(dx, dy, 80.0, 60.0, false, 8.0)
            assertEquals(atan2(dy, dx), atan2(y, x), 1e-9)
            assertTrue(abs(x) <= 72.0 + 1e-9 && abs(y) <= 52.0 + 1e-9)
            assertTrue(abs(abs(x) - 72.0) < 1e-9 || abs(abs(y) - 52.0) < 1e-9, "at one of its sides: $x $y")
        }
    }

    @Test
    fun `a map smaller than the head has it in the middle`() {
        for (round in listOf(true, false)) assertEquals(0.0 to 0.0, within(100.0, 100.0, 5.0, 5.0, round, 8.0))
    }
}
