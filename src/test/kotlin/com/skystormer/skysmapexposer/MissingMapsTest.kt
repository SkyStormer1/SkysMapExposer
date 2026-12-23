package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.MissingMaps
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress

/** A map set for a server that its BlueMap does not have hides nobody; one that only does not answer still does. */
class MissingMapsTest {

    private fun BlueMap.lacks(map: String) = othersIfLacking(map) != null

    private var now = 0L
    private var asked = 0
    private var answer: () -> Boolean = { true }
    private var instead: String? = null
    private val told = ArrayList<String>()
    private val maps = MissingMaps({ asked++; if (answer()) emptyList() else null }, { _, _ -> instead }, { it() }, { map, to -> told += "$map>$to" }, { now })

    /** Asked about at every tick for [ms]. */
    private fun pass(ms: Long): Boolean {
        val until = now + ms
        while (now < until) { now += 50; maps.missing("End") }
        return maps.missing("End")
    }

    @Test
    fun `believed once BlueMap said so twice`() {
        assertFalse(maps.missing("End"))
        assertFalse(pass(MissingMaps.CONFIRM_MS - 1000))
        assertEquals(1, asked)
        assertTrue(pass(2000))
        assertEquals(2, asked)
    }

    @Test
    fun `a map that is there is asked about once`() {
        answer = { false }
        assertFalse(pass(10 * MissingMaps.RETRY_MS))
        assertEquals(1, asked)
    }

    @Test
    fun `not answering is not missing, however long`() {
        answer = { throw IOException("down") }
        assertFalse(pass(10 * MissingMaps.RETRY_MS))
        assertTrue(asked in 9..12, "asked $asked times")
    }

    @Test
    fun `one missing between two failures does not count`() {
        var n = 0
        answer = { if (n++ % 2 == 0) true else throw IOException("down") }
        assertFalse(pass(10 * MissingMaps.RETRY_MS))
    }

    @Test
    fun `a map that comes back is had again, and missing outlasts a failure`() {
        assertFalse(maps.missing("End"))
        assertTrue(pass(MissingMaps.CONFIRM_MS + 1000))
        answer = { throw IOException("down") }
        assertTrue(pass(3 * MissingMaps.RETRY_MS))
        answer = { false }
        assertFalse(pass(MissingMaps.RETRY_MS + 1000))
    }

    @Test
    fun `each map apart`() {
        val two = MissingMaps({ if (it == "End") emptyList() else null }, { _, _ -> null }, { it() }, nowMs = { now })
        for (i in 0..400) { now += 50; two.missing("End"); two.missing("world") }
        assertTrue(two.missing("End"))
        assertFalse(two.missing("world"))
    }

    @Test
    fun `a renamed map still hides, and is told of once`() {
        instead = "the_end"
        assertTrue(pass(5 * MissingMaps.RETRY_MS))
        assertFalse(maps.hidesNobody("End"))
        assertEquals(listOf("End>the_end"), told)
        instead = null
        pass(MissingMaps.RETRY_MS + 1000)
        assertTrue(maps.hidesNobody("End"))
    }

    @Test
    fun `never asked twice at once, however slow the answer`() {
        val waiting = ArrayList<() -> Unit>()
        val slow = MissingMaps({ emptyList() }, { _, _ -> null }, { waiting += it }, nowMs = { now })
        repeat(5000) { now += 50; slow.missing("End") }
        assertEquals(1, waiting.size)
        waiting.removeAt(0)()
        assertFalse(slow.missing("End"))
        now += MissingMaps.CONFIRM_MS - 1
        slow.missing("End")
        assertEquals(0, waiting.size)
        now += 1
        slow.missing("End")
        waiting.single()()
        assertTrue(slow.missing("End"))
    }

    @Test
    fun `which map took a missing one's place`() {
        val server = Config.Server(listOf("a"), "http://a/", mapOf(Config.OVERWORLD to "world", Config.NETHER to "nether", Config.END to "End"), emptySet())
        fun of(vararg ids: String) = Session.insteadOf(server, "End", ids.map { it to it })
        assertEquals(null, of("world", "nether"))
        assertEquals(null, of("world", "nether", "creative"))
        assertEquals("world_the_end", of("world", "nether", "world_the_end"))
        assertEquals("end", of("world", "nether", "end"))
    }

    @Test
    fun `live sync starts again soon, then not so soon`() {
        val s = 1_000_000_000L
        val wait = com.skystormer.skysmapexposer.terrain.RestartWait()
        assertFalse(wait.waiting(0))
        wait.failed(0)
        assertTrue(wait.waiting(s)); assertFalse(wait.waiting(2 * s))
        wait.failed(3 * s)
        assertTrue(wait.waiting(32 * s)); assertFalse(wait.waiting(33 * s))
        wait.failed(200 * s)
        assertFalse(wait.waiting(202 * s))
    }

    @Test
    fun `BlueMap lacks a map only while it answers as BlueMap`() {
        val replies = HashMap<String, Pair<Int, String>>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { x ->
            val (status, body) = replies[x.requestURI.path] ?: (404 to "")
            val bytes = body.toByteArray()
            x.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) x.responseBody.write(bytes)
            x.close()
        }
        server.start()
        try {
            BlueMap("http://127.0.0.1:${server.address.port}/").use { blueMap ->
                replies["/settings.json"] = 200 to """{"maps":["world","End"]}"""
                replies["/maps/world/settings.json"] = 200 to "{}"
                assertFalse(blueMap.lacks("world"))
                assertTrue(blueMap.lacks("End"), "listed or not, one without settings shows nobody")
                replies["/maps/End/live/players.json"] = 200 to """{"players":[]}"""
                assertFalse(blueMap.lacks("End"), "its players are still told of")
                replies.remove("/maps/End/live/players.json")
                // The map that took its place is known by its name only: one not read is not "no other".
                replies["/settings.json"] = 200 to """{"maps":["world","m3"]}"""
                replies["/maps/m3/settings.json"] = 503 to ""
                assertThrows(IOException::class.java) { blueMap.lacks("End") }
                replies["/maps/m3/settings.json"] = 200 to """{"name":"The End"}"""
                assertEquals(listOf("world" to "world", "m3" to "The End"), blueMap.othersIfLacking("End"))
                // Its own list was read a moment ago, but it says 404 to everything now: down, not missing.
                replies.clear()
                assertThrows(IOException::class.java) { blueMap.lacks("End") }
                for (field in listOf("mapDataRoot", "liveDataRoot")) for (root in listOf("https://cdn.example.com/maps", "data")) {
                    replies["/settings.json"] = 200 to """{"maps":["world"],"$field":"$root"}"""
                    assertThrows(IOException::class.java, { blueMap.lacks("End") }, "$field $root: not looked for there")
                }
                replies["/settings.json"] = 200 to """{"maps":["world"],"mapDataRoot":"maps","liveDataRoot":"maps"}"""
                assertTrue(blueMap.lacks("End"))
                replies["/settings.json"] = 200 to "<html>welcome</html>"
                assertThrows(IOException::class.java) { blueMap.lacks("End") }
                replies["/settings.json"] = 200 to """{"maps":["world"]}"""
                replies["/maps/End/settings.json"] = 502 to ""
                assertThrows(IOException::class.java) { blueMap.lacks("End") }
                assertThrows(IOException::class.java) { blueMap.lacks("../End") }
            }
        } finally {
            server.stop(0)
        }
    }
}
