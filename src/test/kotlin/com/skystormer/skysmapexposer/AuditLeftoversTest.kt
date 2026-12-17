package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.nio.ByteBuffer

/** The 1.11 audit's leftovers: tile index rounding, live events beyond the cap. */
class AuditLeftoversTest {

    @Test
    fun `every coarse pixel under a fine tile is searched, whatever the tile size`() {
        // BlueMap's default: 500-block tiles, 25 finest tiles across a coarsest one, 20 pixels each.
        assertEquals(0 until 20, TileIndex.pixelsUnder(0, 500, 25))
        assertEquals(480 until 500, TileIndex.pixelsUnder(24, 500, 25))
        // 512 is not a multiple of 25: each fine tile covers 20.48 pixels, and both part pixels count.
        for (size in listOf(512, 100, 7, 1000)) {
            val covered = BooleanArray(size)
            for (local in 0 until 25) {
                val pixels = TileIndex.pixelsUnder(local, size, 25)
                assertTrue(!pixels.isEmpty(), "fine tile $local of $size has pixels")
                // Every pixel any part of this fine tile lies over is in.
                val from = local * size / 25.0
                val to = (local + 1) * size / 25.0
                for (p in pixels) covered[p] = true
                assertTrue(pixels.first <= Math.floor(from).toInt() && pixels.last >= Math.ceil(to).toInt() - 1, "$local of $size: $pixels for $from..$to")
                assertTrue(pixels.last < size)
            }
            assertTrue(covered.all { it }, "all of $size covered")
        }
    }

    @Test
    fun `events beyond the cap in a second are not lost without trace`() {
        val taken = ArrayList<TileEvent>()
        val stream = TileEventStream(URI("http://127.0.0.1/maps/world/live/sse"), 3) { taken += it }
        val text = buildString { repeat(1500) { append("event: tile\ndata: {\"x\":$it,\"y\":0,\"lod\":1}\n\n") } }
        assertFalse(stream.overflowed)
        stream.onNext(listOf(ByteBuffer.wrap(text.toByteArray())))
        assertEquals(1024, taken.size)
        // Told to the client thread, which then checks again what is on screen ([BlueMapLiveTiles.missed]).
        assertTrue(stream.overflowed)
        stream.close()
    }
}
