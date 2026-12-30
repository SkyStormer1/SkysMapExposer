package com.skystormer.skysmapexposer.gui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** That the panels on the map fit their text at every size and GUI scale ([PanelFit]). */
class PanelFitTest {

    private val sizes = (50..400).map { it / 100f }
    private val guiScales = 1..8

    @Test
    fun `text is a whole number of pixels to a dot`() {
        for (gui in guiScales) for (size in sizes) {
            val pixels = PanelFit.textScale(size, gui) * gui
            assertTrue(pixels >= 0.999f && abs(pixels - pixels.roundToInt()) < 0.001f, "size $size at GUI scale $gui: $pixels")
        }
    }

    @Test
    fun `full size is always full size, and a little off it is too`() {
        for (gui in guiScales) assertEquals(1f, PanelFit.textScale(1f, gui))
        assertEquals(1f, PanelFit.textScale(0.97f, 2))
        assertEquals(1.5f, PanelFit.textScale(1.5f, 2))
        assertEquals(4 / 3f, PanelFit.textScale(1.5f, 3) - 1 / 3f, 0.001f)
    }

    @Test
    fun `a row has room for the tails of its letters`() {
        for (gui in guiScales) for (size in sizes) {
            val row = PanelFit.row(size, PanelFit.textScale(size, gui))
            val top = PanelFit.textTop(row)
            // A button is drawn from 1 below the row's top to 1 above its bottom.
            assertTrue(top >= 2, "above at $size, GUI scale $gui")
            assertTrue(top + PanelFit.TEXT <= row - 2, "below at $size, GUI scale $gui")
        }
    }

    @Test
    fun `a panel as wide as its buttons need holds them`() {
        for (gui in guiScales) for (size in sizes) for (natural in listOf(120, 187, 243)) {
            val text = PanelFit.textScale(size, gui)
            val width = ceil(PanelFit.natural(natural, size, gui) * size).toInt()
            assertTrue(PanelFit.units(width, text) >= natural, "$natural at $size, GUI scale $gui")
        }
    }

    @Test
    fun `what a panel takes at another size is not a share of what it takes now`() {
        // Text at GUI scale 2 doubles from 0.74 to 0.75: panels docked together must not guess each other's size.
        assertEquals(165, PanelFit.natural(243, 0.74f, 2))
        assertEquals(243, PanelFit.natural(243, 1f, 2))
        assertEquals(57, PanelFit.height(6, 6, 0.74f, 2))
        assertEquals(78, PanelFit.height(6, 6, 0.75f, 2))
    }

    @Test
    fun `buttons fill the row evenly, without touching`() {
        for (room in 100..180) {
            val least = listOf(31, 20, 40)
            val boxes = PanelFit.across(least, room, 2)
            assertEquals(2, boxes.first().left)
            boxes.zipWithNext { a, b -> assertEquals(a.left + a.width + 2, b.left) }
            assertEquals(maxOf(room, PanelFit.acrossLeast(least, 2)), boxes.last().run { left + width } + 2)
            val more = boxes.zip(least) { box, needs -> box.width - needs }
            assertTrue(more.min() >= 0 && more.max() - more.min() <= 1, "$more")
        }
        assertEquals(emptyList<PanelFit.Box>(), PanelFit.across(emptyList(), 50, 2))
    }

    @Test
    fun `a row is worked out again only when it changes`() {
        val rows = PanelFit.Rows(2)
        repeat(1000) {
            rows.across(listOf(31, 20, 40), 150)
            rows.across(listOf(25, 25), 150)
        }
        assertEquals(2, rows.made)
        assertEquals(PanelFit.across(listOf(31, 20, 40), 160, 2), rows.across(listOf(31, 20, 40), 160))
        assertEquals(3, rows.made)
    }

    @Test
    fun `text has the same room on both sides`() {
        // Text 21 wide by the font is 20 and a gap.
        assertEquals(24, PanelFit.button(21))
        assertEquals(2, PanelFit.textLeft(21, 24))
        assertEquals(7, PanelFit.textLeft(21, 34))
        assertEquals(0, PanelFit.textLeft(30, 20))
    }
}
