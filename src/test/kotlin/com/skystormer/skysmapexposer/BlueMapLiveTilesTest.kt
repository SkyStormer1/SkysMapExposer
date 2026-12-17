package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapLiveTiles
import com.skystormer.skysmapexposer.bluemap.TileEvent
import com.skystormer.skysmapexposer.bluemap.TileEventParser
import com.skystormer.skysmapexposer.tiles.TileStore
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BlueMapLiveTilesTest {

    @Test
    fun `only complete tile events survive unrelated and oversized frames`() {
        val received = ArrayList<TileEvent>()
        val parser = TileEventParser { received.add(it) }
        val stream = "\uFEFF: keepalive\r\n\r\n" +
            "event: marker\ndata: ${"a".repeat(4096)}\n\n" +
            "event: tile\ndata: {\"x\":2147483648,\"y\":0,\"lod\":1}\n\n" +
            "event: tile\ndata: {\"x\":\"-2\",\"y\":0,\"lod\":1}\n\n" +
            "event: tile\r\ndata: {\"x\":-2,\r\ndata: \"y\":7,\"lod\":2}\r\n\r\n" +
            "event: tile\rdata: {\"x\":0,\"y\":-5,\"lod\":1}\r\r" +
            "event: tile\ndata: {\"x\":1,\"y\":1,\"lod\":1}\n"
        for (byte in stream.toByteArray()) parser.read(ByteBuffer.wrap(byteArrayOf(byte)))
        assertEquals(listOf(TileEvent(2, -2, 7), TileEvent(1, 0, -5)), received)
    }

    @Test
    fun `the displayed map receives exact detail and index updates from its configured live root`() = serve { server, worker ->
        val sendLate = CountDownLatch(1)
        server.createContext("/viewer/settings.json") { exchange ->
            val settings = """{"liveDataRoot":"/live-data"}""".toByteArray()
            exchange.sendResponseHeaders(200, settings.size.toLong())
            exchange.responseBody.use { it.write(settings) }
        }
        server.createContext("/live-data/world/live/sse") { exchange ->
            exchange.responseHeaders.set("Location", "/publisher")
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
        }
        server.createContext("/publisher") { exchange ->
            exchange.responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                for (lod in 0..3) output.write("event: tile\ndata: {\"x\":-3,\"y\":5,\"lod\":$lod}\n\n".toByteArray())
                output.flush()
                sendLate.await(5, TimeUnit.SECONDS)
                // A notification arriving from the previous map after switching must be ignored.
                try {
                    output.write("event: tile\ndata: {\"x\":99,\"y\":0,\"lod\":1}\n\n".toByteArray())
                    output.flush()
                } catch (_: IOException) {
                    // The client can already have closed this exchange.
                }
            }
        }
        server.createContext("/live-data/other/live/sse") { exchange ->
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            val event = "event: tile\ndata: {\"x\":1,\"y\":0,\"lod\":1}\n\n".toByteArray()
            exchange.sendResponseHeaders(200, event.size.toLong())
            exchange.responseBody.use { it.write(event) }
        }
        try {
            val received = LinkedBlockingQueue<TileStore.Key>()
            BlueMap("http://127.0.0.1:${server.address.port}/viewer/").use { blueMap ->
                BlueMapLiveTiles(blueMap, worker) { received.add(it) }.use { live ->
                    tickUntil(live, "world") { received.isNotEmpty() }
                    assertEquals(TileStore.Key("world", 1, -3, 5), received.poll())
                    assertEquals(TileStore.Key("world", 2, -3, 5), received.poll(2, TimeUnit.SECONDS))
                    live.tick("other", 2)
                    sendLate.countDown()
                    tickUntil(live, "other") { received.isNotEmpty() }
                    assertEquals(TileStore.Key("other", 1, 1, 0), received.poll())
                    assertNull(received.poll(100, TimeUnit.MILLISECONDS))
                }
            }
        } finally {
            sendLate.countDown()
        }
    }

    @Test
    fun `an HTML live endpoint is left alone while normal tile requests continue`() = serve { server, worker ->
        val requests = AtomicInteger()
        server.createContext("/settings.json") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.createContext("/maps/world/live/sse") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.set("Content-Type", "text/html")
            val page = "<html></html>".toByteArray()
            exchange.sendResponseHeaders(200, page.size.toLong())
            exchange.responseBody.use { it.write(page) }
        }
        server.createContext("/maps/world/tiles/") { exchange ->
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        BlueMap("http://127.0.0.1:${server.address.port}/").use { blueMap ->
            val received = LinkedBlockingQueue<TileStore.Key>()
            BlueMapLiveTiles(blueMap, worker) { received.add(it) }.use { live ->
                tickUntil(live, "world") { requests.get() > 0 }
                repeat(5) {
                    live.tick("world", 2)
                    Thread.sleep(20)
                }
                // Returning to the same map must not probe a known unavailable endpoint again.
                live.tick(null, null)
                live.tick("world", 2)
                Thread.sleep(600)
                live.tick("world", 2)
                assertEquals(BlueMap.TileReply.Empty, blueMap.fetchTile("world", 1, 0, 0))
                assertEquals(1, requests.get())
                assertNull(received.poll())
            }
        }
    }

    private fun tickUntil(live: BlueMapLiveTiles, map: String, complete: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!complete() && deadline - System.nanoTime() > 0) {
            live.tick(map, 2)
            Thread.sleep(20)
        }
    }

    private fun serve(test: (HttpServer, Executor) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val handlers = Executors.newFixedThreadPool(2)
        val worker = Executors.newSingleThreadExecutor()
        server.executor = handlers
        server.start()
        try {
            test(server, worker)
        } finally {
            worker.shutdownNow()
            server.stop(0)
            handlers.shutdownNow()
        }
    }
}
