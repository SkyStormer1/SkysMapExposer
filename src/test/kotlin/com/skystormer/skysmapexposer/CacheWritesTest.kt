package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles
import com.mojang.serialization.Lifecycle
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheChunkBuilder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapDrawnMaps
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapGroundUnder
import com.skystormer.skysmapexposer.download.InOrder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.Holder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Kind
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Note
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionProgress
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionProgress.Outcome
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.SharedConstants
import net.minecraft.core.MappedRegistry
import net.minecraft.core.RegistryAccess
import net.minecraft.core.Direction
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.resources.ResourceKey
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.Half
import net.minecraft.world.level.block.state.properties.Property
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What downloads, clears and undos leave in JourneyMap's chunk cache, and that nothing of it goes astray. */
class CacheWritesTest {

    // ---- the end of a job ----

    @Test
    fun `a job's writes are over only once all of them are, one that fails too, and it is told once`() {
        val done = ArrayList<String>()
        val over = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val work = InOrder("test")
        work.hand({ }) { hold.await(); done += "first" }
        work.hand({ done += "failed" }) { error("no") }
        work.hand({ }) { done += "last" }
        work.close { done += "over"; over.countDown() }
        work.close { done += "over again" }
        assertEquals(3, work.pending)
        assertFalse(over.await(50, TimeUnit.MILLISECONDS))
        // Too late: nothing may go in after the end was told.
        work.hand({ }) { done += "late" }
        hold.countDown()
        assertTrue(over.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("first", "failed", "last", "over"), done)
        assertEquals(0, work.pending)
    }

    // ---- whose files they are ----

    @Test
    fun `writes go through JourneyMap only while it has that very folder open`() {
        val home = Path.of("one", "overworld")
        val nether = Path.of("one", "nether")
        val other = Path.of("two", "overworld")
        assertEquals(Holder.JOURNEYMAP, JourneyMapCacheFiles.holderOf(home, opened = home, here = home))
        // Another server's cache of the same dimension.
        assertEquals(Holder.NOBODY, JourneyMapCacheFiles.holderOf(home, opened = other, here = other))
        // Through a portal: the last one's stays JourneyMap's until it lets go, the next one's is about to be.
        assertEquals(Holder.JOURNEYMAP, JourneyMapCacheFiles.holderOf(home, opened = home, here = nether))
        assertEquals(Holder.OPENING, JourneyMapCacheFiles.holderOf(nether, opened = home, here = nether))
        assertEquals(Holder.NOBODY, JourneyMapCacheFiles.holderOf(home, opened = nether, here = nether))
        assertEquals(Holder.NOBODY, JourneyMapCacheFiles.holderOf(home, opened = null, here = null))
    }

    // ---- what an undo brings back ----

    @Test
    fun `a chunk is noted for an undo as it was before the job's first write of it`() {
        assertEquals(Note.LIST, JourneyMapCacheWrites.firstSeen(Kind.ABSENT, listed = false, kept = false))
        assertEquals(Note.KEEP, JourneyMapCacheWrites.firstSeen(Kind.ADDED, listed = false, kept = false), "an earlier download's")
        assertEquals(Note.NONE, JourneyMapCacheWrites.firstSeen(Kind.ADDED, listed = true, kept = false), "live sync's own, synced again")
        assertEquals(Note.NONE, JourneyMapCacheWrites.firstSeen(Kind.ADDED, listed = false, kept = true), "kept already")
        assertEquals(Note.LIST, JourneyMapCacheWrites.firstSeen(Kind.WITHDRAWN, listed = false, kept = true), "cleared since")
    }

    private fun set(vararg chunks: Int) = BitSet().apply { chunks.forEach(::set) }

    @Test
    fun `a chunk whose copy did not come out is not written over`() {
        // 1 and 2 were to be kept, and only 1 was; 3 is new, with nothing to keep.
        assertEquals(set(1, 3), JourneyMapCacheWrites.mayWrite(set(1, 2, 3), toKeep = set(1, 2)) { it == 1 })
        assertEquals(set(1, 2, 3), JourneyMapCacheWrites.mayWrite(set(1, 2, 3), toKeep = set(1, 2)) { true })
    }

    @Test
    fun `an older copy put back takes what came after it along, and brings back nothing from after it`() {
        val listed = set(1)
        // 2 was there before the copy; 5 came after it, and was then written over by the same job (live sync's).
        val kept = set(2, 5)
        val (out, back) = JourneyMapCacheWrites.undoing(listed, kept, empty = set(1, 5, 7))
        assertEquals(set(1, 5, 7), out, "7 is a later job's")
        assertEquals(set(2), back)
        assertEquals(set(1) to set(2, 5), JourneyMapCacheWrites.undoing(listed, kept, empty = set()), "the newest copy")
        assertEquals(set(1), listed, "not changed itself")
    }

    @Test
    fun `a chunk is empty on the day map only with nothing at all on it`() {
        val pixels = IntArray(512 * 512)
        // One block of chunk 33 (1, 1), and the last of the region.
        pixels[31 * 512 + 16] = 0xFF00FF00.toInt()
        pixels[511 * 512 + 511] = 0xFF000000.toInt()
        val empty = JourneyMapCacheWrites.emptyIn(pixels)
        assertFalse(empty[33])
        assertFalse(empty[1023])
        assertEquals(1022, empty.cardinality())
    }

    // ---- the chunks themselves ----

    private fun columns(vararg at: Int, block: BlockState, height: Int, biome: ResourceKey<Biome>, overlays: List<SharedTerrain.SharedOverlay>? = null) =
        SharedTerrain.SharedChunk().also { chunk ->
            for (i in at) {
                chunk.state[i] = block
                chunk.height[i] = height.toShort()
                chunk.top[i] = (height + (overlays?.sumOf { it.opacity.coerceAtLeast(1) } ?: 0)).toShort()
                chunk.biome[i] = biome
                chunk.light[i] = 7
                chunk.overlays[i] = overlays
            }
        }

    /** As it reads back from JourneyMap's files. */
    private fun read(built: JourneyMapCacheChunkBuilder.Built): JourneyMapChunkCache.Chunk {
        val blocks = Array<JourneyMapChunkCache.SectionBlocks?>(built.sections.size) { s ->
            val palette = LinkedHashMap<BlockState, Int>()
            val indices = ShortArray(4096) { i ->
                palette.getOrPut(built.sections[s].getBlockState(i and 15, i shr 8, (i shr 4) and 15)) { palette.size }.toShort()
            }
            JourneyMapChunkCache.SectionBlocks(palette.keys.toTypedArray(), indices)
        }
        val shift = if (SharedConstants.getCurrentVersion().name().startsWith("26.4")) 0 else 2
        return JourneyMapChunkCache.Chunk(MIN shr 4, MIN, MAX, Array(built.sections.size) { built.sections[it].biomes }, built.surface, blocks, built.light, shift)
    }

    private fun assertSameColumn(expected: JourneyMapChunkCache.Chunk, now: JourneyMapChunkCache.Chunk, x: Int, z: Int) {
        assertEquals(expected.surface!![x + z * 16], now.surface!![x + z * 16])
        for (y in MIN until MAX) {
            assertEquals(expected.blockAt(x, y, z), now.blockAt(x, y, z), "$x, $y, $z")
            assertEquals(expected.lightAt(x, y, z), now.lightAt(x, y, z), "light at $x, $y, $z")
        }
        assertEquals(expected.biomeAt(x, z, null), now.biomeAt(x, z, null))
    }

    @Test
    fun `a second download over part of a chunk keeps the rest of the first`() {
        val first = read(builder.build(null, columns(0, 5, 200, block = Blocks.STONE.defaultBlockState(), height = 70, biome = Biomes.DESERT), { true })!!)
        val more = columns(5, 100, 200, block = Blocks.SAND.defaultBlockState(), height = 40, biome = Biomes.JUNGLE)
        // Only two of its columns are for writing.
        val both = read(builder.build(first, more, { it != 200 })!!)
        assertSameColumn(first, both, 0, 0)
        assertSameColumn(first, both, 200 / 16, 200 % 16)
        for (i in listOf(5, 100)) {
            val (x, z) = i / 16 to i % 16
            assertEquals(41, both.surface!![x + z * 16])
            assertEquals(Blocks.SAND, both.blockAt(x, 40, z).block)
            assertTrue(both.blockAt(x, 70, z).isAir, "the block that was there is gone")
        }
        assertEquals(Biomes.JUNGLE, both.biomeAt(6, 4, null))
        assertEquals(MIN, both.surface!![1 + 1 * 16], "a column of neither")
    }

    @Test
    fun `a chunk kept for an undo is the same block for block, water under ice too`() {
        val water = SharedTerrain.SharedOverlay(Blocks.WATER.defaultBlockState(), 0, false, 6)
        val ice = SharedTerrain.SharedOverlay(Blocks.ICE.defaultBlockState(), 0, false, 1)
        val chunk = columns(0, 17, block = Blocks.GRAVEL.defaultBlockState(), height = 50, biome = Biomes.FROZEN_OCEAN, overlays = listOf(water, ice))
        val first = read(builder.build(null, chunk, { true })!!)
        assertEquals(Blocks.WATER, first.blockAt(0, 53, 0).block)
        assertEquals(Blocks.ICE, first.blockAt(0, first.surface!![0] - 1, 0).block)
        val copy = read(builder.build(first, null, { false })!!)
        for (x in 0 until 16) for (z in 0 until 16) assertSameColumn(first, copy, x, z)
    }

    @Test
    fun `a block reads back from the cache as itself, whatever this game calls its parts`() {
        for (block in listOf(
            Blocks.STONE.defaultBlockState(), Blocks.WATER.defaultBlockState(),
            Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST).setValue(BlockStateProperties.HALF, Half.TOP),
        )) {
            val properties = CompoundTag()
            for (property in block.properties) properties.putString(property.name, block.valueOf(property))
            assertEquals(block, JourneyMapChunkCache.blockState(BuiltInRegistries.BLOCK, BuiltInRegistries.BLOCK.getKey(block.block).toString(), properties))
        }
        assertEquals(Blocks.AIR.defaultBlockState(), JourneyMapChunkCache.blockState(BuiltInRegistries.BLOCK, "nomod:nothing", CompoundTag()))
    }

    private fun <T : Comparable<T>> BlockState.valueOf(property: Property<T>): String = property.getName(getValue(property))

    @Test
    fun `nothing kept of a chunk makes none, but for the empty one that stands for it taken back`() {
        val chunk = columns(3, block = Blocks.STONE.defaultBlockState(), height = 70, biome = Biomes.DESERT)
        assertNull(builder.build(null, chunk, { false }))
        assertTrue(builder.build(null, null, { false }, evenIfEmpty = true)!!.surface.all { it == MIN })
    }

    @Test
    fun `beds stand under tall plants, and dirt only under plants BlueMap has no bed of`() {
        val kelp = Blocks.KELP.defaultBlockState()
        val chunk = columns(0, 1, 2, block = kelp, height = 50, biome = Biomes.OCEAN)
        chunk.bed[0] = Blocks.GRAVEL.defaultBlockState()
        chunk.bedBelow[0] = 6
        chunk.bed[1] = Blocks.GLASS.defaultBlockState()
        val made = read(builder.build(null, chunk, { true })!!)
        for (y in 45..50) assertEquals(Blocks.KELP, made.blockAt(0, y, 0).block, "$y")
        assertEquals(Blocks.GRAVEL, made.blockAt(0, 44, 0).block)
        assertTrue(made.blockAt(0, 43, 0).isAir)
        assertEquals(listOf(Blocks.GLASS, Blocks.STONE), listOf(49, 48).map { made.blockAt(0, it, 1).block }, "something under what is looked through")
        assertEquals(Blocks.DIRT, made.blockAt(0, 49, 2).block)

        // More beside them, then a copy for an undo: beds and all as they were.
        val more = read(builder.build(made, columns(9, block = Blocks.SAND.defaultBlockState(), height = 40, biome = Biomes.OCEAN), { true })!!)
        val copy = read(builder.build(more, null, { false })!!)
        for (z in 0..2) assertSameColumn(made, copy, 0, z)
    }

    @Test
    fun `under a treetop is the ground beside it for the topo map, and its bed for the day map`() {
        val leaves = Blocks.OAK_LEAVES.defaultBlockState()
        val chunk = columns(0, 1, block = leaves, height = 80, biome = Biomes.FOREST)
        chunk.bed[0] = Blocks.MOSS_BLOCK.defaultBlockState()
        chunk.state[5] = Blocks.TALL_GRASS.defaultBlockState()
        chunk.height[5] = 70
        chunk.bed[5] = Blocks.GRASS_BLOCK.defaultBlockState()
        chunk.bedBelow[5] = 2
        val topo = read(builder.build(null, chunk, { true })!!)
        for (z in 0..1) {
            assertTrue(topo.blockAt(0, 79, z).isAir)
            assertEquals(Blocks.DIRT, topo.blockAt(0, 68, z).block, "as high as the ground of the plant beside it")
        }
        assertEquals(Blocks.GRASS_BLOCK, topo.blockAt(0, 68, 5).block)
        val day = read(builder.build(null, chunk, { true }, forDayMap = true)!!)
        assertEquals(Blocks.MOSS_BLOCK, day.blockAt(0, 79, 0).block)
        assertTrue(day.blockAt(0, 68, 0).isAir)
    }

    @Test
    fun `under a bed the topo map looks past there is ground, however solid the bed`() {
        val slab = Blocks.OAK_SLAB.defaultBlockState()
        val chunk = columns(0, 1, 2, block = slab, height = 70, biome = Biomes.PLAINS)
        for ((i, bed) in listOf(Blocks.OAK_PLANKS, Blocks.OAK_LOG, Blocks.COBBLESTONE).withIndex()) chunk.bed[i] = bed.defaultBlockState()
        fun under(made: JourneyMapChunkCache.Chunk) = (0..2).map { z -> listOf(69, 68).map { made.blockAt(0, it, z).block } }
        assertEquals(
            listOf(listOf(Blocks.OAK_PLANKS, Blocks.STONE), listOf(Blocks.OAK_LOG, Blocks.STONE), listOf(Blocks.COBBLESTONE, Blocks.AIR)),
            under(read(builder.build(null, chunk, { true })!!)),
        )
        assertEquals(listOf(Blocks.AIR, Blocks.AIR, Blocks.AIR), under(read(builder.build(null, chunk, { true }, forDayMap = true)!!)).map { it[1] }, "the day map's as before")
    }

    // ---- the other maps ----

    @Test
    fun `ice lies on water at sea and on the ground elsewhere, and is left as it is for the day map`() {
        for (ice in listOf(Blocks.ICE, Blocks.PACKED_ICE, Blocks.BLUE_ICE)) for ((biome, under) in listOf(Biomes.OCEAN to Blocks.WATER, Biomes.DESERT to Blocks.STONE)) {
            val chunk = columns(0, block = ice.defaultBlockState(), height = 62, biome = biome)
            val made = read(builder.build(null, chunk, { true })!!)
            assertEquals(ice, made.blockAt(0, 62, 0).block)
            assertEquals(under, made.blockAt(0, 61, 0).block, "$ice in $biome")
            assertTrue(read(builder.build(null, chunk, { true }, forDayMap = true)!!).blockAt(0, 61, 0).isAir)
        }
    }

    @Test
    fun `a region that changes as a worker ends with it is always looked at again`() {
        val progress = JourneyMapRegionProgress(maxTries = 4, retryMs = 1000)
        repeat(5_000) {
            progress.begin("overworld", 1L)
            val together = CyclicBarrier(2)
            val change = thread { together.await(); progress.changed("overworld", 1L) }
            together.await()
            progress.ended("overworld", 1L, wanted = 2, Outcome.DONE, now = 0)
            change.join()
            assertTrue(progress.isNeeded("overworld", 1L, wanted = 2, now = 0))
        }
    }

    @Test
    fun `a region something was missed in is tried again a few times, and done for each map by itself`() {
        val progress = JourneyMapRegionProgress(maxTries = 2, retryMs = 1000)
        progress.begin("overworld", 1L)
        progress.ended("overworld", 1L, wanted = 2, Outcome.MISSED, now = 0)
        assertFalse(progress.isNeeded("overworld", 1L, wanted = 2, now = 999))
        assertTrue(progress.isNeeded("overworld", 1L, wanted = 2, now = 1000))
        progress.ended("overworld", 1L, wanted = 2, Outcome.MISSED, now = 1000)
        assertFalse(progress.isNeeded("overworld", 1L, wanted = 2, now = 9000))
        assertTrue(progress.isNeeded("overworld", 1L, wanted = 4, now = 9000))
        assertTrue(progress.isNeeded("nether", 1L, wanted = 2, now = 9000))
        progress.changed("overworld", 1L)
        assertTrue(progress.isNeeded("overworld", 1L, wanted = 2, now = 9000))
    }

    @Test
    fun `a chunk drawn or wiped as you left is done again, whichever picture was saved`() {
        val drawn = JourneyMapDrawnMaps.drawn(0, 2)
        for (left in listOf(JourneyMapDrawnMaps.unsure(0, drawn), JourneyMapDrawnMaps.unsure(drawn, 0))) {
            assertTrue(JourneyMapDrawnMaps.isDrawn(left, 2), "this mod's, so wiped before it is drawn again")
            assertEquals(2, JourneyMapDrawnMaps.toDraw(left, 2))
        }
        assertEquals(drawn, JourneyMapDrawnMaps.unsure(drawn, drawn))
        assertEquals(0.toByte(), JourneyMapDrawnMaps.unsure(0, 0))
    }

    private companion object {
        const val MIN = -64
        const val MAX = 320

        // Before any test touches a block.
        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        val builder: JourneyMapCacheChunkBuilder by lazy {
            val biomes = MappedRegistry(Registries.BIOME, Lifecycle.stable())
            //? if >=26.3 {
            val vanilla = VanillaRegistries.createWorldLookup()
            //?} else {
            /*val vanilla = VanillaRegistries.createLookup()
            *///?}
            vanilla.lookupOrThrow(Registries.BIOME).listElements().forEach { biomes.register(it.key(), it.value(), net.minecraft.core.RegistrationInfo.BUILT_IN) }
            JourneyMapCacheChunkBuilder(RegistryAccess.ImmutableRegistryAccess(listOf(biomes.freeze())).freeze(), MIN, MAX) { state ->
                when (state?.block) {
                    null -> JourneyMapGroundUnder.Top.NONE
                    // Kelp and grass are plants to JourneyMap; what is of wood it keeps off its topo map.
                    Blocks.KELP, Blocks.TALL_GRASS, Blocks.OAK_SLAB, Blocks.OAK_PLANKS -> JourneyMapGroundUnder.Top.PLANT
                    Blocks.OAK_LEAVES, Blocks.OAK_LOG -> JourneyMapGroundUnder.Top.TREE
                    else -> JourneyMapGroundUnder.Top.GROUND
                }
            }
        }
    }

    @Test
    fun `no two regions that touch are drawn at once`() {
        val busy = listOf(packXZ(-1, 0), packXZ(5, -7))
        assertTrue(JourneyMapRegionProgress.isBeside(busy, -1, 0))
        assertTrue(JourneyMapRegionProgress.isBeside(busy, 0, -1), "a corner")
        assertTrue(JourneyMapRegionProgress.isBeside(busy, 4, -8))
        assertFalse(JourneyMapRegionProgress.isBeside(busy, 1, 0))
        assertFalse(JourneyMapRegionProgress.isBeside(busy, 5, -5))
        assertFalse(JourneyMapRegionProgress.isBeside(emptyList(), 0, 0))
    }
}
