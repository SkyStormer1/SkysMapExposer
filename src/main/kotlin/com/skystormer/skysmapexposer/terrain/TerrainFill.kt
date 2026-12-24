package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.terrain.FillTracker.Counts
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillHires.FlatBefore
import com.skystormer.skysmapexposer.terrain.FillTracker.TransferTracker
import com.skystormer.skysmapexposer.terrain.FillPieces.buildHiresPieces
import com.skystormer.skysmapexposer.terrain.FillPieces.buildPiecesFromTiles
import com.skystormer.skysmapexposer.terrain.FillPieces.discoverSurfaceTiles
import com.skystormer.skysmapexposer.terrain.FillTracker.finishMessage
import com.skystormer.skysmapexposer.terrain.FillPieces.pieceHiresTiles
import com.skystormer.skysmapexposer.terrain.FillPieces.pieceSurfaceTiles
import com.skystormer.skysmapexposer.terrain.FillHires.runHiresPieces
import com.skystormer.skysmapexposer.terrain.FillSurface.runSurfacePieces
import com.skystormer.skysmapexposer.terrain.FillTracker.seedAverages
import com.skystormer.skysmapexposer.terrain.FillTracker.summary
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.daemonThreads
import net.minecraft.client.Minecraft
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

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
    internal const val BATCH = 4
    private const val DOWNLOADERS = 3
    internal val BUILDERS = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 3)

    /** How long leaving waits for a fill to stop, as for live sync. */
    private const val NOTED_WAIT_MS = 500L
    internal const val LOGGED_FAILURES = 5
    internal const val DEFAULT_SURFACE_BYTES = 64_000L
    internal const val PIECE_WAIT_MINUTES = 10L

    /** How long a piece with a tile that failed waits before each new try; after the last its ground is left for the next fill. */
    internal val RETRY_WAITS_MS = listOf(30_000L, 60_000L, 120_000L)

    @Volatile private var job: FillJob? = null

    @Volatile internal var liveDimension: String? = null

    @Volatile internal var livePlayerChunkX = 0

    @Volatile internal var livePlayerChunkZ = 0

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
     * another dimension none of it is: the fill goes on there with the mods that still take chunks. Live sync does not ([LiveSyncArea.loadedForSync]).
     */
    internal fun loadedForFill(dimension: String, cx: Int, cz: Int): Boolean {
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
    internal fun noneChosen(): String? = when {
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
        val started = FillJob(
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

    private fun work(job: FillJob) {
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

    /** Where a fill keeps the tiles a later piece still needs, while it runs: [session]'s `fill-tiles` folder. */
    internal fun sparesOf(session: Session): Path = session.folder.resolve("fill-tiles")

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
    internal fun deleteFolder(folder: Path) {
        runCatching { SafeFiles.deleteTree(folder, skipFailures = true) }
    }

    private fun workSurface(job: FillJob, blueMap: BlueMap, downloads: ExecutorService) {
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

    private fun workDetailed3D(job: FillJob, blueMap: BlueMap, downloads: ExecutorService, builders: ExecutorService) {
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

    private fun workHybrid(job: FillJob, blueMap: BlueMap, downloads: ExecutorService, builders: ExecutorService) {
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

    internal fun nowIn(): String? = Minecraft.getInstance().level?.dimension()?.identifier()?.toString()?.let(Ui::dimensionName)
}
