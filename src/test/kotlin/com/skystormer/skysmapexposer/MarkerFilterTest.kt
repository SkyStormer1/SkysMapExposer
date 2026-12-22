package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.gui.FindPanel
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.MarkerFilter.Dye
import com.skystormer.skysmapexposer.pins.MarkerFilter.Item
import com.skystormer.skysmapexposer.pins.MarkerFilter.Kind
import com.skystormer.skysmapexposer.pins.MarkerFilter.Rules
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What the marker filter lets in, and what it takes each marker and waypoint for. */
class MarkerFilterTest {

    private fun item(name: String, set: String = "Banners", x: Int = 0, z: Int = 0, kind: Kind = Kind.BANNER, dye: Dye? = Dye.RED) =
        Item(name, set, x, 64, z, kind, dye, Config.OVERWORLD)

    private fun Rules.lets(item: Item, you: Pair<Double, Double>? = 0.0 to 0.0, saved: Set<Long> = emptySet()) = matches(item, you, saved)

    private fun point(icon: String?, label: String = "x") = Markers.Point("Set", label, "", 1.5, 64.0, -2.5, icon)

    @Test
    fun `the search finds words anywhere, in any order and either case`() {
        val farm = item("Accord Guardian Farm")
        for (search in listOf("guard", "FARM", "farm guardian", "  accord   ", "Banners farm")) assertTrue(Rules(search).lets(farm), search)
        assertFalse(Rules("farm creeper").lets(farm))
        assertTrue(Rules("350").lets(item("Spawn", x = -350)), "coordinates")
    }

    @Test
    fun `accents, colour codes and the kind of apostrophe do not matter`() {
        for (name in listOf("Tom´s Mega Mall", "Tom's Mega Mall", "Tom’s Mega Mall", "§cTom`s Mega Mall")) assertTrue(Rules("tom's mega").lets(item(name)), name)
        assertTrue(Rules("hohle").lets(item("Ärger Höhle")))
        assertTrue(Rules("HÖHLE").lets(item("hohle")))
    }

    @Test
    fun `choices in a row widen, rows narrow`() {
        val red = item("a")
        val pink = item("b", dye = Dye.PINK)
        val shop = item("c", kind = Kind.SHOP, dye = null)
        val colours = Rules(dyes = setOf(Dye.RED, Dye.PINK))
        assertEquals(listOf(true, true, false), listOf(red, pink, shop).map { colours.lets(it) })
        assertFalse(colours.copy(kinds = setOf(Kind.SHOP)).lets(red))
        assertTrue(colours.copy(kinds = setOf(Kind.SHOP, Kind.BANNER), search = "a").lets(red))
    }

    @Test
    fun `a waypoint set shows only waypoints of it`() {
        val rules = Rules(sets = setOf("Farms"))
        assertTrue(rules.lets(item("a", set = "Farms", kind = Kind.WAYPOINT)))
        assertFalse(rules.lets(item("a", set = "Bases", kind = Kind.WAYPOINT)))
        assertFalse(rules.lets(item("a", set = "Farms")), "a BlueMap marker set of the same name is not a waypoint set")
    }

    @Test
    fun `distance and not saved`() {
        assertTrue(Rules(within = 500).lets(item("a", x = 299, z = 399)))
        assertFalse(Rules(within = 500).lets(item("a", x = 301, z = 401)))
        assertFalse(Rules(within = 500).lets(item("a"), you = null), "no distance to the End")
        val saved = setOf(MarkerFilter.spot(-5, 7))
        assertFalse(Rules(unsaved = true).lets(item("a", x = -5, z = 7), saved = saved))
        assertTrue(Rules(unsaved = true).lets(item("a", x = 7, z = -5), saved = saved))
        assertFalse(Rules(unsaved = true).lets(item("a", kind = Kind.WAYPOINT)))
    }

    @Test
    fun `nothing asked for is no filter`() {
        assertFalse(Rules().active)
        assertFalse(Rules(search = "  ").active)
        assertTrue(Rules().lets(item("a"), you = null))
        for (rules in listOf(Rules("a"), Rules(kinds = setOf(Kind.SHOP)), Rules(dyes = setOf(Dye.RED)), Rules(sets = setOf("a")), Rules(within = 1), Rules(unsaved = true))) assertTrue(rules.active)
    }

    @Test
    fun `markers are told apart by their icon`() {
        assertEquals(Kind.SHOP to null, point("assets/shop.png").let { MarkerFilter.kindOf(it) to MarkerFilter.dyeOf(it) })
        assertEquals(Kind.BANNER to Dye.LIGHT_BLUE, point("assets/light_blue.png").let { MarkerFilter.kindOf(it) to MarkerFilter.dyeOf(it) })
        for (icon in listOf("assets/poi.svg", null)) assertEquals(Kind.MARKER to null, point(icon).let { MarkerFilter.kindOf(it) to MarkerFilter.dyeOf(it) })
    }

    @Test
    fun `a banner saved as a waypoint keeps its colour`() {
        for (dye in Dye.entries) {
            // Both spellings, `light_blue` and `lightblue`: banner plugins differ.
            for (name in listOf(dye.name.lowercase(), dye.name.lowercase().replace("_", ""))) {
                val point = point("assets/$name.png")
                assertEquals(Kind.BANNER to dye, MarkerFilter.kindOf(point) to MarkerFilter.dyeOf(point), name)
                assertEquals(dye, MarkerFilter.ofWaypoint(WaypointRules.colourFor(point)), name)
            }
        }
        assertEquals(21, WaypointRules.RGB.size)
        for (i in WaypointRules.RGB.indices) MarkerFilter.ofWaypoint(i)
    }

    @Test
    fun `your place is taken to the other dimension's scale`() {
        assertEquals(1.0, MarkerFilter.scaleBetween(Config.END, Config.END))
        assertEquals(8.0, MarkerFilter.scaleBetween(Config.NETHER, Config.OVERWORLD))
        assertEquals(0.125, MarkerFilter.scaleBetween(Config.OVERWORLD, Config.NETHER))
        assertNull(MarkerFilter.scaleBetween(Config.OVERWORLD, Config.END))
    }

    @Test
    fun `markers are only looked at again when BlueMap gives new ones`() {
        val points = listOf(point("assets/red.png", "Red base"), point("assets/shop.png", "Shop"))
        try {
            val first = MarkerFilter.markersOf(points, Config.OVERWORLD)
            assertEquals(listOf("Red base", "Shop"), first.map { it.name })
            assertSame(first, MarkerFilter.markersOf(points, Config.OVERWORLD))
            assertEquals(Config.NETHER, MarkerFilter.markersOf(points, Config.NETHER).first().dimension, "each dimension its own")
            assertSame(first, MarkerFilter.markersOf(points, Config.OVERWORLD), "another dimension does not undo it")
            assertEquals(listOf("Shop"), MarkerFilter.markersOf(points.drop(1), Config.OVERWORLD).map { it.name })
        } finally {
            MarkerFilter.forget()
        }
    }

    @Test
    fun `leaving takes the filter off and lets go of the markers`() {
        val points = listOf(point("assets/red.png"))
        val before = MarkerFilter.markersOf(points, Config.OVERWORLD)
        MarkerFilter.rules = Rules("red")
        assertTrue(MarkerFilter.active)
        MarkerFilter.forget()
        assertFalse(MarkerFilter.active)
        assertNotSame(before, MarkerFilter.markersOf(points, Config.OVERWORLD))
        MarkerFilter.forget()
    }

    @Test
    fun `the panel first docks under the last of the bar's stack`() {
        assertEquals("bar", FindPanel.lastUnder("bar", mapOf("" to "other")))
        assertEquals("shapes", FindPanel.lastUnder("bar", mapOf("bar" to "structures", "structures" to "shapes", "" to "bar")))
        assertEquals("b", FindPanel.lastUnder("bar", mapOf("bar" to "b", "b" to "bar")), "a loop ends")
    }
}
