package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapLiveTiles
import com.skystormer.skysmapexposer.bluemap.TileEvent
import com.skystormer.skysmapexposer.bluemap.TileEventParser
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.tiles.MapRefresh
import com.skystormer.skysmapexposer.tiles.TileStore
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Regression tests for live-audit bug fixes and SSE hires invalidation. */
class LiveAuditFixesTest {

    private class DirectExecutor : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() {}
        override fun shutdownNow() = mutableListOf<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    @Test
    fun `oversized SSE comment line does not drop the next tile event and lod 0 is parsed`() {
        val events = ArrayList<TileEvent>()
        val parser = TileEventParser(events::add)
        val payload = buildString {
            append(':').append("k".repeat(1500)).append('\n')
            append("event: tile\n")
            append("data: {\"lod\":0,\"x\":3,\"y\":-4}\n\n")
            // Oversized data line still drops only its own event, not subsequent ones.
            append("event: tile\n")
            append("data: ").append("x".repeat(1200)).append("\n\n")
            append("event: tile\n")
            append("data: {\"lod\":1,\"x\":-2,\"y\":5}\n\n")
        }
        parser.read(ByteBuffer.wrap(payload.toByteArray()))
        assertEquals(
            listOf(TileEvent(0, 3, -4), TileEvent(1, -2, 5)),
            events,
        )
    }

    @Test
    fun `liveDataRoot returns null while offline and recovers with lod 0 forwarding`(@TempDir dir: Path) {
        val settingsRequests = AtomicInteger()
        val sseHits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/settings.json") { exchange ->
            val attempt = settingsRequests.incrementAndGet()
            val (code, body) = if (attempt == 1) {
                503 to ByteArray(0)
            } else {
                200 to """{"liveDataRoot":"/custom-live"}""".toByteArray()
            }
            exchange.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong())
            exchange.responseBody.use { if (body.isNotEmpty()) it.write(body) }
        }
        server.createContext("/custom-live/world/live/sse") { exchange ->
            sseHits.incrementAndGet()
            val body = (
                "event: tile\ndata: {\"lod\":0,\"x\":7,\"y\":-3}\n\n" +
                    "event: tile\ndata: {\"lod\":1,\"x\":1,\"y\":2}\n\n"
                ).toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val blueMap = BlueMap("http://127.0.0.1:${server.address.port}/")
            assertNull(blueMap.liveDataRoot())

            val lowres = ArrayList<TileStore.Key>()
            val hires = ArrayList<Triple<String, Int, Int>>()
            val live = BlueMapLiveTiles(
                blueMap,
                DirectExecutor(),
                { lowres.add(it) },
                { map, x, z -> hires.add(Triple(map, x, z)) },
            )
            try {
                // Trigger initial 503 failure, then wait past the initial retry window to test recovery.
                Thread.sleep(550)
                live.tick("world", 3)
                assertEquals(1, settingsRequests.get())
                assertEquals(0, sseHits.get())

                Thread.sleep(2100)
                live.tick("world", 3)
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline && (hires.isEmpty() || lowres.isEmpty())) {
                    Thread.sleep(25)
                }
                assertTrue(settingsRequests.get() >= 2)
                assertEquals(listOf(Triple("world", 7, -3)), hires)
                assertEquals(listOf(TileStore.Key("world", 1, 1, 2)), lowres)
            } finally {
                live.close()
                blueMap.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a BlueMap that is down is not taken for a dropped connection, a real drop catches up once`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val up = java.util.concurrent.atomic.AtomicBoolean(false)
        val sseHits = AtomicInteger()
        server.createContext("/settings.json") { exchange ->
            val body = """{"liveDataRoot":"/live"}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/live/world/live/sse") { exchange ->
            sseHits.incrementAndGet()
            if (!up.get()) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
                return@createContext
            }
            // Opened, then ended at once: a dropped connection.
            val body = ": hello\n\n".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val blueMap = BlueMap("http://127.0.0.1:${server.address.port}/")
        val live = BlueMapLiveTiles(blueMap, DirectExecutor(), {}, { _, _, _ -> })
        val missed = AtomicInteger()
        live.missed = { missed.incrementAndGet() }
        fun tickUntil(hits: Int) {
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline && sseHits.get() < hits) {
                live.tick("world", 3)
                Thread.sleep(50)
            }
            // The stream it opened has ended: noticed on the next ticks.
            repeat(5) { live.tick("world", 3); Thread.sleep(50) }
        }
        try {
            // Down: refused, and nothing taken for missed.
            tickUntil(1)
            assertEquals(0, missed.get(), "a server that never answered missed nothing new")
            // Up: opened and dropped, then opened again: one catch-up.
            up.set(true)
            tickUntil(sseHits.get() + 2)
            assertEquals(1, missed.get())
            assertTrue(sseHits.get() >= 3)
        } finally {
            live.close()
            blueMap.close()
            server.stop(0)
        }
    }

    @Test
    fun `SeaFloor invalidateHires marks cached hires tile changed and skips uncached ones`(@TempDir folder: Path) {
        val blueMap = BlueMap("http://127.0.0.1:1/")
        val store = TileStore(blueMap, folder.resolve("tiles"), DirectExecutor())
        val seaFolder = folder.resolve("seafloor")
        val mapDir = seaFolder.resolve(BlueMap.folderName("world"))
        Files.createDirectories(mapDir)
        Files.write(mapDir.resolve("2_-1.floor"), byteArrayOf(1, 2, 3))

        val seaFloor = SeaFloor(blueMap, seaFolder, store)
        try {
            seaFloor.invalidateHires("world", 2, -1)
            seaFloor.invalidateHires("world", 9, 9)
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline && !Files.exists(mapDir.resolve("2_-1.changed"))) {
                Thread.sleep(15)
            }
            assertTrue(Files.exists(mapDir.resolve("2_-1.changed")))
            assertFalse(Files.exists(mapDir.resolve("9_9.changed")))
        } finally {
            seaFloor.close()
            blueMap.close()
        }
    }

    @Test
    fun `visibleRefresh expires stale view bounds after cooldown`(@TempDir folder: Path) {
        val blueMap = BlueMap("http://127.0.0.1:1/")
        try {
            val store = TileStore(blueMap, folder, DirectExecutor())
            store.refreshVisible(System.currentTimeMillis() + 1)
            assertNotNull(store.visibleRefresh(true, "world") { 0..0 to 0..0 })

            store.refreshVisible(System.currentTimeMillis() - MapRefresh.COOLDOWN_MS - 1)
            assertNull(store.visibleRefresh(true, "world") { 0..0 to 0..0 })
        } finally {
            blueMap.close()
        }
    }

    @Test
    fun `MapLayers downloadLayer accepts null view outside ceiling dimensions`() {
        val (layer, note) = MapLayers.downloadLayer(shownLayer = MapLayers.SURFACE, hasCeiling = false, view = null)
        assertEquals(MapLayers.SURFACE, layer)
        assertNull(note)
    }

    @Test
    fun `JourneyMapRegionJob merge records taken bit even when BlueMap pixel already matches`() {
        val pixels = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION)
        val picture = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION)
        val colour = 0xFF112233.toInt()
        pixels[0] = colour
        picture[0] = colour
        pixels[16] = colour
        picture[16] = colour

        val old = BitSet(32 * 32).apply { set(0) } // chunk (0, 0) was taken; chunk (1, 0) at pixel 16 is player-explored
        val taken = BitSet(pixels.size)
        val changed = JourneyMapRegionJob.merge(pixels, picture, unexploredOnly = true, old = old, taken = taken)
        assertFalse(changed.any)
        assertTrue(taken.get(0), "previously BlueMap-owned matching pixel should retain ownership")
        assertFalse(taken.get(16), "player-explored matching pixel should not be claimed")
    }
}
