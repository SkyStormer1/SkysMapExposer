package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.Spinner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The turning ring over a tile on its way, drawn by both maps. */
class SpinnerTest {

    private class Dot(val x: Double, val z: Double, val bright: Float)

    private fun dots(origins: IntArray, blocksPerUnit: Double = 1.0, right: Double = 400.0, lead: Int = 0): List<Dot> {
        val all = ArrayList<Dot>()
        Spinner.dots(origins, 500, blocksPerUnit, 0.0, 0.0, right, 300.0, lead) { x, z, _, bright -> all += Dot(x, z, bright) }
        return all
    }

    @Test
    fun `a ring of eight goes in the middle of the part of the tile on screen`() {
        // Of the tile from -200 to 300 the screen has 0 to 300 across, and all 300 down.
        val ring = dots(intArrayOf(-200, -100))
        assertEquals(8, ring.size)
        assertEquals(150.0, ring.map { it.x }.average(), 1e-6)
        assertEquals(150.0, ring.map { it.z }.average(), 1e-6)
        assertEquals(156.0, ring.maxOf { it.x }, 1e-6)
    }

    @Test
    fun `the brightest dot goes round`() {
        val tile = intArrayOf(0, 0)
        for (lead in 0 until Spinner.DOTS) assertEquals(lead, dots(tile, lead = lead).let { ring -> ring.indexOf(ring.maxBy { it.bright }) })
        assertTrue(dots(tile).all { it.bright > 0f })
        assertEquals(0, Spinner.lead(0))
        assertEquals(0, Spinner.lead(8 * 90L))
        assertEquals(3, Spinner.lead(3 * 90L + 5))
    }

    @Test
    fun `none where a tile is too small to hold one, or hardly on screen`() {
        assertEquals(0, dots(intArrayOf(0, 0), blocksPerUnit = 60.0).size)
        assertEquals(0, dots(intArrayOf(390, 0)).size)
        assertEquals(8, dots(intArrayOf(390, 0, 0, 0)).size, "the other still has its own")
    }
}
