package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.GameStandIn.Companion.HEIGHT
import com.skystormer.skysmapexposer.GameStandIn.Companion.MIN_Y
import com.skystormer.skysmapexposer.GameStandIn.Companion.OVERWORLD
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.FillEstimate
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.Has
import com.skystormer.skysmapexposer.terrain.SyncChunk
import com.skystormer.skysmapexposer.terrain.SyncTarget
import com.skystormer.skysmapexposer.terrain.Write
import com.skystormer.skysmapexposer.terrain.SyncGuard
import com.skystormer.skysmapexposer.terrain.LiveSyncLoop
import com.skystormer.skysmapexposer.terrain.LiveSyncChecks
import com.skystormer.skysmapexposer.terrain.LiveSync
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedSurface
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncTiles
import com.skystormer.skysmapexposer.terrain.LiveSyncTools
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.SyncIndex
import com.skystormer.skysmapexposer.terrain.BiomePicker
import com.skystormer.skysmapexposer.terrain.ChunkRebuilder
import com.skystormer.skysmapexposer.terrain.SyncPolicy
import com.skystormer.skysmapexposer.terrain.FillDelivery
import com.sun.net.httpserver.HttpServer
import net.minecraft.core.registries.Registries
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.chunk.PalettedContainerFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Fills from start to end ([TerrainFill.work]), their size guesses, and the tiles of live sync ([LiveSyncTiles]), with a small BlueMap to ask. */
class BlueMapTilesTest {

    @TempDir lateinit var folder: Path
    private lateinit var game: GameStandIn
    private lateinit var web: HttpServer

    /** What BlueMap answers for a path: a file, or an HTTP status. Nothing here is a 404. */
    private val answers = ConcurrentHashMap<String, Any>()
    private val asked = Collections.synchronizedList(ArrayList<String>())

    @BeforeEach
    fun open() {
        TestGround.start()
        web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.createContext("/maps/world/") { exchange ->
            val path = exchange.requestURI.path.removePrefix("/maps/world/")
            asked += path
            val answer = answers[path]
            if (answer is ByteArray) {
                exchange.sendResponseHeaders(200, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            } else exchange.sendResponseHeaders(answer as? Int ?: 404, -1)
            exchange.close()
        }
        web.start()
        game = GameStandIn(folder, "http://127.0.0.1:${web.address.port}/")
        settings()
        answers["textures.json"] = TestGround.NAMES.joinToString(",", "[", "]") { """{"resourcePath":"$it"}""" }.toByteArray()
    }

    @AfterEach
    fun close() {
        game.close()
        web.stop(0)
    }

    private fun settings(flat: Int? = 40, lods: Int = 1) {
        val lowres = flat?.let { ""","lowres":{"tileSize":[$it,$it],"lodFactor":5,"lodCount":$lods}""" }.orEmpty()
        answers["settings.json"] = """{"hires":{"tileSize":[32,32],"translate":[0,0]}$lowres}""".toByteArray()
    }

    private fun flatPath(x: Int, z: Int, lod: Int = 1) = "tiles/$lod/x${digits(x)}/z${digits(z)}.png"
    private fun hiresPath(x: Int, z: Int) = "tiles/0/x${digits(x)}/z${digits(z)}.prbm"
    private fun digits(value: Int) = value.toString().replace(Regex("(?<=\\d)(?=\\d)"), "/")

    private fun flat(x: Int, z: Int, height: Int, size: Int = 40, lod: Int = 1) {
        answers[flatPath(x, z, lod)] = TestGround.png(size, { _, _ -> 0xFF7F7F7F.toInt() }, { _, _ -> height })
    }

    private fun hires(x: Int, z: Int, height: Int): ByteArray =
        TestGround.tileBytes((0 until 32 * 32).map { TestGround.top(it % 32, height, it / 32, "stone") }).also { answers[hiresPath(x, z)] = it }

    /** A mod with nothing yet, that live sync could keep up to date. */
    private inner class Mod : FillTarget {
        val flat get() = game.records.dhFlat
        override val name = "Distant Horizons"
        val given = LinkedHashMap<ChunkPos, BuiltChunk>()
        var ended = false
        override fun wants(pos: ChunkPos) = true
        override fun accept(chunk: BuiltChunk, prepared: Any?) {
            check(given.put(chunk.pos, chunk) == null) { "${chunk.pos} was given twice" }
        }

        override fun finished() {
            ended = true
        }

        override fun sync(session: Session, dimension: String) = object : SyncTarget {
            override val name = this@Mod.name
            override val records = session.records.syncOf(name)
            override fun has(positions: List<ChunkPos>) = positions.map { if (it in given) Has.BLUEMAPS else Has.NOTHING }
            override fun seenMillis(pos: ChunkPos, synced: Int) = 0L
            override fun mayHoldReal(pos: ChunkPos, synced: Int) = false
            override fun whole(chunk: BuiltChunk, planned: SyncChunk, emptySection: LevelChunkSection): Write? = null
            override fun merged(chunk: BuiltChunk, planned: SyncChunk, canWrite: () -> Boolean): Write? = null
        }
    }

    private val factory by lazy { PalettedContainerFactory.create(TestGround.registries) }
    private val plains by lazy { TestGround.registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS) }

    // ---- fills ----

    private fun fill(source: Config.TerrainFillSource, radius: Int, vararg targets: FillTarget) = FillJob(
        game.session, "world", OVERWORLD, ChunkPos(0, 0), radius, source, factory, TestGround.registries,
        plains, { 0x7F7F7F }, TestGround.blocks, MIN_Y, HEIGHT, targets.toList(),
    )

    private fun chunks(reach: Int) = (-reach..reach).flatMap { x -> (-reach..reach).map { z -> ChunkPos(x, z) } }.toSet()

    private fun assertWent(job: FillJob, mod: Mod) {
        assertFalse(job.failed, job.message)
        assertTrue(job.finished && mod.ended && !job.finding)
        assertEquals(job.totalTiles, job.doneTiles.get())
        assertEquals(1f, job.progressValue)
        assertEquals(job.downloadedBytes.get(), job.estimatedTotalBytes)
    }

    @Test
    fun `a flat fill builds all there is around you`() {
        for (x in -2..2) for (z in -2..2) flat(x, z, 20)
        val mod = Mod()
        val job = fill(Config.TerrainFillSource.SURFACE, 3, mod, game.target)
        TerrainFill.work(job)
        assertWent(job, mod)
        assertEquals(chunks(3), mod.given.keys)
        assertEquals(mapOf("Distant Horizons" to 49, "Voxy" to 49), job.sent.toMap())
        val index = game.records.voxySyncIndex
        for (x in -3..3) assertEquals(index.get(OVERWORLD, x, 0), game.records.dhSyncIndex.get(OVERWORLD, x, 0), "live sync goes on from the fill, for every mod")
        assertFalse(asked.any { "tiles/0" in it || it == "textures.json" })
        assertEquals(20, game.top(-40, 40))
    }

    @Test
    fun `a 3D fill needs no flat tiles`() {
        settings(flat = null)
        val bytes = HashMap<Pair<Int, Int>, ByteArray>()
        for (x in -1..1) for (z in -1..1) bytes[x to z] = hires(x, z, 24 + x)
        val mod = Mod()
        val job = fill(Config.TerrainFillSource.DETAILED_3D, 2, mod, game.target)
        TerrainFill.work(job)
        assertWent(job, mod)
        assertEquals(chunks(2), mod.given.keys)
        assertEquals(mapOf("Distant Horizons" to 25, "Voxy" to 25), job.sent.toMap())
        assertEquals(9, job.totalTiles)
        for (x in -2..2) {
            assertEquals(24 + Math.floorDiv(x, 2), game.top(x * 16 + 5, 5))
            val packed = game.session.voxySyncIndex.get(OVERWORLD, x, 0)
            assertTrue(SyncIndex.isHires3d(packed))
            val tile = bytes.getValue(Math.floorDiv(x, 2) to 0)
            assertEquals(SyncIndex.combineHashes24(intArrayOf(SyncIndex.bytesHash24(tile))), SyncIndex.hashOf(packed))
        }
    }

    @Test
    fun `a 3D fill puts the flat tiles over it on record first`() {
        for (x in -1..1) for (z in -1..1) {
            hires(x, z, 24)
            flat(x, z, 24)
        }
        val mod = Mod()
        val job = fill(Config.TerrainFillSource.DETAILED_3D, 1, mod)
        TerrainFill.work(job)
        assertWent(job, mod)
        assertEquals(chunks(1), mod.given.keys)
        assertTrue(mod.flat.has(OVERWORLD, 0, 0, 40))
        assertTrue(asked.indexOf(flatPath(0, 0)) in 0 until asked.indexOf(hiresPath(0, 0)))
    }

    @Test
    fun `a Hybrid fill uses 3D tiles near you and flat ones farther out`() {
        settings(flat = 500, lods = 2)
        // The coarse tile over x 5000 to 7499 has land in its first pixels only, which is flat tile 10.
        fun coarse(x: Int) {
            answers[flatPath(x, 0, lod = 2)] = TestGround.png(500, { px, pz -> if (px < 100 && pz < 100) 0xFF7F7F7F.toInt() else 0 }, { _, _ -> 30 })
        }
        coarse(0)
        coarse(2)
        flat(0, 0, 30, 500)
        flat(10, 0, 30, 500)
        for (x in 0..3) for (z in 0..3) hires(x, z, 24)
        val mod = Mod()
        val job = fill(Config.TerrainFillSource.HYBRID, 340, mod)
        TerrainFill.work(job)
        assertWent(job, mod)
        val (near, far) = mod.given.keys.partition { it.x() < 300 }
        assertEquals((0..7).flatMap { x -> (0..7).map { z -> ChunkPos(x, z) } }.toSet(), near.toSet())
        assertEquals((312..340).flatMap { x -> (0..31).map { z -> ChunkPos(x, z) } }.toSet(), far.toSet())
    }

    /** Flat tiles 0 and 10, as in the Hybrid fill above, and 3D ones over both the middle and the edge of the 3D ground. */
    private fun hybridGround() {
        settings(flat = 500, lods = 2)
        for (x in listOf(0, 2)) answers[flatPath(x, 0, lod = 2)] = TestGround.png(500, { px, pz -> if (px < 100 && pz < 100) 0xFF7F7F7F.toInt() else 0 }, { _, _ -> 30 })
        flat(0, 0, 30, 500)
        flat(10, 0, 30, 500)
    }

    @Test
    fun `at the edge of a Hybrid fill's 3D ground a chunk is made once, flat only where there is no 3D tile`() {
        hybridGround()
        // Under chunks 312 and 313, in the last piece of 3D ground, chunks 312 to 315. None over z 64 and on.
        for (z in 0..1) hires(156, z, 24)
        val mod = Mod()
        val job = fill(Config.TerrainFillSource.HYBRID, 340, mod, game.target)
        TerrainFill.work(job)
        assertWent(job, mod)
        game.settle()
        fun is3d(x: Int, z: Int) = SyncIndex.isHires3d(game.session.voxySyncIndex.get(OVERWORLD, x, z))
        for (z in 0..3) {
            for (x in 312..313) {
                assertTrue(is3d(x, z), "$x $z")
                assertEquals(24, game.top(x * 16 + 5, z * 16 + 5))
            }
            assertFalse(is3d(314, z))
            assertEquals(30, game.top(314 * 16 + 5, z * 16 + 5))
        }
        for (z in 4..7) {
            assertFalse(is3d(312, z))
            assertEquals(30, game.top(312 * 16 + 12, z * 16 + 5), "no 3D tile there")
        }
        // Once in all, or [Mod] would have said so.
        assertTrue(ChunkPos(312, 0) in mod.given && ChunkPos(312, 4) in mod.given)

        // Nor does the next fill put flat ground there, once Voxy says what it has.
        TerrainFill.work(fill(Config.TerrainFillSource.HYBRID, 340, game.target))
        game.settle()
        assertTrue(is3d(312, 0) && is3d(313, 3))
    }

    @Test
    fun `a Hybrid fill with as much 3D ground as there may be fills the middle from flat tiles`() {
        hybridGround()
        for (x in 0..3) for (z in 0..3) hires(x, z, 24)
        val index = game.session.voxySyncIndex
        for (z in 0 until 50) index.put(OVERWORLD, 10_000, z, 7, 5, true)
        val mod = Mod()
        val job = fill(Config.TerrainFillSource.HYBRID, 20, mod, game.target)
        assertEquals(400_000, job.most3d)
        job.most3d = 50
        TerrainFill.work(job)
        assertWent(job, mod)
        game.settle()
        assertEquals((0..20).flatMap { x -> (0..20).map { z -> ChunkPos(x, z) } }.toSet(), mod.given.keys.toSet())
        assertEquals(30, game.top(5, 5))
        assertFalse(SyncIndex.isHires3d(index.get(OVERWORLD, 0, 0)))
    }

    @Test
    fun `without dates, 3D tiles over ground you explored are not downloaded once that is known`() {
        settings(flat = null)
        for (x in 0..15) hires(x, 0, 24)
        // All explored a day ago, but for the first piece of 4 chunks.
        val seen = System.currentTimeMillis() - 24 * 60 * 60_000L
        for (x in 4..31) for (z in 0..1) game.records.visits.record(OVERWORLD, x, z, (seen / 60_000).toInt(), seen)
        val job = fill(Config.TerrainFillSource.DETAILED_3D, 31, game.target)
        val ground = ChunkRebuilder(TestGround.blocks, BiomePicker.build(TestGround.registries, OVERWORLD), factory, MIN_Y, HEIGHT)
        val field = ChunkRebuilder.Tile(TestGround.tile((0 until 32 * 512).map { TestGround.top(it % 512, 10, it / 512, "stone") }), 0, 0)
        for (chunk in ground.build((4..31).flatMap { x -> (0..1).map { ChunkPos(x, it) } }, listOf(field), ChunkRebuilder.Textures(TestGround.NAMES))) assertTrue(game.target.accept(chunk, replaceExisting = false))
        game.settle()
        // One piece at a time, so the first tiles have come before the next are asked for.
        val plan = FillDelivery.collectPieceChunks(1 to 0, job, targetHires3d = true, allowQualityDowngrade = false, nowMs = System.currentTimeMillis())
        assertEquals(16, plan.chunks.size)
        // One Voxy won't have still goes on record for the others that want it.
        val pos = plan.chunks.first { plan.voxy.getValue(it).action != SyncPolicy.ChunkAction.FILL_EMPTY }
        val others = Mod()
        val both = FillDelivery.PiecePlan(chunks = arrayListOf(pos), wanted = hashMapOf(pos to mutableListOf(game.target, others)), voxy = hashMapOf(pos to plan.voxy.getValue(pos)))
        assertEquals(mapOf(pos to 5), both.hashes { if (it.action == SyncPolicy.ChunkAction.FILL_EMPTY) 5 else null })
        assertEquals(listOf<FillTarget>(others), both.wanted[pos])
        plan.leaveUndated()
        assertEquals((4..7).flatMap { x -> (2..3).map { ChunkPos(x, it) } }.toSet(), plan.chunks.toSet(), "only what Voxy has nothing for")
    }

    @Test
    fun `under a 3D tile BlueMap refuses nothing is built, and it waits to be tried again`() {
        settings(flat = null)
        for (x in -1..1) for (z in -1..1) hires(x, z, 24)
        answers[hiresPath(1, 1)] = 403
        val mod = Mod()
        val job = fill(Config.TerrainFillSource.DETAILED_3D, 2, mod)
        val run = thread { TerrainFill.work(job) }
        try {
            val until = System.currentTimeMillis() + 15_000
            while (mod.given.size < 24 && System.currentTimeMillis() < until) Thread.sleep(20)
            Thread.sleep(700)
            assertTrue(run.isAlive, "it still has to try")
            assertEquals(chunks(2) - ChunkPos(2, 2), mod.given.keys.toSet())
        } finally {
            job.cancelled = true
            run.join(5_000)
        }
        assertFalse(run.isAlive)
        assertTrue(job.finished && mod.ended)
    }

    // ---- the guess before ----

    /** The guess, without the warning that is always in it. */
    private fun guess(source: Config.TerrainFillSource, blocks: Int = 60, gzipped: Boolean = true, map: String = "world"): String {
        val text = FillEstimate.EstimateParts(game.session, map, 8, 8, blocks, FillEstimate.Checked(null, 1_000_000, gzipped), listOf("Voxy")).estimate(source).text
        val warning = "\n\n" + Ui.text("skysmapexposer.fill.this_cant_be_undone", "Voxy")
        assertTrue(warning in text)
        return text.replace(warning, "")
    }

    @Test
    fun `the guess counts the tiles of each source`() {
        // Land in one flat tile, blocks 0 to 39: all of them are asked for, but only four 3D tiles are over it.
        flat(0, 0, 20)
        assertEquals("Fill 60 blocks around you: about 16 BlueMap surface tiles, roughly 15.3 MB.", guess(Config.TerrainFillSource.SURFACE))
        assertEquals(
            "Fill 60 blocks around you: about 4 BlueMap 3D tiles to download, roughly 3.8 MB, not saved (server is not sending gzip \u2014 downloads will be larger).",
            guess(Config.TerrainFillSource.DETAILED_3D, gzipped = false),
        )
        assertEquals("Fill 60 blocks around you: about 4 3D tiles + 0 horizon tiles, roughly 3.8 MB.", guess(Config.TerrainFillSource.HYBRID))
        assertEquals("Fill 6000 blocks around you: about 97,969 3D tiles + 28,101 horizon tiles, roughly 92.9 GB.", guess(Config.TerrainFillSource.HYBRID, 6_000))
        assertEquals("Fill the whole rendered BlueMap map: about 99,225 BlueMap 3D tiles to download, roughly 92.4 GB, not saved. " + Ui.text("skysmapexposer.fill.full_fallback_note", 5_000), guess(Config.TerrainFillSource.DETAILED_3D, 0))
    }

    @Test
    fun `without flat tiles all 3D tiles count, and without settings there is no guess`() {
        settings(flat = null)
        assertEquals("Fill 60 blocks around you: about 25 BlueMap 3D tiles to download, roughly 23.8 MB, not saved.", guess(Config.TerrainFillSource.DETAILED_3D))
        assertEquals("Fill 60 blocks around you: unknown download size.", guess(Config.TerrainFillSource.SURFACE))
        for (source in Config.TerrainFillSource.entries) assertEquals("Fill 60 blocks around you: unknown download size.", guess(source, map = "other"))
    }

    // ---- live sync's tiles ----

    private fun sync(source: Config.TerrainFillSource = Config.TerrainFillSource.HYBRID, map: Boolean = false): Pair<LiveSyncJob, LiveSyncTiles> {
        val job = LiveSyncJob(
            game.session, OVERWORLD, "world", source, factory, TestGround.registries, plains, { 0x7F7F7F }, TestGround.blocks,
            MIN_Y, HEIGHT, map, game.level, listOf("Voxy"), listOf(game.sync), emptyList(),
        )
        // Not all of the map: which tiles there are is looked up as it starts.
        LiveSync.syncRadius = 60
        return job to LiveSyncTiles(job, LiveSyncTools(job))
    }

    private fun times(path: String) = asked.count { it == path }

    @Test
    fun `live sync finds a Voxy that is there again, and fills what it missed`() {
        for (x in -2..1) for (z in -2..1) flat(x, z, 20)
        val (job, tiles) = sync(Config.TerrainFillSource.SURFACE)
        val voxy = job.far.single()
        val works = voxy.sync
        voxy.sync = game.syncOf(5L)
        val tools = LiveSyncTools(job)
        val run = thread { runCatching { LiveSyncLoop(job, tools, tiles, LiveSyncChecks(job, tools, tiles)).run() } }
        fun until(what: () -> Boolean): Boolean {
            val end = System.currentTimeMillis() + 15_000
            while (!what() && System.currentTimeMillis() < end) Thread.sleep(20)
            return what()
        }
        try {
            assertTrue(until { job.caughtUp })
            assertTrue(run.isAlive && voxy.guard.reopen && voxy.guard.error != null)
            assertEquals(0, game.session.voxySyncIndex.count(OVERWORLD))
            voxy.sync = works
            // Its pause is over.
            val guard = SyncGuard::class.java.getDeclaredField("pause").apply { isAccessible = true }.get(voxy.guard)
            FailurePause::class.java.getDeclaredField("until").apply { isAccessible = true }.setLong(guard, System.nanoTime() - 1)
            assertTrue(until { game.session.voxySyncIndex.count(OVERWORLD) > 0 && voxy.guard.error == null })
        } finally {
            job.stopped = true
            run.interrupt()
            run.join(5_000)
        }
    }

    @Test
    fun `a check downloads each flat tile once, though it compares it and makes ground from it`() {
        for (x in -2..1) for (z in -2..1) flat(x, z, 20)
        val (job, tiles) = sync(map = true)
        val tools = LiveSyncTools(job)
        job.revalidateRequested = true
        val run = thread { runCatching { LiveSyncLoop(job, tools, tiles, LiveSyncChecks(job, tools, tiles)).run() } }
        try {
            val end = System.currentTimeMillis() + 40_000
            while (!(job.caughtUp && tiles.checkedOnce && !tiles.checkContentOnSpiral) && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue(job.caughtUp && tiles.checkedOnce && !tiles.checkContentOnSpiral)
        } finally {
            job.stopped = true
            run.interrupt()
            run.join(5_000)
        }
        // More of them than are kept decoded.
        for (x in -2..1) for (z in -2..1) assertEquals(1, times(flatPath(x, z)), "$x $z")
    }

    @Test
    fun `live sync waits while the drive is nearly full, and goes on once there is room`() {
        for (x in -2..1) for (z in -2..1) flat(x, z, 20)
        val (job, tiles) = sync()
        val tools = LiveSyncTools(job)
        val before = asked.size
        game.driveHas(900L shl 20)
        val run = thread { runCatching { LiveSyncLoop(job, tools, tiles, LiveSyncChecks(job, tools, tiles)).run() } }
        try {
            Thread.sleep(700)
            assertEquals(before, asked.size, "nothing is downloaded")
            // A little more is not enough, or it would stop and start.
            game.driveHas(1100L shl 20)
            Thread.sleep(500)
            assertEquals(before, asked.size)
            assertTrue(run.isAlive && !job.caughtUp)
            game.driveHas(2L shl 30)
            val until = System.currentTimeMillis() + 15_000
            while (!job.caughtUp && System.currentTimeMillis() < until) Thread.sleep(20)
            assertTrue(job.caughtUp && asked.size > before)
        } finally {
            game.driveHas(100L shl 30)
            job.stopped = true
            run.interrupt()
            run.join(5_000)
        }
    }

    @Test
    fun `a flat tile is downloaded once, and one that is not there is not asked for again`() {
        val (job, tiles) = sync()
        flat(0, 0, 20)
        val first = tiles.fetchSurfaceTile(0, 0, forceNetwork = false, ifModifiedSince = null) as FetchResult.Hit
        assertSame(first.value, (tiles.fetchSurfaceTile(0, 0, forceNetwork = false, ifModifiedSince = null) as FetchResult.Hit).value)
        assertSame(first.value, tiles.fetchFlat(0, 0))
        assertEquals(1, times(flatPath(0, 0)))
        assertTrue(tiles.fetchSurfaceTile(0, 0, forceNetwork = true, ifModifiedSince = null) is FetchResult.Hit)
        assertEquals(2, times(flatPath(0, 0)))
        repeat(2) { assertSame(FetchResult.Empty, tiles.fetchSurfaceTile(1, 0, forceNetwork = false, ifModifiedSince = null)) }
        assertEquals(1, times(flatPath(1, 0)))
        answers[flatPath(0, 0)] = 304
        assertSame(FetchResult.NotModified, tiles.fetchSurfaceTile(0, 0, forceNetwork = true, ifModifiedSince = "Thu, 24 Dec 2026 10:00:00 GMT"))
        assertEquals(0, job.surfaceRetry.waiting)
        assertNull(job.error)
    }

    @Test
    fun `a flat tile that fails is tried again later, but not one looked at for the record`() {
        val (job, tiles) = sync()
        answers[flatPath(0, 0)] = 500
        answers[flatPath(1, 0)] = 500
        tiles.checkedOnce = true
        assertSame(FetchResult.Failed, tiles.fetchSurfaceTile(0, 0, forceNetwork = true, ifModifiedSince = null))
        assertEquals(0, job.surfaceRetry.waiting, "BlueMap told of it: it has its own way of coming back")
        assertSame(FetchResult.Failed, tiles.fetchSurfaceTile(0, 0, forceNetwork = false, ifModifiedSince = null))
        assertEquals(1, job.surfaceRetry.waiting)
        assertTrue(tiles.checkedOnce)
        assertNotNull(job.error)
        assertTrue(tiles.nextRetryAt > System.currentTimeMillis())

        assertNull(tiles.fetchFlat(1, 0))
        assertEquals(1, job.surfaceRetry.waiting)
        assertFalse(tiles.checkedOnce)
        flat(0, 0, 20)
        assertNotNull(tiles.fetchFlat(0, 0))
        assertEquals(1, job.surfaceRetry.waiting, "the record's look says nothing of the other")
        assertNull(job.error)
        assertTrue(tiles.fetchSurfaceTile(0, 0, forceNetwork = true, ifModifiedSince = null) is FetchResult.Hit)
        assertEquals(0, job.surfaceRetry.waiting)
    }

    @Test
    fun `a flat tile from the map on screen is used, but not used up by the record`() {
        val (job, tiles) = sync()
        flat(0, 0, 20)
        val shown = DecodedSurface(BlueMapPicture.decode(0, 0, 40, answers[flatPath(0, 0)] as ByteArray), 0L)
        job.shared.add(0 to 0, shown)
        val own = tiles.fetchFlat(0, 0)
        assertTrue(own != null && own !== shown)
        synchronized(tiles.tileCache) { tiles.tileCache.clear() }
        assertSame(shown, (tiles.fetchSurfaceTile(0, 0, forceNetwork = false, ifModifiedSince = null) as FetchResult.Hit).value)
        assertEquals(1, times(flatPath(0, 0)))
        // Nothing there is no answer the record keeps.
        repeat(2) { assertNull(tiles.fetchFlat(1, 1)) }
        assertEquals(2, times(flatPath(1, 1)))
        assertFalse(synchronized(tiles.tileCache) { (1 to 1) in tiles.tileCache })
    }

    @Test
    fun `a 3D tile not changed is the one kept`() {
        val (job, tiles) = sync()
        hires(0, 0, 20)
        val first = (tiles.fetchHiresTile(0, 0, forceNetwork = false, ifModifiedSince = null) as FetchResult.Hit).value
        assertEquals(true, job.hiresUndated)
        assertEquals(SyncIndex.bytesHash24(answers[hiresPath(0, 0)] as ByteArray), first.hash24)
        assertSame(first, (tiles.fetchHiresTile(0, 0, forceNetwork = false, ifModifiedSince = null) as FetchResult.Hit).value)
        assertEquals(1, times(hiresPath(0, 0)))
        answers[hiresPath(0, 0)] = 304
        val since = "Thu, 24 Dec 2026 10:00:00 GMT"
        assertSame(first, (tiles.fetchHiresTile(0, 0, forceNetwork = true, ifModifiedSince = since) as FetchResult.Hit).value)
        answers[hiresPath(1, 0)] = 304
        assertSame(FetchResult.NotModified, tiles.fetchHiresTile(1, 0, forceNetwork = false, ifModifiedSince = since))
        repeat(2) { assertSame(FetchResult.Empty, tiles.fetchHiresTile(2, 0, forceNetwork = false, ifModifiedSince = null)) }
        assertEquals(1, times(hiresPath(2, 0)))
        answers[hiresPath(3, 0)] = byteArrayOf(1, 6, 1, 0, 0, 0, 0, 0, 0)
        assertSame(FetchResult.Failed, tiles.fetchHiresTile(3, 0, forceNetwork = false, ifModifiedSince = null))
        assertEquals(1, job.hiresRetry.waiting)
        assertEquals(0, job.surfaceRetry.waiting)
        job.stopped = true
        assertSame(FetchResult.Empty, tiles.fetchHiresTile(3, 0, forceNetwork = false, ifModifiedSince = null))
    }
}
