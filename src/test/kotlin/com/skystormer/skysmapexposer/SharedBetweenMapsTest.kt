package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.pins.MarkerFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What Xaero's and JourneyMap's sides hand to one function, once for both. */
class SharedBetweenMapsTest {

    @Test
    fun `a move waits for the map for a while, then is given up`() {
        val move = HeldMove("minecraft:the_nether", 10, -20)
        repeat(MapAdapter.GIVE_UP_TICKS) { assertFalse(move.waitedTooLong()) }
        assertTrue(move.waitedTooLong())
        assertFalse(HeldMove("minecraft:the_nether", 10, -20).waitedTooLong(), "the next one starts afresh")
    }

    @Test
    fun `where you died is that, temporary or not`() {
        fun kind(death: Boolean, temporary: Boolean) =
            MarkerFilter.waypoint("Base", "Default", 1, null, 2, death, temporary, colour = 12, dimension = "minecraft:overworld").kind
        assertEquals(MarkerFilter.Kind.DEATH, kind(death = true, temporary = true))
        assertEquals(MarkerFilter.Kind.TEMPORARY, kind(death = false, temporary = true))
        assertEquals(MarkerFilter.Kind.WAYPOINT, kind(death = false, temporary = false))
        val item = MarkerFilter.waypoint("Base", "Default", 1, null, 2, death = false, temporary = false, colour = 99, dimension = "minecraft:overworld")
        assertNull(item.y)
        assertNull(item.point)
    }
}
