package com.skystormer.skysmapexposer

import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.biome.Biome
import net.minecraft.resources.ResourceKey
import com.skystormer.skysmapexposer.terrain.tellBiomes
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.GameStandIn.Companion.HEIGHT
import com.skystormer.skysmapexposer.GameStandIn.Companion.MIN_Y
import com.skystormer.skysmapexposer.GameStandIn.Companion.OVERWORLD
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.terrain.BiomePicker
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.ChunkRebuilder
import com.skystormer.skysmapexposer.terrain.FillDelivery.collectPieceChunks
import com.skystormer.skysmapexposer.terrain.FillHires.FlatBefore
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillPieces.buildPiecesFromTiles
import com.skystormer.skysmapexposer.terrain.FillPieces.pieceSurfaceTiles
import com.skystormer.skysmapexposer.terrain.FillSurface.runSurfacePieces
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.FillTracker.Counts
import com.skystormer.skysmapexposer.terrain.FillTracker.trackerFor
import com.skystormer.skysmapexposer.terrain.LiveSyncArea
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy.ChunkAction
import com.sun.net.httpserver.HttpServer
import net.minecraft.core.registries.Registries
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.chunk.PalettedContainerFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Which chunks of a piece a terrain fill builds, and for which mod ([collectPieceChunks]), and a whole fill from flat tiles ([runSurfacePieces]). */
class FillPiecesTest {

    @TempDir lateinit var folder: Path
    private lateinit var game: GameStandIn
    private lateinit var web: HttpServer

    /** What BlueMap answers for a flat tile: a picture, or an HTTP status. Nothing here is a 404. */
    private val answers = ConcurrentHashMap<Pair<Int, Int>, Any>()
    private val asked = Collections.synchronizedList(ArrayList<Pair<Int, Int>>())

    @BeforeEach
    fun open() {
        TestGround.start()
        web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.createContext("/") { exchange ->
            val at = Regex("""/tiles/1/x(-?\d+)/z(-?\d+)\.png""").find(exchange.requestURI.path)?.destructured?.let { (x, z) -> x.toInt() to z.toInt() }
            at?.let(asked::add)
            val answer = at?.let(answers::get)
            if (answer is ByteArray) {
                exchange.sendResponseHeaders(200, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            } else exchange.sendResponseHeaders(answer as? Int ?: 404, -1)
            exchange.close()
        }
        web.start()
        game = GameStandIn(folder, "http://127.0.0.1:${web.address.port}/")
    }

    @AfterEach
    fun close() {
        game.close()
        web.stop(0)
    }

    /** A mod with land of its own, that keeps what it is given. */
    private class Mod(override val name: String, val has: Set<ChunkPos> = emptySet()) : FillTarget {
        val given = LinkedHashMap<ChunkPos, BuiltChunk>()
        override fun wants(pos: ChunkPos) = pos !in has
        override fun accept(chunk: BuiltChunk, prepared: Any?) {
            check(given.put(chunk.pos, chunk) == null) { "${chunk.pos} was given twice" }
        }
    }

    private val factory by lazy { PalettedContainerFactory.create(TestGround.registries) }

    private fun job(vararg targets: FillTarget, radius: Int = 0) = FillJob(
        game.session, "world", OVERWORLD, ChunkPos(0, 0), radius, Config.TerrainFillSource.SURFACE, factory, TestGround.registries,
        TestGround.registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS), { 0x7F7F7F }, TestGround.blocks, MIN_Y, HEIGHT, targets.toList(),
    )

    private fun plan(job: FillJob, hires: Boolean = false, downgrade: Boolean = true) =
        collectPieceChunks(0 to 0, job, hires, downgrade, System.currentTimeMillis())

    // ---- which chunks ----

    @Test
    fun `a piece is its 16 chunks, but for those you have loaded, those too far away and those a mod has`() {
        val bobby = Mod("Bobby", has = setOf(ChunkPos(0, 0), ChunkPos(1, 1)))
        val dh = Mod("Distant Horizons", has = setOf(ChunkPos(1, 1)))
        game.loaded += ChunkPos(2, 2)
        val all = plan(job(bobby, dh))
        assertEquals(14, all.chunks.size)
        assertFalse(ChunkPos(2, 2) in all.chunks)
        assertFalse(ChunkPos(1, 1) in all.chunks, "nobody wants it")
        assertEquals(listOf(dh), all.wanted[ChunkPos(0, 0)])
        assertEquals(listOf(bobby, dh), all.wanted[ChunkPos(3, 3)])

        assertEquals(setOf(ChunkPos(0, 0), ChunkPos(0, 1), ChunkPos(1, 0)), plan(job(bobby, dh, radius = 1)).chunks.toSet())
    }

    /** Voxy with a chunk of each kind: from a 3D tile, from a flat one, explored a day ago, explored just now. */
    private fun mixedGround() {
        val index = game.session.voxySyncIndex
        val now = System.currentTimeMillis()
        index.put(OVERWORLD, 0, 0, 77, 6, true)
        index.put(OVERWORLD, 1, 0, 78, 5, false)
        for ((x, seen) in listOf(2 to now - 24 * 60 * 60_000L, 3 to now)) game.records.visits.record(OVERWORLD, x, 0, (seen / 60_000).toInt(), seen)
        val solid = ChunkRebuilder(
            TestGround.blocks, BiomePicker.build(TestGround.registries, OVERWORLD), factory, MIN_Y, HEIGHT,
        )
        val field = (0 until 64 * 16).map { TestGround.top(it % 64, 10, it / 64, "stone") }
        val tile = ChunkRebuilder.Tile(TestGround.tile(field), 0, 0)
        for (chunk in solid.build((0..3).map { ChunkPos(it, 0) }, listOf(tile), ChunkRebuilder.Textures(TestGround.NAMES))) assertTrue(game.target.accept(chunk, replaceExisting = false))
        game.settle()
    }

    @Test
    fun `for Voxy it is planned what may happen to each chunk, the same alone as beside other mods`() {
        mixedGround()
        for (targets in listOf(arrayOf<FillTarget>(game.target), arrayOf(Mod("Bobby", has = (0..3).map { ChunkPos(it, 0) }.toSet()), game.target))) {
            val flat = plan(job(*targets))
            assertEquals(ChunkAction.REPLACE, flat.voxy[ChunkPos(0, 0)]?.action, "3D to flat, as that was asked for")
            assertNull(flat.voxy[ChunkPos(1, 0)]?.action, "flat already")
            assertEquals(ChunkAction.REPLACE_IF_TILE_NEWER, flat.voxy[ChunkPos(2, 0)]?.action)
            assertNull(flat.voxy[ChunkPos(3, 0)]?.action, "you were just there")
            assertEquals(ChunkAction.FILL_EMPTY, flat.voxy[ChunkPos(0, 1)]?.action)
            assertEquals(14, flat.voxy.size)
            assertEquals(flat.voxy.keys, flat.chunks.filter { game.target in flat.wanted.getValue(it) }.toSet())
            assertEquals(mapOf(ChunkPos(0, 0) to -4 + 6), flat.voxy.mapNotNull { (at, chunk) -> chunk.oldMaxSectionY(-4)?.let { at to it } }.toMap())
            assertEquals(game.session.voxySyncIndex.get(OVERWORLD, 0, 0), flat.voxy[ChunkPos(0, 0)]?.synced)
            assertTrue(flat.voxy.getValue(ChunkPos(2, 0)).seenMs > 0L)

            assertNull(plan(job(*targets), downgrade = false).voxy[ChunkPos(0, 0)])
            val hires = plan(job(*targets), hires = true, downgrade = false)
            assertNull(hires.voxy[ChunkPos(0, 0)]?.action, "3D already")
            assertEquals(ChunkAction.REPLACE, hires.voxy[ChunkPos(1, 0)]?.action, "flat to 3D")
        }
    }

    @Test
    fun `a mod the server sends land to is left out, and the fill says so`() {
        game.serverSends(1, "Voxy")
        val bobby = Mod("Bobby")
        val job = job(bobby, game.target)
        val plan = plan(job)
        assertEquals(listOf<FillTarget>(bobby), plan.wanted[ChunkPos(1, 1)])
        assertEquals(listOf(bobby, game.target), plan.wanted[ChunkPos(2, 2)])
        assertTrue(job.leftToServer)
        val alone = plan(job(game.target))
        assertEquals(12, alone.chunks.size)
    }

    @Test
    fun `a fill goes on while you are in another dimension, and live sync does not`() {
        game.loaded += ChunkPos(0, 0)
        assertTrue(TerrainFill.loadedForFill(OVERWORLD, 0, 0) && LiveSyncArea.loadedForSync(OVERWORLD, 0, 0))
        TerrainFill.liveDimension = "minecraft:the_nether"
        // Nothing of the overworld is loaded then, for a fill of it; live sync works in the dimension you are in only.
        assertFalse(TerrainFill.loadedForFill(OVERWORLD, 0, 0))
        assertTrue(LiveSyncArea.loadedForSync("minecraft:the_nether", 5, 5))
        assertEquals(16, plan(job(Mod("Bobby"))).chunks.size)
        // Left altogether: neither writes.
        TerrainFill.liveDimension = null
        assertEquals(0, plan(job(Mod("Bobby"))).chunks.size)
    }

    // ---- a whole fill from flat tiles ----

    private fun field(x: Int, z: Int, height: Int) {
        answers[x to z] = TestGround.png(40, { _, _ -> 0xFF7F7F7F.toInt() }, { _, _ -> height })
    }

    /** Leaves in [biome], as a section. */
    private fun leaves(biome: ResourceKey<Biome>): LevelChunkSection {
        val holder = TestGround.registries.lookupOrThrow(Registries.BIOME).getOrThrow(biome)
        val section = LevelChunkSection(factory.createForBlockStates(), PalettedContainer(holder, factory.biomeStrategy()))
        section.setBlockState(0, 0, 0, Blocks.OAK_LEAVES.defaultBlockState(), false)
        return section
    }

    @Test
    fun `Voxy knows the biomes of what it is given, one after the other, before it gets it`() {
        val heard = ArrayList<Pair<Int, Int>>()
        game.engine.mapper.setBiomeCallback { heard += it.id to game.inLine }
        fun fill(x: Int, biome: ResourceKey<Biome>) =
            game.target.accept(BuiltChunk(ChunkPos(x, 0), -4, arrayOf(leaves(biome)), arrayOf(DataLayer()), arrayOf(DataLayer())), replaceExisting = false)
        assertTrue(fill(0, Biomes.DESERT))
        assertTrue(fill(1, Biomes.DESERT))
        // The server's land goes the same way.
        assertTrue(game.target.giveSent(2, 0, listOf(Section(0, leaves(Biomes.PLAINS), null, null))))
        assertEquals(listOf(0 to 0, 1 to 2), heard, "each once, with only what came before it in line")
    }

    @Test
    fun `a section's biomes are made known once, in order`() {
        val heard = ArrayList<Int>()
        game.engine.mapper.setBiomeCallback { heard += it.id }
        val sections = listOf(Section(0, leaves(Biomes.DESERT), null, null), Section(1, leaves(Biomes.PLAINS), null, null))
        sections.forEach { game.engine.mapper.tellBiomes(it.blocks) }
        sections.forEach { game.engine.mapper.tellBiomes(it.blocks) }
        assertEquals(listOf(0, 1), heard)
    }

    private fun run(job: FillJob, tiles: Set<Pair<Int, Int>>): Counts {
        val counts = Counts()
        val pieces = buildPiecesFromTiles(tiles, 40, job.centre, job.radiusChunks)
        val under = pieces.associateWith { pieceSurfaceTiles(it, 40, tiles, job.centre, job.radiusChunks).toSet() }
        val downloads = Executors.newFixedThreadPool(2)
        try {
            runSurfacePieces(job, game.session.blueMap, downloads, BlueMap.MapLayout(40, 5, 1), tiles, under, counts, trackerFor(job, emptyList(), under.values).surface, FlatBefore(job, game.session.blueMap, 40, tiles))
        } finally {
            downloads.shutdownNow()
        }
        game.settle()
        return counts
    }

    private val square = (0..3).flatMap { x -> (0..3).map { z -> x to z } }.toSet()

    @Test
    fun `a flat fill gives every mod each chunk once`() {
        for ((x, z) in square) field(x, z, 20 + x)
        val mod = Mod("Distant Horizons", has = setOf(ChunkPos(9, 9)))
        val job = job(mod, game.target)
        val counts = run(job, square)
        // 160 blocks each way.
        assertEquals(100, counts.built)
        assertEquals(99, mod.given.size)
        assertEquals(mapOf("Distant Horizons" to 99, "Voxy" to 100), job.sent.toMap())
        for (x in listOf(3, 45, 83, 159)) for (z in listOf(3, 159)) assertEquals(20 + x / 40, game.top(x, z), "$x $z")
        assertNull(game.top(165, 3))
        val packed = game.session.voxySyncIndex.get(OVERWORLD, 9, 9)
        assertTrue(packed > 0 && !VoxySyncIndex.isHires3d(packed))
        assertEquals(square, asked.toSet())
        assertEquals(square.size, asked.size, "each tile downloaded once")
        assertEquals(job.totalTiles, job.doneTiles.get())

        // Nothing is left to do the next time.
        val again = Mod("Distant Horizons", has = mod.given.keys + ChunkPos(9, 9))
        assertEquals(0, run(job(again, game.target), square).built)
        assertEquals(0, again.given.size)
    }

    @Test
    fun `a flat tile with nothing in it leaves its ground empty`() {
        for ((x, z) in square) field(x, z, 20)
        answers[3 to 3] = 204
        val mod = Mod("Distant Horizons")
        run(job(mod, game.target), square)
        assertNull(game.top(150, 150))
        assertEquals(20, game.top(110, 110))
        assertFalse(ChunkPos(9, 9) in mod.given)
        assertTrue(ChunkPos(6, 6) in mod.given)
    }

    @Test
    fun `under a flat tile that can't be read nothing is built, and it waits to be tried again`() = failing(byteArrayOf(1, 2, 3))

    /** An answer like that is no outage to wait out: the ground under the other tiles is built meanwhile. */
    @Test
    fun `a flat tile BlueMap refuses does not hold the fill up`() = failing(403)

    private fun failing(answer: Any) {
        for ((x, z) in square) field(x, z, 20)
        answers[3 to 3] = answer
        val mod = Mod("Distant Horizons")
        val job = job(mod)
        val fill = thread { run(job, square) }
        try {
            val until = System.currentTimeMillis() + 15_000
            // Chunks 7 to 9 each way lie under it.
            while (mod.given.size < 100 - 9 && System.currentTimeMillis() < until) Thread.sleep(20)
            Thread.sleep(600)
            assertTrue(fill.isAlive, "it still has to try")
            assertEquals(100 - 9, mod.given.size)
            assertFalse(ChunkPos(7, 7) in mod.given)
            assertTrue(ChunkPos(7, 6) in mod.given)
        } finally {
            job.cancelled = true
            fill.join(5_000)
        }
        assertFalse(fill.isAlive)
    }
}
