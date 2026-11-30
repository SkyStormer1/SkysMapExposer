package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.journeymap.ScreenSquares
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
        val squares = ScreenSquares(doubleArrayOf(-512.7, -0.5, 100.0, 100.0), 512)
        assertEquals(-2, squares.left)
        assertEquals(-1, squares.top)
        assertTrue(squares.contains(-2, -1))
        assertEquals(3L * 2L, squares.count)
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
