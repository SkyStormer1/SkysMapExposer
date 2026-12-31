package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapDiscovery
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class BlueMapDiscoveryTest {

    @Test
    fun `server links first, then ports next to the game port, then map names, then the usual ports`() {
        val where = BlueMapDiscovery.Where(
            "mc.example.com", 25464,
            listOf(URI("https://maps.example.net/world"), URI("ftp://nope.example.com/"), URI("https://user@sneaky.example.com/")),
        )
        val urls = BlueMapDiscovery.candidates(where).map(URI::toString)
        assertEquals("https://maps.example.net/world/", urls[0])
        assertEquals("https://maps.example.net/", urls[1])
        assertEquals((1..5).flatMap { listOf("http://mc.example.com:${25464 + it}/", "http://mc.example.com:${25464 - it}/") }, urls.subList(2, 12))
        assertEquals("https://map.example.com/", urls[12])
        assertTrue("https://bluemap.mc.example.com/" in urls)
        assertTrue("https://example.com/map/" in urls)
        assertEquals(listOf("http://mc.example.com:8100/", "http://mc.example.com:8123/"), urls.takeLast(2))
        assertTrue(urls.none { "nope" in it || "sneaky" in it })
        assertEquals(urls.distinct(), urls)
    }

    @Test
    fun `an address with no name gets no map names, and an IPv6 one stays bracketed`() {
        val urls = BlueMapDiscovery.candidates(BlueMapDiscovery.Where("[2001:db8::1]", 25565)).map(URI::toString)
        assertEquals(12, urls.size)
        assertTrue(urls.all { it.startsWith("http://[2001:db8::1]:") })
        assertEquals(25595, BlueMapDiscovery.portOf("play.example.com:25595"))
        assertEquals(25565, BlueMapDiscovery.portOf("play.example.com"))
    }

    @Test
    fun `an SRV-only name also gets the nearby ports on the address the game is on`() {
        val urls = BlueMapDiscovery.candidates(BlueMapDiscovery.Where("play.example.com", 25577, connectedTo = "203.0.113.7")).map(URI::toString)
        val near = (1..5).flatMap { listOf(25577 + it, 25577 - it) }
        assertEquals(near.map { "http://play.example.com:$it/" } + near.map { "http://203.0.113.7:$it/" }, urls.subList(0, 20))
        assertTrue("https://map.example.com/" in urls)
        assertEquals(listOf("http://play.example.com:8100/", "http://play.example.com:8123/", "http://203.0.113.7:8100/", "http://203.0.113.7:8123/"), urls.takeLast(4))
        // Where the name leads to the same address, it is asked once.
        val once = BlueMapDiscovery.candidates(BlueMapDiscovery.Where("203.0.113.7", 25565, connectedTo = "203.0.113.7"))
        assertEquals(12, once.size)
    }

    @Test
    fun `an IP address gets map names beside its owner's name, never beside a host's machine name`() {
        val owned = BlueMapDiscovery.candidates(BlueMapDiscovery.Where("203.0.113.7", 25565, ownName = "mc.example.com")).map(URI::toString)
        assertTrue("https://map.example.com/" in owned && "https://bluemap.example.com/" in owned && "https://example.com/map/" in owned)
        assertTrue(owned.filter { it.startsWith("http://") && ":" in it.removePrefix("http://") }.all { "203.0.113.7" in it || "example.com" !in it })
        val hosts = BlueMapDiscovery.candidates(BlueMapDiscovery.Where("203.0.113.7", 25565, ownName = "ns1234.ip-203-0-113.host.net")).map(URI::toString)
        assertEquals(12, hosts.size)
        assertTrue(hosts.none { "host.net" in it })
    }

    @Test
    fun `addresses on this computer are only asked when the game server is there too`() = serve { server, base ->
        for ((id, title) in listOf("world" to "World")) {
            server.serve("/maps/$id/settings.json", """{"name":"$title","lowres":{"tileSize":[32,32],"lodFactor":4,"lodCount":3}}""")
        }
        server.serve("/settings.json", """{"maps":["world"]}""")
        assertTrue(BlueMapDiscovery.isPrivate("127.0.0.1"))
        assertNull(BlueMapDiscovery.find(listOf(base), allowPrivate = false))
        assertEquals(base, BlueMapDiscovery.find(listOf(base), allowPrivate = true)?.url)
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

    @Test
    fun `a found BlueMap is checked against who is on the server before it is offered as yours`() = serve { server, base ->
        val me = UUID.fromString("93ec2d75-eeb7-4a55-bbcc-15d7e3dd801e")
        val friend = UUID.fromString("0f0c2d75-eeb7-4a55-bbcc-15d7e3dd8000")
        val stranger = UUID.fromString("1a1c2d75-eeb7-4a55-bbcc-15d7e3dd8111")
        val here = setOf(me, friend)
        fun map(name: String, vararg lists: String): BlueMapDiscovery.Found {
            val ids = listOf("world", "world_nether")
            lists.forEachIndexed { i, players -> server.serve("/$name/maps/${ids[i]}/live/players.json", """{"players":[$players]}""") }
            return BlueMapDiscovery.Found(base.resolve("$name/"), mapOf(Config.OVERWORLD to ids[0], Config.NETHER to ids[1]))
        }
        fun yours(found: BlueMapDiscovery.Found) = BlueMapDiscovery.isThisServers(BlueMapDiscovery.listed(found), here)
        fun entry(uuid: UUID) = """{"uuid":"$uuid","name":"A"}"""

        // You are listed, here only on the second map.
        assertEquals(true, yours(map("listed", entry(stranger), entry(me))))
        // You are hidden, but someone on the server with you is listed.
        assertEquals(true, yours(map("hidden", entry(friend))))
        // You are hidden and nobody else is listed: nothing can be told, so it is not turned down.
        assertNull(yours(map("alone", "", "")))
        assertNull(yours(map("broken", """{"uuid":"not a uuid"}""")))
        // No live lists at all: the same.
        assertNull(yours(map("silent")))
        // A neighbour's on shared hosting: only strangers.
        assertEquals(false, yours(map("next", entry(stranger))))
        // Out of time before the lists say anything: nothing can be told.
        assertEquals(emptySet<UUID>(), BlueMapDiscovery.listed(map("late", entry(me)), deadlineMs = 0))
    }

    @Test
    fun `no line about a found BlueMap sends you to a browser, and one not confirmed says to trust its address first`() {
        val text = javaClass.getResourceAsStream("/assets/skysmapexposer/lang/en_us.json")!!.use { String(it.readBytes(), Charsets.UTF_8) }
        val lines = com.google.gson.JsonParser.parseString(text).asJsonObject
        for (key in listOf("no_bluemap_found", "bluemap_found", "bluemap_found_unconfirmed")) {
            val line = lines.get("skysmapexposer.chat.$key").asString
            assertTrue("browser" !in line, line)
        }
        assertTrue("trust this address" in lines.get("skysmapexposer.chat.bluemap_found_unconfirmed").asString)
    }

    @Test
    fun `a player list still on its way when Find it's time is up is given up on then`() = serve { server, base ->
        serveLate(server)
        val slow = BlueMapDiscovery.Found(base.resolve("slow/"), mapOf(Config.OVERWORLD to "world"))
        val started = System.nanoTime()
        assertEquals(emptySet<UUID>(), BlueMapDiscovery.listed(slow, deadlineMs = 300))
        assertTrue(System.nanoTime() - started < 1_000_000_000L, "given up on at the deadline, not when the reply came")
    }

    @Test
    fun `what one map's player list said counts though the next one's is late`() = serve { server, base ->
        serveLate(server)
        val stranger = UUID.fromString("1a1c2d75-eeb7-4a55-bbcc-15d7e3dd8111")
        server.serve("/slow/maps/quick/live/players.json", """{"players":[{"uuid":"$stranger"}]}""")
        val half = BlueMapDiscovery.Found(base.resolve("slow/"), linkedMapOf(Config.OVERWORLD to "quick", Config.NETHER to "world"))
        assertEquals(setOf(stranger), BlueMapDiscovery.listed(half, deadlineMs = 800))
    }

    /** A player list that answers after 1.2 s: within each reply's own 1.5 s, but past the time given in all. */
    private fun serveLate(server: HttpServer) {
        server.createContext("/slow/maps/world/live/players.json") { exchange ->
            Thread.sleep(1_200)
            val bytes = """{"players":[{"uuid":"0f0c2d75-eeb7-4a55-bbcc-15d7e3dd8000"}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    @Test
    fun `Spigot Paper Folia Canvas default BlueMap world ids and gzipped hires or textures without Last-Modified work`() = serve { server, base ->
        fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(bytes) }
        }.toByteArray()
        fun serveBytes(path: String, data: ByteArray, contentType: String, gzipped: Boolean = false) {
            val body = if (gzipped) gzip(data) else data
            server.createContext(path) { exchange ->
                if (gzipped) exchange.responseHeaders.set("Content-Encoding", "gzip")
                exchange.responseHeaders.set("Content-Type", contentType)
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.serve("/bukkit/settings.json", """{"maps":["world","world_nether","world_the_end"]}""")
        for ((id, title) in listOf("world" to "World", "world_nether" to "World Nether", "world_the_end" to "World The End")) {
            server.serve("/bukkit/maps/$id/settings.json", """{"name":"$title","lowres":{"tileSize":[32,32],"lodFactor":4,"lodCount":3}}""")
        }
        val img = java.awt.image.BufferedImage(33, 66, java.awt.image.BufferedImage.TYPE_INT_ARGB).apply {
            setRGB(0, 0, 0xFF44AA55.toInt())
        }
        val png = ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
        serveBytes("/bukkit/maps/world/tiles/1/x0/z0.png", png, "image/png")
        val textures = """[{"resourcePath":"minecraft:block/grass_block_top","color":[0.4,0.7,0.3,1.0]}]""".toByteArray()
        serveBytes("/bukkit/maps/world/textures.json", textures, "application/json", gzipped = true)
        val hires = gzip("prbm-bytes".toByteArray())
        server.createContext("/bukkit/maps/world/tiles/0/x0/z0.prbm") { exchange ->
            exchange.responseHeaders.set("Content-Encoding", "gzip")
            exchange.sendResponseHeaders(200, hires.size.toLong())
            exchange.responseBody.use { it.write(hires) }
        }
        val found = BlueMapDiscovery.find(listOf(base.resolve("bukkit/")))
        assertEquals(
            BlueMapDiscovery.Found(
                base.resolve("bukkit/"),
                mapOf(Config.OVERWORLD to "world", Config.NETHER to "world_nether", Config.END to "world_the_end"),
            ),
            found,
        )
        BlueMap(base.resolve("bukkit/").toString()).use { blueMap ->
            val reply = blueMap.fetchTile("world", 1, 0, 0) as BlueMap.TileReply.Image
            assertArrayEquals(png, reply.bytes)
            assertNull(reply.lastModified)
            assertEquals(0L, reply.modifiedAtMs)
            assertEquals(1, blueMap.textureColours("world").size)
            val hiresReply = blueMap.fetchHires("world", 0, 0) as BlueMap.TileReply.Image
            assertArrayEquals(hires, hiresReply.bytes)
            assertNull(hiresReply.lastModified)
            assertEquals(0L, hiresReply.modifiedAtMs)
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
