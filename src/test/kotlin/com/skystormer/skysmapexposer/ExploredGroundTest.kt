package com.skystormer.skysmapexposer

import com.mojang.serialization.Lifecycle
import com.skystormer.skysmapexposer.terrain.BiomePicker
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.ChunkRebuilder
import com.skystormer.skysmapexposer.terrain.ColumnChange
import com.skystormer.skysmapexposer.terrain.DrawnGround
import com.skystormer.skysmapexposer.terrain.FlatGround
import com.skystormer.skysmapexposer.terrain.HiresTile
import com.skystormer.skysmapexposer.terrain.ServerSideChunks
import com.skystormer.skysmapexposer.terrain.TextureBlocks
import com.skystormer.skysmapexposer.terrain.goneIfNotDrawn
import com.skystormer.skysmapexposer.terrain.mergeSeen
import com.skystormer.skysmapexposer.terrain.readGround
import com.skystormer.skysmapexposer.terrain.seenByYou
import dev.vox.lss.api.VoxelColumnData.SectionData
import me.cortex.voxy.common.config.section.SectionSerializationStorage
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend
import me.cortex.voxy.common.voxelization.VoxelizedSection
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper
import me.cortex.voxy.common.world.WorldEngine
import me.cortex.voxy.common.world.WorldUpdater
import me.cortex.voxy.common.world.other.Mapper
import net.minecraft.SharedConstants
import net.minecraft.core.MappedRegistry
import net.minecraft.core.RegistrationInfo
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.biome.BiomeGenerationSettings
import net.minecraft.world.level.biome.BiomeSpecialEffects
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.biome.MobSpawnSettings
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.StairBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Updating ground you explored from BlueMap: what it shows is written, everything it cannot see stays. */
class ExploredGroundTest {

    /** One block face: the block it belongs to, the way it looks, its texture and light. */
    private class Face(val x: Int, val y: Int, val z: Int, val dx: Int, val dy: Int, val dz: Int, val texture: String, val sky: Int = 15)

    private fun top(x: Int, y: Int, z: Int, texture: String, sky: Int = 15) = Face(x, y, z, 0, 1, 0, texture, sky)

    private fun tile(faces: List<Face>): HiresTile {
        val corners = faces.size * 6
        val buffer = ByteBuffer.allocate(256 + corners * 21 + faces.size * 12).order(ByteOrder.LITTLE_ENDIAN)
        fun u24(v: Int) { buffer.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte()) }
        fun attribute(name: String, type: Int) {
            buffer.put(name.toByteArray()).put(0).put(type.toByte())
            while (buffer.position() % 4 != 0) buffer.put(0)
        }
        buffer.put(1).put(6)
        u24(corners)
        u24(0)
        attribute("position", 0x21)
        for (f in faces) for ((a, b) in listOf(0 to 0, 1 to 0, 1 to 1, 0 to 0, 1 to 1, 0 to 1)) {
            val at = when {
                f.dy != 0 -> Triple(a, maxOf(f.dy, 0), b)
                f.dx != 0 -> Triple(maxOf(f.dx, 0), a, b)
                else -> Triple(a, b, maxOf(f.dz, 0))
            }
            buffer.putFloat((f.x + at.first).toFloat()).putFloat((f.y + at.second).toFloat()).putFloat((f.z + at.third).toFloat())
        }
        attribute("normal", 0x23)
        for (f in faces) repeat(6) { buffer.put((f.dx * 127).toByte()).put((f.dy * 127).toByte()).put((f.dz * 127).toByte()) }
        attribute("color", 0x23)
        repeat(corners * 3) { buffer.put(-1) }
        attribute("ao", 0x07)
        repeat(corners) { buffer.put(-1) }
        attribute("sunlight", 0x03)
        for (f in faces) repeat(6) { buffer.put(f.sky.toByte()) }
        attribute("blocklight", 0x03)
        repeat(corners) { buffer.put(0) }
        while (buffer.position() % 4 != 0) buffer.put(0)
        faces.forEachIndexed { i, f -> buffer.putInt(NAMES.indexOf("minecraft:block/${f.texture}").also { check(it >= 0) }).putInt(i * 6).putInt(6) }
        buffer.putInt(-1)
        return HiresTile.read(buffer.array().copyOf(buffer.position()))
    }

    private fun rebuild(faces: List<Face>): BuiltChunk {
        val rebuilder = ChunkRebuilder(blocks, BiomePicker.build(registries, "minecraft:overworld"), PalettedContainerFactory.create(registries), MIN_Y, HEIGHT)
        return rebuilder.build(listOf(POS), listOf(ChunkRebuilder.Tile(tile(faces), POS.minBlockX, POS.minBlockZ)), ChunkRebuilder.Textures(NAMES)).single()
    }

    /** Voxy with one chunk in it, made by [block] (x, height above the bottom, z). */
    private fun voxyWith(block: (Int, Int, Int) -> Block, stateOf: (Int, Int, Int) -> BlockState? = { _, _, _ -> null }): WorldEngine {
        val engine = WorldEngine(SectionSerializationStorage(MemoryStorageBackend(1)))
        // What Voxy's saving service does, at once: a changed section cannot be let go of unsaved.
        engine.setSaveCallback { world, section, _, _ ->
            section.acquire()
            section.setNotDirty()
            world.storage.saveSection(section)
            section.release()
            true
        }
        val desert = registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.DESERT)
        for (s in 0 until HEIGHT / 16) {
            val section = VoxelizedSection.createEmpty().setPosition(POS.x(), Math.floorDiv(MIN_Y, 16) + s, POS.z())
            var solid = 0
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                val state = stateOf(x, s * 16 + y, z) ?: block(x, s * 16 + y, z).defaultBlockState()
                if (!state.isAir) solid++
                section.section[(y * 16 + z) * 16 + x] = engine.mapper.getBaseId((if (s * 16 + y > GROUND) 15 else 3).toByte(), state, desert)
            }
            section.lvl0NonAirCount = solid
            WorldVoxilizedSectionMipper.mipSection(section, engine.mapper)
            WorldUpdater.insertUpdate(engine, section)
        }
        return engine
    }

    /** Stone with grass on top, a cave from 10 to 14 and a spawner in it. */
    private fun explored(x: Int, y: Int, z: Int): Block = when {
        x == 4 && y == 10 && z == 4 -> Blocks.SPAWNER
        y in 10..14 -> Blocks.AIR
        y < GROUND -> Blocks.STONE
        y == GROUND -> Blocks.GRASS_BLOCK
        else -> Blocks.AIR
    }

    /** The unchanged surface as BlueMap draws it, but for the columns in [except]. */
    private fun surface(vararg except: Pair<Int, Int>): List<Face> =
        (0 until 256).map { it % 16 to it / 16 }.filter { it !in except }.map { (x, z) -> top(x, MIN_Y + GROUND, z, "grass_block_top") }

    private fun WorldEngine.at(ground: LongArray, x: Int, y: Int, z: Int): BlockState =
        ground[DrawnGround.cell(x, y, z)].let { if (Mapper.isAir(it)) Blocks.AIR.defaultBlockState() else mapper.getBlockStateFromBlockId(Mapper.getBlockId(it)) }

    @Test
    fun `ground BlueMap shows unchanged is left exactly as it was`() {
        val engine = voxyWith(::explored)
        val before = readGround(engine, POS, MIN_Y, HEIGHT)
        assertTrue(mergeSeen(engine, rebuild(surface()), MIN_Y, HEIGHT, hasSky = true) { true })
        assertTrue(before.contentEquals(readGround(engine, POS, MIN_Y, HEIGHT)))
    }

    @Test
    fun `new and removed blocks are written and all else is kept`() {
        val stairs = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, net.minecraft.core.Direction.WEST)
        val engine = voxyWith({ x, y, z ->
            when {
                x == 7 && z == 7 && y == GROUND + 1 -> Blocks.CHEST
                x == 9 && z == 9 && y in GROUND + 1..GROUND + 3 -> Blocks.STONE
                else -> explored(x, y, z)
            }
        }) { x, y, z -> stairs.takeIf { x == 8 && z == 8 && y == GROUND + 1 } }
        val before = readGround(engine, POS, MIN_Y, HEIGHT)
        val g = MIN_Y + GROUND
        val faces = surface(2 to 2, 5 to 5, 8 to 8) + listOf(
            // Two planks on the grass, and stairs that were there already.
            top(2, g + 2, 2, "oak_planks"), Face(2, g + 1, 2, 1, 0, 0, "oak_planks"), top(8, g + 1, 8, "oak_planks"),
            // A hole two deep: its floor, and one side of it.
            top(5, g - 2, 5, "stone"), Face(6, g - 1, 5, -1, 0, 0, "stone"),
        )
        assertTrue(mergeSeen(engine, rebuild(faces), MIN_Y, HEIGHT, hasSky = true) { true })
        val after = readGround(engine, POS, MIN_Y, HEIGHT)

        val expected = mapOf(
            Triple(2, GROUND + 1, 2) to Blocks.OAK_PLANKS, Triple(2, GROUND + 2, 2) to Blocks.OAK_PLANKS,
            Triple(5, GROUND, 5) to Blocks.AIR, Triple(5, GROUND - 1, 5) to Blocks.AIR,
            // A pillar that was there is gone; BlueMap's chest is not read, so yours stays.
            Triple(9, GROUND + 1, 9) to Blocks.AIR, Triple(9, GROUND + 2, 9) to Blocks.AIR, Triple(9, GROUND + 3, 9) to Blocks.AIR,
        )
        for ((at, block) in expected) assertEquals(block, engine.at(after, at.first, at.second, at.third).block, "$at")
        for (y in 0 until HEIGHT) for (z in 0 until 16) for (x in 0 until 16) {
            if (Triple(x, y, z) in expected) continue
            assertEquals(engine.at(before, x, y, z), engine.at(after, x, y, z), "$x $y $z")
        }
        assertEquals(Blocks.SPAWNER, engine.at(after, 4, 10, 4).block)
        assertEquals(Blocks.CHEST, engine.at(after, 7, GROUND + 1, 7).block)
        assertEquals(stairs, engine.at(after, 8, GROUND + 1, 8))
        // New blocks take the biome you saw there, and the hole is lit by the sky.
        val stone = before[DrawnGround.cell(0, 0, 0)]
        assertEquals(Mapper.getBiomeId(stone), Mapper.getBiomeId(after[DrawnGround.cell(2, GROUND + 1, 2)]))
        assertEquals(15, Mapper.getLightId(after[DrawnGround.cell(5, GROUND - 1, 5)]))
        assertEquals(stone, after[DrawnGround.cell(0, 0, 0)])
    }

    @Test
    fun `a cave BlueMap shows part of keeps what is in it`() {
        val engine = voxyWith(::explored)
        val before = readGround(engine, POS, MIN_Y, HEIGHT)
        // The cave's floor around the spawner, drawn in torch light, more than 20 below the surface.
        val floor = (0 until 256).map { top(it % 16, MIN_Y + 9, it / 16, "stone", sky = 0) }
        assertTrue(mergeSeen(engine, rebuild(surface() + floor), MIN_Y, HEIGHT, hasSky = true) { true })
        assertTrue(before.contentEquals(readGround(engine, POS, MIN_Y, HEIGHT)))
    }

    @Test
    fun `water you saw stays and a new pond is dug`() {
        val lake = { x: Int, y: Int, _: Int -> x >= 8 && y in 30..GROUND }
        val engine = voxyWith({ x, y, z -> if (lake(x, y, z)) (if (y == 30) Blocks.KELP else Blocks.WATER) else explored(x, y, z) })
        val before = readGround(engine, POS, MIN_Y, HEIGHT)
        val faces = (0 until 256).map { it % 16 to it / 16 }.flatMap { (x, z) ->
            when {
                // The kelp on the lake's bed is not drawn here, as if BlueMap left it out.
                x >= 8 -> listOf(top(x, MIN_Y + GROUND, z, "water_still"), top(x, MIN_Y + 29, z, "stone", sky = 4))
                x == 3 && z == 3 -> listOf(top(x, MIN_Y + GROUND, z, "water_still"), top(x, MIN_Y + GROUND - 3, z, "stone", sky = 12))
                else -> listOf(top(x, MIN_Y + GROUND, z, "grass_block_top"))
            }
        }
        assertTrue(mergeSeen(engine, rebuild(faces), MIN_Y, HEIGHT, hasSky = true) { true })
        val after = readGround(engine, POS, MIN_Y, HEIGHT)
        for (y in 0 until HEIGHT) for (z in 0 until 16) for (x in 0 until 16) {
            val now = engine.at(after, x, y, z)
            if (x == 3 && z == 3 && y in GROUND - 2..GROUND) assertEquals(Blocks.WATER, now.block, "$y")
            else assertEquals(engine.at(before, x, y, z), now, "$x $y $z")
        }
    }

    @Test
    fun `stopped before writing it changes nothing`() {
        val engine = voxyWith(::explored)
        val before = readGround(engine, POS, MIN_Y, HEIGHT)
        val faces = surface(2 to 2) + top(2, MIN_Y + GROUND + 1, 2, "oak_planks")
        assertEquals(false, mergeSeen(engine, rebuild(faces), MIN_Y, HEIGHT, hasSky = true) { false })
        assertTrue(before.contentEquals(readGround(engine, POS, MIN_Y, HEIGHT)))
    }

    private fun column(vararg parts: Pair<IntRange, Block>): Array<BlockState> =
        Array(HEIGHT) { y -> (parts.firstOrNull { y in it.first }?.second ?: Blocks.AIR).defaultBlockState() }

    private fun flat(top: Int, old: Array<BlockState>, built: Array<BlockState>): ColumnChange =
        ColumnChange(HEIGHT).also { FlatGround(IntArray(256) { top }, ::goneIfNotDrawn).column(0, 0, old, built, it) }

    @Test
    fun `a flat tile changes a column only where its height changed`() {
        val old = column(0..9 to Blocks.STONE, 15..40 to Blocks.STONE)
        for (same in 39..41) assertTrue(flat(same, old, column(same - 2..same to Blocks.SAND)).states.all { it == null }, "$same")

        val dug = flat(35, old, column(33..35 to Blocks.SAND))
        assertEquals((36..40).toSet(), dug.states.indices.filter { dug.states[it] != null }.toSet())
        assertTrue((36..40).all { dug.states[it]!!.isAir })

        val raised = flat(45, old, column(43..45 to Blocks.SAND))
        assertEquals((43..45).toSet(), raised.states.indices.filter { raised.states[it] != null }.toSet())

        assertTrue(flat(-1, old, column()).states.all { it == null })
    }

    @Test
    fun `a roof BlueMap leaves out is not taken off`() {
        val marks = ByteArray(HEIGHT * 256)
        marks[DrawnGround.cell(0, 30, 0)] = DrawnGround.DRAWN
        val old = column(0..30 to Blocks.NETHERRACK, 50..55 to Blocks.BEDROCK)
        val change = ColumnChange(HEIGHT)
        DrawnGround(HEIGHT, marks, BooleanArray(256), ::goneIfNotDrawn) { _, _ -> true }.column(0, 0, old, column(0..30 to Blocks.NETHERRACK), change)
        for (y in 0 until HEIGHT) assertNull(change.states[y], "$y")
    }

    /** A section as the server sends it. */
    private fun sent(sectionY: Int, block: (Int, Int, Int) -> Block): SectionData {
        val section = LevelChunkSection(PalettedContainerFactory.create(registries))
        for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) section.setBlockState(x, y, z, block(x, y, z).defaultBlockState(), false)
        return SectionData(sectionY, section, null, null)
    }

    private val owned = { block: (Int, Int, Int) -> Block -> { cell: Int -> block(cell and 15, cell shr 8, (cell shr 4) and 15).defaultBlockState() } }

    @Test
    fun `blocks the server hides stay and its real changes are taken`() {
        val sections = arrayOf(
            sent(0) { x, y, z -> if (y == 5 && x == 1) Blocks.AIR else if (y == 6 && z == 3) Blocks.OAK_PLANKS else Blocks.DEEPSLATE },
            sent(1) { _, _, _ -> Blocks.STONE },
        )
        val mine = owned { x, y, z ->
            when {
                y == 5 && z == 0 && x < 3 -> Blocks.DIAMOND_ORE
                y == 6 && x == 0 -> Blocks.CHEST
                y == 7 && x == 0 -> Blocks.DIRT
                y == 8 && x == 0 -> Blocks.AIR
                else -> Blocks.DEEPSLATE
            }
        }
        val kept = ServerSideChunks.keepExplored(sections, 0, 2, mine)
        val low = kept.first { it.sectionY() == 0 }.section()
        assertEquals(Blocks.DIAMOND_ORE, low.getBlockState(0, 5, 0).block)
        assertEquals(Blocks.AIR, low.getBlockState(1, 5, 0).block, "mined")
        assertEquals(Blocks.CHEST, low.getBlockState(0, 6, 0).block)
        assertEquals(Blocks.OAK_PLANKS, low.getBlockState(0, 6, 3).block, "built")
        assertEquals(Blocks.DEEPSLATE, low.getBlockState(0, 7, 0).block, "plain ground is never hidden")
        assertEquals(Blocks.DEEPSLATE, low.getBlockState(0, 8, 0).block)
        // The section handed over is shared with other mods.
        assertEquals(Blocks.DEEPSLATE, sections[0].section().getBlockState(0, 5, 0).block)
    }

    @Test
    fun `ground sent as one block or as nothing is left as you saw it`() {
        val cave = owned { x, y, _ -> if (y < 32 && x == 4 && y % 16 in 3..6) Blocks.AIR else Blocks.STONE }
        val sections = arrayOf(sent(0) { _, _, _ -> Blocks.AIR }, sent(1) { _, _, _ -> Blocks.DEEPSLATE }, sent(2) { _, y, _ -> if (y < 8) Blocks.DIRT else Blocks.AIR })
        assertEquals(listOf(2), ServerSideChunks.keepExplored(sections, 0, 3, cave).map { it.sectionY() })
        // A tower pulled down: nothing above it any more, so the air is real.
        val cleared = arrayOf(sent(0) { _, _, _ -> Blocks.STONE }, sent(1) { _, _, _ -> Blocks.AIR })
        assertEquals(listOf(0, 1), ServerSideChunks.keepExplored(cleared, 0, 2, owned { _, _, _ -> Blocks.STONE }).map { it.sectionY() })
        assertEquals(listOf(0, 1, 2, 3), ServerSideChunks.withAir(cleared, 0, 4) { LevelChunkSection(PalettedContainerFactory.create(registries)) }.map { it.sectionY() })
    }

    companion object {
        private const val MIN_Y = -64
        private const val HEIGHT = 128
        private const val GROUND = 40
        private val POS = ChunkPos(3, -5)
        private val NAMES = listOf("grass_block_top", "grass_block_side", "dirt", "stone", "oak_planks", "water_still").map { "minecraft:block/$it" }
        private lateinit var registries: RegistryAccess
        private lateinit var blocks: TextureBlocks

        @BeforeAll
        @JvmStatic
        fun start() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            val biomes = MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable())
            for (key in listOf(Biomes.PLAINS, Biomes.DESERT)) {
                val biome = Biome.BiomeBuilder().hasPrecipitation(false).temperature(1f).downfall(0f)
                    .specialEffects(BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
                    .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build()
                biomes.register(key, biome, RegistrationInfo.BUILT_IN)
            }
            biomes.bindAllTagsToEmpty()
            registries = RegistryAccess.ImmutableRegistryAccess(listOf(biomes.freeze()))
            fun names(vararg short: String) = short.map { "minecraft:block/$it" }.toSet()
            val textures: Map<Block, Set<String>> = mapOf(
                Blocks.GRASS_BLOCK to names("grass_block_top", "grass_block_side", "dirt"), Blocks.DIRT to names("dirt"),
                Blocks.STONE to names("stone"), Blocks.OAK_PLANKS to names("oak_planks"), Blocks.OAK_STAIRS to names("oak_planks"),
                Blocks.WATER to names("water_still"),
            )
            blocks = TextureBlocks(textures, textures.entries.flatMap { (b, t) -> t.map { it to b } }.groupBy({ it.first }, { it.second }))
        }
    }

    @Test
    fun `ground only the server ever sent is not taken for ground you saw`() {
        assertFalse(seenByYou(synced = 0, visited = 0, kept = 0, served = 100))
        assertFalse(seenByYou(synced = 5, visited = 0, kept = 0, served = 0))
        // There before this mod kept count, a visit, or something of yours kept under what was sent.
        assertTrue(seenByYou(synced = 0, visited = 0, kept = 0, served = 0))
        assertTrue(seenByYou(synced = -1, visited = 0, kept = 0, served = 0))
        assertTrue(seenByYou(synced = 0, visited = 90, kept = 0, served = 100))
        assertTrue(seenByYou(synced = 0, visited = 0, kept = 90, served = 100))
    }
}
