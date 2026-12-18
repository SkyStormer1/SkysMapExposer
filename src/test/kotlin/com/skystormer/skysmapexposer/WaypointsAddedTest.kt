package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Shared waypoints are added the same way on Xaero's map and JourneyMap: the ones you lack, one answer. */
class WaypointsAddedTest {

    private fun waypoint(name: String, x: Int) = ShareFormat.SharedWaypoint(name, "", x, 64, 0, true, 0)

    private val kept = ArrayList<ShareFormat.SharedWaypoint>()
    private var saves = 0

    private fun add(vararg waypoints: ShareFormat.SharedWaypoint) = WaypointRules.addMissing(
        "Sky", waypoints.toList(), "Overworld (set \"Default\")",
        has = { w -> kept.any { it.name == w.name && it.x == w.x && it.z == w.z } }, add = { kept += it },
    ) { saves++ }

    @Test
    fun `only the ones you lack go in, saved once`() {
        kept += waypoint("Base", 0)
        val added = add(waypoint("Base", 0), waypoint("Farm", 10), waypoint("Farm", 10))
        // The second Farm is one you have by then.
        assertEquals(1, added.added)
        assertEquals(1, saves)
        assertEquals("Added 1 of Sky's waypoints to the Overworld (set \"Default\"); 2 you already had", added.said)
    }

    @Test
    fun `having them all saves nothing`() {
        kept += waypoint("Base", 0)
        val added = add(waypoint("Base", 0))
        assertEquals(0, added.added)
        assertEquals(0, saves)
        assertEquals("You already have all 1 of Sky's waypoints", added.said)
    }

    @Test
    fun `a failure says so and counts none`() {
        val added = WaypointRules.addMissing("Sky", listOf(waypoint("Base", 0)), "the End", has = { false }, add = { error("disk full") })
        assertNull(added.added)
        assertEquals("Could not add Sky's waypoints: disk full", added.said)
    }
}
