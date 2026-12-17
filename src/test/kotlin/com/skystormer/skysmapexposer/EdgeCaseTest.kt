package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/** Edges the audit of 2026-11-29 found or named: each pins a behaviour that once went wrong or was never checked. */
class EdgeCaseTest {

    @Test
    fun `squares on screen reach the first row and column at negative fractional edges`() {
        // A left edge at -512.7 is in square -2 (blocks -1024 to -513), not -1, as a cast to Int had it.
        val squares = Squares(doubleArrayOf(-512.7, -0.5, 100.0, 100.0), 512)
        assertEquals(-2, squares.left)
        assertEquals(-1, squares.top)
        assertTrue(squares.contains(-2, -1))
        assertEquals(3L * 2L, squares.count)
    }

    @Test
    fun `one walk over squares serves the screen, downloads and BlueMap's tiles alike`() {
        // Whole blocks: the same regions as the old per-file loops, a column at a time.
        assertEquals(listOf(-1 to -1, -1 to 0, 0 to -1, 0 to 0), BlueMapPicture.regionsOver(-1, -1, 0, 0))
        assertEquals(listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1), BlueMapPicture.tilesOver(0, 0, 1000, 600, 501))
        val walked = ArrayList<Pair<Int, Int>>()
        Squares(-600, 0, 600, 511, 512).forEach { x, z -> walked.add(x to z) }
        assertEquals(listOf(-2 to 0, -1 to 0, 0 to 0, 1 to 0), walked)
        // Nearest the middle first, for the screen and for any list of regions around a block.
        assertEquals(0 to 0, Squares(-600.0, -600.0, 1100.0, 1100.0, 512).nearestFirst().first())
        val around = Squares.nearestFirst(listOf(5 to 5, 0 to 0, -3 to 1, 1 to 0), 512, 700.0, 100.0)
        assertEquals(listOf(1 to 0, 0 to 0, -3 to 1, 5 to 5), around)
    }

    @Test
    fun `a 3D tile and its blocks are worked out in one place, both ways`() {
        val layout = BlueMap.HiresLayout(32, 2, 5)
        assertEquals(-1, layout.tileX(1))
        assertEquals(0, layout.tileX(2))
        assertEquals(0, layout.tileZ(36))
        assertEquals(1, layout.tileZ(37))
        assertEquals(2, layout.blockX(0))
        assertEquals(-27, layout.blockZ(-1))
        for (block in -100..100) {
            assertTrue(block - layout.blockX(layout.tileX(block)) in 0 until 32)
            assertTrue(block - layout.blockZ(layout.tileZ(block)) in 0 until 32)
        }
    }

    @Test
    fun `a server answers to its addresses however they are written`() {
        val server = Config.Server(listOf("Play.Example.com", "10.0.0.5:25566"), "http://example.com", emptyMap())
        assertTrue(server.answers("play.example.com:25565"))
        assertTrue(server.answers(" play.example.com. "))
        assertTrue(server.answers("10.0.0.5:25566"))
        assertEquals(false, server.answers("10.0.0.5"))
        assertEquals(false, server.answers(null))
    }

    @Test
    fun `the three dimensions are listed and cycled through in one place`() {
        assertEquals(listOf(Config.OVERWORLD, Config.NETHER, Config.END), Config.DIMENSIONS)
        assertEquals(Config.NETHER, Config.nextDimension(Config.OVERWORLD))
        assertEquals(Config.OVERWORLD, Config.nextDimension(Config.END))
        // Another mod's dimension, or none: back to the Overworld.
        assertEquals(Config.OVERWORLD, Config.nextDimension("othermod:moon"))
        assertEquals(Config.OVERWORLD, Config.nextDimension(null))
    }

    @Test
    fun `room on the drive is judged by one rule for downloads and terrain fill`() {
        assertTrue(DownloadCheck.noRoom(1L shl 20, DownloadCheck.ROOM_SPARE))
        assertEquals(false, DownloadCheck.noRoom(1L shl 20, DownloadCheck.ROOM_SPARE + (1L shl 20)))
        assertEquals(false, DownloadCheck.noRoom(Long.MAX_VALUE / 2, null))
        assertEquals(3 to -4, DownloadCheck.regionOf("c.3.-4.jmc"))
        assertNull(DownloadCheck.regionOf("c.123456789.0.jmc"))
    }

    @Test
    fun `a redirect is followed on the same server but never to another`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        fun redirect(path: String, to: String) = server.createContext(path) { exchange ->
            exchange.responseHeaders.add("Location", to)
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        redirect("/same", "http://127.0.0.1:$port/target")
        // Another host name for the same machine still counts as another server.
        redirect("/other", "http://localhost:$port/target")
        server.createContext("/target") { exchange ->
            exchange.sendResponseHeaders(200, 3)
            exchange.responseBody.write(byteArrayOf(1, 2, 3))
            exchange.close()
        }
        server.start()
        try {
            val blueMap = BlueMap("http://127.0.0.1:$port/")
            assertArrayEquals(byteArrayOf(1, 2, 3), blueMap.file("same"))
            assertNull(blueMap.file("other"), "a redirect to another server comes back as nothing there")
        } finally {
            server.stop(0)
        }
    }
}
