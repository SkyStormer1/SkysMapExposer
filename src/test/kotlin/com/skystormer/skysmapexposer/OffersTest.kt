package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What chat buttons ask for by number: the newest are kept, by when they were added or by when they were last used. */
class OffersTest {

    @Test
    fun `the oldest added goes first, however often it is asked for`() {
        val offers = Offers<String>(2)
        val first = offers.add("first")
        val second = offers.add("second")
        assertEquals("first", offers[first])
        val third = offers.add("third")
        assertNull(offers[first])
        assertEquals("second", offers[second])
        assertEquals(third, offers.newest)
    }

    @Test
    fun `by use, the one asked for longest ago goes first`() {
        val offers = Offers<String>(2, byUse = true)
        val first = offers.add("first")
        val second = offers.add("second")
        assertEquals("first", offers[first])
        offers.add("third")
        assertEquals("first", offers[first])
        assertNull(offers[second])
    }

    @Test
    fun `one that comes again under its own number is the newest again`() {
        val offers = Offers<String>(2)
        assertEquals(7, offers.add("a share", 7))
        offers.add("another", 8)
        offers.add("the same share", 7)
        offers.add("a third", 9)
        assertEquals("the same share", offers[7])
        assertNull(offers[8])
        offers.clear()
        assertNull(offers.newest)
    }
}
