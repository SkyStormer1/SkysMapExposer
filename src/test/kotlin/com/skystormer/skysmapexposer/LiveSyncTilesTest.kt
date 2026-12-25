package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.GameStandIn.Companion.HEIGHT
import com.skystormer.skysmapexposer.GameStandIn.Companion.MIN_Y
import com.skystormer.skysmapexposer.GameStandIn.Companion.OVERWORLD
import com.skystormer.skysmapexposer.TestGround.top
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.terrain.BiomePicker
import com.skystormer.skysmapexposer.terrain.ChunkRebuilder
import com.skystormer.skysmapexposer.terrain.LiveSync
import com.skystormer.skysmapexposer.terrain.LiveSyncHires.syncHiresTile
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedHires
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedSurface
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.Looked
import com.skystormer.skysmapexposer.terrain.LiveSyncSurface.syncSurfaceTile
import com.skystormer.skysmapexposer.terrain.LiveSyncTools
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.terrain.SurfaceChunkBuilder
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import net.minecraft.core.registries.Registries
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** What live sync does with one of BlueMap's tiles, 3D ([syncHiresTile]) and flat ([syncSurfaceTile]): what ends up in Voxy and in your map, and what is left alone. */
class LiveSyncTilesTest {

    @TempDir lateinit var folder: Path
    private lateinit var game: GameStandIn

    @BeforeEach
    fun open() {
        TestGround.start()
        game = GameStandIn(folder)
    }

    @AfterEach
    fun close() = game.close()

    private val factory by lazy { PalettedContainerFactory.create(TestGround.registries) }
    private val plains by lazy { TestGround.registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS) }
    private val air by lazy { LevelChunkSection(factory) }

    private fun job(source: Config.TerrainFillSource = Config.TerrainFillSource.HYBRID, voxy: Boolean = true, map: Boolean = false) = LiveSyncJob(
        game.session, OVERWORLD, "world", source, game.target.takeIf { voxy }, factory, TestGround.registries, plains, { 0x7F7F7F }, TestGround.blocks,
        MIN_Y, HEIGHT, map, game.level, emptyList(), emptyList(), emptyList(), voxy,
    )

    // ---- 3D ----

    /** Tiles of 32 blocks, beginning [offset] blocks on, as BlueMap's do. */
    private inner class Hires(val offset: Int = 0, val job: LiveSyncJob = job()) {
        val tiles = HashMap<Pair<Int, Int>, FetchResult<DecodedHires>>()
        val asked = ArrayList<Pair<Int, Int>>()

        /** A flat field at [height]. */
        fun field(x: Int, z: Int, height: Int, texture: String = "stone", hash: Int = height, modified: Long = 0L) {
            val faces = (0 until 32 * 32).map { top(it % 32, height, it / 32, texture) }
            tiles[x to z] = FetchResult.Hit(DecodedHires(ChunkRebuilder.Tile(TestGround.tile(faces), x * 32 + offset, z * 32 + offset), hash, modified, System.currentTimeMillis()))
        }

        fun sync(x: Int = 0, z: Int = 0, live: Boolean = false, check: Boolean = false, changedAfter: (ChunkPos) -> Long = { 0L }): Looked {
            val rebuilder = ChunkRebuilder(TestGround.blocks, BiomePicker.build(TestGround.registries, OVERWORLD), factory, MIN_Y, HEIGHT)
            val detailed = LiveSyncTools.Detailed(BlueMap.HiresLayout(32, offset, offset), ChunkRebuilder.Textures(TestGround.NAMES), rebuilder)
            return syncHiresTile(job, detailed, x, z, live, check, air,
                { tx, tz, _, _ -> asked += tx to tz; tiles[tx to tz] ?: FetchResult.Empty }, {}, changedAfter).also { game.settle() }
        }
    }

    private fun packed(x: Int, z: Int) = game.session.voxySyncIndex.get(OVERWORLD, x, z)

    @Test
    fun `a 3D tile fills the chunks under it and is then left alone`() {
        val hires = Hires()
        hires.field(0, 0, 20)
        assertTrue(hires.sync().done)
        for (x in 0..1) for (z in 0..1) {
            assertEquals(20, game.top(x * 16 + 5, z * 16 + 9), "$x $z")
            assertTrue(VoxySyncIndex.isHires3d(packed(x, z)), "$x $z")
        }
        assertEquals(Blocks.STONE, game.block(3, 20, 3))
        assertEquals(4, hires.job.syncedNow.get())
        assertNull(game.top(40, 5), "only under the tile")

        hires.asked.clear()
        assertTrue(hires.sync().done)
        assertEquals(emptyList<Pair<Int, Int>>(), hires.asked, "nothing to ask for")
        // Looked at again because it may have changed, it is asked for and found the same.
        assertTrue(hires.sync(check = true).done)
        assertEquals(listOf(0 to 0), hires.asked)
        assertEquals(4, hires.job.syncedNow.get())
    }

    @Test
    fun `a changed 3D tile takes the place of the old one, lower ground too`() {
        val hires = Hires()
        hires.field(0, 0, 60)
        hires.sync()
        val before = packed(0, 0)
        hires.field(0, 0, 5, "dirt")
        assertTrue(hires.sync(live = true).done)
        assertEquals(5, game.top(5, 5))
        assertEquals(Blocks.DIRT, game.block(5, 5, 5))
        assertNotEquals(before, packed(0, 0))
        assertEquals(8, hires.job.syncedNow.get())
    }

    @Test
    fun `chunks the server has sent are not written`() {
        game.loaded += ChunkPos(1, 0)
        val hires = Hires()
        hires.field(0, 0, 20)
        assertTrue(hires.sync().done)
        assertNull(game.top(20, 5))
        assertEquals(0, packed(1, 0))
        assertEquals(20, game.top(5, 5))
        assertEquals(3, hires.job.syncedNow.get())
    }

    @Test
    fun `a 3D tile that is not there or can't be had writes nothing`() {
        val hires = Hires()
        val none = hires.sync()
        assertTrue(none.done)
        hires.tiles[0 to 0] = FetchResult.Failed
        val failed = hires.sync()
        assertTrue(failed.failed)
        assertFalse(failed.settled)
        assertNull(game.top(5, 5))
        assertEquals(0, hires.job.syncedNow.get())
    }

    @Test
    fun `a chunk over two 3D tiles is made from both`() {
        val hires = Hires(offset = 2)
        for (x in -1..1) for (z in -1..1) hires.field(x, z, 20 + x * 4 + z, hash = 100 + x * 3 + z)
        assertTrue(hires.sync().done)
        // Chunk 0,0 begins two blocks before the tile.
        assertEquals(20 - 4 - 1, game.top(0, 0))
        assertEquals(20 - 4, game.top(1, 5))
        assertEquals(20, game.top(5, 5))
        assertEquals((0..1).flatMap { x -> (0..1).map { z -> x to z } }.toSet() + setOf(-1 to -1, -1 to 0, -1 to 1, 0 to -1, 1 to -1), hires.asked.toSet())
        assertEquals(9, hires.job.syncedNow.get())
    }

    @Test
    fun `with a neighbour missing an empty chunk is filled but a written one is not changed`() {
        val hires = Hires(offset = 2)
        for (x in -1..1) for (z in -1..1) hires.field(x, z, 20)
        hires.sync()
        val before = packed(0, 0)
        hires.tiles[-1 to 0] = FetchResult.Failed
        hires.field(0, 0, 30)
        val looked = hires.sync(live = true)
        assertTrue(looked.failed)
        assertFalse(looked.settled)
        assertEquals(before, packed(0, 0))
        assertEquals(20, game.top(5, 5))
        assertEquals(30, game.top(20, 20), "chunk 1,1 lies in this tile alone")

        val other = Hires(offset = 2, job = hires.job)
        other.field(10, 10, 25)
        other.sync(10, 10)
        assertEquals(25, game.top(10 * 32 + 4, 10 * 32 + 4))
        assertNull(game.top(10 * 32, 10 * 32), "nothing is known of there")
    }

    @Test
    fun `ground you explored is only touched by a tile that is newer`() {
        val hires = Hires()
        hires.field(0, 0, 20)
        hires.sync()
        // As if all of it were yours: seen a day ago, and no longer on record as BlueMap's.
        val day = 24 * 60 * 60_000L
        val seen = System.currentTimeMillis() - day
        for (x in 0..1) for (z in 0..1) {
            game.records.visits.record(OVERWORLD, x, z, (seen / 60_000).toInt(), seen)
            game.session.voxySyncIndex.markExternal(OVERWORLD, x, z)
        }
        hires.field(0, 0, 21, "oak_planks", modified = seen - day)
        hires.sync(live = true)
        assertEquals(20, game.top(5, 5), "BlueMap's is older than your visit")
        hires.field(0, 0, 21, "oak_planks", modified = System.currentTimeMillis() - 60_000)
        hires.sync(live = true)
        assertEquals(21, game.top(5, 5))
        assertEquals(Blocks.STONE, game.block(5, 20, 5), "what was under it stays")
    }

    @Test
    fun `a tile without a date is only used over ground you explored if it is known to have changed since`() {
        val hires = Hires()
        hires.field(0, 0, 20)
        hires.sync()
        val seen = System.currentTimeMillis() - 24 * 60 * 60_000L
        for (x in 0..1) for (z in 0..1) {
            game.records.visits.record(OVERWORLD, x, z, (seen / 60_000).toInt(), seen)
            game.session.voxySyncIndex.markExternal(OVERWORLD, x, z)
        }
        hires.field(0, 0, 21, "oak_planks")
        hires.sync(live = true)
        assertEquals(20, game.top(5, 5))
        // Known for one chunk only.
        hires.sync(live = true) { if (it == ChunkPos(0, 0)) seen + 60_000L else 0L }
        assertEquals(21, game.top(5, 5))
        assertEquals(20, game.top(20, 20))
    }

    @Test
    fun `a change too far away is not taken for done`() {
        LiveSync.syncRadius = 160
        val hires = Hires()
        hires.field(40, 0, 20)
        assertTrue(hires.sync(40, 0).done)
        assertFalse(hires.sync(40, 0) { 1L }.settled)
        assertEquals(emptyList<Pair<Int, Int>>(), hires.asked)
    }

    // ---- flat ----

    /** Tiles of 40 blocks, so some chunks lie over two. */
    private inner class Flat(val job: LiveSyncJob = job(Config.TerrainFillSource.SURFACE)) {
        val tiles = HashMap<Pair<Int, Int>, FetchResult<DecodedSurface>>()
        val asked = ArrayList<Pair<Int, Int>>()

        fun field(x: Int, z: Int, height: Int, modified: Long = 0L) {
            val tile = BlueMapPicture.decode(x, z, 40, TestGround.png(40, { _, _ -> 0xFF7F7F7F.toInt() }, { _, _ -> height }))
            tiles[x to z] = FetchResult.Hit(DecodedSurface(tile, modified))
        }

        fun sync(x: Int = 0, z: Int = 0, live: Boolean = false, check: Boolean = false): Looked {
            val source = LowresSource(40, hasSea = true) { tx, tz -> (tiles[tx to tz] as? FetchResult.Hit)?.value?.tile }
            val builder = SurfaceChunkBuilder(BlockGuesser(TestGround.registries, OVERWORLD) { 0x7F7F7F }, null, factory, TestGround.registries, 40, MIN_Y, HEIGHT, plains)
            return syncSurfaceTile(job, x, z, 40, live, check, builder.takeIf { job.voxyEnabled }, source, air, null, HashMap(),
                { tx, tz, _, _ -> asked += tx to tz; tiles[tx to tz] ?: FetchResult.Empty }).also { game.settle() }
        }
    }

    @Test
    fun `a flat tile fills the chunks under it and is then left alone`() {
        val flat = Flat()
        for (x in -1..1) for (z in -1..1) flat.field(x, z, 30)
        assertTrue(flat.sync().done)
        for (x in 0..2) for (z in 0..2) {
            assertEquals(30, game.top(x * 16 + 3, z * 16 + 3), "$x $z")
            assertTrue(packed(x, z) > 0 && !VoxySyncIndex.isHires3d(packed(x, z)), "$x $z")
        }
        assertEquals(9, flat.job.syncedNow.get())
        flat.asked.clear()
        assertTrue(flat.sync().done)
        assertEquals(emptyList<Pair<Int, Int>>(), flat.asked)
        assertTrue(flat.sync(check = true).done)
        assertEquals(9, flat.job.syncedNow.get())

        flat.field(0, 0, 10)
        assertTrue(flat.sync(live = true).done)
        assertEquals(10, game.top(3, 3))
        assertEquals(18, flat.job.syncedNow.get())
    }

    @Test
    fun `a flat tile does not take the place of 3D ground near you`() {
        val hires = Hires()
        hires.field(0, 0, 20)
        hires.sync()
        val flat = Flat(job())
        for (x in -1..1) for (z in -1..1) flat.field(x, z, 30)
        assertTrue(flat.sync().done)
        assertEquals(emptyList<Pair<Int, Int>>(), flat.asked, "near you the 3D tiles fill what is empty")
        flat.sync(live = true)
        assertEquals(20, game.top(5, 5))
        assertEquals(30, game.top(35, 35), "nothing was there yet")
        // With flat ground asked for everywhere it does.
        val everywhere = Flat()
        everywhere.tiles += flat.tiles
        everywhere.sync()
        assertEquals(30, game.top(5, 5))
        assertFalse(VoxySyncIndex.isHires3d(packed(0, 0)))
    }

    @Test
    fun `with a flat neighbour missing a written chunk is not changed, and it is tried again`() {
        val flat = Flat()
        for (x in -1..1) for (z in -1..1) flat.field(x, z, 30)
        flat.sync()
        flat.field(0, 0, 10)
        flat.tiles[1 to 0] = FetchResult.Failed
        val looked = flat.sync(live = true)
        assertTrue(looked.failed)
        assertFalse(looked.settled)
        assertEquals(10, game.top(3, 3))
        assertEquals(30, game.top(35, 3), "chunk 2,0 lies over both")
    }

    @Test
    fun `your map is handed the chunks it has nothing for, whole ones only`() {
        val flat = Flat(job(voxy = false, map = true))
        flat.field(0, 0, 30)
        flat.field(1, 0, 31)
        game.loaded += ChunkPos(1, 1)
        assertFalse(flat.sync().failed)
        val patch = game.patches.single()
        assertEquals(0 to 0, patch.regionX to patch.regionZ)
        fun at(x: Int, z: Int) = z * 32 + x
        // 2,2 and 0,2, 1,2 need tiles there are not; 1,1 is on your screen.
        assertEquals(setOf(at(0, 0), at(1, 0), at(2, 0), at(0, 1), at(2, 1)), patch.fillEmpty.stream().toArray().toSet())
        assertTrue(patch.replace.isEmpty)
        for (i in patch.fillEmpty.stream().toArray()) assertNotEquals(0, patch.hashes[i])
        assertNull(game.top(3, 3), "Voxy is not asked for")
        assertEquals(flat.asked.size, flat.asked.toSet().size, "each tile asked for once")
    }

    @Test
    fun `Voxy and your map are given the same tile in one go`() {
        val flat = Flat(job(Config.TerrainFillSource.SURFACE, map = true))
        for (x in 0..1) for (z in 0..1) flat.field(x, z, 30)
        assertTrue(flat.sync().done)
        assertEquals(30, game.top(35, 35))
        val patch = game.patches.single()
        assertEquals(9, patch.fillEmpty.cardinality())
        assertEquals(VoxySyncIndex.hashOf(packed(2, 2)), patch.hashes[2 * 32 + 2])
        assertEquals(flat.asked.size, flat.asked.toSet().size, "each tile asked for once")
    }

    @Test
    fun `what the server sends itself is not written from BlueMap`() {
        game.serverSends(1, "Voxy")
        val hires = Hires()
        for (x in 0..1) hires.field(x, 0, 20)
        assertTrue(hires.sync().done)
        assertEquals(emptyList<Pair<Int, Int>>(), hires.asked)
        val flat = Flat(job(Config.TerrainFillSource.SURFACE, map = true))
        for (x in 0..1) for (z in 0..1) flat.field(x, z, 30)
        assertTrue(flat.sync().done)
        assertNull(game.top(5, 5))
        assertEquals(30, game.top(35, 5), "past the server's land")
        assertEquals(9, game.patches.single().fillEmpty.cardinality(), "it sends none for your map")
    }

    @Test
    fun `with trouble in Voxy your map still gets the tile, and Voxy gets it later`() {
        val job = job(Config.TerrainFillSource.SURFACE, map = true)
        val works = job.target
        // Of a world Voxy does not have open.
        job.target = game.targetOf(5L)
        val flat = Flat(job)
        for (x in 0..1) for (z in 0..1) flat.field(x, z, 30)
        val looked = flat.sync()
        assertTrue(looked.failed && !looked.settled, "to be tried again")
        assertEquals(9, game.patches.single().fillEmpty.cardinality())
        assertNull(game.top(5, 5))
        assertFalse(game.session.voxySyncIndex.isExternal(OVERWORLD, 0, 0), "not put down as not ours")
        assertTrue(job.voxy.error != null && !job.stopped && !job.failed)

        val hires = Hires(job = job(Config.TerrainFillSource.DETAILED_3D).also { it.target = game.targetOf(5L) })
        hires.field(0, 0, 20)
        assertTrue(hires.sync().let { it.failed && !it.settled })
        assertEquals(emptyList<Pair<Int, Int>>(), hires.asked, "nothing is downloaded for it")

        job.target = works
        assertTrue(flat.sync().settled)
        assertEquals(30, game.top(5, 5))
        assertNull(job.voxy.error)
    }

    @Test
    fun `stopping, with Voxy closed already, nothing is put down as not ours`() {
        val hires = Hires()
        hires.field(0, 0, 20)
        hires.job.stopped = true
        game.target.close()
        assertFalse(hires.sync().settled)
        assertFalse(game.session.voxySyncIndex.isExternal(OVERWORLD, 0, 0))
    }

    @Test
    fun `a job that was stopped writes nothing more`() {
        val flat = Flat()
        flat.field(0, 0, 30)
        flat.job.stopped = true
        assertFalse(flat.sync().settled)
        val hires = Hires()
        hires.field(0, 0, 20)
        hires.job.stopped = true
        assertFalse(hires.sync().settled)
        assertNull(game.top(5, 5))
    }
}
