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

    private var now = 0L
    private var asked = 0
    private var answer: () -> Boolean = { true }
    private val maps = MissingMaps({ asked++; answer() }, { it() }, { now })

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
        val two = MissingMaps({ it == "End" }, { it() }, { now })
        for (i in 0..400) { now += 50; two.missing("End"); two.missing("world") }
        assertTrue(two.missing("End"))
        assertFalse(two.missing("world"))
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
                // Its own list was read a moment ago, but it says 404 to everything now: down, not missing.
                replies.clear()
                assertThrows(IOException::class.java) { blueMap.lacks("End") }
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
