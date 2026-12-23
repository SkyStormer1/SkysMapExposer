package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture.REGION
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLights
import com.skystormer.skysmapexposer.terrain.HiresSurface
import com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook
import com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook.Glow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

/** The Natural look of Detailed downloads on JourneyMap, by day and by lamplight. */
class NaturalLookTest {

    private val grey = 0xFF808080.toInt()
    private fun bright(colour: Int) = (colour ushr 16 and 255) + (colour ushr 8 and 255) + (colour and 255)

    /** Flat ground at 64 over 1024 blocks from ([originX], 0) less [size], with what [height] and [colour] change. */
    private fun tile(tx: Int, tz: Int, size: Int = 500, colour: (Int, Int) -> Int = { _, _ -> grey }, height: (Int, Int) -> Int) = BlueMapPicture.Tile(
        tx, tz, size, IntArray(size * size) { colour(tx * size + it % size, tz * size + it / size) },
        ShortArray(size * size) { height(tx * size + it % size, tz * size + it / size).toShort() }, ByteArray(size * size),
    )

    private fun day(rx: Int, columns: HiresSurface.Columns = HiresSurface.Columns(REGION * REGION), colour: (Int, Int) -> Int = { _, _ -> grey }, height: (Int, Int) -> Int): Pair<IntArray, BlueMapPicture.RegionPicture> {
        val tiles = (-1..2).flatMap { x -> (-1..1).map { z -> tile(x, z, colour = colour, height = height) } }
        val flat = BlueMapPicture.region(rx, 0, 500, null, null, null, null) { x, z -> tiles.firstOrNull { it.tileX == x && it.tileZ == z } }
        val around = JourneyMapNaturalLook.Around(rx, 0).also { tiles.forEach(it::fill) }
        return JourneyMapNaturalLook.day(flat, columns, around) to flat
    }

    @Test
    fun `level ground is exactly Standard's, and a wall darkens the ground south-east of it only`() {
        val (level, flat) = day(0) { _, _ -> 64 }
        assertEquals(flat.shaded(100, 100), level[100 * REGION + 100])
        val (walled, flatWalled) = day(0) { x, z -> if (x in 90..100 && z in 90..100) 76 else 64 }
        val southEast = 104 * REGION + 104
        assertTrue(bright(walled[southEast]) < bright(flatWalled.shaded(104, 104)) * 0.8)
        assertEquals(flatWalled.shaded(60, 60), walled[60 * REGION + 60], "far from it nothing changes")
    }

    @Test
    fun `shadows cross from one region into the next without a seam`() {
        // A long wall along the north-west diagonal's way, just west of the border at x = 512.
        val height = { x: Int, _: Int -> if (x in 500..510) 80 else 64 }
        val (right, flat) = day(1, height = height)
        val row = 200 * REGION
        assertTrue(bright(right[row + 2]) < bright(flat.shaded(2, 200)) * 0.8, "the wall is in the other region")
        assertEquals(flat.shaded(100, 200), right[row + 100])
    }

    @Test
    fun `ground BlueMap lacks stays empty and throws no shadow`() {
        val (picture, flat) = day(0, colour = { x, _ -> if (x < 50) 0 else grey }) { x, _ -> if (x < 50) 200 else 64 }
        assertEquals(0, picture[100 * REGION + 20])
        assertEquals(flat.shaded(55, 100), picture[100 * REGION + 55])
    }

    @Test
    fun `shallow water shows more of its bed than deep, and water of unknown depth is drawn`() {
        val columns = HiresSurface.Columns(REGION * REGION)
        for (i in columns.colour.indices) {
            val x = i % REGION
            columns.colour[i] = grey
            columns.height[i] = 62
            columns.waterColour[i] = 0xB42C58A0.toInt()
            columns.tint[i] = 0x3F76E4
            columns.groundColour[i] = 0xFFDBCFA3.toInt()
            columns.depth[i] = when { x < 100 -> 2; x < 200 -> 30; else -> -1 }
        }
        val (picture) = day(0, columns) { _, _ -> 62 }
        val row = 100 * REGION
        assertTrue(bright(picture[row + 50]) > bright(picture[row + 150]))
        assertEquals(255, picture[row + 300] ushr 24)
        assertTrue((picture[row + 300] and 255) > (picture[row + 300] ushr 16 and 255), "still blue")
    }

    @Test
    fun `a lamp is warm close by, moonlight is blue, and a lava lake keeps its colour`() {
        val light = ByteArray(Glow.SIZE * Glow.SIZE)
        fun put(x: Int, z: Int, level: Int) { light[(z + Glow.REACH) * Glow.SIZE + x + Glow.REACH] = level.toByte() }
        for (z in -14..14) for (x in -14..14) put(100 + x, 100 + z, (15 - Math.abs(x) - Math.abs(z)).coerceAtLeast(0))
        for (z in 300..400) for (x in 300..400) put(x, z, 15)
        val glow = Glow(light)
        val near = glow.night(grey, 101, 100)
        val dark = glow.night(grey, 200, 200)
        assertTrue((near ushr 16 and 255) > (near and 255) * 1.3)
        assertTrue((dark and 255) > (dark ushr 16 and 255))
        assertTrue(bright(near) > bright(dark) * 2)
        val lava = glow.night(0xFFCF5B14.toInt(), 350, 350)
        assertTrue((lava ushr 8 and 255) < 200 && (lava and 255) < 100, "not washed out")
    }

    @Test
    fun `lights are kept by chunk, restamped by each change and dropped by another look`(@TempDir folder: Path) {
        val light = ByteArray(REGION * REGION) { 9 }
        fun put(rx: Int, chunks: Map<Int, Boolean>, light: ByteArray?) = JourneyMapLights.put(folder, rx, 0, chunks, light)
        fun stamp(rx: Int, chunk: Int) = JourneyMapLights.read(folder, rx, 0)!!.stamp(chunk)
        val here = setOf(-1 to 0)
        assertEquals(emptySet<Any>(), put(-1, mapOf(33 to true), null), "nothing to drop")
        assertEquals(here, put(-1, mapOf(33 to false, 34 to true), light), "a chunk whose picture stayed the same gets its lamps too")
        assertEquals(listOf(0, 1, 1), listOf(32, 33, 34).map { stamp(-1, it) })
        assertEquals(9, JourneyMapLights.read(folder, -1, 0)!!.light[16 * REGION + 16].toInt())
        assertEquals(0, JourneyMapLights.read(folder, -1, 0)!!.light[0].toInt())
        assertEquals(emptySet<Any>(), put(-1, mapOf(33 to false, 34 to false), light), "the same again draws nothing again")
        assertEquals(here, put(-1, mapOf(33 to true), light))
        assertEquals(2, stamp(-1, 33))
        assertEquals(here, put(-1, mapOf(33 to true), null))
        assertEquals(0, stamp(-1, 33))
        assertEquals(0, JourneyMapLights.read(folder, -1, 0)!!.light[16 * REGION + 16].toInt())
        put(-1, mapOf(33 to true), light)
        assertEquals(3, stamp(-1, 33), "never the stamp it was last drawn with")
        repeat(20) { put(-1, mapOf(34 to true), light) }
        assertTrue(stamp(-1, 34) in 1..15)
        Files.write(folder.resolve("0,0.lights"), byteArrayOf(1, 2, 3))
        assertNull(JourneyMapLights.read(folder, 0, 0))
    }

    /** A day map with nothing on [empty]. */
    private fun nothingOn(vararg empty: Int): () -> BitSet = { BitSet().apply { empty.forEach(::set) } }

    private fun JourneyMapLights.Region.lampOf(chunk: Int) = if (stamp(chunk) == 0) null else light[(chunk shr 5) * 16 * REGION + (chunk and 31) * 16].toInt()

    @Test
    fun `lamps cleared off the map come back with an undo, and go again with a redo`(@TempDir folder: Path) {
        val (lights, job, before, redo) = listOf("lights", "job", "before", "redo").map(folder::resolve)
        fun lamps() = JourneyMapLights.read(lights, 0, 0)!!.let { r -> listOf(5, 6, 9).map { r.lampOf(it) } }
        JourneyMapLights.put(lights, 0, 0, mapOf(5 to true, 6 to true), ByteArray(REGION * REGION) { 9 })
        val drawnWith = JourneyMapLights.read(lights, 0, 0)!!.stamp(5)
        // Cleared, one chunk of three left alone.
        JourneyMapLights.keep(lights, job, 0, 0, setOf(5, 9))
        JourneyMapLights.put(lights, 0, 0, mapOf(5 to true, 9 to true), null)
        assertEquals(listOf(null, 9, null), lamps())
        assertEquals(setOf(0 to 0), JourneyMapLights.putBack(lights, job, before, 0, 0, nothingOn()))
        assertEquals(listOf(9, 9, null), lamps())
        assertTrue(JourneyMapLights.read(lights, 0, 0)!!.stamp(5) != drawnWith, "drawn again")
        JourneyMapLights.putBack(lights, before, redo, 0, 0, nothingOn(5))
        assertEquals(listOf(null, 9, null), lamps())
        // And the same copy put back a second time.
        JourneyMapLights.putBack(lights, job, folder.resolve("before2"), 0, 0, nothingOn())
        assertEquals(listOf(9, 9, null), lamps())
    }

    @Test
    fun `undoing a second Natural download brings the first one's lamps back, however often it wrote`(@TempDir folder: Path) {
        val (lights, job, before) = listOf("lights", "job", "before").map(folder::resolve)
        fun download(chunks: Set<Int>, light: Int) = JourneyMapLights.put(lights, 0, 0, chunks.associateWith { true }, ByteArray(REGION * REGION) { light.toByte() })
        fun lamps() = JourneyMapLights.read(lights, 0, 0)!!.let { r -> listOf(1, 2, 3).map { r.lampOf(it) } }
        download(setOf(1), 4)
        for (light in listOf(8, 12)) {
            JourneyMapLights.keep(lights, job, 0, 0, setOf(1, 2))
            download(setOf(1, 2), light)
        }
        // A later job's, on land the copy had nothing of.
        download(setOf(3), 7)
        assertEquals(listOf(12, 12, 7), lamps())
        JourneyMapLights.putBack(lights, job, before, 0, 0, nothingOn(2, 3))
        assertEquals(listOf(4, null, null), lamps())
        // Redone: all three as they were.
        JourneyMapLights.putBack(lights, before, folder.resolve("again"), 0, 0, nothingOn())
        assertEquals(listOf(12, 12, 7), lamps())
    }

    @Test
    fun `lamps where no copy and no region has any cost nothing`(@TempDir folder: Path) {
        assertEquals(emptySet<Any>(), JourneyMapLights.putBack(folder.resolve("lights"), folder.resolve("job"), folder.resolve("before"), 0, 0) { error("not looked at") })
        assertTrue(Files.list(folder).use { it.count() } == 0L)
    }

    @Test
    fun `new lamps draw the chunks they shine into again, across the region's edge too`(@TempDir folder: Path) {
        fun stamp(rx: Int, chunk: Int) = JourneyMapLights.read(folder, rx, 0)!!.stamp(chunk)
        val dark = ByteArray(REGION * REGION)
        val lamps = ByteArray(REGION * REGION) { 14 }
        JourneyMapLights.put(folder, 0, 0, mapOf(31 to true, 30 to true, 20 to true), dark)
        assertEquals(setOf(1 to 0), JourneyMapLights.put(folder, 1, 0, mapOf(5 to true), lamps), "too far from the edge")
        assertEquals(setOf(1 to 0, 0 to 0), JourneyMapLights.put(folder, 1, 0, mapOf(0 to true), lamps))
        assertEquals(listOf(2, 2, 1), listOf(31, 30, 20).map { stamp(0, it) })
        assertEquals(1, stamp(1, 0))
    }

    @Test
    fun `blocks without a tint take the biome their neighbours' tints proved`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val biomes = net.minecraft.world.level.biome.Biomes.SWAMP to net.minecraft.world.level.biome.Biomes.FOREST
        val chunk = com.skystormer.skysmapexposer.sharing.SharedTerrain.SharedChunk()
        val votes = com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns.BiomeVotes()
        fun column(c: Int, tinted: Boolean, guess: net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>?, biome: net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>) {
            chunk.biome[c] = biome
            votes.add(c, com.skystormer.skysmapexposer.download.BlockGuesser.Pixel().also { it.guess = guess; it.tinted = tinted; it.biome = biome })
        }
        column(0, true, biomes.first, biomes.second)
        column(1, false, biomes.first, biomes.first)
        column(2, false, biomes.second, biomes.second)
        column(3, false, null, net.minecraft.world.level.biome.Biomes.PLAINS)
        column(4, true, null, biomes.second)
        votes.settle(chunk)
        assertEquals(biomes.second, chunk.biome[3], "no guess at all: the tints around it")
        assertEquals(biomes.second, chunk.biome[1], "planks in a forest guessed to be a swamp")
        assertEquals(biomes.second, chunk.biome[2], "a guess nothing spoke against stays")
    }

    @Test
    fun `ground past a region's edge has the biome at the edge`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val region = com.skystormer.skysmapexposer.sharing.SharedTerrain.Region(-1, 0)
        val jungle = net.minecraft.world.level.biome.Biomes.JUNGLE
        // Chunk (-1, 2), its column at x = -1, z = 37.
        region.chunks[2 * 32 + 31] = com.skystormer.skysmapexposer.sharing.SharedTerrain.SharedChunk().also { it.biome[15 * 16 + 5] = jungle; it.biome[15 * 16 + 15] = jungle }
        val columns = com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns
        assertEquals(jungle, columns.nearestBiome(region, 3, 37))
        assertEquals(jungle, columns.nearestBiome(region, -1, 50), "beside a partial area")
        assertEquals(null, columns.nearestBiome(region, -300, 300))
    }

    @Test
    fun `ice past a region's edge stands on something, so JourneyMap does not take it for a hole`() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val ice = net.minecraft.world.level.block.Blocks.ICE
        val guesser = com.skystormer.skysmapexposer.download.BlockGuesser(net.minecraft.core.RegistryAccess.EMPTY, Config.OVERWORLD) { if (it.block == ice) 0xA0C0FF else 0x604020 }
        val around = JourneyMapNaturalLook.Around(0, 0)
        around.fill(BlueMapPicture.Tile(-1, 0, 16, IntArray(256) { 0xFFA0C0FF.toInt() }, ShortArray(256) { 70 }, ByteArray(256)))
        val chunk = com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns.flatChunk(around, -1, 0, guesser, com.skystormer.skysmapexposer.sharing.SharedTerrain.Region(0, 0))!!
        assertEquals(ice, chunk.state[0]!!.block)
        assertTrue(chunk.bed.all { it != null })
    }

    @Test
    fun `a download that leaves a chunk as it was still draws it again for a new or removed lamp beside it`(@TempDir folder: Path) {
        fun stamps() = listOf(33, 34, 45).map { JourneyMapLights.read(folder, 0, 0)!!.stamp(it) }
        val dark = ByteArray(REGION * REGION)
        val lamp = ByteArray(REGION * REGION).also { it[(16 + 8) * REGION + 32 + 8] = 14 } // In chunk 34.
        val again = mapOf(33 to false, 34 to true, 45 to false) // Only the lamp's own chunk changed.
        JourneyMapLights.put(folder, 0, 0, again.mapValues { true }, dark)
        assertEquals(listOf(1, 1, 1), stamps())
        JourneyMapLights.put(folder, 0, 0, again, lamp)
        assertEquals(listOf(2, 2, 1), stamps(), "the chunk beside the lamp, once; not the far one")
        JourneyMapLights.put(folder, 0, 0, again, dark)
        assertEquals(listOf(3, 3, 1), stamps(), "and when it is gone")
        JourneyMapLights.put(folder, 0, 0, again.mapValues { false }, dark)
        assertEquals(listOf(3, 3, 1), stamps(), "nothing changed")
    }
}
