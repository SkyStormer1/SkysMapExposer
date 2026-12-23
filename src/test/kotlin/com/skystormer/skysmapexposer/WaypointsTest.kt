package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.waypoints.WaypointStore
import com.skystormer.skysmapexposer.waypoints.Waypoints
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What is done with waypoints is one thing on every map: each map only keeps them its own way. */
class WaypointsTest {

    /** A map that keeps waypoints in lists, with none to add to in the End. */
    private class Store : WaypointStore {
        val kept = ArrayList<Pair<String, ShareFormat.SharedWaypoint>>()
        val temporary = ArrayList<List<Any?>>()
        var saves = 0

        override fun open(dimension: String): Pair<WaypointStore.Place?, String?> =
            if (dimension == Config.END) null to "nothing there" else object : WaypointStore.Place {
                override val into = "the list"
                override fun has(waypoint: ShareFormat.SharedWaypoint) =
                    kept.any { (d, w) -> d == dimension && w.name == waypoint.name && w.x == waypoint.x && w.z == waypoint.z }
                override fun add(waypoint: ShareFormat.SharedWaypoint) { kept += dimension to waypoint }
                override fun addTemporary(name: String, x: Int, y: Int?, z: Int) { temporary += listOf(dimension, x, y, z) }
                override fun save() { saves++ }
            } to null

        override fun mine(dimension: String?): Pair<String, List<ShareableWaypoint>>? = null
    }

    private val store = Store()
    private fun ping(x: Double, z: Double) = Markers.Ping(java.util.UUID(0, 1), "Sky", x, 70.0, z, 0L)
    private fun waypoint(name: String) = ShareFormat.SharedWaypoint(name, "", 1, 64, 2, true, 0)

    @Test
    fun `a pin is saved once, in the dimension it is of`() {
        val pin = ping(10.5, -3.5)
        Waypoints.save(store, pin, Config.NETHER)
        Waypoints.save(store, pin, Config.NETHER)
        assertEquals(listOf(Config.NETHER), store.kept.map { it.first })
        assertEquals(1, store.saves)
        Waypoints.save(store, pin, Config.OVERWORLD)
        assertEquals(2, store.kept.size, "the same place in another dimension is another waypoint")
    }

    @Test
    fun `a counterpart goes into the other dimension, rounded down on both sides of zero`() {
        Waypoints.setCounterpart(store, -9, 17, Config.OVERWORLD)
        Waypoints.setCounterpart(store, -9, 17, Config.NETHER)
        assertEquals(listOf(listOf(Config.NETHER, -2, 128, 2), listOf(Config.OVERWORLD, -72, null, 136)), store.temporary)
        Waypoints.setCounterpart(store, 1, 1, Config.END)
        assertEquals(2, store.temporary.size, "the End has no counterpart")
    }

    @Test
    fun `where the map has no waypoints, it says why and nothing is written`() {
        assertEquals("nothing there", Waypoints.save(store, ping(0.0, 0.0), Config.END))
        assertEquals("nothing there", Waypoints.setTemporary(store, Config.END, "Base", 1, null, 2))
        val added = Waypoints.addShared(store, Config.END, "Sky", listOf(waypoint("Base")))
        assertEquals("nothing there", added.said)
        assertNull(added.added)
        assertTrue(store.kept.isEmpty() && store.temporary.isEmpty() && store.saves == 0)
    }

    @Test
    fun `shared ones are written together, once`() {
        val added = Waypoints.addShared(store, Config.OVERWORLD, "Sky", listOf(waypoint("Base"), waypoint("Farm"), waypoint("Base")))
        assertEquals(2, added.added)
        assertEquals(1, store.saves)
    }
}
