package com.skystormer.skysmapexposer

import com.mojang.serialization.Lifecycle
import com.skystormer.skysmapexposer.download.journeymap.CacheChunkBuilder
import com.skystormer.skysmapexposer.download.journeymap.GroundUnder
import com.skystormer.skysmapexposer.download.journeymap.InOrder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Holder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Kind
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Note
import com.skystormer.skysmapexposer.download.journeymap.RegionProgress
import com.skystormer.skysmapexposer.download.journeymap.RegionProgress.Outcome
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.SharedConstants
import net.minecraft.core.MappedRegistry
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.resources.ResourceKey
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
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
        assertEquals(Holder.JOURNEYMAP, JourneyMapCacheWrites.holderOf(home, opened = home, here = home))
        // Another server's cache of the same dimension.
        assertEquals(Holder.NOBODY, JourneyMapCacheWrites.holderOf(home, opened = other, here = other))
        // Through a portal: the last one's stays JourneyMap's until it lets go, the next one's is about to be.
        assertEquals(Holder.JOURNEYMAP, JourneyMapCacheWrites.holderOf(home, opened = home, here = nether))
        assertEquals(Holder.OPENING, JourneyMapCacheWrites.holderOf(nether, opened = home, here = nether))
        assertEquals(Holder.NOBODY, JourneyMapCacheWrites.holderOf(home, opened = nether, here = nether))
        assertEquals(Holder.NOBODY, JourneyMapCacheWrites.holderOf(home, opened = null, here = null))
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
    private fun read(built: CacheChunkBuilder.Built): JourneyMapChunkCache.Chunk {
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
    fun `nothing kept of a chunk makes none, but for the empty one that stands for it taken back`() {
        val chunk = columns(3, block = Blocks.STONE.defaultBlockState(), height = 70, biome = Biomes.DESERT)
        assertNull(builder.build(null, chunk, { false }))
        assertTrue(builder.build(null, null, { false }, evenIfEmpty = true)!!.surface.all { it == MIN })
    }

    // ---- the other maps ----

    @Test
    fun `a region that changes as a worker ends with it is always looked at again`() {
        val progress = RegionProgress(maxTries = 4, retryMs = 1000)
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
        val progress = RegionProgress(maxTries = 2, retryMs = 1000)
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

    private companion object {
        const val MIN = -64
        const val MAX = 320

        // Before any test touches a block.
        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        val builder: CacheChunkBuilder by lazy {
            val biomes = MappedRegistry(Registries.BIOME, Lifecycle.stable())
            //? if >=26.3 {
            val vanilla = VanillaRegistries.createWorldLookup()
            //?} else {
            /*val vanilla = VanillaRegistries.createLookup()
            *///?}
            vanilla.lookupOrThrow(Registries.BIOME).listElements().forEach { biomes.register(it.key(), it.value(), net.minecraft.core.RegistrationInfo.BUILT_IN) }
            CacheChunkBuilder(RegistryAccess.ImmutableRegistryAccess(listOf(biomes.freeze())).freeze(), MIN, MAX) { state ->
                if (state == null) GroundUnder.Top.NONE else GroundUnder.Top.GROUND
            }
        }
    }
}
