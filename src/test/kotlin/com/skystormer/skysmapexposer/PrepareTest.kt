package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.TileCache
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.tiles.TileStore
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/** The whole-world scan, background preparation's order and skipping, and the tile cache on disk. */
class PrepareTest {

    /** A BlueMap tile [size] blocks a side, with something everywhere. */
    private fun png(size: Int = 4): ByteArray {
        val image = BufferedImage(size + 1, (size + 1) * 2, BufferedImage.TYPE_INT_ARGB)
        for (z in 0..size) for (x in 0..size) image.setRGB(x, z, 0xFF336699.toInt())
        for (z in size + 1 until (size + 1) * 2) for (x in 0..size) image.setRGB(x, z, 0xFF000040.toInt())
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    /** Where [png] has anything, as the scan reads a coarsest tile. */
    private val present = TilePixels.presence(png(), 4)

    // Coarsest tiles 4 pixels of 25 blocks: 100 blocks a side, over finest tiles 4 blocks a side.
    private val layout = BlueMap.MapLayout(tileSize = 4, lodFactor = 5, lodCount = 3)

    @Test
    fun `download everything reaches past the old four tiles, and stops at an empty ring`() {
        val asked = ArrayList<Pair<Int, Int>>()
        val has = { x: Int, z: Int -> maxOf(Math.abs(x), Math.abs(z)) <= 7 }
        val scan = CoarseScan.scan(layout, 0, 0, { false }) { x, z -> asked.add(x to z); if (has(x, z)) present else null }!!
        // Rings 0 to 7 have something, ring 8 nothing: 9 rings read, and no further.
        assertEquals(9, scan.rings)
        assertTrue(asked.none { (x, z) -> maxOf(Math.abs(x), Math.abs(z)) > 8 })
        assertTrue((7 * 25 to 0) in scan.finest, "the far edge was not found")
        assertFalse(scan.limited)

        // A small world is still looked around a few rings out, for islands.
        val small = CoarseScan.scan(layout, 0, 0, { false }) { x, z -> if (x == 0 && z == 0) present else null }!!
        assertEquals(CoarseScan.MIN_RINGS, small.rings)
        assertEquals(25 * 25, small.finest.size)

        // An endless world stops at the limit and says so.
        assertTrue(CoarseScan.scan(layout, 0, 0, { false }) { _, _ -> present }!!.limited)
        assertEquals(8 * 3, CoarseScan.ring(3).size)
        assertEquals(null, CoarseScan.scan(layout, 0, 0, { true }) { _, _ -> present })
    }

    @Test
    fun `a download box typed as the whole world finds the world, not one empty corner`() {
        // The world: coarsest tiles -3..3 each way (about ±350 blocks).
        val has = { x: Int, z: Int -> maxOf(Math.abs(x), Math.abs(z)) <= 3 }
        val whole = CoarseScan.over(layout, -10_000_000, -10_000_000, 10_000_000, 10_000_000, { false }) { x, z -> if (has(x, z)) present else null }!!
        assertEquals(49 * 25 * 25, whole.finest.size)
        assertFalse(whole.limited)
        // A box off to one side of the world: only what lies in it.
        val east = CoarseScan.over(layout, 0, -10_000_000, 10_000_000, 10_000_000, { false }) { x, z -> if (has(x, z)) present else null }!!
        assertTrue(east.finest.all { (tx, _) -> tx >= 0 })
        assertEquals(4 * 7 * 25 * 25, east.finest.size)
        // A small box is read tile by tile, as before.
        assertEquals(25 * 25, CoarseScan.over(layout, 0, 0, 99, 99, { false }) { x, z -> if (has(x, z)) present else null }!!.finest.size)
        // A huge box given corners backwards: nothing in it, and no error.
        assertTrue(CoarseScan.over(layout, 10_000_000, 10_000_000, -10_000_000, -10_000_000, { false }) { x, z -> if (has(x, z)) present else null }!!.finest.isEmpty())
    }

    @Test
    fun `preparation goes from the middle outwards`() {
        val tiles = listOf(5 to 5, 0 to 0, -1 to 0, 3 to -2, 10 to 0, 1 to 1)
        assertEquals(listOf(0 to 0, -1 to 0, 1 to 1, 3 to -2, 5 to 5, 10 to 0), MapPrep.order(tiles, 0, 0))
        assertEquals(10 to 0, MapPrep.order(tiles, 10, 0).first())
    }

    private lateinit var server: HttpServer
    private val tileRequests = AtomicInteger()
    @Volatile private var down = false
    @Volatile private var status = 503
    private val refused = AtomicInteger()

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            if (down && path.contains("/tiles/")) {
                refused.incrementAndGet()
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
                return@createContext
            }
            val body = when {
                path.endsWith("settings.json") -> """{"lowres":{"tileSize":[4,4],"lodFactor":5,"lodCount":3}}""".toByteArray()
                path.contains("/tiles/1/") -> png().also { tileRequests.incrementAndGet() }
                else -> null
            }
            if (body == null) exchange.sendResponseHeaders(204, -1)
            else {
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun blueMap() = BlueMap("http://127.0.0.1:${server.address.port}/")

    @Test
    fun `preparing says when BlueMap is not answering, so it can wait`(@TempDir folder: Path) {
        val workers = Executors.newSingleThreadExecutor()
        try {
            val store = TileStore(blueMap(), folder, workers)
            down = true
            assertEquals(TileStore.Prepared.FAILED, store.prepare(TileStore.Key("world", 1, 0, 0), 1, 4))
            down = false
            assertEquals(TileStore.Prepared.ASKED, store.prepare(TileStore.Key("world", 1, 0, 0), 1, 4))
            assertEquals(TileStore.Prepared.NOT_ASKED, store.prepare(TileStore.Key("world", 1, 0, 0), 1, 4))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `a tile due for a check while BlueMap is not answering is not counted as checked`(@TempDir folder: Path) {
        val workers = Executors.newSingleThreadExecutor()
        try {
            val store = TileStore(blueMap(), folder, workers)
            val key = TileStore.Key("world", 1, 0, 0)
            fun look(): TileStore.Tile {
                val tile = store.get(key, 1, 4)
                workers.submit {}.get()
                return tile
            }
            val tile = look()
            assertEquals(TileStore.State.READY, tile.state)
            val hardAt = tile.hardAt
            down = true
            var before = -1
            var other = 1
            while (refused.get() != before) {
                before = refused.get()
                store.prepare(TileStore.Key("world", 1, other++, 0), 1, 4)
            }
            tile.checkedAt = 1L
            look()
            assertEquals(before, refused.get(), "it was not asked for")
            assertEquals(1L, tile.checkedAt)
            assertEquals(hardAt, tile.hardAt)
            assertTrue(tile.checkAgainAt > System.currentTimeMillis(), "nor is it tried again at every frame")
            assertFalse(store.get(key, 1, 4).refreshing)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `preparing skips what is on disk, and carries on after a restart`(@TempDir folder: Path) {
        val workers = Executors.newSingleThreadExecutor()
        try {
            val keys = (0 until 6).map { TileStore.Key("world", 1, it, 0) }
            val first = TileStore(blueMap(), folder, workers)
            keys.take(3).forEach { assertEquals(TileStore.Prepared.ASKED, first.prepare(it, 1, 4)) }
            assertEquals(3, tileRequests.get())

            // Joined again: the first three are on disk and up to date.
            val again = TileStore(blueMap(), folder, workers)
            assertEquals(listOf(false, false, false, true, true, true), keys.map { again.prepare(it, 1, 4) == TileStore.Prepared.ASKED })
            assertEquals(6, tileRequests.get())
            assertTrue(Files.exists(folder.resolve("world/1/5_0.smet")))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `the cache is tidied on joining and can be cleared`(@TempDir folder: Path) {
        val here = folder.resolve("play.example.net/tiles")
        val tiles = here.resolve("world/1")
        Files.createDirectories(tiles)
        Files.write(tiles.resolve("0_0.smet"), ByteArray(1000))
        Files.write(tiles.resolve("0_0.meta"), ByteArray(10))
        Files.write(tiles.resolve("1_0.png"), ByteArray(500))
        Files.write(tiles.resolve("1_0.smet.123.tmp"), ByteArray(99))
        Files.write(tiles.resolve("2_0.smet.456.tmp"), ByteArray(7))
        // Left by a game closed part way through a write; the other one a worker is writing now.
        Files.setLastModifiedTime(tiles.resolve("1_0.smet.123.tmp"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 120_000L))
        val other = folder.resolve("other.example.net/tiles/world/1")
        Files.createDirectories(other)
        Files.write(other.resolve("0_0.smet"), ByteArray(2000))

        val size = TileCache.tidy(here)
        assertEquals(2, size.tiles)
        assertEquals(1517, size.bytes)
        assertFalse(Files.exists(tiles.resolve("1_0.smet.123.tmp")))
        assertTrue(Files.exists(tiles.resolve("2_0.smet.456.tmp")), "a write under way is left alone")
        assertEquals(3, TileCache.measureAll(folder).tiles)
        assertEquals(3517, TileCache.measureAll(folder).bytes)

        TileCache.clear(here)
        assertFalse(Files.exists(here))
        assertEquals(0, TileCache.measure(here).tiles)
        assertEquals(1, TileCache.measureAll(folder).tiles)
    }

    @Test
    fun `map ready says how many tiles BlueMap did not give`() {
        assertEquals("Map ready", MapPrep.finished(refresh = false, failures = 0, leftOut = ""))
        assertEquals("Map ready, except 3 tiles BlueMap did not give; they load when you look at them", MapPrep.finished(refresh = false, failures = 3, leftOut = ""))
        val leftOut = Ui.text("skysmapexposer.prep.left_out_cave_mode", "Nether")
        assertTrue(MapPrep.finished(refresh = false, failures = 2, leftOut = leftOut).let { it.startsWith("Map ready (left out") && it.endsWith("except 2 tiles BlueMap did not give; they load when you look at them") })
        assertEquals("BlueMap terrain refresh finished with 4 tile requests failing", MapPrep.finished(refresh = true, failures = 4, leftOut = ""))
        assertEquals("BlueMap terrain refreshed", MapPrep.finished(refresh = true, failures = 0, leftOut = ""))
    }

    @Test
    fun `a BlueMap that does not answer is left alone after a few tiles, but one that refuses a tile is not`(@TempDir folder: Path) {
        val store = TileStore(blueMap(), folder, Executors.newSingleThreadExecutor())
        fun prepare(x: Int) = store.prepare(TileStore.Key("world", 1, x, 0), 1, 4)
        assertEquals(TileStore.Prepared.ASKED, prepare(0))
        down = true
        for (x in 1..30) assertEquals(TileStore.Prepared.FAILED, prepare(x))
        assertEquals(5, refused.get(), "the others are not asked for")
        // On disk already: no need of BlueMap, and no sign of it.
        assertEquals(TileStore.Prepared.NOT_ASKED, prepare(0))
        assertEquals(TileStore.Prepared.FAILED, prepare(1))
        // Its pause is over: one tile tells.
        val pause = TileStore::class.java.getDeclaredField("failing").apply { isAccessible = true }.get(store)
        FailurePause::class.java.getDeclaredField("until").apply { isAccessible = true }.setLong(pause, System.nanoTime() - 1)
        prepare(1)
        prepare(2)
        assertEquals(6, refused.get())
        FailurePause::class.java.getDeclaredField("until").apply { isAccessible = true }.setLong(pause, System.nanoTime() - 1)
        down = false
        for (x in 1..30) assertEquals(TileStore.Prepared.ASKED, prepare(x))

        down = true
        status = 403
        for (x in 31..50) assertEquals(TileStore.Prepared.FAILED, prepare(x))
        assertEquals(6 + 20, refused.get())
    }

    @Test
    fun `preparing stops at the tile cache's limit, and says so`(@TempDir folder: Path) {
        val store = TileStore(blueMap(), folder, Executors.newSingleThreadExecutor())
        val key = TileStore.Key("world", 1, 0, 0)
        assertFalse(store.isOnDisk(key))
        store.prepare(key, 1, 4)
        assertTrue(store.isOnDisk(key))
        val size = Files.size(folder.resolve("world/1/0_0.smet"))
        assertEquals(size, store.added.get())
        // The same tile again takes no more.
        store.refreshForPreparation(key, 1, 4) { false }
        assertEquals(size, store.added.get())

        // What a trimmed cache is left with is full, or each join would trim it and fill it again.
        assertTrue(TileCache.isFull(900, 1000))
        assertFalse(TileCache.isFull(899, 1000))
        val said = MapPrep.finished(refresh = false, failures = 1, leftOut = "", noRoom = 12)
        assertTrue(said.startsWith("Map ready, except 12 tiles the tile cache has no room for (its limit is "), said)
        assertTrue(said.endsWith(". BlueMap did not give 1 more tile"), said)
        assertFalse("BlueMap did not" in MapPrep.finished(refresh = false, failures = 0, leftOut = "", noRoom = 12))
    }
}
