package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.gui.Pages
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Lists shown a page at a time fit the screen, and the wheel only turns a page that can turn. */
class PagesTest {

    @Test
    fun `the share pickers fit their rows to a short screen`() {
        // Share waypoints: 130 of other widgets, rows 20 tall and 4 apart, 8 at most.
        assertEquals(3, Pages.rowsThatFit(240, 130, 20, 4, 8)) // Auto GUI scale on 1440p and 4K
        assertEquals(5, Pages.rowsThatFit(270, 130, 20, 4, 8)) // Auto GUI scale on 1080p
        assertEquals(8, Pages.rowsThatFit(540, 130, 20, 4, 8)) // GUI scale 2 on 1080p
        assertEquals(2, Pages.rowsThatFit(100, 130, 20, 4, 8)) // never fewer than 2
        val rows = Pages.rowsThatFit(240, 130, 20, 4, 8)
        val top = Pages.top(240, 130, rows, 20, 4)
        assertTrue(top + 130 + rows * 24 <= 240, "the last button ends on screen")
    }

    @Test
    fun `the wheel turns only a page that can turn`() {
        val pages = Pages()
        pages.of((1..25).toList(), 10)
        assertFalse(pages.scroll(1.0)) // already on the first page
        assertTrue(pages.scroll(-1.0))
        assertEquals(1, pages.page)
        assertTrue(pages.scroll(-1.0))
        assertFalse(pages.scroll(-1.0)) // already on the last
        assertEquals(2, pages.page)
        assertFalse(pages.scroll(0.0))
    }
}
