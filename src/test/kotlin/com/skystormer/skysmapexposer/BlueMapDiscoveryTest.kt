package com.skystormer.skysmapexposer

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class BlueMapDiscoveryTest {

    @Test
    fun `only the configured web ports on the Minecraft host are checked`() {
        val addresses = BlueMapDiscovery.candidates(" [2001:db8::1]:25595 ")
        assertEquals(listOf(8100, 25566, 25567, 443, 80, 8080, 8123), addresses.map(URI::getPort))
        assertEquals(listOf("[2001:db8::1]"), addresses.map(URI::getHost).distinct())
        assertEquals("https", addresses.single { it.port == 443 }.scheme)
        assertEquals("play.example.com", BlueMapDiscovery.candidates("play.example.com:25595").first().host)
        assertEquals(emptyList<URI>(), BlueMapDiscovery.candidates("http://play.example.com/path"))
    }

    @Test
    fun `discovery verifies BlueMap metadata and links the three published dimensions`() = serve { server, base ->
        val redirectsFollowed = AtomicInteger()
        server.createContext("/redirect/settings.json") {
            it.responseHeaders.add("Location", "/elsewhere")
            it.sendResponseHeaders(302, -1)
            it.close()
        }
        server.createContext("/elsewhere") {
            redirectsFollowed.incrementAndGet()
            it.sendResponseHeaders(200, -1)
            it.close()
        }
        server.serve("/other/settings.json", """{"maps":["world"]}""")
        server.serve("/blue/settings.json", """{"maps":[null,{}, "city", "under", "outer", "outer", "../bad"]}""")
        for ((id, title) in listOf("city" to "Survival", "under" to "The Nether", "outer" to "The End")) {
            server.serve("/blue/maps/$id/settings.json",
                """{"name":"$title","lowres":{"tileSize":[32,32],"lodFactor":4,"lodCount":3}}""")
        }
        assertNull(BlueMapDiscovery.find(listOf(base.resolve("redirect/"), base.resolve("other/"))))
        assertEquals(0, redirectsFollowed.get())
        val found = BlueMapDiscovery.find(listOf(base.resolve("other/"), base.resolve("blue/")))
        assertEquals(
            BlueMapDiscovery.Found(base.resolve("blue/"), mapOf(
                Config.OVERWORLD to "city", Config.NETHER to "under", Config.END to "outer",
            )),
            found,
        )
    }

    @Test
    fun `live player positions and heads follow the viewer data roots`() = serve { server, base ->
        val player = UUID.fromString("93ec2d75-eeb7-4a55-bbcc-15d7e3dd801e")
        val polls = AtomicInteger()
        server.serve("/viewer/settings.json", """{"liveDataRoot":"/live-data","mapDataRoot":"/assets-data"}""")
        server.createContext("/live-data/world/live/players.json") { exchange ->
            if (polls.incrementAndGet() == 1) {
                val data = """{"players":[{"uuid":"$player","name":"Sneaking","position":{"x":10.75,"y":64,"z":-5.5}}]}""".toByteArray()
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.use { it.write(data) }
            } else {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
        }
        server.serve("/assets-data/world/assets/playerheads/$player.png", "face bytes")
        BlueMap(base.resolve("viewer/").toString()).use { blueMap ->
            val players = blueMap.players("world")!!.getAsJsonArray("players")
            assertEquals(10.75, players[0].asJsonObject.getAsJsonObject("position").get("x").asDouble)
            assertArrayEquals("face bytes".toByteArray(), blueMap.playerHead("world", player))
            assertNull(blueMap.players("world"))
        }
    }

    private fun serve(test: (HttpServer, URI) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        try {
            test(server, URI("http://127.0.0.1:${server.address.port}/"))
        } finally {
            server.stop(0)
        }
    }

    private fun HttpServer.serve(path: String, data: String) {
        createContext(path) { exchange ->
            val bytes = data.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }
}
