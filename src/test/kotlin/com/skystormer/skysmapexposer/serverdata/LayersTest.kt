package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.download.LivePatch
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLiveSync
import com.skystormer.skysmapexposer.sharing.SharedTerrain.SharedChunk
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

/** The server's land on the layers a map has of a dimension with a ceiling. */
class LayersTest {

    @TempDir lateinit var folder: Path

    // --- What a layer shows of a chunk ---

    /** A chunk of the Nether, 256 high from 0: [block] at each height, bedrock on top at 127, light 7 everywhere in block light. */
    private fun nether(sky: Int? = null, block: (y: Int, x: Int) -> Block): Array<Section> = Array(16) { s ->
        val blocks = LevelChunkSection(ServerDataTest.factory)
        for (y in 0 until 16) for (x in 0 until 16) for (z in 0 until 16) {
            val h = s * 16 + y
            val at = if (h > 127) Blocks.AIR else if (h == 127) Blocks.BEDROCK else block(h, x)
            blocks.setBlockState(x, y, z, at.defaultBlockState(), false)
        }
        Section(s, blocks, DataLayer(ByteArray(2048) { 0x77 }), sky?.let { level -> DataLayer(ByteArray(2048) { (level * 17).toByte() }) })
    }

    /** Rock with a cave from 40 to 59, and lava up to 31 under another from 32 to 59. */
    private fun cave(y: Int, x: Int): Block = when (x) {
        0 -> if (y in 40..59) Blocks.AIR else if (y == 39) Blocks.SOUL_SAND else Blocks.NETHERRACK
        1 -> if (y in 32..59) Blocks.AIR else if (y <= 31) Blocks.LAVA else Blocks.NETHERRACK
        2 -> Blocks.NETHERRACK
        // Two caves over each other.
        else -> if (y in 70..75 || y in 50..55) Blocks.AIR else if (y == 69) Blocks.BASALT else if (y == 49) Blocks.BLACKSTONE else Blocks.NETHERRACK
    }

    private fun layer(start: Int, depth: Int = 30, ignoresHeightmaps: Boolean = false) =
        MapLayers.Drawn(if (start == Int.MIN_VALUE) start else start shr 4, folder, start, depth, ignoresHeightmaps)

    private fun SharedChunk.at(x: Int) = Triple(state[x * 16]!!.block, height[x * 16].toInt(), top[x * 16].toInt())

    @Test
    fun `a cave layer shows the floor under the rock it starts in`() {
        val shown = SurfaceColumns.of(nether(block = ::cave), layer(63))!!
        assertEquals(Triple(Blocks.SOUL_SAND, 39, 39), shown.at(0))
        assertEquals(7, shown.light[0].toInt(), "the light over the floor")
        assertEquals("minecraft:plains", shown.biome[0]?.identifier().toString())
        assertEquals(Triple(Blocks.BLACKSTONE, 49, 49), shown.at(3), "not the cave above where it starts")
        assertEquals(Triple(Blocks.BASALT, 69, 69), SurfaceColumns.of(nether(block = ::cave), layer(79))!!.at(3))
        assertEquals(Triple(Blocks.BEDROCK, 127, 127), SurfaceColumns.of(nether(block = ::cave), MapLayers.Drawn(MapLayers.SURFACE, folder))!!.at(3), "the roof")
    }

    @Test
    fun `a layer that starts in an open cave goes down from there`() {
        assertEquals(Triple(Blocks.SOUL_SAND, 39, 39), SurfaceColumns.of(nether(block = ::cave), layer(47))!!.at(0))
    }

    @Test
    fun `solid rock and what is deeper than the cave depth are left black`() {
        val shown = SurfaceColumns.of(nether(block = ::cave), layer(63))!!
        assertEquals(Triple(Blocks.AIR, 0, 34), shown.at(2), "no cave in it: Xaero notes the bottom of what it looked through")
        assertEquals(Triple(Blocks.AIR, 0, 34), shown.at(1), "the lava is further down")
        assertEquals(0, shown.light[2 * 16].toInt())
        assertEquals(Triple(Blocks.LAVA, 31, 31), SurfaceColumns.of(nether(block = ::cave), layer(63, depth = 40))!!.at(1))
    }

    @Test
    fun `lava counts as ground, also where the layer starts inside it`() {
        val over = SurfaceColumns.of(nether(block = ::cave), layer(47))!!
        assertEquals(Triple(Blocks.LAVA, 31, 31), over.at(1))
        assertTrue(over.glowing[16])
        assertEquals(Triple(Blocks.LAVA, 20, 20), SurfaceColumns.of(nether(block = ::cave), layer(20))!!.at(1))
    }

    @Test
    fun `the full cave mode shows the highest cave under the ground`() {
        for (ignores in listOf(false, true)) {
            val shown = SurfaceColumns.of(nether(block = ::cave), layer(Int.MIN_VALUE, ignoresHeightmaps = ignores))!!
            assertEquals(Triple(Blocks.SOUL_SAND, 39, 39), shown.at(0))
            assertEquals(Triple(Blocks.BASALT, 69, 69), shown.at(3))
            assertEquals(Triple(Blocks.AIR, 0, 0), shown.at(2))
        }
    }

    @Test
    fun `sky light counts on a cave layer, where the dimension has any`() {
        assertEquals(12, SurfaceColumns.of(nether(sky = 12, block = ::cave), layer(63))!!.light[0].toInt())
        assertEquals(7, SurfaceColumns.of(nether(sky = 3, block = ::cave), layer(63))!!.light[0].toInt())
        assertEquals(7, SurfaceColumns.of(nether(sky = 12, block = ::cave))!!.light[0].toInt(), "never on the surface")
        assertEquals(15, SurfaceColumns.of(nether(sky = 3, block = ::cave), layer(140))!!.light[0].toInt(), "it starts over all of the ground")
    }

    @Test
    fun `ice over a cave floor is a layer over it`() {
        val shown = SurfaceColumns.of(nether { y, _ -> if (y in 45..59) Blocks.AIR else if (y == 44) Blocks.ICE else Blocks.NETHERRACK }, layer(63))!!
        assertEquals(Triple(Blocks.NETHERRACK, 43, 44), shown.at(0))
        assertEquals(Blocks.ICE, shown.overlays[0]!!.single().state.block)
    }

    // --- Which layer ---

    @Test
    fun `a layer only counts once it was shown for a moment`() {
        fun on(layer: Int, start: Int = 0) = MapLayers.Drawn(layer, folder.resolve("$layer"), start)
        val settling = ShownLayer.Settling()
        settling.look(on(3), 0)
        assertEquals(3, settling.settled?.layer, "the first at once")
        settling.look(on(4), 1000)
        settling.look(on(3, start = 60), 2000)
        settling.look(on(4), 2100)
        assertEquals(3, settling.settled?.layer)
        assertEquals(60, settling.settled?.start, "where it starts is as it is now")
        settling.look(on(4), 2100 + ShownLayer.STAYS_MS)
        assertEquals(4, settling.settled?.layer)
        settling.look(null, 9000)
        assertNull(settling.settled, "the map shows another dimension")
        assertEquals(63, MapLayers.topOf(3))
        assertEquals(-1, MapLayers.topOf(-1))
    }

    // --- What may be written over ---

    @Test
    fun `on a cave layer only land that is not yours gives way, or what is older than the server's copy`() {
        fun there(written: Int = 0, visited: Int = 0) = ServerGround.OnLayer(written, visited)
        assertFalse(ServerGround.mayReplace(there(), 1_000_000), "nobody knows whose it is, so only empty land is filled")
        assertTrue(ServerGround.mayReplace(there(written = 10), 1))
        assertTrue(ServerGround.mayReplace(there(written = 10, visited = 9), 1))
        assertFalse(ServerGround.mayReplace(there(written = 10, visited = 20), 1140), "you were there after it was written")
        assertTrue(ServerGround.mayReplace(there(written = 10, visited = 20), 1141))
        assertFalse(ServerGround.mayReplace(there(visited = 20), 1140))
        assertTrue(ServerGround.mayReplace(there(visited = 20), 1141))
    }

    @Test
    fun `one layer says nothing about another`() {
        val records = ServerRecords(folder)
        val (three, four) = folder.resolve("3") to folder.resolve("4")
        records.writtenIn(three).note(NETHER, 1, 2, 50)
        assertTrue(ServerGround.isDrawn(ServerGround.onLayer(records, NETHER, 1, 2, three), cameAt = 50))
        assertFalse(ServerGround.isDrawn(ServerGround.onLayer(records, NETHER, 1, 2, three), cameAt = 51), "a newer copy came")
        assertFalse(ServerGround.isDrawn(ServerGround.onLayer(records, NETHER, 1, 2, four), cameAt = 50))
        records.visits.note(NETHER, 1, 2, 60)
        assertFalse(ServerGround.isDrawn(ServerGround.onLayer(records, NETHER, 1, 2, three), cameAt = 50), "your map may have drawn over it since")
    }

    @Test
    fun `a cave layer of JourneyMap keeps its holes, and only fills chunks with nothing in them`() {
        val on = MapLayers.Drawn(3, folder)
        val patch = object : LivePatch(NETHER, 0, 0, BitSet().apply { set(0, 2) }, BitSet().apply { set(2) }) {
            override val drawn = on
            override val records: ServerRecords? = null
            override val isCurrent = true
            override val switchedOn = true
            override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int) = 256
            // Only the first row of each chunk has a cave.
            override fun flatColour(px: Int, pz: Int) = if (pz == 0) CAVE else 0
            override fun leaveAlone(level: ClientLevel?, chunkX: Int, chunkZ: Int) = false
            override fun wrote(chunks: Collection<Pair<Int, Int>>, newBiomes: Collection<Pair<Int, Int>>) {}
            override fun recordOutcome(synced: BitSet, external: BitSet) {}
            override fun putBack(failed: Boolean) {}
        }
        val pixels = IntArray(512 * 512)
        for (z in 0 until 16) for (x in 16 until 48) pixels[z * 512 + x] = YOURS
        val merged = JourneyMapLiveSync.mergePatch(pixels, patch, null)
        assertEquals(listOf(CAVE, 0), listOf(pixels[0], pixels[512]), "filled")
        assertEquals(listOf(YOURS, YOURS), listOf(pixels[16], pixels[512 + 16]), "yours stays")
        assertEquals(listOf(CAVE, 0), listOf(pixels[32], pixels[512 + 32]), "written over, and solid rock is empty again")
        assertEquals(listOf(BitSet().apply { set(0); set(2) }, BitSet().apply { set(1) }), listOf(merged.synced, merged.external))
    }

    // --- Keeping the chunks ---

    private fun kept(records: ServerRecords, map: String = "a", limit: Long = LayerLand.LIMIT) =
        LayerLand(NETHER, map, records, SavedChunk(ServerDataTest.factory, 0, 16), limit)

    @Test
    fun `a chunk is read back as it was sent, for the other layers`() {
        val records = ServerRecords(folder)
        val land = kept(records)
        val sent = nether(block = ::cave).also { it[2] = Section(2, it[2].blocks, it[2].blockLight, null, unknownBiomes = UNKNOWN) }
        assertEquals(0L, land.time(-3, 40))
        land.put(-3, 40, 1234, sent, 0 to 0)
        assertEquals(1234L, land.time(-3, 40))
        val back = land.read(-3, 40)!!
        val (before, after) = listOf(sent, back).map { SurfaceColumns.of(it, layer(63))!! }
        for (x in 0..3) assertEquals(before.at(x), after.at(x))
        assertEquals(7, after.light[0].toInt())
        assertNull(after.biome[0], "a biome this game does not know is still not known")
        assertEquals(UNKNOWN, back[2].unknownBiomes)
        assertEquals(0L, kept(records, map = "b").time(-3, 40), "another world of the same server")
        val came = land.cameAt(-3, 40)
        land.put(-3, 40, 1300, sent, 0 to 0)
        assertTrue(land.cameAt(-3, 40) > came, "every layer drawn before that is out of date")
        val all = ArrayList<Triple<Int, Int, Long>>()
        land.forEach { x, z, time -> all += Triple(x, z, time) }
        assertEquals(listOf(Triple(-3, 40, 1300L)), all)
        land.close()
        assertNull(land.read(-3, 40))
        land.closeFiles()
    }

    @Test
    fun `over the limit the furthest land goes, and is only asked for again once you are back there`() {
        val records = ServerRecords(folder)
        val land = kept(records, limit = 700_000)
        val sent = nether(block = ::cave)
        for (i in 0 until 256) land.put(if (i % 2 == 0) i / 2 % 32 else 3200 + i / 2 % 32, i / 64, 500, sent, 0 to 0)
        val files = Files.walk(folder.resolve("layer-land")).use { all -> all.filter(Files::isRegularFile).map { it.fileName.toString() }.toList() }
        assertEquals(listOf("r.0.0.mca"), files)
        assertNotNull(land.read(0, 0))
        assertNull(land.read(3200, 0))
        assertEquals(500L, land.time(3200, 0))
        assertEquals(500L, land.time(3200, 0, near = 0 to 0))
        assertEquals(0L, land.time(3200, 0, near = 3200 + 40 to 40))
        assertEquals(500L, land.time(0, 0, near = 0 to 0), "still there")
        land.close()
        land.closeFiles()
        Files.delete(folder.resolve("layer-land").resolve(Files.list(folder.resolve("layer-land")).use { it.findFirst().get().fileName }).resolve("r.0.0.mca"))
        assertEquals(0L, kept(records).time(0, 0), "you deleted the files, so it is asked for again")
    }

    @Test
    fun `land around you is not deleted, however much it takes`() {
        val records = ServerRecords(folder)
        val land = kept(records, limit = 1)
        val sent = nether(block = ::cave)
        for (i in 0 until 256) land.put(-64 + i % 128, i / 128, 500, sent, 0 to 0)
        for (x in listOf(-64, -1, 0, 63)) assertNotNull(land.read(x, 0), "$x")
        land.close()
        land.closeFiles()
    }

    private companion object {
        const val NETHER = "minecraft:the_nether"

        const val CAVE = 0xFF804020.toInt()
        const val YOURS = 0xFF102030.toInt()

        /** The biome from height 4 to 7 of a section, at its north-west corner. */
        const val UNKNOWN = 1L shl 16
    }
}
