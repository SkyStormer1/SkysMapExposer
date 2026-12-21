package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.client.Minecraft
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max

/**
 * Tiles being fetched and read, or lately read (the last [keep]), so pieces side by side share
 * them. A tile that failed is asked for again by the next piece, not shared as a hole. One thread.
 */
internal class SharedTiles<T>(keep: Int) {
    private val tiles = lruMap<Long, CompletableFuture<T>>(keep)

    /** Tile [key] as being fetched or read, else as [fetch] starts fetching it. */
    fun get(key: Long, fetch: () -> CompletableFuture<T>): CompletableFuture<T> =
        tiles[key]?.takeUnless { it.isCompletedExceptionally } ?: fetch().also { tiles[key] = it }
}

/**
 * Experimental: fills Bobby, Voxy and Distant Horizons with terrain rebuilt from BlueMap's 3D
 * tiles ([ChunkRebuilder]), around where you stand, in the chunks they have nothing for.
 *
 * Works through the area nearest first, a few chunks at a time ([BATCH] × [BATCH]): download that
 * piece's tiles, rebuild its chunks, hand them over, forget them. So memory use stays the same
 * however big the area, and it waits whenever one of the mods falls behind. Downloaded tiles are
 * kept on disk for a week, so filling the same place again costs no downloading.
 *
 * None of it runs on the client thread. The next few pieces ([AHEAD]) are downloaded ([DOWNLOADERS]
 * tiles at a time: BlueMap usually runs on the game server itself) and rebuilt ([BUILDERS] threads,
 * at low priority) while the mods take the one before, in order, on the fill's own thread.
 *
 * Before it starts ([check]): BlueMap must have 3D tiles around you (a map drawn flat only has
 * none, and that is said at once), and you are shown how much it would download and that it cannot
 * be undone. On the way, a tile that cannot be downloaded or read is skipped and counted, and a
 * mod that can no longer take chunks (Bobby and Distant Horizons close a dimension's storage when
 * you leave it) drops out while the others carry on in the dimension the fill started in.
 */
object TerrainFill {

    /** Sizes offered, in blocks from you to the edge. */
    val RADII = listOf(250, 500, 1000, 2000, 4000)

    /** The size used until another is picked, and the settings screen's reset value. */
    const val DEFAULT_RADIUS = 500
    var radius = DEFAULT_RADIUS

    private const val BATCH = 4

    /**
     * Tiles downloaded at once. BlueMap usually runs on the game server itself, so only a few; they
     * are fetched ahead while earlier pieces are rebuilt, so the downloading never stands idle.
     */
    private const val DOWNLOADERS = 3

    /** 3D tiles already downloaded that a fill's size guess prices tiles from ([typicalSize]), at least. */
    private const val MIN_PRICED = 24

    /** BlueMap's coarsest tiles a fill's size guess reads at most; past this it counts every 3D tile instead. */
    private const val MAX_ESTIMATE_READS = 48

    /**
     * Threads rebuilding chunks (at low priority): a quarter of the cores, at least one and at most
     * three, so the game always keeps most of the machine.
     */
    private val BUILDERS = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 3)

    /** Pieces downloaded and rebuilt ahead of the one the mods are taking: enough to keep every thread busy, few enough to hold little memory. */
    private val AHEAD = BUILDERS + 3

    /** Read tiles kept for the pieces beside the next ones (a tile is a few hundred KB read). */
    private const val KEPT_TILES = 48

    /** The longest one piece may take to download and rebuild before the fill gives up. */
    private const val PIECE_WAIT_MINUTES = 10L

    /**
     * The most one 3D tile may unpack to. Real ones are well under 10 MB; a server sending more is
     * broken or hostile, and [DOWNLOADERS] of these at once must still fit in a small game's memory.
     */
    private const val MAX_TILE_BYTES = 32 * 1024 * 1024
    private const val KEEP_TILES_MS = 7L * 24 * 60 * 60 * 1000

    /** How long "BlueMap has no tile here" is believed: a day, so a map the server starts drawing in 3D is picked up soon. */
    private const val KEEP_MISSING_MS = 24L * 60 * 60 * 1000

    /** Rings of 3D tiles around you looked at before saying a map has none. */
    private const val CHECK_RINGS = 2

    /** Skipped tiles named in the log; the rest are only counted. */
    private const val LOGGED_FAILURES = 5

    private class Job(
        val session: Session,
        val map: String,
        val dimension: String,
        val centre: ChunkPos,
        val radiusChunks: Int,
        val rebuilderOf: (minY: Int, height: Int) -> ChunkRebuilder,
        val minY: Int,
        val height: Int,
        val targets: List<FillTarget>,
    ) {
        @Volatile var cancelled = false
        @Volatile var finished = false
        @Volatile var message = Ui.text("skysmapexposer.fill.starting")
        // Every target listed from the start, so one getting nothing shows as 0.
        val sent = LinkedHashMap<String, Int>().also { map -> targets.forEach { map[it.name] = 0 } }
        val progress = FillProgress(targets, Ui.dimensionName(dimension) ?: dimension)
        var endedAt = 0L
    }

    @Volatile
    private var job: Job? = null

    val running: Boolean get() = job?.let { !it.finished } ?: false

    /** One line on how it is going, or null when there is nothing to say. */
    fun status(): String? {
        val current = job ?: return null
        if (current.finished && System.currentTimeMillis() - current.endedAt > 60_000L) return null
        return current.message
    }

    fun cancel() {
        job?.cancelled = true
    }

    /** Leaving the world: nothing more can be handed over. */
    fun forget() {
        job?.cancelled = true
        job = null
    }

    /**
     * Whether a BlueMap map has 3D tiles to fill from, as found by [check]: null [problem] when it
     * has, with the middle size of the tiles found, for the estimate.
     */
    private class Checked(val problem: String?, val typicalBytes: Long)

    /**
     * Answers of [check] per map, for the session they were found in; asked again next session.
     * Read on the check's own thread too, so it is one that any thread may read.
     */
    private val checked = java.util.concurrent.ConcurrentHashMap<String, Checked>()
    private var checkedFor: Session? = null

    private fun checkedHere(session: Session): MutableMap<String, Checked> {
        if (checkedFor !== session) {
            checked.clear()
            checkedFor = session
        }
        return checked
    }

    /** Why the fill cannot start in the dimension you are in, if that is already known; for the button's tooltip. */
    fun knownProblem(): String? {
        val session = Session.current ?: return null
        val level = Minecraft.getInstance().level ?: return null
        val map = session.server.markersFor(level.dimension().identifier().toString()) ?: return null
        return checkedHere(session)[map]?.problem
    }

    /** What a fill around you would download, and that it cannot be undone, for the confirm screen. */
    class Estimate(val text: String)

    /**
     * Before a fill: off the client thread, checks that BlueMap has 3D tiles around you, then works
     * out how many tiles the fill would download and roughly how much. [done] gets, on the client
     * thread, either why not or the [Estimate] to confirm.
     */
    fun check(done: (problem: String?, estimate: Estimate?) -> Unit) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val player = minecraft.player ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val session = Session.current ?: return done(Ui.text("skysmapexposer.common.no_bluemap"), null)
        val map = session.server.markersFor(level.dimension().identifier().toString())
            ?: return done(Ui.text("skysmapexposer.fill.no_bluemap_map_set"), null)
        val chosen = FillTarget.chosen()
        if (chosen.isEmpty()) return done(Ui.text("skysmapexposer.fill.switch_on_at_least"), null)
        val x = player.blockX
        val z = player.blockZ
        val blocks = radius
        val known = checkedHere(session)
        background("SkysMapExposer terrain check") {
            val answer = known[map] ?: findTiles(session, map, x, z)
            val estimate = if (answer.problem != null) null else estimate(session, map, x, z, blocks, answer.typicalBytes, chosen)
            minecraft.execute {
                if (checkedFor === session) known[map] = answer
                done(answer.problem, estimate)
            }
        }
    }

    /** Whether [map] has its 3D layout and a 3D tile near block ([x], [z]): the player's tile, then a little wider. */
    private fun findTiles(session: Session, map: String, x: Int, z: Int): Checked {
        val noTerrain = Checked(
            Ui.text("skysmapexposer.fill.bluemap_map_has_no", map), 0,
        )
        return try {
            val layout = session.blueMap.hiresLayout(map)
            val cache = cacheOf(session, map)
            val cx = layout.tileX(x)
            val cz = layout.tileZ(z)
            val sizes = ArrayList<Int>()
            for (ring in 0..CHECK_RINGS) {
                for ((dx, dz) in CoarseScan.ring(ring)) {
                    cached(cache, cx + dx, cz + dz) { session.blueMap.hiresTile(map, cx + dx, cz + dz) }?.let { sizes.add(it.size) }
                }
                if (sizes.isNotEmpty() && ring >= 1) break
            }
            // The middle size, not the average: a single huge tile (a big build next to you) must not
            // make every tile of the fill look that big.
            if (sizes.isEmpty()) noTerrain else Checked(null, sizes.sorted()[sizes.size / 2].toLong())
        } catch (e: Exception) {
            Log.info("Terrain fill: BlueMap map '{}' has no usable 3D tiles: {}", map, e.toString())
            noTerrain
        }
    }

    private fun estimate(session: Session, map: String, x: Int, z: Int, blocks: Int, typicalBytes: Long, chosen: List<String>): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.common.and")))
        val layout = try {
            session.blueMap.hiresLayout(map)
        } catch (e: Exception) {
            return Estimate(Ui.text("skysmapexposer.fill.fill_blocks_around_you", blocks, warning))
        }
        val cache = cacheOf(session, map)
        // Only 3D tiles over land BlueMap has drawn, read now for this square off its coarsest tiles
        // (a few downloads, each pixel about 25 blocks): land never rendered and past the border has
        // no 3D tiles to download. If that cannot be read, or would take more than a few dozen
        // downloads (a BlueMap with one lowres level, or small tiles), everything counts. Within one
        // flat tile of you everything counts too, as a margin for coarse tiles BlueMap has not redrawn yet.
        val minX = layout.blockX(layout.tileX(x - blocks))
        val minZ = layout.blockZ(layout.tileZ(z - blocks))
        val maxX = layout.blockX(layout.tileX(x + blocks)) + layout.tileSize - 1
        val maxZ = layout.blockZ(layout.tileZ(z + blocks)) + layout.tileSize - 1
        // The flat tile size, and where BlueMap has anything.
        val drawn: Pair<Int, CoarseScan.Coverage>? = try {
            val flatLayout = session.blueMap.layout(map)
            // Told before reading anything, from how many coarsest tiles lie over the square.
            if (Squares(minX, minZ, maxX, maxZ, flatLayout.tileBlocks(flatLayout.lodCount)).count > MAX_ESTIMATE_READS) {
                null
            } else {
                flatLayout.tileSize to CoarseScan.coverage(flatLayout, minX, minZ, maxX, maxZ, CoarseScan.fromBlueMap(session.blueMap, map, flatLayout))
            }
        } catch (e: Exception) {
            // BlueMap out of reach, or a picture that does not read: counted as everything rather than the check left hanging.
            null
        }
        var missing = 0
        val now = System.currentTimeMillis()
        for (tx in layout.tileX(x - blocks)..layout.tileX(x + blocks)) {
            for (tz in layout.tileZ(z - blocks)..layout.tileZ(z + blocks)) {
                if (drawn != null) {
                    val (flat, coverage) = drawn
                    val left = layout.blockX(tx)
                    val top = layout.blockZ(tz)
                    val right = left + layout.tileSize - 1
                    val bottom = top + layout.tileSize - 1
                    val near = right >= x - flat && left <= x + flat && bottom >= z - flat && top <= z + flat
                    if (!near && !coverage.any(left, top, right, bottom)) continue
                }
                if (!fresh(cache, tx, tz, now)) missing++
            }
        }
        val size = missing * typicalSize(cache, typicalBytes)
        val download = if (missing == 0) Ui.text("skysmapexposer.fill.bluemaps_3d_tiles_there")
        else Ui.plural("skysmapexposer.fill.about_tiles", missing, SharedTerrain.size(size))
        // The tiles are kept on this drive, and the mods filled write theirs besides, which cannot be told ahead.
        val free = DownloadCheck.room(cache).first
        // A guess from a few tiles near you, so more than the drive has is said, not refused: tiles
        // away from builds are often far smaller.
        val little = when {
            free != null && DownloadCheck.noRoom(size, free) -> "\n\n" + Ui.text("skysmapexposer.fill.may_not_fit", SharedTerrain.size(free))
            free != null && DownloadCheck.leavesLittle(size, free) -> "\n\n" + Ui.text("skysmapexposer.fill.leaves_little", SharedTerrain.size(free - size))
            else -> ""
        }
        return Estimate(Ui.text("skysmapexposer.fill.confirm", blocks, download, warning) + little)
    }

    /**
     * The middle size of the 3D tiles already downloaded for this map, once there are a fair few
     * ([MIN_PRICED]): tiles from fills and the sea floor all over, not only the few around you, which
     * near builds are several times the usual. Else [nearYou], the middle of those around you.
     */
    private fun typicalSize(cache: Path, nearYou: Long): Long {
        val sizes = try {
            Files.list(cache).use { files -> files.filter { it.fileName.toString().endsWith(".prbm") }.map { Files.size(it) }.toList() }
        } catch (e: IOException) {
            return nearYou
        }
        return if (sizes.size < MIN_PRICED) nearYou else sizes.sorted()[sizes.size / 2]
    }

    private fun cacheOf(session: Session, map: String): Path = session.folder.resolve("hires").resolve(SafeFiles.name(map))

    /** A recently fetched model can also serve a map download, which normally wants current terrain. */
    internal fun recentModel(session: Session, map: String, x: Int, z: Int): ByteArray? = runCatching {
        val file = cacheOf(session, map).resolve("${x}_$z.prbm")
        if (!recent(file, 10 * 60 * 1000L, System.currentTimeMillis())) return null
        Files.newInputStream(file).use { input -> input.readNBytes(MAX_TILE_BYTES + 1).takeIf { it.size <= MAX_TILE_BYTES } }
    }.getOrNull()

    /**
     * Why a fill cannot start now (none of the mods chosen is installed or active here, no BlueMap
     * map for this dimension…), or null when it can: asked before offering one. Each mod is asked
     * whether it is ready here, then let go ([FillTarget.finished]): [start] sets them up afresh.
     */
    fun cannotStart(): String? {
        whyNot()?.let { return it }
        val level = Minecraft.getInstance().level!!
        val (targets, notes) = FillTarget.ready(level, PalettedContainerFactory.create(level.registryAccess()))
        targets.forEach { runCatching { it.finished() } }
        return if (targets.isEmpty()) Ui.text("skysmapexposer.fill.nothing_fill", notes.joinToString("; ")) else null
    }

    /** What [cannotStart] and [start] both check before any mod is set up. */
    private fun whyNot(): String? {
        if (running) return Ui.text("skysmapexposer.fill.terrain_fill_already_running")
        val level = Minecraft.getInstance().level ?: return Ui.text("skysmapexposer.fill.join_world_first")
        val session = Session.current ?: return Ui.text("skysmapexposer.common.no_bluemap")
        session.server.markersFor(level.dimension().identifier().toString()) ?: return Ui.text("skysmapexposer.fill.no_bluemap_map_set")
        if (FillTarget.installed().isEmpty()) return Ui.text("skysmapexposer.fill.install_bobby_voxy_distant")
        if (FillTarget.chosen().isEmpty()) return Ui.text("skysmapexposer.fill.switch_on_at_least")
        return null
    }

    /** Starts a fill around you, setting up each mod once. Call on the client thread; returns what to tell the player. */
    fun start(): String {
        whyNot()?.let { return it }
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level!!
        val player = minecraft.player ?: return Ui.text("skysmapexposer.fill.join_world_first")
        val session = Session.current!!
        val dimension = level.dimension().identifier().toString()
        val map = session.server.markersFor(dimension)!!

        val factory = PalettedContainerFactory.create(level.registryAccess())
        val (targets, notes) = FillTarget.ready(level, factory)
        if (targets.isEmpty()) return Ui.text("skysmapexposer.fill.nothing_fill", notes.joinToString("; "))

        val blocks = TextureBlocks.build(minecraft)
        val biomes = BiomePicker.build(level, level.getBiome(player.blockPosition()))
        val radiusChunks = max(1, radius / 16)
        val started = Job(session, map, dimension, player.chunkPosition(), radiusChunks,
            { minY, height -> ChunkRebuilder(blocks, biomes, factory, minY, height) },
            level.minY, level.height, targets)
        job = started
        background("SkysMapExposer terrain fill") { work(started) }
        val names = targets.joinToString(", ") { it.name }
        return Ui.text("skysmapexposer.fill.filling_from_bluemap_blocks", names, radius) + if (notes.isEmpty()) "" else Ui.text("skysmapexposer.fill.skipped", notes.joinToString("; "))
    }

    /** A piece of the area on its way: its chunks, which mods want each, and the rebuild under way. */
    private class Pending(val chunks: List<ChunkPos>, val wanted: Map<ChunkPos, List<FillTarget>>, val built: Future<Built>)

    /** A rebuilt piece: its chunks with what each mod made of them, and its tiles' fate. */
    private class Built(val chunks: List<Pair<BuiltChunk, Map<FillTarget, Any?>>>, val asked: Int, val found: Int, val failed: List<String>)

    private fun work(job: Job) {
        val blueMap = BlueMap(job.session.server.url)
        val downloads = Executors.newFixedThreadPool(DOWNLOADERS, daemonThreads("SkysMapExposer terrain tiles"))
        val builders = Executors.newFixedThreadPool(BUILDERS, daemonThreads("SkysMapExposer terrain build"))
        val startedAt = System.nanoTime()
        try {
            job.message = Ui.text("skysmapexposer.fill.asking_bluemap_about_its")
            val layout = blueMap.hiresLayout(job.map)
            val textures = ChunkRebuilder.Textures(blueMap.textures(job.map))
            // One rebuilder for each rebuilding thread: each keeps its own working space.
            val rebuilders = ThreadLocal.withInitial { job.rebuilderOf(job.minY, job.height) }
            val cache = cacheOf(job.session, job.map)
            prune(cache)
            val progress = job.progress
            // The fill keeps to the dimension it started in, wherever you go; the mods that can no
            // longer take its chunks drop out ([FillProgress.use]).
            fun nowIn(): String? = Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf)?.let(Ui::dimensionName)

            // Small square pieces, nearest first, going round each ring in turn so that one piece
            // follows the next beside it: neighbours share tiles, which are then read only once.
            val c = job.centre
            val r = job.radiusChunks
            val pieces = ArrayList<Pair<Int, Int>>()
            for (bx in Math.floorDiv(c.x() - r, BATCH)..Math.floorDiv(c.x() + r, BATCH)) {
                for (bz in Math.floorDiv(c.z() - r, BATCH)..Math.floorDiv(c.z() + r, BATCH)) pieces += bx to bz
            }
            pieces.sortWith(compareBy<Pair<Int, Int>> { (bx, bz) -> max(abs(bx * BATCH + BATCH / 2 - c.x()), abs(bz * BATCH + BATCH / 2 - c.z())) }
                .thenBy { (bx, bz) -> atan2((bz * BATCH + BATCH / 2 - c.z()).toDouble(), (bx * BATCH + BATCH / 2 - c.x()).toDouble()) })

            val tiles = SharedTiles<ChunkRebuilder.Tile?>(KEPT_TILES)
            fun tile(tx: Int, tz: Int): CompletableFuture<ChunkRebuilder.Tile?> = tiles.get(packXZ(tx, tz)) {
                CompletableFuture.supplyAsync({
                    val bytes = cached(cache, tx, tz) { blueMap.hiresTile(job.map, tx, tz) } ?: return@supplyAsync null
                    val faces = HiresTile.read(BlueMap.gunzipIfNeeded(bytes, MAX_TILE_BYTES))
                    ChunkRebuilder.Tile(faces, layout.blockX(tx), layout.blockZ(tz))
                }, downloads)
            }

            var built = 0
            var empty = 0
            // Tiles asked for, and how many BlueMap had: a map drawn flat only (no 3D tiles) has none.
            var asked = 0
            var found = 0
            val pending = ArrayDeque<Pending>()
            // None while a mod is still taking what it was given.
            fun waitWhileBusy() {
                while (!job.cancelled && progress.active.toList().any { target -> progress.use(target, nowIn()) { target.busy() } == true }) Thread.sleep(250)
            }

            // Hands a rebuilt piece to the mods, in order, here on the fill's own thread.
            fun finish(piece: Pending) {
                // Waited for a little at a time, so a stop is heard at once.
                val giveUp = System.nanoTime() + TimeUnit.MINUTES.toNanos(PIECE_WAIT_MINUTES)
                var got: Built? = null
                while (got == null) {
                    if (job.cancelled) return
                    got = try {
                        piece.built.get(250, TimeUnit.MILLISECONDS)
                    } catch (e: TimeoutException) {
                        if (System.nanoTime() > giveUp) throw IOException("a piece of the fill took over $PIECE_WAIT_MINUTES minutes")
                        null
                    } catch (e: ExecutionException) {
                        throw e.cause ?: e
                    }
                }
                val result = got
                asked += result.asked
                found += result.found
                progress.batch(result.asked, result.failed)
                if (progress.hopeless) {
                    throw IOException(Ui.text("skysmapexposer.fill.every_bluemap_3d_tile", progress.firstReasons().firstOrNull()))
                }
                empty += piece.chunks.size - result.chunks.size
                for ((chunk, prepared) in result.chunks) {
                    for (target in piece.wanted[chunk.pos].orEmpty()) {
                        if (!prepared.containsKey(target)) continue
                        val made = prepared[target]
                        if (progress.use(target, nowIn()) { if (made is Throwable) throw made; target.accept(chunk, made) } != null) {
                            job.sent.merge(target.name, 1, Int::plus)
                        }
                    }
                }
                built += result.chunks.size
                progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            }

            for ((index, piece) in pieces.withIndex()) {
                if (job.cancelled || progress.active.isEmpty()) break
                // Never more than a few pieces ahead of what the mods have taken; and none while one is behind.
                while (pending.size >= AHEAD) finish(pending.removeFirst())
                waitWhileBusy()
                if (job.cancelled) break
                // Out of room (the guess before starting is only a guess): stopped, not every tile left asked for and lost.
                DownloadCheck.room(cache).first?.let { free ->
                    if (DownloadCheck.noRoom(0, free)) throw IOException(Ui.text("skysmapexposer.fill.drive_full", SharedTerrain.size(free)))
                }

                val inPiece = ArrayList<ChunkPos>()
                for (x in piece.first * BATCH until piece.first * BATCH + BATCH) {
                    for (z in piece.second * BATCH until piece.second * BATCH + BATCH) {
                        if (abs(x - c.x()) > r || abs(z - c.z()) > r) continue
                        inPiece += ChunkPos(x, z)
                    }
                }
                val wanted = HashMap<ChunkPos, ArrayList<FillTarget>>()
                for (target in progress.active.toList()) {
                    val yes = progress.use(target, nowIn()) { target.wanted(inPiece) } ?: continue
                    for (pos in yes) wanted.getOrPut(pos) { ArrayList() } += target
                }
                job.message = Ui.text("skysmapexposer.fill.filling_from_bluemap", index * 100 / pieces.size, summary(job))
                val chunks = inPiece.filter { it in wanted }
                if (chunks.isEmpty()) continue

                val minX = chunks.minOf { it.minBlockX }; val maxX = chunks.maxOf { it.maxBlockX }
                val minZ = chunks.minOf { it.minBlockZ }; val maxZ = chunks.maxOf { it.maxBlockZ }
                val fetches = ArrayList<CompletableFuture<ChunkRebuilder.Tile?>>()
                for (tx in layout.tileX(minX)..layout.tileX(maxX)) {
                    for (tz in layout.tileZ(minZ)..layout.tileZ(maxZ)) fetches += tile(tx, tz)
                }
                val targetsHere = wanted.values.flatten().distinct()
                // Rebuilt on a rebuilding thread once its tiles are in; the mods' own forms made there too.
                val rebuild = CompletableFuture.supplyAsync({
                    // One tile that times out, fails to download or cannot be read is skipped, not the fill.
                    val failed = ArrayList<String>()
                    val ready = fetches.mapNotNull { fetch ->
                        if (job.cancelled) return@mapNotNull null
                        try {
                            fetch.get(2, TimeUnit.MINUTES)
                        } catch (e: Exception) {
                            val cause = (e as? ExecutionException)?.cause ?: e
                            synchronized(progress) {
                                if (progress.unreadable + failed.size <= LOGGED_FAILURES) Log.warn("Terrain fill: skipped a BlueMap 3D tile: {}", cause.toString())
                            }
                            failed.add(cause.toString())
                            null
                        }
                    }
                    if (job.cancelled) return@supplyAsync Built(emptyList(), 0, 0, emptyList())
                    val done = rebuilders.get().build(chunks, ready, textures).map { chunk ->
                        chunk to targetsHere.filter { it in wanted[chunk.pos].orEmpty() }.associateWith { target ->
                            try { target.prepare(chunk) } catch (e: Exception) { e }
                        }
                    }
                    Built(done, fetches.size, ready.size, failed)
                }, builders)
                pending.addLast(Pending(chunks, wanted, rebuild))
            }
            while (pending.isNotEmpty() && !job.cancelled) finish(pending.removeFirst())
            waitWhileBusy()
            job.message = if (!job.cancelled && progress.active.isEmpty()) {
                Ui.text("skysmapexposer.fill.stopped_no_mod_can", summary(job), progress.afterword())
            } else if (!job.cancelled && asked > 0 && found == 0 && progress.unreadable == 0) {
                // Without 3D tiles there is nothing to build from: say so, rather than a quiet 0.
                Ui.text("skysmapexposer.fill.nothing_build_bluemap_map", job.map, job.targets.joinToString(", ") { it.name })
            } else {
                Ui.text(if (job.cancelled) "skysmapexposer.fill.stopped" else "skysmapexposer.fill.done", summary(job)) +
                    (if (empty > 0) Ui.plural("skysmapexposer.fill.chunks_bluemap_never_drew", empty) else "") + progress.afterword()
            }
            Log.info("Terrain fill: {} chunks built in {} s; {}; {} of {} BlueMap 3D tiles found for map '{}'",
                built, (System.nanoTime() - startedAt) / 1_000_000_000L, summary(job), found, asked, job.map)
        } catch (e: Exception) {
            if (job.cancelled) {
                // Leaving the world closes the mods' storage under us; that is a stop, not a fault.
                job.message = Ui.text("skysmapexposer.fill.stopped", summary(job))
                Log.info("Terrain fill stopped on leaving: {}", summary(job))
            } else {
                job.message = Ui.text("skysmapexposer.fill.failed", e.message ?: e.javaClass.simpleName)
                Log.error("Terrain fill failed", e)
            }
        } finally {
            // Stopped too, so the last batch shows: a target reloads only into the level it was made
            // for ([BobbyTarget.afterBatch]), so leaving the world tells nothing to reload into it.
            job.progress.active.forEach { runCatching { it.afterBatch(last = true) } }
            job.progress.all.forEach { runCatching { it.finished() } }
            downloads.shutdownNow()
            builders.shutdownNow()
            blueMap.close()
            job.finished = true
            job.endedAt = System.currentTimeMillis()
        }
    }

    private fun summary(job: Job): String =
        job.sent.entries.joinToString(", ") { Ui.plural("skysmapexposer.fill.chunks_to", it.value, it.key) }

    /** Deletes cached tiles older than a week, so the cache doesn't grow for ever. */
    private fun prune(folder: Path) {
        if (!Files.isDirectory(folder)) return
        val cutoff = System.currentTimeMillis() - KEEP_TILES_MS
        Files.list(folder).use { files ->
            files.filter { Files.isRegularFile(it) && Files.getLastModifiedTime(it).toMillis() < cutoff }
                .forEach { runCatching { Files.delete(it) } }
        }
    }

    /** Whether tile ([tx], [tz]) is on disk, or known to be missing, recently enough not to be asked for again. */
    private fun fresh(folder: Path, tx: Int, tz: Int, now: Long): Boolean = freshFile(tileFiles(folder, tx, tz), now) != null

    /** Tile ([tx], [tz])'s file in the disk cache, and the empty file that notes BlueMap has none. */
    private fun tileFiles(folder: Path, tx: Int, tz: Int): Pair<Path, Path> =
        folder.resolve("${tx}_$tz.prbm") to folder.resolve("${tx}_$tz.none")

    /**
     * Which of [files] ([tileFiles]) is recent enough not to ask BlueMap again: the tile for a week,
     * the note that it has none for a day; null when neither is. The one rule for [fresh] and [cached].
     */
    private fun freshFile(files: Pair<Path, Path>, now: Long): Path? = when {
        recent(files.first, KEEP_TILES_MS, now) -> files.first
        recent(files.second, KEEP_MISSING_MS, now) -> files.second
        else -> null
    }

    /** Whether [file] is there and was written less than [keep] before [now]. */
    private fun recent(file: Path, keep: Long, now: Long): Boolean =
        Files.exists(file) && now - Files.getLastModifiedTime(file).toMillis() < keep

    /** A tile from the disk cache if it is under a week old (a missing one, a day), else from BlueMap (and kept). Null: BlueMap has none. */
    private fun cached(folder: Path, tx: Int, tz: Int, fetch: () -> ByteArray?): ByteArray? {
        val files = tileFiles(folder, tx, tz)
        val (file, empty) = files
        when (freshFile(files, System.currentTimeMillis())) {
            file -> return Files.readAllBytes(file)
            empty -> return null
        }
        val bytes = fetch()
        Files.createDirectories(folder)
        if (bytes == null) SafeFiles.write(empty, ByteArray(0)) else SafeFiles.write(file, bytes)
        return bytes
    }
}
