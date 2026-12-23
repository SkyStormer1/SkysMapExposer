package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.client.Minecraft
import net.minecraft.core.Holder
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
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

    /** Tile [key] as being fetched or read, if it still is, without starting anything or marking it used. */
    fun peek(key: Long): CompletableFuture<T>? = tiles.entries.firstOrNull { it.key == key }?.value

    /** Lets go of every tile that is not still being fetched. */
    fun release() {
        tiles.values.removeIf { it.isDone }
    }
}

/**
 * Pure piece-based tile and byte progress tracker for [TerrainFill], kept free of Minecraft
 * classes so it can be unit-tested directly.
 */
internal class FillTransferTracker(
    hiresPieceTiles: List<Set<Pair<Int, Int>>>,
    surfacePieceTiles: List<Set<Pair<Int, Int>>>,
    private val seedHiresAvg: Long,
    private val seedSurfaceAvg: Long,
) {
    private val remainingHires = HashMap<Pair<Int, Int>, Int>()
    private val remainingSurface = HashMap<Pair<Int, Int>, Int>()

    init {
        for (tiles in hiresPieceTiles) for (t in tiles) remainingHires.merge(t, 1, Int::plus)
        for (tiles in surfacePieceTiles) for (t in tiles) remainingSurface.merge(t, 1, Int::plus)
    }

    val plannedHires: Set<Pair<Int, Int>> = remainingHires.keys.toSet()
    val plannedSurface: Set<Pair<Int, Int>> = remainingSurface.keys.toSet()

    private val completedHires = HashSet<Pair<Int, Int>>()
    private val completedSurface = HashSet<Pair<Int, Int>>()
    private val seenHires = HashSet<Pair<Int, Int>>()
    private val seenSurface = HashSet<Pair<Int, Int>>()

    val totalPieces: Int = hiresPieceTiles.size + surfacePieceTiles.size
    var donePieces: Int = 0
        private set

    private var fetchedHires = 0
    private var hiresBytes = 0L
    private var fetchedSurface = 0
    private var surfaceBytes = 0L

    val totalTiles: Int = plannedHires.size + plannedSurface.size

    val doneTiles: Int
        @Synchronized get() = completedHires.size + completedSurface.size

    val downloadedBytes: Long
        @Synchronized get() = hiresBytes + surfaceBytes

    val estimatedTotalBytes: Long
        @Synchronized get() {
            val accountedHires = (completedHires.size + seenHires.count { it !in completedHires })
                .coerceAtMost(plannedHires.size)
            val accountedSurface = (completedSurface.size + seenSurface.count { it !in completedSurface })
                .coerceAtMost(plannedSurface.size)
            return ProgressBossBar.estimateTotalBytes(
                doneHires = accountedHires,
                totalHires = plannedHires.size,
                fetchedHires = fetchedHires,
                hiresBytes = hiresBytes,
                seedHiresAvg = seedHiresAvg,
                doneSurface = accountedSurface,
                totalSurface = plannedSurface.size,
                fetchedSurface = fetchedSurface,
                surfaceBytes = surfaceBytes,
                seedSurfaceAvg = seedSurfaceAvg,
            )
        }

    val progress: Float
        @Synchronized get() = if (totalPieces > 0) (donePieces.toFloat() / totalPieces).coerceIn(0f, 1f) else 0f

    @Synchronized
    fun recordHires(coord: Pair<Int, Int>, bytes: Long) {
        if (bytes > 0L) {
            fetchedHires++
            hiresBytes += bytes
        }
        if (coord in plannedHires) seenHires.add(coord)
    }

    @Synchronized
    fun recordSurface(coord: Pair<Int, Int>, bytes: Long) {
        if (bytes > 0L) {
            fetchedSurface++
            surfaceBytes += bytes
        }
        if (coord in plannedSurface) seenSurface.add(coord)
    }

    @Synchronized
    fun finishHiresPiece(coords: Set<Pair<Int, Int>>) {
        if (donePieces < totalPieces) donePieces++
        for (c in coords) {
            val rem = remainingHires[c] ?: continue
            if (rem <= 1) {
                remainingHires.remove(c)
                completedHires.add(c)
            } else {
                remainingHires[c] = rem - 1
            }
        }
    }

    @Synchronized
    fun finishSurfacePiece(coords: Set<Pair<Int, Int>>) {
        if (donePieces < totalPieces) donePieces++
        for (c in coords) {
            val rem = remainingSurface[c] ?: continue
            if (rem <= 1) {
                remainingSurface.remove(c)
                completedSurface.add(c)
            } else {
                remainingSurface[c] = rem - 1
            }
        }
    }
}

/**
 * Orders surface pieces by nearest BlueMap surface tile first, grouping all pieces belonging to
 * the same tile contiguously so the decoded surface tile LRU cache does not thrash.
 */
internal fun orderSurfacePiecesByTile(
    pieces: List<Pair<Int, Int>>,
    tileSize: Int,
    centreChunkX: Int,
    centreChunkZ: Int,
    batch: Int = 4,
): List<Pair<Int, Int>> {
    if (pieces.size <= 1 || tileSize <= 0) return pieces
    val centreBx = centreChunkX * 16 + 8
    val centreBz = centreChunkZ * 16 + 8
    return pieces.sortedWith(
        compareBy<Pair<Int, Int>>(
            { (bx, bz) ->
                val midX = bx * batch * 16 + batch * 8
                val midZ = bz * batch * 16 + batch * 8
                val tx = Math.floorDiv(midX, tileSize)
                val tz = Math.floorDiv(midZ, tileSize)
                val tileMidX = tx * tileSize + tileSize / 2
                val tileMidZ = tz * tileSize + tileSize / 2
                max(abs(tileMidX - centreBx), abs(tileMidZ - centreBz))
            },
            { (bx, _) -> Math.floorDiv(bx * batch * 16 + batch * 8, tileSize) },
            { (_, bz) -> Math.floorDiv(bz * batch * 16 + batch * 8, tileSize) },
            { (bx, bz) -> max(abs(bx * batch + batch / 2 - centreChunkX), abs(bz * batch + batch / 2 - centreChunkZ)) },
        ),
    )
}

/** Result of resolving the rendered surface tile set for a fill or live sync ([TerrainFill.discoverSurfaceTiles]). */
internal data class SurfaceDiscovery(
    val tiles: Set<Pair<Int, Int>>,
    val limited: Boolean = false,
    val usedFallbackRadius: Boolean = false,
)

/**
 * Fills Bobby, Voxy and Distant Horizons with terrain rebuilt from BlueMap, around
 * where you stand (or the whole BlueMap map when [radius] is `0`).
 *
 * Three sources ([Config.TerrainFillSource]): BlueMap's 3D tiles ([ChunkRebuilder]), its flat pictures
 * ([SurfaceChunkBuilder]), or 3D near you and flat pictures farther out.
 *
 * Works through the area nearest to you first ([PiecesLeft], in order again as you move), a few chunks at a time ([BATCH] × [BATCH]), so memory use
 * stays the same however big the area, and it waits whenever one of the mods falls behind. The next
 * few 3D pieces ([AHEAD]) are downloaded ([DOWNLOADERS] tiles at a time: BlueMap usually runs on the
 * game server itself) and rebuilt ([BUILDERS] threads, at low priority) while the mods take the one
 * before, in order, on the fill's own thread. None of it runs on the client thread.
 *
 * 3D tiles are held in memory only while their pieces are rebuilt, and a tile a later piece needs as
 * well (the next ring out shares its edge) waits in a folder of its own until that piece has read it:
 * nothing is kept once the fill ends.
 *
 * With memory running short it works on one piece at a time, then waits ([MemoryGuard]); with Worldmap
 * live sync on, the two take turns ([WorkTurns]).
 *
 * What a tile that cannot be downloaded or read covers is tried again a little later ([RETRY_WAITS_MS]),
 * and skipped and counted once it has failed every time. BlueMap restarting part way is
 * waited out ([Outage]), and a mod that can no longer take chunks (Bobby and Distant Horizons close a
 * dimension's storage when you leave it) drops out while the others carry on in the dimension the
 * fill started in.
 */
object TerrainFill {

    /** Sizes offered, in blocks from you to the edge; `0` means the whole BlueMap map. */
    val RADII = listOf(250, 500, 1000, 2000, 4000, 5000, 0)

    /** Default fill radius in blocks. */
    const val DEFAULT_RADIUS = 2000
    var radius = DEFAULT_RADIUS

    /** Radius and chunk budget for the 3D core in [Config.TerrainFillSource.HYBRID] mode. */
    const val HYBRID_3D_RADIUS = 5_000
    const val HYBRID_3D_CHUNK_CAP = 400_000

    private const val BATCH = 4
    private const val DOWNLOADERS = 3
    private val BUILDERS = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 3)

    /** How long leaving waits for a fill to stop, as for live sync. */
    private const val NOTED_WAIT_MS = 500L

    /** Pieces downloaded and rebuilt ahead of the one the mods are taking: enough to keep every thread busy, few enough to hold little memory. */
    private val AHEAD = BUILDERS + 3
    private const val KEPT_TILES = 48

    /** BlueMap's coarsest tiles a fill's size guess reads at most to leave out land BlueMap never drew; past this it counts every 3D tile. */
    private const val MAX_ESTIMATE_READS = 48

    /**
     * BlueMap going quiet part way (a restart, a dropped connection): a tile that gets no answer, or a
     * server error, is asked for again every [RETRY_MS] for up to [OUTAGE_NS]. When at least
     * [OUTAGE_TILES] different tiles, and no tile at all, have come in for that long, BlueMap is taken
     * to be gone and the fill stops, saying to run it again.
     */
    private val OUTAGE_NS = TimeUnit.SECONDS.toNanos(60)
    private const val RETRY_MS = 5_000L
    private const val OUTAGE_TILES = 3
    private const val MAX_TILE_BYTES = 32 * 1024 * 1024
    private const val CHECK_RINGS = 2
    private const val MAX_CHECK_SAMPLES = 12
    private const val LOGGED_FAILURES = 5
    private const val MAX_DECODED_LOWRES = 16
    private const val DEFAULT_HIRES_BYTES = 200_000L
    private const val DEFAULT_SURFACE_BYTES = 64_000L
    private const val PIECE_WAIT_MINUTES = 10L

    /** How long a piece with a tile that failed waits before each new try; after the last it is built without the tile. */
    private val RETRY_WAITS_MS = listOf(30_000L, 60_000L, 120_000L)

    private class CachedSurface(val tile: BlueMapPicture.Tile, val modifiedAtMs: Long)
    private class HiresTileEntry(val tile: ChunkRebuilder.Tile, val hash24: Int, val modifiedAtMs: Long)

    private class Job(
        val session: Session,
        val map: String,
        val dimension: String,
        val centre: ChunkPos,
        val radiusChunks: Int,
        val source: Config.TerrainFillSource,
        val factory: PalettedContainerFactory,
        val registries: net.minecraft.core.RegistryAccess,
        val standingBiome: Holder<Biome>,
        val vanillaColors: (BlockState) -> Int,
        val textureBlocks: TextureBlocks?,
        val minY: Int,
        val height: Int,
        val targets: List<FillTarget>,
    ) {
        @Volatile var cancelled = false
        @Volatile var finished = false
        @Volatile var failed = false
        @Volatile var finding = true
        /** Some land was left out, because the server sends it itself. */
        @Volatile var leftToServer = false
        @Volatile var progressValue = 0f
        @Volatile var totalTiles = 0
        val doneTiles = AtomicInteger()
        val downloadedBytes = AtomicLong()
        @Volatile var estimatedTotalBytes = 0L
        @Volatile var message = Ui.text("skysmapexposer.fill.starting")
        /** Set, with why, once BlueMap has given no tile for [OUTAGE_NS] ([Outage]): the fill stops at its next piece. */
        @Volatile var blueMapGone: String? = null
        val outage = Outage(this)
        val startedAt = System.nanoTime()
        /** Why the fill is waiting, while it waits for memory or for live sync's turn. */
        @Volatile var waitingFor: String? = null
        /** The chunk you were last in, in the fill's dimension: what it works outward from. */
        var aroundX = centre.x()
        var aroundZ = centre.z()
        val sent = LinkedHashMap<String, Int>().also { m -> targets.forEach { m[it.name] = 0 } }
        val progress = FillProgress(targets, Ui.dimensionName(dimension) ?: dimension)
        @Volatile var endedAt = 0L
        @Volatile var thread: Thread? = null
        /** Once what it wrote is on the session's records, and those are handed over to be saved. */
        val noted = java.util.concurrent.CountDownLatch(1)
        @Volatile var blueMap: BlueMap? = null
    }

    @Volatile private var job: Job? = null
    @Volatile private var liveDimension: String? = null
    @Volatile private var livePlayerChunkX = 0
    @Volatile private var livePlayerChunkZ = 0

    val running: Boolean get() = job?.let { !it.finished && !it.cancelled } ?: false

    /** Client thread, each tick. Keeps loaded-chunk awareness fresh so active player areas are never touched. */
    fun tick(client: Minecraft) {
        val level = client.level
        val player = client.player
        if (level == null || player == null) {
            liveDimension = null
            return
        }
        liveDimension = level.dimension().identifier().toString()
        livePlayerChunkX = player.chunkPosition().x()
        livePlayerChunkZ = player.chunkPosition().z()
    }

    /**
     * Whether you have chunk ([cx], [cz]) of [dimension] loaded from the server; yes when that cannot be told. In
     * another dimension none of it is: the fill goes on there with the mods that still take chunks.
     */
    private fun isLoadedNow(dimension: String, cx: Int, cz: Int): Boolean {
        val here = liveDimension ?: return true
        if (here != dimension) return false
        return runCatching {
            val level = Minecraft.getInstance().level ?: return true
            level.dimension().identifier().toString() != dimension || MapExposerClient.hasServersChunk(level, cx, cz)
        }.getOrDefault(true)
    }

    /** Whether live sync may work now: always, except in a running fill's turns ([WorkTurns]). */
    fun syncMayWork(): Boolean {
        val current = job?.takeIf { !it.finished && !it.cancelled } ?: return true
        return !WorkTurns.fills((System.nanoTime() - current.startedAt) / 1_000_000L)
    }

    fun status(): String? {
        val current = job ?: return null
        if (current.finished && System.currentTimeMillis() - current.endedAt > 60_000L) return null
        return current.message
    }

    /** Progress snapshot for the top-of-screen Vanilla bossbar while a forced fill runs. */
    fun bossBarSnapshot(): ProgressBossBar.Snapshot? {
        val current = job ?: return null
        val active = !current.finished && !current.cancelled
        val dim = Ui.dimensionName(current.dimension) ?: current.dimension
        val pct = (current.progressValue.coerceIn(0f, 1f) * 100).toInt()
        val title = when {
            !active -> current.message
            current.finding -> Ui.text("skysmapexposer.bossbar.fill_finding", dim)
            current.waitingFor != null -> current.waitingFor ?: current.message
            else -> {
                val transfer = ProgressBossBar.formatTransfer(current.downloadedBytes.get(), current.estimatedTotalBytes)
                Ui.text("skysmapexposer.bossbar.fill", dim, current.doneTiles.get(), current.totalTiles, transfer, pct)
            }
        }
        return ProgressBossBar.Snapshot(
            title = title,
            fraction = current.progressValue,
            active = active,
            done = current.finished && !current.failed && !current.cancelled,
            failed = current.finished && current.failed,
            endedAt = current.endedAt,
        )
    }

    fun cancel() {
        val current = job ?: return
        current.cancelled = true
        runCatching { current.blueMap?.close() }
        current.thread?.interrupt()
    }

    fun forget() {
        val current = job ?: return
        current.cancelled = true
        runCatching { current.blueMap?.close() }
        current.thread?.interrupt()
        job = null
        // The records are saved and closed next: what it is in the middle of handing over goes on them first.
        runCatching { current.noted.await(NOTED_WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    /**
     * What [check] found of a map: null [problem] when it can be filled from, with the middle size of
     * the tiles tried (one huge build must not make every tile look that big). [keep] only for what
     * BlueMap itself said: BlueMap out of reach is asked again on the next check.
     */
    private class Checked(val problem: String?, val typicalBytes: Long, val gzipped: Boolean = true, val keep: Boolean = true)

    private fun middle(sizes: List<Int>): Long = sizes.sorted()[sizes.size / 2].toLong()

    /** [e] from asking about [map]: BlueMap's own answer that it has nothing usable is [none]; anything else is no answer to go by. */
    private fun failedCheck(map: String, e: Exception, none: Checked): Checked {
        if (e is BlueMap.NoHires || e is BlueMap.ReplyTooBig) {
            Log.info("Terrain fill: BlueMap map '{}' has nothing usable to fill from: {}", map, e.toString())
            return none
        }
        Log.info("Terrain fill: could not ask BlueMap about map '{}': {}", map, e.toString())
        return Checked(Ui.text("skysmapexposer.fill.could_not_ask", map, e.message ?: e.javaClass.simpleName), 0, keep = false)
    }

    private val checked = ConcurrentHashMap<String, Checked>()
    private var checkedFor: Session? = null

    private fun checkedHere(session: Session): MutableMap<String, Checked> {
        if (checkedFor !== session) {
            checked.clear()
            checkedFor = session
        }
        return checked
    }

    fun knownProblem(source: Config.TerrainFillSource = Config.terrainFillSource): String? {
        val session = Session.current ?: return null
        val level = Minecraft.getInstance().level ?: return null
        val map = session.server.markersFor(level.dimension().identifier().toString()) ?: return null
        return checkedHere(session)["$map:${source.name}"]?.problem
    }

    /** Returns why a fill cannot start right now (checking target readiness and closing probe caches), or null. */
    fun cannotStart(): String? {
        whyNot()?.let { return it }
        val level = Minecraft.getInstance().level!!
        val (targets, notes) = FillTarget.ready(level, PalettedContainerFactory.create(level.registryAccess()))
        targets.forEach { runCatching { it.finished() } }
        return if (targets.isEmpty()) Ui.text("skysmapexposer.fill.nothing_fill", notes.joinToString("; ")) else null
    }

    private fun whyNot(): String? {
        if (running) return Ui.text("skysmapexposer.fill.terrain_fill_already_running")
        val level = Minecraft.getInstance().level ?: return Ui.text("skysmapexposer.fill.join_world_first")
        val session = Session.current ?: return Ui.text("skysmapexposer.common.no_bluemap")
        session.server.markersFor(level.dimension().identifier().toString())
            ?: return Ui.text("skysmapexposer.fill.no_bluemap_map_set")
        return noneChosen()
    }

    /** That no mod to fill is installed, or none is switched on; null when one is. */
    private fun noneChosen(): String? = when {
        FillTarget.installed().isEmpty() -> {
            //? if >=26.4 {
            /*Ui.text("skysmapexposer.fill.install_bobby_distant")
            *///?} else {
            Ui.text("skysmapexposer.fill.install_bobby_voxy_distant")
            //?}
        }
        FillTarget.chosen().isEmpty() -> Ui.text("skysmapexposer.fill.switch_on_at_least")
        else -> null
    }

    class Estimate(val text: String)

    /** Checks BlueMap has tiles to fill from, and guesses how much a fill would download, off the client thread. */
    fun check(source: Config.TerrainFillSource = Config.terrainFillSource, done: (problem: String?, estimate: Estimate?) -> Unit) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val player = minecraft.player ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val session = Session.current ?: return done(Ui.text("skysmapexposer.common.no_bluemap"), null)
        val map = session.server.markersFor(level.dimension().identifier().toString())
            ?: return done(Ui.text("skysmapexposer.fill.no_bluemap_map_set"), null)
        noneChosen()?.let { return done(it, null) }
        val chosen = FillTarget.chosen()
        val x = player.blockX
        val z = player.blockZ
        val blocks = radius
        val cacheKey = "$map:${source.name}"
        val known = checkedHere(session)
        background("SkysMapExposer terrain check") {
            val answer = known[cacheKey] ?: when (source) {
                Config.TerrainFillSource.SURFACE -> findSurfaceTiles(session, map, x, z)
                Config.TerrainFillSource.DETAILED_3D, Config.TerrainFillSource.HYBRID -> findHiresTiles(session, map, x, z, blocks)
            }
            val estimate = if (answer.problem != null) null else when (source) {
                Config.TerrainFillSource.SURFACE -> estimateSurface(session, map, x, z, blocks, answer.typicalBytes, chosen)
                Config.TerrainFillSource.DETAILED_3D -> estimate3D(session, map, x, z, blocks, answer.typicalBytes, answer.gzipped, chosen)
                Config.TerrainFillSource.HYBRID -> estimateHybrid(session, map, x, z, blocks, answer.typicalBytes, answer.gzipped, chosen)
            }
            minecraft.execute {
                if (checkedFor === session && answer.keep) known[cacheKey] = answer
                done(answer.problem, estimate)
            }
        }
    }

    /** Starts the fill in the current dimension. Call on the client thread after confirmation. */
    fun start(source: Config.TerrainFillSource = Config.terrainFillSource): String {
        whyNot()?.let { return it }
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level!!
        val player = minecraft.player!!
        val session = Session.current!!
        val dimension = level.dimension().identifier().toString()
        val map = session.server.markersFor(dimension)!!
        val factory = PalettedContainerFactory.create(level.registryAccess())
        val (targets, notes) = FillTarget.ready(level, factory)
        if (targets.isEmpty()) return Ui.text("skysmapexposer.fill.nothing_fill", notes.joinToString("; "))
        val radiusChunks = if (radius == 0) 0 else (radius + 15) / 16
        val textureBlocks = if (source != Config.TerrainFillSource.SURFACE) TextureBlocks.build(minecraft) else null
        val started = Job(
            session = session,
            map = map,
            dimension = dimension,
            centre = player.chunkPosition(),
            radiusChunks = radiusChunks,
            source = source,
            factory = factory,
            registries = level.registryAccess(),
            standingBiome = level.getBiome(player.blockPosition()),
            vanillaColors = VanillaBlockColors.build(minecraft),
            textureBlocks = textureBlocks,
            minY = level.minY,
            height = level.height,
            targets = targets,
        )
        job = started
        started.thread = background("SkysMapExposer terrain fill") { work(started) }
        val areaLabel = if (radius == 0) Ui.text("skysmapexposer.fill.full_map") else "${radius}m"
        return Ui.text("skysmapexposer.fill.started", targets.joinToString(", ") { it.name }, areaLabel)
    }

    private fun findSurfaceTiles(session: Session, map: String, x: Int, z: Int): Checked {
        val noTerrain = Checked(Ui.text("skysmapexposer.fill.bluemap_map_has_no_surface", map), 0)
        return try {
            val layout = session.blueMap.layout(map)
            val cx = Math.floorDiv(x, layout.tileSize)
            val cz = Math.floorDiv(z, layout.tileSize)
            val sizes = ArrayList<Int>()
            for (ring in 0..CHECK_RINGS) {
                for ((dx, dz) in CoarseScan.ring(ring)) {
                    session.blueMap.tile(map, 1, cx + dx, cz + dz)?.let { sizes.add(it.size) }
                    if (sizes.size >= 4) break
                }
                if (sizes.size >= 4) break
            }
            if (sizes.isEmpty() && layout.lodCount > 1) {
                val scan = CoarseScan.scan(layout, x, z, { false }, CoarseScan.fromBlueMap(session.blueMap, map, layout))
                for ((tx, tz) in scan?.finest.orEmpty().take(4)) {
                    session.blueMap.tile(map, 1, tx, tz)?.let { sizes.add(it.size) }
                }
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, middle(sizes))
        } catch (e: Exception) {
            failedCheck(map, e, noTerrain)
        }
    }

    private fun findHiresTiles(session: Session, map: String, x: Int, z: Int, blocks: Int): Checked {
        val noTerrain = Checked(Ui.text("skysmapexposer.fill.bluemap_map_has_no", map), 0)
        return try {
            val layout = session.blueMap.hiresLayout(map)
            val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
            val sampleRadius = if (blocks == 0) HYBRID_3D_RADIUS else blocks
            val surfaceSample = lowres?.let { discoverSurfaceTiles(session.blueMap, map, it, x, z, sampleRadius) }?.tiles
            val candidates = ArrayList<Pair<Int, Int>>()
            if (!surfaceSample.isNullOrEmpty()) {
                val list = surfaceSample.sortedBy { (lx, lz) -> abs(lx * lowres.tileSize - x) + abs(lz * lowres.tileSize - z) }
                val step = max(1, list.size / MAX_CHECK_SAMPLES)
                var i = 0
                while (i < list.size && candidates.size < MAX_CHECK_SAMPLES) {
                    val (lx, lz) = list[i]
                    val bx = lx * lowres.tileSize + lowres.tileSize / 2
                    val bz = lz * lowres.tileSize + lowres.tileSize / 2
                    candidates += layout.tileX(bx) to layout.tileZ(bz)
                    i += step
                }
            }
            // Those around you too, should none of the spread ones have a 3D tile.
            val cx = layout.tileX(x)
            val cz = layout.tileZ(z)
            val around = (0..CHECK_RINGS).flatMap { CoarseScan.ring(it) }.map { (dx, dz) -> (cx + dx) to (cz + dz) }
            val sizes = ArrayList<Int>()
            var gzipCount = 0
            for ((i, at) in (candidates + around).withIndex()) {
                if (sizes.size >= MAX_CHECK_SAMPLES || (i >= candidates.size && sizes.isNotEmpty())) break
                val bytes = session.blueMap.hiresTile(map, at.first, at.second) ?: continue
                sizes.add(bytes.size)
                if (isGzip(bytes)) gzipCount++
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, middle(sizes), gzipped = gzipCount > 0)
        } catch (e: Exception) {
            failedCheck(map, e, noTerrain)
        }
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

    /**
     * Surface tile discovery shared by [TerrainFill] and [VoxyLiveSync]: uses [CoarseScan] when multiple LODs exist, and consistently falls
     * back to a bounded [HYBRID_3D_RADIUS] grid when `lodCount <= 1` or the scan returns empty.
     */
    internal fun discoverSurfaceTiles(
        blueMap: BlueMap,
        map: String,
        layout: BlueMap.MapLayout,
        x: Int,
        z: Int,
        blocks: Int,
        coarsest: (Int, Int) -> BitSet? = CoarseScan.fromBlueMap(blueMap, map, layout),
        cancelled: () -> Boolean = { false },
    ): SurfaceDiscovery {
        if (layout.lodCount > 1) {
            val scan = if (blocks == 0) {
                CoarseScan.scan(layout, x, z, cancelled, coarsest)
            } else {
                CoarseScan.over(layout, x - blocks, z - blocks, x + blocks, z + blocks, cancelled, coarsest)
            }
            if (scan != null && scan.finest.isNotEmpty()) {
                val tiles = if (blocks == 0) {
                    scan.finest
                } else {
                    scan.finest.filterTo(HashSet()) { (tx, tz) ->
                        val minX = tx * layout.tileSize
                        val maxX = minX + layout.tileSize - 1
                        val minZ = tz * layout.tileSize
                        val maxZ = minZ + layout.tileSize - 1
                        maxX >= x - blocks && minX <= x + blocks && maxZ >= z - blocks && minZ <= z + blocks
                    }
                }
                return SurfaceDiscovery(tiles, limited = scan.limited, usedFallbackRadius = false)
            }
        }
        val span = if (blocks == 0) HYBRID_3D_RADIUS else blocks
        val minTx = Math.floorDiv(x - span, layout.tileSize)
        val maxTx = Math.floorDiv(x + span, layout.tileSize)
        val minTz = Math.floorDiv(z - span, layout.tileSize)
        val maxTz = Math.floorDiv(z + span, layout.tileSize)
        val fallback = HashSet<Pair<Int, Int>>()
        for (tx in minTx..maxTx) for (tz in minTz..maxTz) fallback += tx to tz
        return SurfaceDiscovery(fallback, limited = blocks == 0, usedFallbackRadius = blocks == 0)
    }

    /** [CoarseScan.fromBlueMap], each tile read once: the estimate looks at the same few twice. */
    private fun coarsestOnce(session: Session, map: String, layout: BlueMap.MapLayout): (Int, Int) -> BitSet? {
        val fetch = CoarseScan.fromBlueMap(session.blueMap, map, layout)
        val read = HashMap<Pair<Int, Int>, BitSet?>()
        return { tx, tz -> val key = tx to tz; if (key in read) read[key] else fetch(tx, tz).also { read[key] = it } }
    }

    /** The surface tiles a guess counts under; null when BlueMap could not say, so everything counts rather than the check left hanging. */
    private fun discoverForEstimate(
        session: Session, map: String, layout: BlueMap.MapLayout?, x: Int, z: Int, blocks: Int, coarsest: ((Int, Int) -> BitSet?)?,
    ): SurfaceDiscovery? {
        if (layout == null || coarsest == null) return null
        return runCatching { discoverSurfaceTiles(session.blueMap, map, layout, x, z, blocks, coarsest) }.getOrNull()
    }

    private fun areaConfirmLine(blocks: Int, download: String, warning: String, extra: String = ""): String =
        if (blocks == 0) Ui.text("skysmapexposer.fill.confirm_full", download, warning) + extra
        else Ui.text("skysmapexposer.fill.confirm", blocks, download, warning) + extra

    private fun fallbackNote(discovery: SurfaceDiscovery?): String = when {
        discovery == null -> ""
        discovery.usedFallbackRadius -> " " + Ui.text("skysmapexposer.fill.full_fallback_note", HYBRID_3D_RADIUS)
        discovery.limited -> " " + Ui.text("skysmapexposer.fill.scan_limited_note")
        else -> ""
    }

    private fun estimateSurface(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        typicalBytes: Long,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val layout = runCatching { session.blueMap.layout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val discovery = discoverForEstimate(session, map, layout, x, z, blocks, CoarseScan.fromBlueMap(session.blueMap, map, layout))
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val size = discovery.tiles.size * typicalBytes
        val download = if (discovery.tiles.isEmpty()) Ui.text("skysmapexposer.fill.no_rendered_tiles_there")
        else Ui.text("skysmapexposer.fill.about_surface_tiles", discovery.tiles.size, SharedTerrain.size(size))
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery)))
    }

    private fun countHiresTiles(
        hires: BlueMap.HiresLayout,
        lowres: BlueMap.MapLayout?,
        renderedTiles: Set<Pair<Int, Int>>?,
        x: Int,
        z: Int,
        blocks: Int,
        coarsest: ((Int, Int) -> BitSet?)?,
    ): Int {
        if (lowres != null && renderedTiles != null) {
            val coveredHires = HashSet<Pair<Int, Int>>()
            val minBx = if (blocks == 0) Int.MIN_VALUE else x - blocks
            val maxBx = if (blocks == 0) Int.MAX_VALUE else x + blocks
            val minBz = if (blocks == 0) Int.MIN_VALUE else z - blocks
            val maxBz = if (blocks == 0) Int.MAX_VALUE else z + blocks
            for ((lx, lz) in renderedTiles) {
                val tx0 = maxOf(lx * lowres.tileSize, minBx)
                val tx1 = minOf((lx + 1) * lowres.tileSize - 1, maxBx)
                val tz0 = maxOf(lz * lowres.tileSize, minBz)
                val tz1 = minOf((lz + 1) * lowres.tileSize - 1, maxBz)
                if (tx0 > tx1 || tz0 > tz1) continue
                for (hx in hires.tileX(tx0)..hires.tileX(tx1)) {
                    for (hz in hires.tileZ(tz0)..hires.tileZ(tz1)) coveredHires.add(hx to hz)
                }
            }
            // Only 3D tiles over land BlueMap drew, off its coarsest pixels (about 25 blocks each), not all of any
            // 500-block tile with land in it. Everything counts if that would take too many downloads or fails.
            if (blocks == 0 || coarsest == null) return coveredHires.size
            if (Squares(x - blocks, z - blocks, x + blocks, z + blocks, lowres.tileBlocks(lowres.lodCount)).count > MAX_ESTIMATE_READS) return coveredHires.size
            val edge = hires.tileSize
            val drawn = runCatching { CoarseScan.coverage(lowres, x - blocks - edge, z - blocks - edge, x + blocks + edge, z + blocks + edge, coarsest) }.getOrNull()
                ?: return coveredHires.size
            return coveredHires.count { (hx, hz) ->
                val left = hires.blockX(hx)
                val top = hires.blockZ(hz)
                drawn.any(left, top, left + edge - 1, top + edge - 1)
            }
        }
        val span = if (blocks == 0) HYBRID_3D_RADIUS else blocks
        return (hires.tileX(x + span) - hires.tileX(x - span) + 1) * (hires.tileZ(z + span) - hires.tileZ(z - span) + 1)
    }

    private fun estimate3D(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        typicalBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val coarsest = lowres?.let { coarsestOnce(session, map, it) }
        val discovery = discoverForEstimate(session, map, lowres, x, z, blocks, coarsest)
        val count = countHiresTiles(hires, lowres, discovery?.tiles, x, z, blocks, coarsest)
        val size = count * typicalBytes
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.plural("skysmapexposer.fill.about_tiles", count, SharedTerrain.size(size)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery)))
    }

    private fun estimateHybrid(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        typicalHiresBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val coarsest = lowres?.let { coarsestOnce(session, map, it) }
        val discovery = discoverForEstimate(session, map, lowres, x, z, blocks, coarsest)
        val radius3d = if (blocks == 0) HYBRID_3D_RADIUS else minOf(blocks, HYBRID_3D_RADIUS)
        val count3d = countHiresTiles(hires, lowres, discovery?.tiles, x, z, radius3d, coarsest)
        val outerSurface = if (lowres != null && discovery != null && (blocks == 0 || blocks > HYBRID_3D_RADIUS)) {
            discovery.tiles.count { (lx, lz) ->
                abs(lx * lowres.tileSize + lowres.tileSize / 2 - x) > HYBRID_3D_RADIUS ||
                    abs(lz * lowres.tileSize + lowres.tileSize / 2 - z) > HYBRID_3D_RADIUS
            }
        } else 0
        val size = count3d * typicalHiresBytes + outerSurface * DEFAULT_SURFACE_BYTES
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.text("skysmapexposer.fill.about_hybrid", count3d, outerSurface, SharedTerrain.size(size)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery)))
    }

    // ---- worker execution ----

    private fun work(job: Job) {
        val blueMap = BlueMap(job.session.server.url)
        job.blueMap = blueMap
        val downloads = Executors.newFixedThreadPool(DOWNLOADERS, daemonThreads("SkysMapExposer terrain tiles"))
        val builders = Executors.newFixedThreadPool(BUILDERS) { task ->
            Thread(task, "SkysMapExposer terrain rebuild").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
        try {
            when (job.source) {
                Config.TerrainFillSource.SURFACE -> workSurface(job, blueMap, downloads)
                Config.TerrainFillSource.DETAILED_3D -> workDetailed3D(job, blueMap, downloads, builders)
                Config.TerrainFillSource.HYBRID -> workHybrid(job, blueMap, downloads, builders)
            }
            if (!job.cancelled) job.progressValue = 1f
        } catch (e: Throwable) {
            if (job.cancelled) {
                job.failed = true
                job.message = Ui.text("skysmapexposer.fill.stopped_summary", summary(job))
                Log.info("Terrain fill stopped on leaving: {}", summary(job))
            } else {
                job.failed = true
                val why = job.blueMapGone?.let { Ui.text("skysmapexposer.fill.bluemap_stopped_answering", it) } ?: e.message ?: e.javaClass.simpleName
                job.message = Ui.text("skysmapexposer.fill.failed", why)
                Log.error("Terrain fill failed", e)
            }
        } finally {
            // A failure ends it as a stop does (its message is already set): the rebuilding threads
            // stop waiting on downloads that will never come, and prepare nothing more for the mods.
            job.cancelled = true
            // A stop interrupts this thread; cleared, or the saving and waiting below would fail at once.
            Thread.interrupted()
            runCatching { job.session.saveVoxySync() }
            runCatching { job.session.saveCopies() }
            job.noted.countDown()
            // Live sync looks at it soon, as it can only find changes in ground it has on record.
            if (Config.farLiveSync) job.session.flatRecord.checkedAt.remove(job.dimension)
            // Stopped too, so the last batch shows ([BobbyTarget.afterBatch]).
            job.progress.active.toList().forEach { runCatching { it.afterBatch(last = true) } }
            job.progress.all.forEach { runCatching { it.finished() } }
            downloads.shutdownNow()
            builders.shutdownNow()
            runCatching { blueMap.close() }
            job.blueMap = null
            // Nothing of the tiles is kept past the fill, finished, stopped or failed: once the
            // downloads still under way have stopped (they write no spare once cancelled).
            runCatching { downloads.awaitTermination(10, TimeUnit.SECONDS) }
            deleteFolder(sparesOf(job.session))
            job.endedAt = System.currentTimeMillis()
            job.finished = true
        }
    }

    /**
     * Asks BlueMap for tiles, waiting out a restart or a dropped connection ([OUTAGE_NS]). One or two
     * tiles that keep failing are no outage (the fill waits behind them, so no other comes in
     * meanwhile): they give up on their own. Shared by the downloads of 3D and surface tiles.
     */
    private class Outage(private val job: Job) {
        /** When tiles began failing one after another; 0 while they come in. */
        private val failingSince = AtomicLong(0)
        private val failing = ConcurrentHashMap.newKeySet<Long>()

        fun <T> ask(tile: Long, fetch: () -> T): T {
            var mine = 0L
            while (true) {
                try {
                    return fetch().also {
                        failingSince.set(0)
                        failing.clear()
                    }
                } catch (e: IOException) {
                    // An answer, not silence: too big, or refused (4xx) as every try would be.
                    if (e is BlueMap.ReplyTooBig || (e is BlueMap.HttpStatus && e.status < 500) || job.cancelled) throw e
                    val now = System.nanoTime()
                    failingSince.compareAndSet(0, now)
                    failing += tile
                    if (mine == 0L) mine = now
                    val since = failingSince.get()
                    if (since != 0L && now - since > OUTAGE_NS && failing.size >= OUTAGE_TILES) {
                        if (job.blueMapGone == null) job.blueMapGone = e.message ?: e.javaClass.simpleName
                        throw e
                    }
                    if (now - mine > OUTAGE_NS) throw e
                    Thread.sleep(RETRY_MS)
                }
            }
        }
    }

    /** Counts a piece's tiles, and ends the fill if BlueMap has gone or every tile so far failed ([allFailed] says so). */
    private fun checkBatch(job: Job, asked: Int, failed: List<String>, again: Boolean, allFailed: (String?) -> String) {
        job.progress.batch(asked, failed, again)
        job.blueMapGone?.let { throw IOException(Ui.text("skysmapexposer.fill.bluemap_stopped_answering", it)) }
        if (job.progress.hopeless) throw IOException(allFailed(job.progress.firstReasons().firstOrNull()))
    }

    /** Why the fill should start nothing new just now: memory is low, or it is live sync's turn; null when it can go on. */
    private fun holdUp(): String? = when {
        MemoryGuard.game.low -> Ui.text("skysmapexposer.memory.fill_paused")
        VoxyLiveSync.wantsTurn && syncMayWork() -> Ui.text("skysmapexposer.fill.live_syncs_turn")
        else -> null
    }

    /** Waits out [holdUp], saying why. */
    private fun waitForRoom(job: Job) {
        var why = holdUp() ?: return
        while (!job.cancelled) {
            job.waitingFor = why
            job.message = why
            Thread.sleep(250)
            why = holdUp() ?: break
        }
        job.waitingFor = null
        updateFillMessage(job)
    }

    /** The next piece to do: one whose new try is due, else the nearest to you left. */
    private fun nextPiece(job: Job, left: PiecesLeft, retries: RetryLater<Pair<Int, Int>>): Pair<Int, Int>? {
        if (liveDimension == job.dimension) {
            job.aroundX = livePlayerChunkX
            job.aroundZ = livePlayerChunkZ
        }
        return retries.next(System.currentTimeMillis()) ?: left.next(job.aroundX, job.aroundZ)
    }

    /** Nothing left but pieces waiting for another try: a moment's wait, saying so; false when none is waiting. */
    private fun waitForRetries(job: Job, retries: RetryLater<Pair<Int, Int>>): Boolean {
        val waiting = retries.waiting
        if (waiting == 0) return false
        job.message = Ui.plural("skysmapexposer.fill.trying_again", waiting)
        Thread.sleep(500)
        return true
    }

    /** Before each piece: waits while memory is low or a mod is behind, and stops before the drive is full, as the mods and the spare tiles write to it. */
    private fun beforePiece(job: Job) {
        waitForRoom(job)
        waitWhileBusy(job)
        if (job.cancelled) return
        DownloadCheck.room(job.session.folder).first?.let { free ->
            if (DownloadCheck.noRoom(0, free)) throw IOException(Ui.text("skysmapexposer.download.drive_nearly_full", SharedTerrain.size(free)))
        }
    }

    /** Where a fill keeps the tiles a later piece still needs, while it runs: [session]'s `fill-tiles` folder. */
    private fun sparesOf(session: Session): Path = session.folder.resolve("fill-tiles")

    /**
     * Deletes the 3D tiles earlier versions kept on disk for a week, in [session]'s `hires` folder
     * (up to tens of GB, as they were kept unpacked): once as the session starts, on its cache thread ([Session]).
     */
    fun clearOldCache(session: Session) {
        // First: a fill cut short by the game closing leaves its spare tiles. Not while a fill runs (a
        // session restarted by `reload` or saved settings, with the fill going on): it wipes them itself
        // as it starts. One may start while the old week's tiles below are deleted.
        if (!running) deleteFolder(sparesOf(session))
        deleteFolder(session.folder.resolve("hires"))
    }

    /** Deletes [folder] and everything in it, if it is there; a file that will not go is left, and nothing throws. */
    private fun deleteFolder(folder: Path) {
        runCatching { SafeFiles.deleteTree(folder, skipFailures = true) }
    }

    private fun workSurface(job: Job, blueMap: BlueMap, downloads: ExecutorService) {
        val layout = blueMap.layout(job.map)
        val discovery = discoverSurfaceTiles(blueMap, job.map, layout, job.centre.minBlockX + 8, job.centre.minBlockZ + 8, job.radiusChunks * 16) { job.cancelled }
        val pieces = buildPiecesFromTiles(discovery.tiles, layout.tileSize, job.centre, job.radiusChunks)
        val pieceTiles = pieces.map { pieceSurfaceTiles(it, layout.tileSize, discovery.tiles, job.centre, job.radiusChunks).toSet() }
        val (_, seedSurface) = seedAverages(job)
        val tracker = TransferTracker(job, emptyList(), pieceTiles, 0L, seedSurface)
        val counts = Counts()
        runSurfacePieces(job, blueMap, downloads, layout, discovery.tiles, pieces, pieceTiles, counts, tracker, FlatBefore(job, blueMap, layout.tileSize, discovery.tiles))
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = false)
    }

    private fun workDetailed3D(job: Job, blueMap: BlueMap, downloads: ExecutorService, builders: ExecutorService) {
        val hires = blueMap.hiresLayout(job.map)
        val textures = ChunkRebuilder.Textures(blueMap.textures(job.map))
        val lowres = runCatching { blueMap.layout(job.map) }.getOrNull()
        val discovery = lowres?.let { discoverSurfaceTiles(blueMap, job.map, it, job.centre.minBlockX + 8, job.centre.minBlockZ + 8, job.radiusChunks * 16) { job.cancelled } }
        val flatBefore = if (lowres != null && discovery != null) FlatBefore(job, blueMap, lowres.tileSize, discovery.tiles) else null
        val pieces = buildHiresPieces(hires, lowres, discovery?.tiles, job.centre, job.radiusChunks)
        val pieceTiles = pieces.map { pieceHiresTiles(it, hires, job.centre, job.radiusChunks).toSet() }
        val (seedHires, _) = seedAverages(job)
        val tracker = TransferTracker(job, pieceTiles, emptyList(), seedHires, 0L)
        val counts = Counts()
        runHiresPieces(job, blueMap, downloads, builders, hires, textures, pieces, pieceTiles, counts, tracker, flatBefore, chunkCap = Int.MAX_VALUE)
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = true)
    }

    private fun workHybrid(job: Job, blueMap: BlueMap, downloads: ExecutorService, builders: ExecutorService) {
        val hires = blueMap.hiresLayout(job.map)
        val textures = ChunkRebuilder.Textures(blueMap.textures(job.map))
        val lowres = blueMap.layout(job.map)
        val radiusBlocks = job.radiusChunks * 16
        val discovery = discoverSurfaceTiles(blueMap, job.map, lowres, job.centre.minBlockX + 8, job.centre.minBlockZ + 8, radiusBlocks) { job.cancelled }
        val flatBefore = FlatBefore(job, blueMap, lowres.tileSize, discovery.tiles)
        val radius3dChunks = if (job.radiusChunks == 0) HYBRID_3D_RADIUS / 16 else minOf(job.radiusChunks, HYBRID_3D_RADIUS / 16)
        val hiresPieces = buildHiresPieces(hires, lowres, discovery.tiles, job.centre, radius3dChunks)
        val surfacePieces = if (job.radiusChunks == 0 || radiusBlocks > HYBRID_3D_RADIUS) {
            buildPiecesFromTiles(discovery.tiles, lowres.tileSize, job.centre, job.radiusChunks).filter { (bx, bz) ->
                abs(bx * BATCH + BATCH / 2 - job.centre.x()) > radius3dChunks ||
                    abs(bz * BATCH + BATCH / 2 - job.centre.z()) > radius3dChunks
            }
        } else emptyList()
        val hiresPieceTiles = hiresPieces.map { pieceHiresTiles(it, hires, job.centre, radius3dChunks).toSet() }
        val surfacePieceTiles = surfacePieces.map { pieceSurfaceTiles(it, lowres.tileSize, discovery.tiles, job.centre, job.radiusChunks).toSet() }
        val (seedHires, seedSurface) = seedAverages(job)
        val tracker = TransferTracker(job, hiresPieceTiles, surfacePieceTiles, seedHires, seedSurface)
        val counts = Counts()
        runHiresPieces(
            job, blueMap, downloads, builders, hires, textures, hiresPieces, hiresPieceTiles, counts, tracker, flatBefore,
            chunkCap = HYBRID_3D_CHUNK_CAP,
        )
        if (!job.cancelled && job.progress.active.isNotEmpty() && surfacePieces.isNotEmpty()) {
            runSurfacePieces(job, blueMap, downloads, lowres, discovery.tiles, surfacePieces, surfacePieceTiles, counts, tracker, flatBefore)
        }
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = hiresPieces.isNotEmpty())
    }

    /**
     * Puts what the flat tiles look like on the records of the mods live sync can keep up to date ([LiveCopy.flat]), before ground
     * is filled under them: only then does a change made during the fill, or before live sync first looks, stand out later.
     * Kept whether live sync is on or not. On the fill's own thread.
     */
    private class FlatBefore(private val job: Job, private val blueMap: BlueMap, private val tileSize: Int, private val rendered: Set<Pair<Int, Int>>) {
        private val copies = job.targets.filterIsInstance<LiveCopy>().filter { it.unfit() == null }

        /** What each tile was last put on record as, this fill. */
        private val done = HashMap<Pair<Int, Int>, Int>()

        /** Before the 3D tiles under [chunks] are downloaded. One that cannot be had stays off the record: all of its ground is looked at then. */
        fun download(chunks: List<ChunkPos>) {
            if (copies.isEmpty()) return
            for (at in tilesOver(chunks)) {
                if (at in done || at !in rendered || job.cancelled) continue
                done[at] = 0
                try {
                    val asked = System.currentTimeMillis()
                    val reply = job.outage.ask(packXZ(at.first, at.second)) { blueMap.fetchTile(job.map, 1, at.first, at.second, revalidate = true) }
                    if (reply is BlueMap.TileReply.Image) put(at, BlueMapPicture.decode(at.first, at.second, tileSize, reply.bytes), asked)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    Log.warn("Terrain fill: BlueMap surface tile {} is not on record for live sync: {}", at, e.toString())
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                }
            }
        }

        /** Before [chunks] built from the flat tiles themselves are handed over. */
        fun use(chunks: List<ChunkPos>, tile: (Int, Int) -> BlueMapPicture.Tile?) {
            if (copies.isEmpty()) return
            for (at in tilesOver(chunks)) tile(at.first, at.second)?.let { put(at, it, System.currentTimeMillis()) }
        }

        private fun put(at: Pair<Int, Int>, tile: BlueMapPicture.Tile, seenAt: Long) {
            val hashes = FlatRecord.hashes(tile)
            // The same again: what was filled under it since is no older ground.
            if (done.put(at, hashes.contentHashCode()) == hashes.contentHashCode()) return
            for (copy in copies) {
                val ours by lazy { oursUnder(copy, at) }
                copy.flat.beforeFill(job.dimension, at.first, at.second, hashes, seenAt) { cell ->
                    ours?.let { known -> CopySync.chunksIn(at.first, at.second, tileSize, cell).any { it in known } } ?: true
                }
            }
        }

        /** What was filled there before, or null when the mod cannot say: then all of it may be. */
        private fun oursUnder(copy: LiveCopy, at: Pair<Int, Int>): Set<ChunkPos>? = try {
            copy.ours((0 until FlatRecord.cells(tileSize)).flatMap { CopySync.chunksIn(at.first, at.second, tileSize, it) }.distinct())
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            null
        }

        private fun tilesOver(chunks: List<ChunkPos>): List<Pair<Int, Int>> = if (chunks.isEmpty()) emptyList() else BlueMapPicture.tilesOver(
            chunks.minOf { it.minBlockX }, chunks.minOf { it.minBlockZ }, chunks.maxOf { it.maxBlockX }, chunks.maxOf { it.maxBlockZ }, tileSize,
        )
    }

    /** A piece of the area on its way: what is to be built of it, and the rebuild under way. */
    private class Pending(val piece: Pair<Int, Int>, val lastTry: Boolean, val plan: PiecePlan, val pieceTiles: Set<Pair<Int, Int>>, val built: Future<Built>)

    /** A rebuilt piece: its chunks with what each mod made of them, their hashes for Voxy, and its tiles' fate. */
    private class Built(
        val chunks: List<BuiltChunk>,
        val prepared: Map<ChunkPos, Map<FillTarget, Any?>>,
        val hashes: Map<ChunkPos, Int>,
        val empty: Int,
        val asked: Int,
        val found: Int,
        val failed: List<String>,
        /** How many of [failed] failed for want of memory, not through any fault of the tile. */
        val ranOut: Int = 0,
    )

    /**
     * A fill's 3D tiles: each downloaded once, shared by the pieces side by side, and kept in a folder
     * ([sparesOf]) only while a piece not yet started still needs it. [get], [starting] and [lastUsed]
     * on the fill's own thread.
     */
    private class HiresTiles(
        private val job: Job,
        private val blueMap: BlueMap,
        private val layout: BlueMap.HiresLayout,
        private val downloads: ExecutorService,
        private val tracker: TransferTracker,
        pieces: List<Set<Pair<Int, Int>>>,
    ) {
        private val shared = SharedTiles<HiresTileEntry?>(KEPT_TILES)
        private val spare = sparesOf(job.session)

        /** How many pieces not yet started read each tile. */
        private val later = ConcurrentHashMap<Long, Int>()

        /** When BlueMap last changed each tile kept in [spare]. */
        private val modified = ConcurrentHashMap<Long, Long>()

        init {
            for (tiles in pieces) for ((tx, tz) in tiles) later.merge(packXZ(tx, tz), 1, Int::plus)
            deleteFolder(spare)
        }

        private fun file(key: Long): Path = spare.resolve("${(key shr 32).toInt()}_${key.toInt()}.prbm")

        fun get(tx: Int, tz: Int): CompletableFuture<HiresTileEntry?> {
            val key = packXZ(tx, tz)
            return shared.get(key) { CompletableFuture.supplyAsync({ read(key, tx, tz) }, downloads) }
        }

        private fun read(key: Long, tx: Int, tz: Int): HiresTileEntry? {
            val file = file(key)
            val saved = if (modified.containsKey(key)) runCatching { Files.readAllBytes(file) }.getOrNull() else null
            var modifiedAt = modified[key] ?: 0L
            val bytes = saved ?: (job.outage.ask(key) { blueMap.fetchHires(job.map, tx, tz) } as? BlueMap.TileReply.Image)?.let {
                modifiedAt = it.modifiedAtMs
                it.bytes
            }
            if (saved == null) tracker.recordHires(tx to tz, bytes?.size?.toLong() ?: 0L)
            // Read first, so a tile that does not read is never kept to be read again.
            val faces = bytes?.let { HiresTile.read(BlueMap.gunzipIfNeeded(it, MAX_TILE_BYTES)) }
            if ((later[key] ?: 0) > 0) {
                if (saved == null && bytes != null && !job.cancelled) runCatching {
                    Files.createDirectories(spare)
                    SafeFiles.write(file, bytes)
                    modified[key] = modifiedAt
                }
            } else if (saved != null) {
                runCatching { Files.deleteIfExists(file) }
            }
            if (bytes == null || faces == null) return null
            return HiresTileEntry(ChunkRebuilder.Tile(faces, layout.blockX(tx), layout.blockZ(tz)), VoxySyncIndex.bytesHash24(bytes), modifiedAt)
        }

        /** A piece starting no longer waits for its [tiles]; returns those no later piece reads, for [lastUsed]. */
        fun starting(tiles: Set<Pair<Int, Int>>): List<Long> =
            tiles.map { (tx, tz) -> packXZ(tx, tz) }.filter { key -> later.merge(key, -1, Int::plus)!! <= 0 }

        /** Lets go of the tiles held in memory; what a later piece needs is on disk. */
        fun release() = shared.release()

        /** After the piece has asked for its own: [keys] with no fetch under way go now; a fetch still under way deletes its file itself. */
        fun lastUsed(keys: List<Long>) {
            for (key in keys) if (shared.peek(key)?.isDone != false) runCatching { Files.deleteIfExists(file(key)) }
        }
    }

    private fun runHiresPieces(
        job: Job,
        blueMap: BlueMap,
        downloads: ExecutorService,
        builders: ExecutorService,
        layout: BlueMap.HiresLayout,
        textures: ChunkRebuilder.Textures,
        pieces: List<Pair<Int, Int>>,
        pieceTilesList: List<Set<Pair<Int, Int>>>,
        counts: Counts,
        tracker: TransferTracker,
        flatBefore: FlatBefore?,
        chunkCap: Int,
    ) {
        val tb = job.textureBlocks ?: return
        val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
        // One rebuilder for each rebuilding thread: each keeps its own working space.
        val rebuilders = ThreadLocal.withInitial { ChunkRebuilder(tb, biomes, job.factory, job.minY, job.height, filterDeepCaves = true) }
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress
        val tiles = HiresTiles(job, blueMap, layout, downloads, tracker, pieceTilesList)
        val loggedFailures = AtomicInteger()
        val pending = ArrayDeque<Pending>()
        val tilesOf = pieces.zip(pieceTilesList).toMap()
        val left = PiecesLeft(pieces, job.aroundX, job.aroundZ, ::orderPiecesByDistance)
        val retries = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)

        // Hands a rebuilt piece to the mods, in order, here on the fill's own thread.
        fun finish(piece: Pending) {
            val built = try {
                awaitPiece(job, piece.built) ?: return
            } catch (e: OutOfMemoryError) {
                MemoryGuard.game.ranOut()
                Built(emptyList(), emptyMap(), emptyMap(), 0, 1, 0, listOf(e.toString()), ranOut = 1)
            }
            val again = built.failed.isNotEmpty() && retries.failed(piece.piece, System.currentTimeMillis())
            if (!again) retries.done(piece.piece)
            counts.asked += built.asked
            counts.found += built.found
            // Short of memory says nothing against the tiles, so it does not count towards giving up on them all.
            val fault = if (again) built.ranOut else 0
            checkBatch(job, built.asked - fault, built.failed.drop(fault), again) { Ui.text("skysmapexposer.fill.every_bluemap_3d_tile", it) }
            counts.empty += built.empty
            deliverChunks(job, built.chunks, piece.plan, emptySection, is3d = true, prepared = built.prepared) { pos -> built.hashes[pos] ?: 1 }
            counts.built += built.chunks.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            if (!again) tracker.finishHiresPiece(piece.pieceTiles)
            updateFillMessage(job)
        }

        while (!job.cancelled && progress.active.isNotEmpty()) {
            // Never more than a few pieces ahead of what the mods have taken, one with memory running
            // short; and none while one is behind.
            val short = MemoryGuard.game.level != MemoryGuard.Level.FINE
            while (pending.size >= (if (short) 1 else AHEAD)) finish(pending.removeFirst())
            // Nothing is held in memory through a wait.
            if (holdUp() != null) while (pending.isNotEmpty() && !job.cancelled) finish(pending.removeFirst())
            if (short) tiles.release()
            beforePiece(job)
            if (job.cancelled || job.session.voxySyncIndex.countHires3d(job.dimension) >= chunkCap) break
            val piece = nextPiece(job, left, retries)
            if (piece == null) {
                if (pending.isNotEmpty()) finish(pending.removeFirst()) else if (!waitForRetries(job, retries)) break
                continue
            }
            val pieceTiles = tilesOf.getValue(piece)
            val lastTry = retries.lastTry(piece)
            val done = if (retries.again(piece)) emptyList() else tiles.starting(pieceTiles)
            val plan = collectPieceChunks(piece, job, targetHires3d = true, allowQualityDowngrade = false, nowMs = System.currentTimeMillis())
            if (plan.chunks.isEmpty()) {
                tiles.lastUsed(done)
                retries.done(piece)
                tracker.finishHiresPiece(pieceTiles)
                updateFillMessage(job)
                continue
            }
            flatBefore?.download(plan.chunks)
            val needed = LinkedHashSet<Pair<Int, Int>>()
            for (pos in plan.chunks) needed += tilesUnder(pos, layout)
            val fetches = needed.map { it to tiles.get(it.first, it.second) }
            tiles.lastUsed(done)
            // Rebuilt on a rebuilding thread once its tiles are in; the mods' own forms made there too.
            val rebuild = CompletableFuture.supplyAsync({ rebuild(job, plan, layout, fetches, rebuilders.get(), textures, loggedFailures, lastTry) }, builders)
            pending.addLast(Pending(piece, lastTry, plan, pieceTiles, rebuild))
        }
        while (pending.isNotEmpty() && !job.cancelled) finish(pending.removeFirst())
        waitWhileBusy(job)
    }

    /** What came of [piece], waited for a little at a time, so a stop is heard at once; null when stopped. */
    private fun awaitPiece(job: Job, piece: Future<Built>): Built? {
        val giveUp = System.nanoTime() + TimeUnit.MINUTES.toNanos(PIECE_WAIT_MINUTES)
        while (!job.cancelled) {
            try {
                return piece.get(250, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                if (System.nanoTime() > giveUp) throw IOException("a piece of the fill took over $PIECE_WAIT_MINUTES minutes")
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
        return null
    }

    private fun tilesUnder(pos: ChunkPos, layout: BlueMap.HiresLayout): List<Pair<Int, Int>> = buildList {
        for (tx in layout.tileX(pos.minBlockX)..layout.tileX(pos.maxBlockX)) {
            for (tz in layout.tileZ(pos.minBlockZ)..layout.tileZ(pos.maxBlockZ)) add(tx to tz)
        }
    }

    /** Rebuilds [plan]'s chunks from [fetches], once they are in, leaving out of it what Voxy should not take. Rebuilding thread. */
    private fun rebuild(
        job: Job,
        plan: PiecePlan,
        layout: BlueMap.HiresLayout,
        fetches: List<Pair<Pair<Int, Int>, CompletableFuture<HiresTileEntry?>>>,
        rebuilder: ChunkRebuilder,
        textures: ChunkRebuilder.Textures,
        loggedFailures: AtomicInteger,
        lastTry: Boolean,
    ): Built {
        val loaded = HashMap<Pair<Int, Int>, HiresTileEntry>(fetches.size)
        val failedCoords = HashSet<Pair<Int, Int>>()
        val errors = ArrayList<String>()
        var ranOut = 0
        for ((coord, fetch) in fetches) {
            if (job.cancelled) return Built(emptyList(), emptyMap(), emptyMap(), 0, 0, 0, emptyList())
            // One tile that times out, fails to download or cannot be read is skipped, not the fill.
            try {
                fetch.get(2, TimeUnit.MINUTES)?.let { loaded[coord] = it }
            } catch (e: Exception) {
                val cause = (e as? ExecutionException)?.cause ?: e
                failedCoords += coord
                if (cause is OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                    errors.add(ranOut++, cause.toString())
                } else errors += cause.toString()
                if (loggedFailures.incrementAndGet() <= LOGGED_FAILURES) {
                    Log.warn("Terrain fill: {} BlueMap 3D tile {}: {}", if (lastTry) "skipped" else "will try again", coord, cause.toString())
                }
            }
        }
        // What a failed tile covers is left for the next try, not built with a hole in it, until the last.
        if (!lastTry && failedCoords.isNotEmpty()) plan.chunks.removeAll { pos -> tilesUnder(pos, layout).any { it in failedCoords } }

        val now = System.currentTimeMillis()
        val hashes = HashMap<ChunkPos, Int>(plan.chunks.size)
        for (pos in plan.chunks) {
            val targets = plan.wanted[pos] ?: continue
            if (targets.none { it is VoxyTarget }) continue
            val action = plan.voxyActions[pos] ?: continue
            val overlapping = tilesUnder(pos, layout)
            // Never replace an existing chunk if any 3D tile over it failed or is missing.
            val missingOverlap = overlapping.any { it in failedCoords }
            val present = overlapping.mapNotNull { loaded[it] }
            if (present.isEmpty() || (action != VoxySyncPolicy.ChunkAction.FILL_EMPTY && (missingOverlap || present.size < overlapping.size))) {
                targets.removeAll { it is VoxyTarget }
                continue
            }
            val sortedHashes = overlapping.sortedWith(compareBy({ it.first }, { it.second })).mapNotNull { loaded[it]?.hash24 }.toIntArray()
            val combinedHash = VoxySyncIndex.combineHashes24(sortedHashes)
            val apply = VoxySyncPolicy.shouldApplyTile(
                action = action,
                syncedPacked = plan.voxySynced[pos] ?: 0,
                targetHires3d = true,
                visitSeenMs = plan.voxySeenMs[pos] ?: 0L,
                tileModifiedMs = present.maxOf { it.modifiedAtMs },
                tileHash24 = combinedHash,
                isLiveSse = false,
                nowMs = now,
            )
            if (!apply) targets.removeAll { it is VoxyTarget } else hashes[pos] = combinedHash
        }

        val wanted = plan.chunks.filter { !plan.wanted[it].isNullOrEmpty() }
        val chunks = if (wanted.isEmpty()) emptyList() else rebuilder.build(wanted, loaded.values.map { it.tile }, textures)
        val prepared = chunks.associate { it.pos to prepare(it, plan.wanted[it.pos].orEmpty()) }
        return Built(chunks, prepared, hashes, wanted.size - chunks.size, fetches.size, loaded.size, errors, ranOut)
    }

    /** What each of [targets] makes of [chunk] ([FillTarget.prepare]), or the failure to, thrown when it is handed over. */
    private fun prepare(chunk: BuiltChunk, targets: List<FillTarget>): Map<FillTarget, Any?> =
        targets.associateWith { target -> try { target.prepare(chunk) } catch (e: Exception) { e } }

    private fun runSurfacePieces(
        job: Job,
        blueMap: BlueMap,
        downloads: ExecutorService,
        layout: BlueMap.MapLayout,
        renderedTiles: Set<Pair<Int, Int>>,
        pieces: List<Pair<Int, Int>>,
        pieceTilesList: List<Set<Pair<Int, Int>>>,
        counts: Counts,
        tracker: TransferTracker,
        flatBefore: FlatBefore,
    ) {
        val tileSize = layout.tileSize
        val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
        val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
        val builder = SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress
        val loggedFailures = AtomicInteger()

        val tileCache = lruMap<Pair<Int, Int>, CachedSurface?>(MAX_DECODED_LOWRES)
        // The tiles this piece could not get: nothing is built under them, and the next piece asks again.
        val failedHere = HashSet<Pair<Int, Int>>()
        val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
            if (tx to tz !in renderedTiles || tx to tz in failedHere) return@LowresSource null
            synchronized(tileCache) {
                if (tileCache.containsKey(tx to tz)) return@LowresSource tileCache[tx to tz]?.tile
            }
            val reply = job.outage.ask(packXZ(tx, tz)) { blueMap.fetchTile(job.map, 1, tx, tz) }
            if (reply is BlueMap.TileReply.Image) {
                tracker.recordSurface(tx to tz, reply.bytes.size.toLong())
                val decoded = BlueMapPicture.decode(tx, tz, tileSize, reply.bytes)
                synchronized(tileCache) { tileCache[tx to tz] = CachedSurface(decoded, reply.modifiedAtMs) }
                decoded
            } else {
                tracker.recordSurface(tx to tz, 0L)
                synchronized(tileCache) { tileCache[tx to tz] = null }
                null
            }
        }

        val tilesOf = pieces.zip(pieceTilesList).toMap()
        val left = PiecesLeft(pieces, job.aroundX, job.aroundZ) { some, x, z -> orderSurfacePiecesByTile(some, tileSize, x, z) }
        val retries = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)

        // [piece] is over: done with, unless [missed] some of it that gets another try.
        fun settle(piece: Pair<Int, Int>, missed: Boolean) {
            if (!missed || !retries.failed(piece, System.currentTimeMillis())) {
                retries.done(piece)
                tracker.finishSurfacePiece(tilesOf.getValue(piece))
            }
            updateFillMessage(job)
        }

        while (!job.cancelled && progress.active.isNotEmpty()) {
            if (MemoryGuard.game.low) {
                synchronized(tileCache) { tileCache.clear() }
                lowresSource.clear()
            }
            beforePiece(job)
            if (job.cancelled) break
            val piece = nextPiece(job, left, retries)
            if (piece == null) {
                if (!waitForRetries(job, retries)) break
                continue
            }
            val lastTry = retries.lastTry(piece)
            for ((tx, tz) in failedHere) lowresSource.invalidate(tx, tz)
            failedHere.clear()
            val nowMs = System.currentTimeMillis()
            val plan = collectPieceChunks(piece, job, targetHires3d = false, allowQualityDowngrade = true, nowMs = nowMs)
            if (plan.chunks.isEmpty()) {
                settle(piece, missed = false)
                continue
            }

            val minX = plan.chunks.minOf { it.minBlockX } - 1
            val maxX = plan.chunks.maxOf { it.maxBlockX } + 1
            val minZ = plan.chunks.minOf { it.minBlockZ } - 1
            val maxZ = plan.chunks.maxOf { it.maxBlockZ } + 1
            val neededTiles = BlueMapPicture.tilesOver(minX, minZ, maxX, maxZ, tileSize).filter { it in renderedTiles }
            val missingTiles = neededTiles.filter { key -> synchronized(tileCache) { !tileCache.containsKey(key) } }
            val fetches = missingTiles.map { (tx, tz) ->
                val overlapping = plan.chunks.filter { pos ->
                    Math.floorDiv(pos.minBlockX + 8, tileSize) == tx && Math.floorDiv(pos.minBlockZ + 8, tileSize) == tz
                }
                val ims = ifModifiedSinceForTile(overlapping, plan, blueMap.serverClockOffsetMs)
                Triple(tx to tz, ims != null, downloads.submit<CachedSurface?> {
                    when (val reply = job.outage.ask(packXZ(tx, tz)) { blueMap.fetchTile(job.map, 1, tx, tz, lastModified = ims) }) {
                        is BlueMap.TileReply.Image -> {
                            tracker.recordSurface(tx to tz, reply.bytes.size.toLong())
                            CachedSurface(BlueMapPicture.decode(tx, tz, tileSize, reply.bytes), reply.modifiedAtMs)
                        }
                        else -> {
                            tracker.recordSurface(tx to tz, 0L)
                            null
                        }
                    }
                })
            }
            val errors = ArrayList<String>()
            for ((coord, usedIms, future) in fetches) {
                counts.asked++
                try {
                    val result = future.get(PIECE_WAIT_MINUTES, TimeUnit.MINUTES)
                    if (result != null) {
                        synchronized(tileCache) { tileCache[coord] = result }
                        lowresSource.invalidate(coord.first, coord.second)
                        counts.found++
                    } else if (!usedIms) {
                        synchronized(tileCache) { tileCache[coord] = null }
                    }
                } catch (e: Exception) {
                    if (job.cancelled) return
                    val cause = (e as? ExecutionException)?.cause ?: e
                    if (cause is OutOfMemoryError) MemoryGuard.game.ranOut()
                    if (cause !is OutOfMemoryError || lastTry) errors += cause.toString()
                    failedHere += coord
                    if (loggedFailures.incrementAndGet() <= LOGGED_FAILURES) {
                        Log.warn("Terrain fill: {} BlueMap surface tile {}: {}", if (lastTry) "skipped" else "will try again", coord, cause.toString())
                    }
                }
            }
            if (job.cancelled) break
            checkBatch(job, fetches.size, errors, again = !lastTry) { Ui.text("skysmapexposer.fill.every_bluemap_surface_tile", it) }
            if (failedHere.isNotEmpty()) {
                plan.chunks.removeAll { pos -> BlueMapPicture.tilesOver(pos.minBlockX, pos.minBlockZ, pos.maxBlockX, pos.maxBlockZ, tileSize).any { it in failedHere } }
            }

            val stage2Now = System.currentTimeMillis()
            val surfaceHashes = HashMap<ChunkPos, Int>()
            for (pos in plan.chunks) {
                val action = plan.voxyActions[pos] ?: continue
                val targets = plan.wanted[pos] ?: continue
                if (targets.none { it is VoxyTarget }) continue
                val overlappingCoords = BlueMapPicture.tilesOver(pos.minBlockX, pos.minBlockZ, pos.maxBlockX, pos.maxBlockZ, tileSize)
                val overlappingCached = synchronized(tileCache) { overlappingCoords.mapNotNull { tileCache[it] } }
                val tiles = overlappingCoords.mapNotNull { (x, z) -> lowresSource.tile(x, z)?.tile }
                val apply = if (overlappingCached.isEmpty() || (action != VoxySyncPolicy.ChunkAction.FILL_EMPTY &&
                        !VoxySyncIndex.hasCompleteSurface(tiles, pos.x(), pos.z()))) false else {
                    val hash = VoxySyncIndex.chunkHash24(tiles, pos.x(), pos.z())
                    val modifiedMs = overlappingCached.minOfOrNull { it.modifiedAtMs } ?: 0L
                    surfaceHashes[pos] = hash
                    VoxySyncPolicy.shouldApplyTile(
                        action = action,
                        syncedPacked = plan.voxySynced[pos] ?: 0,
                        targetHires3d = false,
                        visitSeenMs = plan.voxySeenMs[pos] ?: 0L,
                        tileModifiedMs = modifiedMs,
                        tileHash24 = hash,
                        isLiveSse = false,
                        nowMs = stage2Now,
                    )
                }
                if (!apply) targets.removeAll { it is VoxyTarget }
            }
            val buildChunks = plan.chunks.filter { !plan.wanted[it].isNullOrEmpty() }
            if (buildChunks.isEmpty()) {
                settle(piece, missed = failedHere.isNotEmpty())
                continue
            }

            val done = try {
                builder.build(buildChunks, lowresSource)
            } catch (e: OutOfMemoryError) {
                MemoryGuard.game.ranOut()
                if (lastTry) progress.batch(1, listOf(e.toString()))
                settle(piece, missed = true)
                continue
            }
            counts.empty += buildChunks.size - done.size
            flatBefore.use(done.map { it.pos }) { x, z -> lowresSource.tile(x, z)?.tile }
            deliverChunks(job, done, plan, emptySection, is3d = false) { pos ->
                surfaceHashes.getValue(pos)
            }
            counts.built += done.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            settle(piece, missed = failedHere.isNotEmpty())
        }
        waitWhileBusy(job)
    }

    private fun deliverChunks(
        job: Job,
        chunks: List<BuiltChunk>,
        plan: PiecePlan,
        emptySection: LevelChunkSection,
        is3d: Boolean,
        prepared: Map<ChunkPos, Map<FillTarget, Any?>>? = null,
        hashFor: (ChunkPos) -> Int,
    ) {
        val progress = job.progress
        for (chunk in chunks) {
            if (job.cancelled) return
            val targets = plan.wanted[chunk.pos] ?: continue
            // Re-check live dimension, loaded state, visit grace, and index right before delivery.
            if (isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z())) continue
            val plannedSeenMs = plan.voxySeenMs[chunk.pos] ?: 0L
            val made = prepared?.get(chunk.pos) ?: prepare(chunk, targets.filter { it !is VoxyTarget })
            for (target in targets) {
                if (target !in progress.active || serverSends(job, target, chunk.pos.x(), chunk.pos.z())) continue
                if (target is VoxyTarget) {
                    val action = plan.voxyActions[chunk.pos] ?: continue
                    val plannedPacked = plan.voxySynced[chunk.pos] ?: 0
                    // Record index ownership only when Voxy accepted every section.
                    val accepted = progress.use(target, nowIn()) {
                        target.deliver(job.session, job.dimension, chunk, action, plannedPacked, plannedSeenMs, hashFor(chunk.pos), is3d,
                            plan.oldMax[chunk.pos], emptySection,
                            canStillIngest = { !job.cancelled && !isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z()) },
                        )
                    } == true
                    if (accepted) {
                        synchronized(job.sent) { job.sent[target.name] = (job.sent[target.name] ?: 0) + 1 }
                    }
                } else {
                    val form = made[target]
                    val ok = progress.use(target, nowIn()) {
                        if (form is Throwable) throw form
                        // Pieces are planned well ahead: where you went since, the mod has the real chunk by now, or is saving it.
                        val visits = job.session.visits
                        val (x, z) = chunk.pos.x() to chunk.pos.z()
                        FillTarget.giveUnlessSeen(
                            visits, { target.askFirst(chunk, form) },
                            { visits.seenSince(job.dimension, x, z, plan.at) || isLoadedNow(job.dimension, x, z) || ServerData.sentDuringFill(job.dimension, x, z) },
                        ) { target.accept(chunk, form) }
                    } == true
                    if (ok) synchronized(job.sent) { job.sent[target.name] = (job.sent[target.name] ?: 0) + 1 }
                }
            }
        }
    }

    private fun collectPieceChunks(
        piece: Pair<Int, Int>,
        job: Job,
        targetHires3d: Boolean,
        allowQualityDowngrade: Boolean,
        nowMs: Long,
    ): PiecePlan {
        val plan = PiecePlan()
        val r = job.radiusChunks
        val c = job.centre
        val minSectionY = Math.floorDiv(job.minY, 16)
        val progress = job.progress
        val index = job.session.voxySyncIndex
        val visits = job.session.visits
        val coverBeforeMs = job.session.server.coverBefore[job.dimension] ?: 0L
        val voxyOnly = progress.active.singleOrNull() as? VoxyTarget

        if (voxyOnly != null) {
            for (sz in piece.second * 2 until piece.second * 2 + 2) {
                for (sx in piece.first * 2 until piece.first * 2 + 2) {
                    val mask = progress.use(voxyOnly, nowIn()) { voxyOnly.wantsSectionColumn(sx, sz) } ?: continue
                    for (dz in 0..1) for (dx in 0..1) {
                        val cx = sx * 2 + dx
                        val cz = sz * 2 + dz
                        if (r > 0 && (abs(cx - c.x()) > r || abs(cz - c.z()) > r)) continue
                        if (isLoadedNow(job.dimension, cx, cz) || serverSends(job, voxyOnly, cx, cz)) continue
                        val pos = ChunkPos(cx, cz)
                        val emptyInVoxy = (mask and (1 shl ((dz shl 1) or dx))) != 0
                        val synced = index.get(job.dimension, cx, cz)
                        val seenMs = job.session.seenInVoxyMillis(job.dimension, cx, cz)
                        val action = VoxySyncPolicy.planChunk(
                            isLoadedNow = false,
                            emptyInVoxy = emptyInVoxy,
                            syncedPacked = synced,
                            visitSeenMs = seenMs,
                            coverBeforeMs = coverBeforeMs,
                            targetHires3d = targetHires3d,
                            allowQualityDowngrade = allowQualityDowngrade,
                            isLiveSse = false,
                            checkContentHash = false,
                            nowMs = nowMs,
                        )
                        if (action != VoxySyncPolicy.ChunkAction.SKIP) {
                            plan.chunks += pos
                            plan.wanted[pos] = mutableListOf(voxyOnly)
                            plan.voxyActions[pos] = action
                            plan.voxySeenMs[pos] = seenMs
                            plan.voxySynced[pos] = synced
                            if (synced > 0) plan.oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(synced)
                        }
                    }
                }
            }
            return plan
        }

        val inPiece = ArrayList<ChunkPos>(BATCH * BATCH)
        for (x in piece.first * BATCH until piece.first * BATCH + BATCH) {
            for (z in piece.second * BATCH until piece.second * BATCH + BATCH) {
                if (r > 0 && (abs(x - c.x()) > r || abs(z - c.z()) > r)) continue
                if (!isLoadedNow(job.dimension, x, z)) inPiece += ChunkPos(x, z)
            }
        }
        val others = HashMap<FillTarget, Set<ChunkPos>>()
        for (target in progress.active.toList()) {
            if (target is VoxyTarget) continue
            others[target] = progress.use(target, nowIn()) { target.wanted(inPiece.filterNot { serverSends(job, target, it.x(), it.z()) }) } ?: continue
        }
        for (pos in inPiece) {
            val x = pos.x()
            val z = pos.z()
            val wanting = ArrayList<FillTarget>(progress.active.size)
            for (target in progress.active.toList()) {
                if (target is VoxyTarget) {
                    if (serverSends(job, target, x, z)) continue
                    val emptyInVoxy = progress.use(target, nowIn()) { target.wants(pos) } ?: continue
                    val synced = index.get(job.dimension, x, z)
                    val seenMs = job.session.seenInVoxyMillis(job.dimension, x, z)
                    val action = VoxySyncPolicy.planChunk(
                        isLoadedNow = false,
                        emptyInVoxy = emptyInVoxy,
                        syncedPacked = synced,
                        visitSeenMs = seenMs,
                        coverBeforeMs = coverBeforeMs,
                        targetHires3d = targetHires3d,
                        allowQualityDowngrade = allowQualityDowngrade,
                        isLiveSse = false,
                        checkContentHash = false,
                        nowMs = nowMs,
                    )
                    if (action != VoxySyncPolicy.ChunkAction.SKIP) {
                        wanting += target
                        plan.voxyActions[pos] = action
                        plan.voxySeenMs[pos] = seenMs
                        plan.voxySynced[pos] = synced
                        if (synced > 0) plan.oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(synced)
                    }
                } else {
                    if (pos !in others[target].orEmpty()) continue
                    // Not into Bobby where you have been: your map would take the chunk's guessed
                    // biomes over the ones you saw. Bobby gets it the next time you go there.
                    if (target is BobbyTarget && visits.lastSeen(job.dimension, x, z) != 0) continue
                    wanting += target
                }
            }
            if (wanting.isNotEmpty()) {
                plan.chunks += pos
                plan.wanted[pos] = wanting
            }
        }
        return plan
    }

    /** Whether [target] gets the chunk from the server, so it needs nothing from BlueMap. */
    private fun serverSends(job: Job, target: FillTarget, x: Int, z: Int): Boolean =
        ServerData.covers(target.name, job.dimension, x, z).also { if (it) job.leftToServer = true }

    private fun ifModifiedSinceForTile(overlapping: List<ChunkPos>, plan: PiecePlan, clockOffsetMs: Long?): String? {
        if (overlapping.isEmpty()) return null
        if (overlapping.any { plan.voxyActions[it] != VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }) return null
        val minSeen = overlapping.minOf { plan.voxySeenMs[it] ?: 0L }
        return VoxySyncPolicy.ifModifiedSinceHeader(minSeen, clockOffsetMs)
    }

    /** Waits while a mod is still taking what it was given; one that can no longer say drops out ([FillProgress.use]). */
    private fun waitWhileBusy(job: Job) {
        val progress = job.progress
        while (!job.cancelled && progress.active.toList().any { target -> progress.use(target, nowIn()) { target.busy() } == true }) Thread.sleep(250)
    }

    private fun updateFillMessage(job: Job) {
        val pct = (job.progressValue.coerceIn(0f, 1f) * 100).toInt()
        val transfer = ProgressBossBar.formatTransfer(job.downloadedBytes.get(), job.estimatedTotalBytes)
        job.message = Ui.text("skysmapexposer.fill.progress", job.doneTiles.get(), job.totalTiles, transfer, pct, summary(job))
    }

    private class Counts(var built: Int = 0, var empty: Int = 0, var asked: Int = 0, var found: Int = 0)

    private class TransferTracker(
        private val job: Job,
        hiresPieceTiles: List<Set<Pair<Int, Int>>>,
        surfacePieceTiles: List<Set<Pair<Int, Int>>>,
        seedHiresAvg: Long,
        seedSurfaceAvg: Long,
    ) {
        private val delegate = FillTransferTracker(hiresPieceTiles, surfacePieceTiles, seedHiresAvg, seedSurfaceAvg)

        init {
            job.totalTiles = delegate.totalTiles
            sync()
            job.finding = false
        }

        fun recordHires(coord: Pair<Int, Int>, bytes: Long) {
            delegate.recordHires(coord, bytes)
            sync()
        }

        fun recordSurface(coord: Pair<Int, Int>, bytes: Long) {
            delegate.recordSurface(coord, bytes)
            sync()
        }

        fun finishHiresPiece(coords: Set<Pair<Int, Int>>) {
            delegate.finishHiresPiece(coords)
            sync()
        }

        fun finishSurfacePiece(coords: Set<Pair<Int, Int>>) {
            delegate.finishSurfacePiece(coords)
            sync()
        }

        private fun sync() {
            synchronized(delegate) {
                job.doneTiles.set(delegate.doneTiles)
                job.downloadedBytes.set(delegate.downloadedBytes)
                job.estimatedTotalBytes = delegate.estimatedTotalBytes
                job.progressValue = delegate.progress
            }
        }
    }

    private class PiecePlan(
        /** When it was looked at what each mod has there. */
        val at: Long = System.currentTimeMillis(),
        val chunks: ArrayList<ChunkPos> = ArrayList(BATCH * BATCH),
        val wanted: HashMap<ChunkPos, MutableList<FillTarget>> = HashMap(),
        val voxyActions: HashMap<ChunkPos, VoxySyncPolicy.ChunkAction> = HashMap(),
        val voxySeenMs: HashMap<ChunkPos, Long> = HashMap(),
        val voxySynced: HashMap<ChunkPos, Int> = HashMap(),
        val oldMax: HashMap<ChunkPos, Int> = HashMap(),
    )

    private fun seedAverages(job: Job): Pair<Long, Long> {
        val known = checkedHere(job.session)
        val hiresAvg = known["${job.map}:${job.source.name}"]?.typicalBytes?.takeIf { it > 0L } ?: DEFAULT_HIRES_BYTES
        val surfaceAvg = known["${job.map}:${Config.TerrainFillSource.SURFACE.name}"]?.typicalBytes?.takeIf { it > 0L } ?: DEFAULT_SURFACE_BYTES
        return hiresAvg to surfaceAvg
    }

    private fun pieceHiresTiles(piece: Pair<Int, Int>, layout: BlueMap.HiresLayout, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        var minCx = piece.first * BATCH
        var maxCx = minCx + BATCH - 1
        var minCz = piece.second * BATCH
        var maxCz = minCz + BATCH - 1
        if (radiusChunks > 0) {
            minCx = maxOf(minCx, centre.x() - radiusChunks)
            maxCx = minOf(maxCx, centre.x() + radiusChunks)
            minCz = maxOf(minCz, centre.z() - radiusChunks)
            maxCz = minOf(maxCz, centre.z() + radiusChunks)
        }
        if (minCx > maxCx || minCz > maxCz) return emptyList()
        val out = ArrayList<Pair<Int, Int>>(4)
        for (tx in layout.tileX(minCx * 16)..layout.tileX(maxCx * 16 + 15)) {
            for (tz in layout.tileZ(minCz * 16)..layout.tileZ(maxCz * 16 + 15)) out.add(tx to tz)
        }
        return out
    }

    private fun pieceSurfaceTiles(piece: Pair<Int, Int>, tileSize: Int, renderedTiles: Set<Pair<Int, Int>>, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        var minCx = piece.first * BATCH
        var maxCx = minCx + BATCH - 1
        var minCz = piece.second * BATCH
        var maxCz = minCz + BATCH - 1
        if (radiusChunks > 0) {
            minCx = maxOf(minCx, centre.x() - radiusChunks)
            maxCx = minOf(maxCx, centre.x() + radiusChunks)
            minCz = maxOf(minCz, centre.z() - radiusChunks)
            maxCz = minOf(maxCz, centre.z() + radiusChunks)
        }
        if (minCx > maxCx || minCz > maxCz) return emptyList()
        return BlueMapPicture.tilesOver(minCx * 16 - 1, minCz * 16 - 1, maxCx * 16 + 16, maxCz * 16 + 16, tileSize).filter { it in renderedTiles }
    }

    private fun buildHiresPieces(
        hires: BlueMap.HiresLayout,
        lowres: BlueMap.MapLayout?,
        renderedTiles: Set<Pair<Int, Int>>?,
        centre: ChunkPos,
        radiusChunks: Int,
    ): List<Pair<Int, Int>> {
        val c = centre
        if (lowres != null && renderedTiles != null) {
            return buildPiecesFromTiles(renderedTiles, lowres.tileSize, centre, radiusChunks)
        }
        val effectiveChunks = if (radiusChunks == 0) HYBRID_3D_RADIUS / 16 else radiusChunks
        val bx0 = Math.floorDiv(c.x() - effectiveChunks, BATCH)
        val bx1 = Math.floorDiv(c.x() + effectiveChunks, BATCH)
        val bz0 = Math.floorDiv(c.z() - effectiveChunks, BATCH)
        val bz1 = Math.floorDiv(c.z() + effectiveChunks, BATCH)
        return buildList { for (bx in bx0..bx1) for (bz in bz0..bz1) add(bx to bz) }
    }

    private fun nowIn(): String? = Minecraft.getInstance().level?.dimension()?.identifier()?.toString()?.let(Ui::dimensionName)

    private fun finishMessage(job: Job, built: Int, empty: Int, asked: Int, found: Int, is3d: Boolean) {
        val progress = job.progress
        job.message = if (!job.cancelled && progress.active.isEmpty()) {
            job.failed = true
            Ui.text("skysmapexposer.fill.stopped_no_mod_can", summary(job), progress.afterword())
        } else if (!job.cancelled && asked > 0 && found == 0 && progress.unreadable == 0) {
            val key = if (is3d) "skysmapexposer.fill.nothing_build_bluemap_map" else "skysmapexposer.fill.nothing_build_bluemap_surface"
            Ui.text(key, job.map, job.targets.joinToString(", ") { it.name })
        } else {
            Ui.text(if (job.cancelled) "skysmapexposer.fill.stopped" else "skysmapexposer.fill.done", summary(job)) +
                (if (empty > 0) Ui.plural("skysmapexposer.fill.chunks_bluemap_never_drew", empty) else "") + progress.afterword()
        }
        if (job.leftToServer) job.message += " " + Ui.text("skysmapexposer.fill.left_to_server")
        Log.info("Terrain fill ({}): {} chunks built in {} s; {}; {} of {} BlueMap tiles found for map '{}'", job.source, built, (System.nanoTime() - job.startedAt) / 1_000_000_000L, summary(job), found, asked, job.map)
    }

    private fun buildPiecesFromTiles(tiles: Set<Pair<Int, Int>>, tileSize: Int, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        val out = HashSet<Pair<Int, Int>>()
        val blockBatch = BATCH * 16
        for ((tx, tz) in tiles) {
            val bx0 = Math.floorDiv(tx * tileSize, blockBatch)
            val bx1 = Math.floorDiv((tx + 1) * tileSize - 1, blockBatch)
            val bz0 = Math.floorDiv(tz * tileSize, blockBatch)
            val bz1 = Math.floorDiv((tz + 1) * tileSize - 1, blockBatch)
            for (bx in bx0..bx1) for (bz in bz0..bz1) {
                if (radiusChunks > 0) {
                    val minCx = bx * BATCH
                    val maxCx = minCx + BATCH - 1
                    val minCz = bz * BATCH
                    val maxCz = minCz + BATCH - 1
                    if (maxCx < centre.x() - radiusChunks || minCx > centre.x() + radiusChunks ||
                        maxCz < centre.z() - radiusChunks || minCz > centre.z() + radiusChunks
                    ) continue
                }
                out.add(bx to bz)
            }
        }
        return out.toList()
    }

    private fun summary(job: Job): String = synchronized(job.sent) {
        job.sent.entries.joinToString(", ") { Ui.text("skysmapexposer.fill.chunks", it.value, it.key) }
    }
}
