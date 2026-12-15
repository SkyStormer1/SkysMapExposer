package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.SurfaceColumnMath
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import javax.imageio.ImageIO

class VoxySyncTest {

    private class Direct : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() {}
        override fun shutdownNow() = mutableListOf<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    @Test
    fun `SurfaceColumnMath creates thin shells on flat terrain and skirts cliffs without holes`() {
        // Flat plains at Y=64 stay a 3-block shell (62..64), never filling down to minY=-64.
        assertEquals(62, SurfaceColumnMath.shellBottom(64, 64, 64, 64, 64, minY = -64))
        // Cliff at Y=80 next to Y=64 drops down to 63 to seal the vertical side wall.
        assertEquals(63, SurfaceColumnMath.shellBottom(80, 64, 80, 80, 80, minY = -64))
        // Near world bottom: clamped cleanly to minY.
        assertEquals(-64, SurfaceColumnMath.shellBottom(-63, -63, -63, -63, -63, minY = -64))
        // Occupied sections only cover sections containing actual blocks.
        assertEquals(8..8, SurfaceColumnMath.occupiedSectionRange(minSectionY = -4, sectionCount = 24, minBlockY = 64, maxBlockY = 70))
        assertTrue(SurfaceColumnMath.occupiedSectionRange(-4, 24, 10, 5).isEmpty())
        // Leaves stay capped as a thin canopy rather than turning into tall columns.
        assertEquals(78, SurfaceColumnMath.leafBottom(80, minY = -64))
    }

    @Test
    fun `VoxySyncIndex persists synced chunk hashes, tracks 3D quality and section bounds, and keeps external flags in memory only`(@TempDir folder: Path) {
        val index = VoxySyncIndex(folder, Direct())
        index.put(Config.OVERWORLD, 3, -5, hash24 = 0x123456, maxSectionOffset = 9, hires3d = false)
        index.put(Config.OVERWORLD, 3, -4, hash24 = 0x654321, maxSectionOffset = 12, hires3d = true)
        index.markExternal(Config.OVERWORLD, 4, -5)
        assertEquals(2, index.count(Config.OVERWORLD))
        assertEquals(1, index.countHires3d(Config.OVERWORLD))
        assertTrue(index.isExternal(Config.OVERWORLD, 4, -5))

        val surfacePacked = index.get(Config.OVERWORLD, 3, -5)
        val hiresPacked = index.get(Config.OVERWORLD, 3, -4)
        assertEquals(0x123456, VoxySyncIndex.hashOf(surfacePacked))
        assertEquals(9, VoxySyncIndex.maxSectionOffsetOf(surfacePacked))
        assertFalse(VoxySyncIndex.isHires3d(surfacePacked))
        assertEquals(0x654321, VoxySyncIndex.hashOf(hiresPacked))
        assertEquals(12, VoxySyncIndex.maxSectionOffsetOf(hiresPacked))
        assertTrue(VoxySyncIndex.isHires3d(hiresPacked))
        index.save()

        val reloaded = VoxySyncIndex(folder, Direct())
        assertEquals(2, reloaded.count(Config.OVERWORLD))
        assertEquals(1, reloaded.countHires3d(Config.OVERWORLD))
        assertEquals(surfacePacked, reloaded.get(Config.OVERWORLD, 3, -5))
        assertEquals(hiresPacked, reloaded.get(Config.OVERWORLD, 3, -4))
        assertFalse(reloaded.isExternal(Config.OVERWORLD, 4, -5), "external markers are not persisted across sessions")
    }

    @Test
    fun `ProgressBossBar chooses active forced jobs by priority and hides finished bars after timeout`() {
        val terrainActive = ProgressBossBar.Snapshot("Fill 42%", 0.42f, active = true, done = false, failed = false, endedAt = 0L)
        val prepActive = ProgressBossBar.Snapshot("Prep 10%", 0.1f, active = true, done = false, failed = false, endedAt = 0L)
        val chosenActive = ProgressBossBar.choose(terrainActive, null, prepActive, nowMs = 10_000L)
        assertEquals("Fill 42%", chosenActive?.title)
        assertEquals(ProgressBossBar.Tone.ACTIVE, chosenActive?.tone)

        val prepDone = ProgressBossBar.Snapshot("Map ready", 1f, active = false, done = true, failed = false, endedAt = 10_000L)
        val shownRecently = ProgressBossBar.choose(null, null, prepDone, nowMs = 12_000L)
        assertEquals(ProgressBossBar.Tone.DONE, shownRecently?.tone)
        assertEquals(1f, shownRecently?.fraction)
        assertNull(ProgressBossBar.choose(null, null, prepDone, nowMs = 15_000L))
    }

    @Test
    fun `chunkHash24 detects single pixel colour or height changes`() {
        fun tileWith(colour: Int, height: Int): BlueMapPicture.Tile {
            val size = 32
            val width = size + 1
            val image = BufferedImage(width, width * 2, BufferedImage.TYPE_INT_ARGB)
            for (z in 0 until width) for (x in 0 until width) {
                val c = if (x == 5 && z == 7) colour else 0xFF558844.toInt()
                val h = if (x == 5 && z == 7) height else 64
                image.setRGB(x, z, c)
                image.setRGB(x, width + z, (0xFF shl 24) or (h and 0xFFFF))
            }
            val png = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
            return BlueMapPicture.decode(0, 0, size, png)
        }

        val a = VoxySyncIndex.chunkHash24(tileWith(0xFF558844.toInt(), 64), 0, 0)
        val same = VoxySyncIndex.chunkHash24(tileWith(0xFF558844.toInt(), 64), 0, 0)
        val changedColor = VoxySyncIndex.chunkHash24(tileWith(0xFFAA4422.toInt(), 64), 0, 0)
        val changedHeight = VoxySyncIndex.chunkHash24(tileWith(0xFF558844.toInt(), 65), 0, 0)

        assertEquals(a, same)
        assertTrue(a != changedColor)
        assertTrue(a != changedHeight)
    }

    @Test
    fun `DebounceQueue coalesces bursts and honors max wait`() {
        val queue = VoxySyncIndex.DebounceQueue()
        queue.mark(1, 2, 1_000L)
        queue.mark(1, 2, 10_000L)
        assertNull(queue.pollReady(20_000L, debounceMs = 15_000L, maxWaitMs = 30_000L))
        assertEquals(1 to 2, queue.pollReady(25_000L, debounceMs = 15_000L, maxWaitMs = 30_000L))

        queue.mark(3, 4, 1_000L)
        queue.mark(3, 4, 28_000L)
        assertEquals(3 to 4, queue.pollReady(31_500L, debounceMs = 15_000L, maxWaitMs = 30_000L))
    }

    @Test
    fun `BlueMap fetchHires sends Accept-Encoding gzip and unpacks compressed payload`() {
        val acceptEncoding = AtomicReference<String?>()
        val payload = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(byteArrayOf(1, 2, 3, 4)) }
        }.toByteArray()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/maps/world/tiles/0/x0/z0.prbm") { exchange ->
            acceptEncoding.set(exchange.requestHeaders.getFirst("Accept-Encoding"))
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
            exchange.close()
        }
        server.start()
        try {
            val blueMap = BlueMap("http://127.0.0.1:${server.address.port}/")
            try {
                val reply = blueMap.hiresTile("world", 0, 0)!!
                assertEquals("gzip", acceptEncoding.get())
                assertEquals(listOf<Byte>(1, 2, 3, 4), BlueMap.gunzipIfNeeded(reply, 1024).toList())
            } finally {
                blueMap.close()
            }
        } finally {
            server.stop(0)
        }
    }
}
