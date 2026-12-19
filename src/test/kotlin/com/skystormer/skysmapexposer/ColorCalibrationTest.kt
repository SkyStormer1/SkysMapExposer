package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.download.BlockPalette
import com.skystormer.skysmapexposer.download.ColorCalibration
import com.skystormer.skysmapexposer.tiles.TileFile
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.tiles.TileStore
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class ColorCalibrationTest {

    private class Direct : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() {}
        override fun shutdownNow() = mutableListOf<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    @Test
    fun `fromLab inverts toLab accurately across representative colours`() {
        val samples = listOf(0x7FB238, 0x3F76E4, 0x9C7B4E, 0xD87F33, 0x808080, 0x224466, 0xC8B482)
        for (rgb in samples) {
            val roundTrip = BlockPalette.fromLab(BlockPalette.toLab(rgb))
            for (shift in intArrayOf(16, 8, 0)) {
                val expected = (rgb ushr shift) and 0xFF
                val actual = (roundTrip ushr shift) and 0xFF
                assertTrue(kotlin.math.abs(expected - actual) <= 2, "channel mismatch for 0x${rgb.toString(16)}: expected $expected, got $actual")
            }
        }
    }

    @Test
    fun `calibration fits median shift, resists outliers, clamps bounds, and ignores tiny sample sets`() {
        val tooFew = List(10) { ColorCalibration.Sample(0x668844, 0x779955) }
        assertTrue(ColorCalibration.fit(tooFew).isIdentity)

        val samples = ArrayList<ColorCalibration.Sample>()
        repeat(40) { i ->
            val base = 0x558844 + (i % 5) * 0x020201
            val lab = BlockPalette.toLab(base)
            val shifted = BlockPalette.fromLab(BlockPalette.Lab((lab.l * 1.07f).coerceIn(0f, 1f), lab.a - 0.015f, lab.b + 0.01f))
            samples.add(ColorCalibration.Sample(base, shifted))
        }
        // Extreme outliers (e.g. a newly built terracotta roof over grass) must not derail the median.
        repeat(8) { samples.add(ColorCalibration.Sample(0x336622, 0xFF2200)) }

        val fit = ColorCalibration.fit(samples)
        assertFalse(fit.isIdentity)
        assertEquals(48, fit.samples)
        assertTrue(fit.scaleL in 1.04f..1.10f, "unexpected scaleL ${fit.scaleL}")
        assertTrue(fit.biasA in -0.025f..-0.005f, "unexpected biasA ${fit.biasA}")
        assertTrue(fit.biasB in 0.002f..0.020f, "unexpected biasB ${fit.biasB}")

        // Extreme shift is clamped to [0.88, 1.12] and [-0.03, 0.03].
        val extreme = List(30) { ColorCalibration.Sample(0x303030, 0xEEEEEE) }
        val clamped = ColorCalibration.fit(extreme)
        assertEquals(1.12f, clamped.scaleL, 0.001f)
    }

    @Test
    fun `JourneyMap shading keeps flat terrain at 1_0x, shades slopes gently, and relights seams with Rim`() {
        assertEquals(1.0f, TilePixels.journeyMapLight(64, 64, 64), 0.0001f)
        assertTrue(TilePixels.xaeroLight(64, 64, 64) > 1.15f)
        assertTrue(TilePixels.journeyMapLight(66, 64, 64) > 1.0f)
        assertTrue(TilePixels.journeyMapLight(62, 64, 64) < 1.0f)

        val flatJm = TilePixels.shade(0xFF808080.toInt(), 64, 64, 64, 1, TilePixels.Shading.JOURNEYMAP)
        assertEquals(0xFF808080.toInt(), flatJm)

        val size = 4
        val width = size + 1
        val source = IntArray(width * width * 2)
        for (z in 0 until width) for (x in 0 until width) {
            source[z * width + x] = 0xFF808080.toInt()
            source[(z + width) * width + x] = 0xFF000040.toInt()
        }
        val alone = TilePixels.decode(source, size, 1, shading = TilePixels.Shading.JOURNEYMAP)
        val northEdge = IntArray(width) { 68 }
        val rim = TilePixels.Rim(north = northEdge, west = null, northWest = TilePixels.NONE)
        val relit = TilePixels.relit(alone, TilePixels.presence(alone), size, TilePixels.Edges.of(source, size, 1), rim, TilePixels.Shading.JOURNEYMAP)
        assertTrue((relit[0] and 0xFF) < (alone[0] and 0xFF), "Expected north border pixel to darken under taller neighbor with JourneyMap shading")
    }

    @Test
    fun `TileFile v4 stores shading byte and TileStore rebuilds when shading mode changes`(@TempDir folder: Path) {
        val image = BufferedImage(5, 10, BufferedImage.TYPE_INT_ARGB)
        for (z in 0 until 5) for (x in 0 until 5) image.setRGB(x, z, 0xFF80A060.toInt())
        for (z in 5 until 10) for (x in 0 until 5) image.setRGB(x, z, 0xFF000040.toInt())
        val pngBytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val tilePath = "/" + BlueMap.tilePath("world", 1, 0, 0)
        server.createContext("/") { exchange ->
            if (exchange.requestURI.path == tilePath) {
                exchange.sendResponseHeaders(200, pngBytes.size.toLong())
                exchange.responseBody.use { it.write(pngBytes) }
            } else {
                exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        server.start()
        try {
            val blueMap = BlueMap("http://127.0.0.1:${server.address.port}/")
            try {
                val key = TileStore.Key("world", 1, 0, 0)
                val smet = folder.resolve("world/1/0_0.smet")

                val xaeroStore = TileStore(blueMap, folder, Direct(), TilePixels.Shading.XAERO)
                xaeroStore.get(key, 1, 4)
                assertEquals(4, TileFile.VERSION)
                assertEquals(TilePixels.Shading.XAERO.id, TileFile.header(smet).shading)
                val xaeroPixel = TileFile.pixels(smet, 1)!![0] and 0xFFFFFF

                val jmStore = TileStore(blueMap, folder, Direct(), TilePixels.Shading.JOURNEYMAP)
                jmStore.get(key, 1, 4)
                assertEquals(TilePixels.Shading.JOURNEYMAP.id, TileFile.header(smet).shading)
                val jmPixel = TileFile.pixels(smet, 1)!![0] and 0xFFFFFF

                assertNotEquals(xaeroPixel, jmPixel)
                assertEquals(0x80A060, jmPixel)
            } finally {
                blueMap.close()
            }
        } finally {
            server.stop(0)
        }
    }
}
