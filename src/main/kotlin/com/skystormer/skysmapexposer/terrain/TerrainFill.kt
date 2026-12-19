package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.Session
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
import com.skystormer.skysmapexposer.tiles.TilePixels
import net.minecraft.client.Minecraft
import net.minecraft.core.Holder
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

/** Result of resolving the rendered surface tile set for a fill or live sync (`review-1.11.md` P2 #11). */
internal data class SurfaceDiscovery(
    val tiles: Set<Pair<Int, Int>>,
    val limited: Boolean = false,
    val usedFallbackRadius: Boolean = false,
)

/**
 * Experimental: fills Bobby, Voxy and Distant Horizons with terrain rebuilt from BlueMap, around
 * where you stand (or the whole BlueMap map when [radius] is `0`).
 *
 * Hybrid combining upstream's pipelined `SharedTiles`, off-thread `FillTarget.prepare`, drive-space
 * checks, and `FillTarget.finished()` with our `HYBRID`/`SURFACE`/`DETAILED_3D` modes, `Full BlueMap`
 * radius, in-memory LRU, bossbar transfer tracking, self-voxel grace priority, quality upgrade/downgrade
 * clearing, and all `review-1.11.md` fixes (P1 #1/#3/#4, P2 #9/#11).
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
    private const val KEPT_TILES = 48
    private const val MAX_TILE_BYTES = 32 * 1024 * 1024
    private const val CHECK_RINGS = 2
    private const val MAX_CHECK_SAMPLES = 12
    private const val LOGGED_FAILURES = 5
    private const val MAX_RECENT_HIRES = 24
    private const val MAX_DECODED_LOWRES = 16
    private const val DEFAULT_HIRES_BYTES = 200_000L
    private const val DEFAULT_SURFACE_BYTES = 64_000L
    private const val MAX_BUSY_WAIT_MS = 30_000L
    private const val PIECE_WAIT_MINUTES = 10L

    private class CachedHires(val bytes: ByteArray, val modifiedAtMs: Long, val hash24: Int)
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
        @Volatile var progressValue = 0f
        @Volatile var totalTiles = 0
        val doneTiles = AtomicInteger()
        val downloadedBytes = AtomicLong()
        @Volatile var estimatedTotalBytes = 0L
        @Volatile var message = Ui.text("skysmapexposer.fill.starting")
        val sent = LinkedHashMap<String, Int>().also { m -> targets.forEach { m[it.name] = 0 } }
        val progress = FillProgress(targets, Ui.dimensionName(dimension) ?: dimension)
        @Volatile var endedAt = 0L
        @Volatile var thread: Thread? = null
        @Volatile var blueMap: BlueMap? = null
    }

    @Volatile private var job: Job? = null
    @Volatile private var liveDimension: String? = null
    @Volatile private var livePlayerChunkX = 0
    @Volatile private var livePlayerChunkZ = 0
    @Volatile private var liveRenderDistance = 12

    val running: Boolean get() = job?.let { !it.finished && !it.cancelled } ?: false

    /** Small in-memory LRU of recently fetched 3D tiles so downloads share boundary tiles without disk bloat. */
    private val recentHires = lruMap<String, CachedHires>(MAX_RECENT_HIRES)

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
        liveRenderDistance = client.options.effectiveRenderDistance
    }

    private fun isLoadedNow(dimension: String, cx: Int, cz: Int): Boolean {
        if (liveDimension != dimension) return false
        if (abs(cx - livePlayerChunkX) <= liveRenderDistance && abs(cz - livePlayerChunkZ) <= liveRenderDistance) return true
        return runCatching {
            Minecraft.getInstance().level?.takeIf { it.dimension().identifier().toString() == dimension }?.chunkSource?.hasChunk(cx, cz) == true
        }.getOrDefault(false)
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
        synchronized(recentHires) { recentHires.clear() }
    }

    private class Checked(val problem: String?, val averageBytes: Long, val gzipped: Boolean = true)

    private val checked = ConcurrentHashMap<String, Checked>()
    private var checkedFor: Session? = null

    private fun checkedHere(session: Session): MutableMap<String, Checked> {
        if (checkedFor !== session) {
            checked.clear()
            checkedFor = session
        }
        return checked
    }

    fun knownProblem(): String? {
        val session = Session.current ?: return null
        val level = Minecraft.getInstance().level ?: return null
        val map = session.server.markersFor(level.dimension().identifier().toString()) ?: return null
        return checkedHere(session)["$map:${Config.terrainFillSource.name}"]?.problem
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
        if (FillTarget.chosen().isEmpty()) return Ui.text("skysmapexposer.fill.switch_on_at_least")
        return null
    }

    class Estimate(val text: String, val problem: String? = null)

    /** Checks tiles and estimates download size + drive space off the client thread. */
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
        val source = Config.terrainFillSource
        val cacheKey = "$map:${source.name}"
        val known = checkedHere(session)
        background("SkysMapExposer terrain check") {
            val answer = known[cacheKey] ?: when (source) {
                Config.TerrainFillSource.SURFACE -> findSurfaceTiles(session, map, x, z)
                Config.TerrainFillSource.DETAILED_3D, Config.TerrainFillSource.HYBRID -> findHiresTiles(session, map, x, z, blocks)
            }
            val estimate = if (answer.problem != null) null else when (source) {
                Config.TerrainFillSource.SURFACE -> estimateSurface(session, map, x, z, blocks, answer.averageBytes, chosen)
                Config.TerrainFillSource.DETAILED_3D -> estimate3D(session, map, x, z, blocks, answer.averageBytes, answer.gzipped, chosen)
                Config.TerrainFillSource.HYBRID -> estimateHybrid(session, map, x, z, blocks, answer.averageBytes, answer.gzipped, chosen)
            }
            minecraft.execute {
                if (checkedFor === session) known[cacheKey] = answer
                done(estimate?.problem ?: answer.problem, estimate)
            }
        }
    }

    /** Starts the fill in the current dimension. Call on the client thread after confirmation. */
    fun start(): String {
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
        val source = Config.terrainFillSource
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

    /** Recently fetched 3D model bytes from the in-memory LRU, if available (for [DetailedBlueMap]). */
    fun recentModel(session: Session, map: String, x: Int, z: Int): ByteArray? {
        if (checkedFor !== session) return null
        return synchronized(recentHires) { recentHires["$map:$x:$z"]?.bytes }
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
                val scan = CoarseScan.scan(layout, x, z, { false }) { tx, tz ->
                    session.blueMap.tile(map, layout.lodCount, tx, tz)?.let { TilePixels.presence(it, layout.tileSize) }
                }
                for ((tx, tz) in scan?.finest.orEmpty().take(4)) {
                    session.blueMap.tile(map, 1, tx, tz)?.let { sizes.add(it.size) }
                }
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, sizes.average().toLong())
        } catch (e: Exception) {
            Log.info("Terrain fill: BlueMap map '{}' has no usable surface tiles: {}", map, e.toString())
            noTerrain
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
            if (candidates.isEmpty()) {
                val cx = layout.tileX(x)
                val cz = layout.tileZ(z)
                for (ring in 0..CHECK_RINGS) {
                    for ((dx, dz) in CoarseScan.ring(ring)) candidates += (cx + dx) to (cz + dz)
                }
            }
            val sizes = ArrayList<Int>()
            var gzipCount = 0
            for ((hx, hz) in candidates) {
                val bytes = fetchHiresCached(session, session.blueMap, map, hx, hz)?.bytes ?: continue
                sizes.add(bytes.size)
                if (isGzip(bytes)) gzipCount++
                if (sizes.size >= MAX_CHECK_SAMPLES) break
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, sizes.average().toLong(), gzipped = gzipCount > 0)
        } catch (e: Exception) {
            Log.info("Terrain fill: BlueMap map '{}' has no usable 3D tiles: {}", map, e.toString())
            noTerrain
        }
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

    private fun fetchHiresCached(
        session: Session,
        blueMap: BlueMap,
        map: String,
        hx: Int,
        hz: Int,
        lastModified: String? = null,
    ): CachedHires? {
        val key = "$map:$hx:$hz"
        val reply = blueMap.fetchHires(map, hx, hz, lastModified = lastModified)
        return when (reply) {
            is BlueMap.TileReply.Image -> CachedHires(reply.bytes, reply.modifiedAtMs, VoxySyncIndex.bytesHash24(reply.bytes)).also {
                if (checkedFor === session && reply.bytes.size <= 2 * 1024 * 1024) {
                    synchronized(recentHires) { recentHires[key] = it }
                }
            }
            is BlueMap.TileReply.NotModified -> synchronized(recentHires) { recentHires[key] }
            is BlueMap.TileReply.Empty -> null
        }
    }

    /**
     * Unified `Full BlueMap` surface tile discovery shared by [TerrainFill] and [VoxyLiveSync]
     * (`review-1.11.md` P2 #11): uses [CoarseScan] when multiple LODs exist, and consistently falls
     * back to a bounded [HYBRID_3D_RADIUS] grid when `lodCount <= 1` or the scan returns empty.
     */
    internal fun discoverSurfaceTiles(
        blueMap: BlueMap,
        map: String,
        layout: BlueMap.MapLayout,
        x: Int,
        z: Int,
        blocks: Int,
        cancelled: () -> Boolean = { false },
    ): SurfaceDiscovery {
        val coarsest: (Int, Int) -> java.util.BitSet? = { tx, tz ->
            blueMap.tile(map, layout.lodCount, tx, tz)?.let { TilePixels.presence(it, layout.tileSize) }
        }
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

    private fun roomNote(session: Session, estimatedBytes: Long): Pair<String?, String> {
        val free = DownloadCheck.room(session.folder).first ?: return null to ""
        if (DownloadCheck.noRoom(estimatedBytes, free)) {
            return Ui.text("skysmapexposer.fill.no_room", SharedTerrain.size(estimatedBytes), SharedTerrain.size(free)) to ""
        }
        val little = if (DownloadCheck.leavesLittle(estimatedBytes, free)) {
            "\n\n" + Ui.text("skysmapexposer.fill.leaves_little", SharedTerrain.size(free - estimatedBytes))
        } else ""
        return null to little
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
        averageBytes: Long,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val layout = runCatching { session.blueMap.layout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val discovery = discoverSurfaceTiles(session.blueMap, map, layout, x, z, blocks)
        val size = discovery.tiles.size * averageBytes
        val (noRoom, little) = roomNote(session, size)
        if (noRoom != null) return Estimate("", noRoom)
        val download = if (discovery.tiles.isEmpty()) Ui.text("skysmapexposer.fill.no_rendered_tiles_there")
        else Ui.text("skysmapexposer.fill.about_surface_tiles", discovery.tiles.size, SharedTerrain.size(size))
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery) + little))
    }

    private fun countHiresTiles(
        hires: BlueMap.HiresLayout,
        lowres: BlueMap.MapLayout?,
        renderedTiles: Set<Pair<Int, Int>>?,
        x: Int,
        z: Int,
        blocks: Int,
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
            return coveredHires.size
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
        averageBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val discovery = lowres?.let { discoverSurfaceTiles(session.blueMap, map, it, x, z, blocks) }
        val count = countHiresTiles(hires, lowres, discovery?.tiles, x, z, blocks)
        val size = count * averageBytes
        val (noRoom, little) = roomNote(session, size)
        if (noRoom != null) return Estimate("", noRoom)
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.plural("skysmapexposer.fill.about_tiles", count, SharedTerrain.size(size)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery) + little))
    }

    private fun estimateHybrid(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        averageHiresBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val discovery = lowres?.let { discoverSurfaceTiles(session.blueMap, map, it, x, z, blocks) }
        val radius3d = if (blocks == 0) HYBRID_3D_RADIUS else minOf(blocks, HYBRID_3D_RADIUS)
        val count3d = countHiresTiles(hires, lowres, discovery?.tiles, x, z, radius3d)
        val outerSurface = if (lowres != null && discovery != null && (blocks == 0 || blocks > HYBRID_3D_RADIUS)) {
            discovery.tiles.count { (lx, lz) ->
                abs(lx * lowres.tileSize + lowres.tileSize / 2 - x) > HYBRID_3D_RADIUS ||
                    abs(lz * lowres.tileSize + lowres.tileSize / 2 - z) > HYBRID_3D_RADIUS
            }
        } else 0
        val size = count3d * averageHiresBytes + outerSurface * DEFAULT_SURFACE_BYTES
        val (noRoom, little) = roomNote(session, size)
        if (noRoom != null) return Estimate("", noRoom)
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.text("skysmapexposer.fill.about_hybrid", count3d, outerSurface, SharedTerrain.size(size)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery) + little))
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
                job.message = Ui.text("skysmapexposer.fill.failed", e.message ?: e.javaClass.simpleName)
                Log.error("Terrain fill failed", e)
            }
        } finally {
            runCatching { job.session.voxySyncIndex.save() }
            job.progress.active.toList().forEach { runCatching { it.afterBatch() } }
            job.progress.all.forEach { runCatching { it.finished() } }
            runCatching { downloads.shutdownNow() }
            runCatching { builders.shutdownNow() }
            runCatching { blueMap.close() }
            job.blueMap = null
            if (job.endedAt == 0L) job.endedAt = System.currentTimeMillis()
            job.finished = true
        }
    }

    private fun workSurface(job: Job, blueMap: BlueMap, downloads: ExecutorService) {
        val layout = blueMap.layout(job.map)
        val discovery = discoverSurfaceTiles(blueMap, job.map, layout, job.centre.minBlockX + 8, job.centre.minBlockZ + 8, job.radiusChunks * 16) { job.cancelled }
        val pieces = orderSurfacePiecesByTile(buildPiecesFromTiles(discovery.tiles, layout.tileSize, job.centre, job.radiusChunks), layout.tileSize, job.centre.x(), job.centre.z())
        val pieceTiles = pieces.map { pieceSurfaceTiles(it, layout.tileSize, discovery.tiles, job.centre, job.radiusChunks).toSet() }
        val (_, seedSurface) = seedAverages(job)
        val tracker = TransferTracker(job, emptyList(), pieceTiles, 0L, seedSurface)
        val counts = Counts()
        runSurfacePieces(job, blueMap, downloads, layout, discovery.tiles, pieces, pieceTiles, counts, tracker)
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = false)
    }

    private fun workDetailed3D(job: Job, blueMap: BlueMap, downloads: ExecutorService, builders: ExecutorService) {
        val hires = blueMap.hiresLayout(job.map)
        val textures = ChunkRebuilder.Textures(blueMap.textures(job.map))
        val lowres = runCatching { blueMap.layout(job.map) }.getOrNull()
        val discovery = lowres?.let { discoverSurfaceTiles(blueMap, job.map, it, job.centre.minBlockX + 8, job.centre.minBlockZ + 8, job.radiusChunks * 16) { job.cancelled } }
        val pieces = buildHiresPieces(hires, lowres, discovery?.tiles, job.centre, job.radiusChunks)
        val pieceTiles = pieces.map { pieceHiresTiles(it, hires, job.centre, job.radiusChunks).toSet() }
        val (seedHires, _) = seedAverages(job)
        val tracker = TransferTracker(job, pieceTiles, emptyList(), seedHires, 0L)
        val counts = Counts()
        runHiresPieces(job, blueMap, downloads, builders, hires, textures, pieces, pieceTiles, counts, tracker, chunkCap = Int.MAX_VALUE, hasMoreAfter = false)
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = true)
    }

    private fun workHybrid(job: Job, blueMap: BlueMap, downloads: ExecutorService, builders: ExecutorService) {
        val hires = blueMap.hiresLayout(job.map)
        val textures = ChunkRebuilder.Textures(blueMap.textures(job.map))
        val lowres = blueMap.layout(job.map)
        val radiusBlocks = job.radiusChunks * 16
        val discovery = discoverSurfaceTiles(blueMap, job.map, lowres, job.centre.minBlockX + 8, job.centre.minBlockZ + 8, radiusBlocks) { job.cancelled }
        val radius3dChunks = if (job.radiusChunks == 0) HYBRID_3D_RADIUS / 16 else minOf(job.radiusChunks, HYBRID_3D_RADIUS / 16)
        val hiresPieces = buildHiresPieces(hires, lowres, discovery.tiles, job.centre, radius3dChunks)
        val surfacePieces = if (job.radiusChunks == 0 || radiusBlocks > HYBRID_3D_RADIUS) {
            val outer = buildPiecesFromTiles(discovery.tiles, lowres.tileSize, job.centre, job.radiusChunks).filter { (bx, bz) ->
                abs(bx * BATCH + BATCH / 2 - job.centre.x()) > radius3dChunks ||
                    abs(bz * BATCH + BATCH / 2 - job.centre.z()) > radius3dChunks
            }
            orderSurfacePiecesByTile(outer, lowres.tileSize, job.centre.x(), job.centre.z())
        } else emptyList()
        val hiresPieceTiles = hiresPieces.map { pieceHiresTiles(it, hires, job.centre, radius3dChunks).toSet() }
        val surfacePieceTiles = surfacePieces.map { pieceSurfaceTiles(it, lowres.tileSize, discovery.tiles, job.centre, job.radiusChunks).toSet() }
        val (seedHires, seedSurface) = seedAverages(job)
        val tracker = TransferTracker(job, hiresPieceTiles, surfacePieceTiles, seedHires, seedSurface)
        val counts = Counts()
        runHiresPieces(
            job, blueMap, downloads, builders, hires, textures, hiresPieces, hiresPieceTiles, counts, tracker,
            chunkCap = HYBRID_3D_CHUNK_CAP, hasMoreAfter = surfacePieces.isNotEmpty(),
        )
        if (!job.cancelled && job.progress.active.isNotEmpty() && surfacePieces.isNotEmpty()) {
            runSurfacePieces(job, blueMap, downloads, lowres, discovery.tiles, surfacePieces, surfacePieceTiles, counts, tracker)
        }
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = hiresPieces.isNotEmpty())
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
        chunkCap: Int,
        hasMoreAfter: Boolean,
    ) {
        val tb = job.textureBlocks ?: return
        val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
        val rebuilder = ChunkRebuilder(tb, biomes, job.factory, job.minY, job.height, filterDeepCaves = true)
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress
        val sharedTiles = SharedTiles<HiresTileEntry?>(KEPT_TILES)
        val loggedFailures = AtomicInteger()

        for ((index, piece) in pieces.withIndex()) {
            if (job.cancelled || progress.active.isEmpty()) break
            if (job.session.voxySyncIndex.countHires3d(job.dimension) >= chunkCap) break
            val nowMs = System.currentTimeMillis()
            val plan = collectPieceChunks(piece, job, targetHires3d = true, allowQualityDowngrade = false, nowMs = nowMs)
            val pieceTiles = pieceTilesList[index]
            if (plan.chunks.isEmpty()) {
                tracker.finishHiresPiece(pieceTiles)
                updateFillMessage(job)
                continue
            }

            val neededCoords = HashSet<Pair<Int, Int>>()
            for (pos in plan.chunks) {
                for (tx in layout.tileX(pos.minBlockX)..layout.tileX(pos.maxBlockX)) {
                    for (tz in layout.tileZ(pos.minBlockZ)..layout.tileZ(pos.maxBlockZ)) neededCoords += tx to tz
                }
            }
            val futures = neededCoords.map { (tx, tz) ->
                (tx to tz) to sharedTiles.get(packXZ(tx, tz)) {
                    CompletableFuture.supplyAsync({
                        val cached = fetchHiresCached(job.session, blueMap, job.map, tx, tz)
                        if (cached == null) {
                            tracker.recordHires(tx to tz, 0L)
                            null
                        } else {
                            tracker.recordHires(tx to tz, cached.bytes.size.toLong())
                            val faces = HiresTile.read(BlueMap.gunzipIfNeeded(cached.bytes, MAX_TILE_BYTES))
                            HiresTileEntry(
                                ChunkRebuilder.Tile(faces, layout.blockX(tx), layout.blockZ(tz)),
                                cached.hash24,
                                cached.modifiedAtMs,
                            )
                        }
                    }, downloads)
                }
            }

            val loadedTiles = HashMap<Pair<Int, Int>, HiresTileEntry>(futures.size)
            val failedCoords = HashSet<Pair<Int, Int>>()
            val errors = ArrayList<String>()
            for ((coord, future) in futures) {
                counts.asked++
                try {
                    val entry = future.get(PIECE_WAIT_MINUTES, TimeUnit.MINUTES)
                    if (entry != null) {
                        loadedTiles[coord] = entry
                        counts.found++
                    }
                } catch (e: TimeoutException) {
                    failedCoords += coord
                    errors += "timeout on hires tile $coord"
                } catch (e: ExecutionException) {
                    failedCoords += coord
                    val cause = e.cause ?: e
                    errors += cause.toString()
                    if (loggedFailures.incrementAndGet() <= LOGGED_FAILURES) {
                        Log.warn("Terrain fill: could not read 3D tile {}: {}", coord, cause.toString())
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
            progress.batch(futures.size, errors)
            if (progress.hopeless || job.cancelled) break

            val stage2Now = System.currentTimeMillis()
            val chunkHashes = HashMap<ChunkPos, Int>(plan.chunks.size)
            for (pos in plan.chunks) {
                val targets = plan.wanted[pos] ?: continue
                if (targets.none { it is VoxyTarget }) continue
                val action = plan.voxyActions[pos] ?: continue
                val overlapping = ArrayList<Pair<Int, Int>>(4)
                for (tx in layout.tileX(pos.minBlockX)..layout.tileX(pos.maxBlockX)) {
                    for (tz in layout.tileZ(pos.minBlockZ)..layout.tileZ(pos.maxBlockZ)) overlapping += tx to tz
                }
                // `review-1.11.md` P1 #4: never replace an existing chunk if any overlapping hires tile failed/is missing.
                val missingOverlap = overlapping.any { it in failedCoords }
                val present = overlapping.mapNotNull { loadedTiles[it] }
                if (present.isEmpty() || (action != VoxySyncPolicy.ChunkAction.FILL_EMPTY && (missingOverlap || present.size < overlapping.size))) {
                    targets.removeAll { it is VoxyTarget }
                    continue
                }
                val sortedHashes = overlapping.sortedWith(compareBy({ it.first }, { it.second })).mapNotNull { loadedTiles[it]?.hash24 }.toIntArray()
                val combinedHash = VoxySyncIndex.combineHashes24(sortedHashes)
                val maxModMs = present.maxOf { it.modifiedAtMs }
                val apply = VoxySyncPolicy.shouldApplyTile(
                    action = action,
                    syncedPacked = plan.voxySynced[pos] ?: 0,
                    targetHires3d = true,
                    visitSeenMs = plan.voxySeenMs[pos] ?: 0L,
                    tileModifiedMs = maxModMs,
                    tileHash24 = combinedHash,
                    isLiveSse = false,
                    nowMs = stage2Now,
                )
                if (!apply) targets.removeAll { it is VoxyTarget } else chunkHashes[pos] = combinedHash
            }

            val buildChunks = plan.chunks.filter { !plan.wanted[it].isNullOrEmpty() }
            if (buildChunks.isEmpty()) {
                tracker.finishHiresPiece(pieceTiles)
                updateFillMessage(job)
                continue
            }

            val tileList = loadedTiles.values.map { it.tile }
            val done = CompletableFuture.supplyAsync({ rebuilder.build(buildChunks, tileList, textures) }, builders).get()
            counts.empty += buildChunks.size - done.size
            deliverChunks(job, done, plan, emptySection, is3d = true) { pos -> chunkHashes[pos] ?: 1 }
            counts.built += done.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            waitWhileBusy(job, hasMoreWork = index < pieces.lastIndex || hasMoreAfter)
            tracker.finishHiresPiece(pieceTiles)
            updateFillMessage(job)
        }
    }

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
    ) {
        val tileSize = layout.tileSize
        val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
        val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
        val builder = SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress

        val tileCache = lruMap<Pair<Int, Int>, CachedSurface?>(MAX_DECODED_LOWRES)
        val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
            if (tx to tz !in renderedTiles) return@LowresSource null
            synchronized(tileCache) {
                if (tileCache.containsKey(tx to tz)) return@LowresSource tileCache[tx to tz]?.tile
            }
            val reply = blueMap.fetchTile(job.map, 1, tx, tz)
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

        for ((index, piece) in pieces.withIndex()) {
            if (job.cancelled || progress.active.isEmpty()) break
            val nowMs = System.currentTimeMillis()
            val plan = collectPieceChunks(piece, job, targetHires3d = false, allowQualityDowngrade = true, nowMs = nowMs)
            val pieceTiles = pieceTilesList[index]
            if (plan.chunks.isEmpty()) {
                tracker.finishSurfacePiece(pieceTiles)
                updateFillMessage(job)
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
                    when (val reply = blueMap.fetchTile(job.map, 1, tx, tz, lastModified = ims)) {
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
                    errors += e.toString()
                    Log.warn("Terrain fill: could not read surface tile {}: {}", coord, e.toString())
                }
            }
            progress.batch(fetches.size, errors)
            if (progress.hopeless || job.cancelled) break

            val stage2Now = System.currentTimeMillis()
            for (pos in plan.chunks) {
                val action = plan.voxyActions[pos] ?: continue
                val targets = plan.wanted[pos] ?: continue
                if (targets.none { it is VoxyTarget }) continue
                val tx = Math.floorDiv(pos.minBlockX + 8, tileSize)
                val tz = Math.floorDiv(pos.minBlockZ + 8, tileSize)
                val cached = synchronized(tileCache) { tileCache[tx to tz] }
                val apply = if (cached == null) false else {
                    val hash = VoxySyncIndex.chunkHash24(cached.tile, pos.x(), pos.z())
                    VoxySyncPolicy.shouldApplyTile(
                        action = action,
                        syncedPacked = plan.voxySynced[pos] ?: 0,
                        targetHires3d = false,
                        visitSeenMs = plan.voxySeenMs[pos] ?: 0L,
                        tileModifiedMs = cached.modifiedAtMs,
                        tileHash24 = hash,
                        isLiveSse = false,
                        nowMs = stage2Now,
                    )
                }
                if (!apply) targets.removeAll { it is VoxyTarget }
            }
            val buildChunks = plan.chunks.filter { !plan.wanted[it].isNullOrEmpty() }
            if (buildChunks.isEmpty()) {
                tracker.finishSurfacePiece(pieceTiles)
                updateFillMessage(job)
                continue
            }

            val done = builder.build(buildChunks, lowresSource)
            counts.empty += buildChunks.size - done.size
            deliverChunks(job, done, plan, emptySection, is3d = false) { pos ->
                val tx = Math.floorDiv(pos.minBlockX + 8, tileSize)
                val tz = Math.floorDiv(pos.minBlockZ + 8, tileSize)
                val tile = synchronized(tileCache) { tileCache[tx to tz]?.tile }
                if (tile != null) VoxySyncIndex.chunkHash24(tile, pos.x(), pos.z()) else 1
            }
            counts.built += done.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            waitWhileBusy(job, hasMoreWork = index < pieces.lastIndex)
            tracker.finishSurfacePiece(pieceTiles)
            updateFillMessage(job)
        }
    }

    private fun deliverChunks(
        job: Job,
        chunks: List<BuiltChunk>,
        plan: PiecePlan,
        emptySection: LevelChunkSection,
        is3d: Boolean,
        hashFor: (ChunkPos) -> Int,
    ) {
        val progress = job.progress
        val index = job.session.voxySyncIndex
        val visits = job.session.visits
        for (chunk in chunks) {
            if (job.cancelled) return
            val targets = plan.wanted[chunk.pos] ?: continue
            // `review-1.11.md` P1 #1: re-check live dimension, loaded state, visit grace, and index right before delivery.
            if (isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z())) continue
            val currentSeenMs = visits.lastSeenMillis(job.dimension, chunk.pos.x(), chunk.pos.z())
            val plannedSeenMs = plan.voxySeenMs[chunk.pos] ?: 0L
            val chunkNow = System.currentTimeMillis()
            val freshlyVisited = currentSeenMs > plannedSeenMs || (currentSeenMs > 0L && chunkNow - currentSeenMs <= VoxySyncPolicy.SELF_VOXEL_GRACE_MS)
            for (target in targets) {
                if (target !in progress.active) continue
                if (target is VoxyTarget) {
                    val action = plan.voxyActions[chunk.pos] ?: continue
                    if (freshlyVisited) continue
                    val currentPacked = index.get(job.dimension, chunk.pos.x(), chunk.pos.z())
                    val plannedPacked = plan.voxySynced[chunk.pos] ?: 0
                    if (currentPacked != plannedPacked && action != VoxySyncPolicy.ChunkAction.FILL_EMPTY) continue
                    val replaceExisting = action != VoxySyncPolicy.ChunkAction.FILL_EMPTY
                    // `review-1.11.md` P1 #3: record index ownership only when Voxy accepted every section.
                    val accepted = progress.use(target, nowIn()) {
                        target.accept(chunk, plan.oldMax[chunk.pos], emptySection, replaceExisting = replaceExisting)
                    } == true
                    if (accepted) {
                        index.put(job.dimension, chunk.pos.x(), chunk.pos.z(), hashFor(chunk.pos), chunk.maxOccupiedSection, hires3d = is3d)
                        synchronized(job.sent) { job.sent[target.name] = (job.sent[target.name] ?: 0) + 1 }
                    }
                } else {
                    val prepared = target.prepare(chunk)
                    val ok = progress.use(target, nowIn()) { target.accept(chunk, prepared) } != null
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
                        if (isLoadedNow(job.dimension, cx, cz)) continue
                        val pos = ChunkPos(cx, cz)
                        val emptyInVoxy = (mask and (1 shl ((dz shl 1) or dx))) != 0
                        val synced = index.get(job.dimension, cx, cz)
                        val seenMs = visits.lastSeenMillis(job.dimension, cx, cz)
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

        for (x in piece.first * BATCH until piece.first * BATCH + BATCH) {
            for (z in piece.second * BATCH until piece.second * BATCH + BATCH) {
                if (r > 0 && (abs(x - c.x()) > r || abs(z - c.z()) > r)) continue
                if (isLoadedNow(job.dimension, x, z)) continue
                val pos = ChunkPos(x, z)
                val wanting = ArrayList<FillTarget>(progress.active.size)
                for (target in progress.active.toList()) {
                    if (target is VoxyTarget) {
                        val emptyInVoxy = progress.use(target, nowIn()) { target.wants(pos) } ?: continue
                        val synced = index.get(job.dimension, x, z)
                        val seenMs = visits.lastSeenMillis(job.dimension, x, z)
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
                        if (progress.use(target, nowIn()) { target.wants(pos) } == true) wanting += target
                    }
                }
                if (wanting.isNotEmpty()) {
                    plan.chunks += pos
                    plan.wanted[pos] = wanting
                }
            }
        }
        return plan
    }

    private fun ifModifiedSinceForTile(overlapping: List<ChunkPos>, plan: PiecePlan, clockOffsetMs: Long?): String? {
        if (overlapping.isEmpty()) return null
        if (overlapping.any { plan.voxyActions[it] != VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }) return null
        val minSeen = overlapping.minOf { plan.voxySeenMs[it] ?: 0L }
        return VoxySyncPolicy.ifModifiedSinceHeader(minSeen, clockOffsetMs)
    }

    private fun waitWhileBusy(job: Job, hasMoreWork: Boolean) {
        if (!hasMoreWork) return
        val deadline = System.currentTimeMillis() + MAX_BUSY_WAIT_MS
        while (!job.cancelled && System.currentTimeMillis() < deadline && job.progress.active.any { it.busy() }) {
            Thread.sleep(200)
        }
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
        val chunks: ArrayList<ChunkPos> = ArrayList(BATCH * BATCH),
        val wanted: HashMap<ChunkPos, MutableList<FillTarget>> = HashMap(),
        val voxyActions: HashMap<ChunkPos, VoxySyncPolicy.ChunkAction> = HashMap(),
        val voxySeenMs: HashMap<ChunkPos, Long> = HashMap(),
        val voxySynced: HashMap<ChunkPos, Int> = HashMap(),
        val oldMax: HashMap<ChunkPos, Int> = HashMap(),
    )

    private fun seedAverages(job: Job): Pair<Long, Long> {
        val known = checkedHere(job.session)
        val hiresAvg = known["${job.map}:${job.source.name}"]?.averageBytes?.takeIf { it > 0L } ?: DEFAULT_HIRES_BYTES
        val surfaceAvg = known["${job.map}:${Config.TerrainFillSource.SURFACE.name}"]?.averageBytes?.takeIf { it > 0L } ?: DEFAULT_SURFACE_BYTES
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
            .sortedWith(
                compareBy<Pair<Int, Int>> { (bx, bz) -> max(abs(bx * BATCH + BATCH / 2 - c.x()), abs(bz * BATCH + BATCH / 2 - c.z())) }
                    .thenBy { (bx, bz) -> atan2((bz * BATCH + BATCH / 2 - c.z()).toDouble(), (bx * BATCH + BATCH / 2 - c.x()).toDouble()) },
            )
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
            (if (job.cancelled) Ui.text("skysmapexposer.fill.stopped") else Ui.text("skysmapexposer.fill.done")) + summary(job) +
                (if (empty > 0) Ui.text("skysmapexposer.fill.chunks_bluemap_never_drew", empty) else "") + progress.afterword()
        }
        Log.info("Terrain fill ({}): {} chunks built; {}; {} of {} BlueMap tiles found for map '{}'", job.source, built, summary(job), found, asked, job.map)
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
        return out.sortedBy { (bx, bz) -> max(abs(bx * BATCH + BATCH / 2 - centre.x()), abs(bz * BATCH + BATCH / 2 - centre.z())) }
    }

    private fun summary(job: Job): String = synchronized(job.sent) {
        job.sent.entries.joinToString(", ") { Ui.text("skysmapexposer.fill.chunks", it.value, it.key) }
    }
}
