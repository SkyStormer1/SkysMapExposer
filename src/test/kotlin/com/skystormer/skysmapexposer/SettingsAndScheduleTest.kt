package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.tiles.MapRefresh
import com.skystormer.skysmapexposer.tiles.TileCache
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.tiles.TileStore
import com.skystormer.skysmapexposer.gui.DownloadPress
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The logic behind screens and schedules that does not need the game: the settings checks, when a
 * tile is asked about again, the Refresh button's cooldown, which Xaero layer BlueMap belongs in,
 * BlueMap's start position, and the pixel and size helpers.
 */
class SettingsAndScheduleTest {

    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private fun parse(text: String): Long? =
        runCatching { LocalDateTime.parse(text.trim(), time).toEpochSecond(ZoneOffset.UTC) * 1000 }.getOrNull()

    private fun entry(addresses: String, url: String, cover: String = "") =
        SettingsCheck.Entry(addresses.split(',').map { it.trim() }.filter { it.isNotEmpty() }, url, cover)

    private fun problem(entry: SettingsCheck.Entry) = SettingsCheck.problemIn(entry, ::parse)

    @Test
    fun `server entries with nothing wrong save`() {
        assertNull(problem(entry("play.example.net", "https://map.example.net/", "2026-10-20 14:00")))
        assertNull(problem(entry("a.net, b.net", "https://map/")))
    }

    @Test
    fun `a server missing its BlueMap address or its own address stops saving and says which`() {
        val (field, message) = problem(entry("play.example.net", "  "))!!
        assertEquals(SettingsCheck.Field.URL, field)
        assertEquals("play.example.net has no BlueMap address", message)

        val (addressField, addressMessage) = problem(entry("", "https://map.example.net/"))!!
        assertEquals(SettingsCheck.Field.ADDRESS, addressField)
        assertTrue("https://map.example.net/" in addressMessage)
    }

    @Test
    fun `an empty new server entry is simply left out`() {
        assertNull(problem(entry("", "   ")))
    }

    @Test
    fun `a mistyped season date stops saving`() {
        val (field, message) = problem(entry("play.example.net", "https://map/", "20/10/2026"))!!
        assertEquals(SettingsCheck.Field.COVER, field)
        assertEquals("play.example.net: the season date must look like 2026-10-20 14:00", message)
        // Blank means never: fine.
        assertNull(problem(entry("play.example.net", "https://map/", "  ")))
    }

    @Test
    fun `only a change to the server's own settings counts as a change`() {
        val before = Config.Server(listOf("Play.Example.net:25565", "1.2.3.4"), "https://map/", mapOf("minecraft:overworld" to "world"), setOf("minecraft:the_nether"))
        val same = Config.Server(listOf("1.2.3.4", "play.example.net"), " https://map/ ", mapOf("minecraft:overworld" to "world"), setOf("minecraft:the_nether"))
        assertEquals(SettingsCheck.serverKey(before), SettingsCheck.serverKey(same))
        val otherUrl = Config.Server(before.addresses, "https://other/", before.maps, before.off)
        val netherOn = Config.Server(before.addresses, before.url, before.maps, emptySet())
        val newSeason = Config.Server(before.addresses, before.url, before.maps, before.off, mapOf("minecraft:overworld" to 1L))
        for (changed in listOf(otherUrl, netherOn, newSeason)) assertNotEquals(SettingsCheck.serverKey(before), SettingsCheck.serverKey(changed))
    }

    @Test
    fun `tiles are asked about every 15 minutes and downloaded whole every 4 hours`() {
        val checkMinutes = Config.tileCheckMinutes
        val hardHours = Config.fullDownloadHours
        try {
            Config.tileCheckMinutes = 15
            Config.fullDownloadHours = 4
            val now = 100L * 3_600_000L
            val due = { checked: Long, hard: Long, refetch: Long, at: Long -> TileStore.Schedule.due(checked, hard, refetch, at) }
            assertEquals(TileStore.Schedule.Due.NO, due(now - 14 * 60_000L, now - 60_000L, 0L, now))
            assertEquals(TileStore.Schedule.Due.CHECK, due(now - 15 * 60_000L, now - 60_000L, 0L, now))
            assertEquals(TileStore.Schedule.Due.DOWNLOAD, due(now, now - 4 * 3_600_000L, 0L, now))
            // Refresh pressed after the last whole download: downloaded again, however recently checked.
            assertEquals(TileStore.Schedule.Due.DOWNLOAD, due(now, now - 1000L, now - 500L, now))
            assertEquals(TileStore.Schedule.Due.NO, due(now, now - 1000L, now - 2000L, now))
        } finally {
            Config.tileCheckMinutes = checkMinutes
            Config.fullDownloadHours = hardHours
        }
    }

    @Test
    fun `whole downloads come due every 3 days, spread over half as long again, and never when off`() {
        val hardHours = Config.fullDownloadHours
        try {
            Config.fullDownloadHours = 72
            val day = 24 * 3_600_000L
            val now = 1000 * day
            val due = TileStore.Schedule::due
            assertEquals(TileStore.Schedule.Due.DOWNLOAD, due(now, now - 3 * day, 0L, now, 0.0))
            assertEquals(TileStore.Schedule.Due.NO, due(now, now - 3 * day, 0L, now, 0.5), "a tile further into the spread waits")
            assertEquals(TileStore.Schedule.Due.DOWNLOAD, due(now, now - 3 * day - 18 * 3_600_000L, 0L, now, 0.5))
            assertEquals(TileStore.Schedule.Due.NO, due(now, now - 3 * day - day / 2 + 1, 0L, now, 0.9999))

            // Tiles downloaded together: about a third come due in the first 12 hours after the 3 days are up.
            val keys = (0 until 40).flatMap { x -> (0 until 40).map { z -> TileStore.Key("world", 1, x, z) } }
            val spreads = keys.map(TileStore.Schedule::spread)
            assertTrue(spreads.all { it >= 0.0 && it < 1.0 })
            assertEquals(spreads, keys.map(TileStore.Schedule::spread), "the same for a tile every time")
            val dueSoon = spreads.count { due(now, now - 3 * day - day / 2, 0L, now, it) == TileStore.Schedule.Due.DOWNLOAD }
            assertTrue(dueSoon in 450..620, "$dueSoon of ${keys.size}")

            Config.fullDownloadHours = 0
            assertEquals(TileStore.Schedule.Due.CHECK, due(now - day, now - 365 * day, 0L, now, 0.0), "off: only asked")
            assertEquals(TileStore.Schedule.Due.DOWNLOAD, due(now, now - 1000L, now - 500L, now, 0.0), "Refresh still downloads")
        } finally {
            Config.fullDownloadHours = hardHours
        }
    }

    @Test
    fun `sea floor tiles are asked about like the terrain, and downloaded again under what changed`() {
        val checkMinutes = Config.tileCheckMinutes
        val hardHours = Config.fullDownloadHours
        try {
            Config.tileCheckMinutes = 15
            Config.fullDownloadHours = 72
            val hour = 3_600_000L
            // A server that can say "not modified": asked every 15 minutes.
            assertFalse(SeaFloor.due(14 * 60_000L, true, 0.0))
            assertTrue(SeaFloor.due(15 * 60_000L, true, 0.0))
            // One that cannot: downloaded whole every 3 days, spread over half as long again.
            assertFalse(SeaFloor.due(71 * hour, false, 0.0))
            assertTrue(SeaFloor.due(72 * hour, false, 0.0))
            assertFalse(SeaFloor.due(100 * hour, false, 0.9))
            Config.fullDownloadHours = 0
            assertFalse(SeaFloor.due(365 * 24 * hour, false, 0.0), "off: only when BlueMap's picture changes")

            // A 64-block tile at block (64, -64) over 32-block 3D tiles starting at block 2, 2.
            val layout = BlueMap.HiresLayout(32, 2, 2)
            val before = IntArray(64 * 64) { 0xFF1E4A7A.toInt() }
            assertEquals(emptySet<Pair<Int, Int>>(), SeaFloor.changedHires(layout, 64, -64, 64, before, before.copyOf()))
            val after = before.copyOf()
            after[10 * 64 + 40] = 0xFF8A7F5C.toInt() // block 104, -54
            assertEquals(setOf(3 to -2), SeaFloor.changedHires(layout, 64, -64, 64, before, after))
            after[0] = 0xFF8A7F5C.toInt() // block 64, -64: the 3D tile west and north of it
            assertEquals(setOf(1 to -3, 3 to -2), SeaFloor.changedHires(layout, 64, -64, 64, before, after))
        } finally {
            Config.tileCheckMinutes = checkMinutes
            Config.fullDownloadHours = hardHours
        }
    }

    @Test
    fun `Refresh can be pressed once every 30 seconds and counts down`() {
        val cooldown = MapRefresh.Cooldown(MapRefresh.COOLDOWN_MS)
        assertEquals(0, cooldown.secondsLeft(1_000_000L))
        assertTrue(cooldown.use(1_000_000L))
        assertFalse(cooldown.use(1_000_001L), "pressed twice in a row")
        assertEquals(23, cooldown.secondsLeft(1_007_000L))
        assertEquals(1, cooldown.secondsLeft(1_029_500L), "rounds up, so it never says 0 while still greyed out")
        assertTrue(cooldown.use(1_030_000L))
    }

    @Test
    fun `BlueMap's roof of the Nether goes over the surface, its inside over the cave layer, never the other way`() {
        val ceiling = { true }
        val open = { false }
        val surface = MapLayers.SURFACE
        // The Overworld: the surface only, whatever the map; its caves BlueMap has nothing for.
        assertEquals(surface, MapLayers.blueMapLayer(surface, open) { null })
        assertNull(MapLayers.blueMapLayer(3, open) { MapLayers.View.INSIDE })
        // The Nether: the roof over Xaero's surface, the inside over the cave layer on screen.
        assertEquals(surface, MapLayers.blueMapLayer(surface, ceiling) { MapLayers.View.ROOF })
        assertNull(MapLayers.blueMapLayer(3, ceiling) { MapLayers.View.ROOF }, "found in game: the roof was drawn over the explored inside")
        assertEquals(3, MapLayers.blueMapLayer(3, ceiling) { MapLayers.View.INSIDE })
        assertNull(MapLayers.blueMapLayer(surface, ceiling) { MapLayers.View.INSIDE })
        // Not known yet: neither.
        assertNull(MapLayers.blueMapLayer(surface, ceiling) { null })
        assertNull(MapLayers.blueMapLayer(3, ceiling) { null })
        assertEquals(MapLayers.SURFACE, XaeroWriter.SURFACE)
    }

    @Test
    fun `a download into the Nether goes where the map belongs, or not at all`() {
        val surface = MapLayers.SURFACE
        assertEquals(surface to null, MapLayers.downloadLayer(3, false, null), "Overworld caves: the surface, as before")
        assertEquals(surface, MapLayers.downloadLayer(3, true, MapLayers.View.ROOF).first)
        assertTrue("roof layer" in MapLayers.downloadLayer(3, true, MapLayers.View.ROOF).second!!)
        assertEquals(surface to null, MapLayers.downloadLayer(surface, true, MapLayers.View.ROOF))
        assertEquals(3 to null, MapLayers.downloadLayer(3, true, MapLayers.View.INSIDE))
        assertNull(MapLayers.downloadLayer(surface, true, MapLayers.View.INSIDE).first)
        assertNull(MapLayers.downloadLayer(3, true, null).first)
    }

    @Test
    fun `a map is of the roof when most of its ground is up at the roof`() {
        assertNull(MapLayers.viewOf(IntArray(0)))
        // Measured on a real server's Nether map: 97% at y 127, a few pillars and builds above.
        assertEquals(MapLayers.View.ROOF, MapLayers.viewOf(IntArray(97) { 127 } + IntArray(3) { 34 }))
        // Cut off at y 100 to show the inside, lava sea and all.
        assertEquals(MapLayers.View.INSIDE, MapLayers.viewOf(IntArray(60) { 31 } + IntArray(40) { 64 + it }))
        assertEquals(MapLayers.View.INSIDE, MapLayers.viewOf(IntArray(10) { 127 } + IntArray(90) { 70 }), "a few pillars up to the roof")
    }

    @Test
    fun `BlueMap's picture is lit the way Xaero lights its own map`() {
        // Flat ground at sea level, as Xaero draws it (worked through by hand from its sums).
        assertEquals(1.1714f, TilePixels.xaeroLight(63, 63, 63), 0.0005f)
        // Rising towards the light a block each way: Xaero's brightest.
        assertEquals(0.7f + 2f / 3, TilePixels.xaeroLight(63, 62, 62), 0.0005f)
        // Falling away from it: ambient light only.
        assertEquals(0.7f, TilePixels.xaeroLight(63, 64, 64), 0.0005f)
        // Deep ground is darker, but never below 0.9 of it; high ground no brighter than at sea level.
        assertEquals(1.1714f * 0.9f, TilePixels.xaeroLight(20, 20, 20), 0.0005f)
        assertEquals(TilePixels.xaeroLight(63, 63, 63), TilePixels.xaeroLight(120, 120, 120))
        // Found in game: BlueMap's deep ocean (31, 43, 102) came out darker than Xaero's (42, 56, 119).
        val ocean = TilePixels.xaeroLight(62, 62, 62)
        assertTrue((102 * ocean).toInt() in 115..121, "near Xaero's 119")
    }

    @Test
    fun `heights are read from the lower half of a lowres tile, where there is ground`() {
        val image = java.awt.image.BufferedImage(3, 6, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 0xFF336699.toInt()) // ground at 0, 0 ...
        image.setRGB(0, 3, 0xFF00007F.toInt()) // ... 127 high
        image.setRGB(2, 2, 0xFF336699.toInt())
        image.setRGB(2, 5, 0xFF00FFC0.toInt()) // -64, as BlueMap writes heights below 0
        image.setRGB(1, 4, 0xFF000050.toInt()) // a height under no ground: not counted
        val bytes = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "png", it) }.toByteArray()
        assertEquals(listOf(127, -64), TilePixels.heights(bytes, 2).toList())
    }

    @Test
    fun `BlueMap's start position is read when it is there and sensible`() {
        val bodies = mapOf(
            "/maps/world/settings.json" to """{"startPos":[-1632,2048.7],"lowres":{}}""",
            "/maps/nether/settings.json" to """{"lowres":{}}""",
            "/maps/far/settings.json" to """{"startPos":[1e12,0]}""",
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = bodies[exchange.requestURI.path]?.toByteArray()
            if (body == null) exchange.sendResponseHeaders(404, -1)
            else {
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        server.start()
        try {
            BlueMap("http://127.0.0.1:${server.address.port}/").use { blueMap ->
                assertEquals(-1632 to 2048, blueMap.startPosition("world"))
                assertNull(blueMap.startPosition("nether"))
                assertNull(blueMap.startPosition("far"))
                assertTrue(runCatching { blueMap.startPosition("missing") }.isFailure)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `shrinking averages only the pixels BlueMap has`() {
        val red = TilePixels.OPAQUE or 0xFF0000
        val blue = TilePixels.OPAQUE or 0x0000FF
        // A 2-block tile, 3 pixels a side with BlueMap's overlap: two red, one blue, one empty.
        val colours = intArrayOf(red, red, 0x7, blue, 0, 0x7, 0x7, 0x7, 0x7)
        val one = TilePixels.shrink(colours, 3, 2, 2)
        assertEquals(1, one.size)
        assertEquals(TilePixels.OPAQUE or (170 shl 16) or 85, one[0])
        assertEquals(0, TilePixels.shrink(IntArray(9), 3, 2, 2)[0], "nothing stays nothing")
        assertEquals(listOf(1, 2, 4, 5, 10, 20, 25, 50, 100), TilePixels.factorsFor(500))
        assertEquals(listOf(1, 2, 4, 8, 16, 32), TilePixels.factorsFor(512).filter { it <= 32 })
        assertEquals(6, TilePixels.presence(intArrayOf(0, 1, 2, 0, 3, 4, 5, 6)).cardinality())
    }

    @Test
    fun `cache sizes read naturally`() {
        assertEquals("%,d MB".format(412), TileCache.megabytes(412L * 1024 * 1024))
        assertEquals("%.1f GB".format(1.5), TileCache.megabytes(1536L * 1024 * 1024))
        assertEquals("%,d MB · %,d tiles".format(0, 3180), TileCache.Size(1000, 3180).toString())
    }

    @Test
    fun `BlueMap addresses are cleaned the way people type and copy them`() {
        fun clean(typed: String) = SettingsCheck.blueMapAddress(typed)
        assertEquals("http://map.example.com:8100/", clean("map.example.com:8100").url)
        assertEquals("added http://", clean("map.example.com:8100").fixed)
        assertEquals("http://1.2.3.4:8100/", clean(" http://1.2.3.4:8100/#world:0:64:0:500:0:0:0:0:perspective ").url)
        assertEquals("https://map.example.com/", clean("https://map.example.com").url)
        assertNull(clean("https://map.example.com/").fixed)
        assertEquals("http://host:8100/", clean("http://host:8100/index.html").url)
        assertEquals("http://host/map/", clean("host/map/index.html?x=1").url)
        assertEquals("", clean("   ").url)
        assertEquals("http://1.2.3.4:8100/", clean("http://1.2.3.4:8100").url)
        assertEquals("http://1.2.3.4:8100/", clean("1.2.3.4:8100").url)
        assertEquals("https://example.com/map/", clean("https://example.com/map").url)
        assertEquals("http://1.2.3.4:8100/", SettingsCheck.rootOf("http://1.2.3.4:8100/maps/"))
        assertNull(SettingsCheck.rootOf("http://1.2.3.4:8100/"))
        assertTrue(clean("ftp://host/").problem != null)
        assertTrue(clean("http:// spaced name/").problem != null)
        assertTrue(clean("http://").problem != null)
        val entry = SettingsCheck.Entry(listOf("play.example.com"), "ftp://x/", "")
        assertEquals(SettingsCheck.Field.URL, problem(entry)?.first)
    }

    @Test
    fun `the settings' Stop button stops only a download, and says what else holds the map`() {
        assertEquals(DownloadPress.STOP, DownloadPress.of(downloading = true, status = "Downloading 3 of 9 regions"))
        // A clear, an import, a restore or a copy: not stopped from there, said instead.
        assertEquals(DownloadPress.SAY_WHAT_HOLDS_THE_MAP, DownloadPress.of(downloading = false, status = "Clearing the map"))
        assertEquals(DownloadPress.OFFER, DownloadPress.of(downloading = false, status = null))
    }
}
