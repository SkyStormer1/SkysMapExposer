package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.serverdata.MapLand
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.serverdata.ServerRange
import com.skystormer.skysmapexposer.tiles.FramePacer
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.TileStore
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.BitSet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Client-only Voxy & Worldmap live sync powered by BlueMap, and the loop Bobby's and Distant Horizons' share ([CopySync]):
 *  - Zero-double-decode bridge via [TileStore.lowresArrived] (`onDecodedLowresTile`).
 *  - Includes all `review-1.11.md` fixes: P1 #1 (re-validate right before accept), P1 #2 (dual-cache
 *    invalidation & rendered set update before LowresSource access), P1 #3 (index update only after
 *    confirmed Voxy accept), P1 #4 (complete overlapping hires coverage before replace), P2 #6 (O(1)
 *    hires3d count & surface fallback when 3D budget is full), P2 #7 (per-tile error backoff without
 *    killing the worker + `stopped = true` in `finally`), P2 #8 (`revalidate = true` for SSE fetches),
 *    P2 #9 (deterministic combined 3D tile hash), P2 #10 (catch-up after missed SSE + periodic
 *    revalidation), and P2 #11 (shared `TerrainFill.discoverSurfaceTiles` fallback).
 */
object VoxyLiveSync {

    private class DecodedSurface(val tile: BlueMapPicture.Tile, val modifiedAtMs: Long, val fetchedAt: Long = System.currentTimeMillis())
    private class DecodedHires(val tile: ChunkRebuilder.Tile, val hash24: Int, val modifiedAtMs: Long, val fetchedAt: Long)

    /** A square of a flat tile that is not as [FlatRecord] has it: its 3D ground is to be looked at again. */
    private class ChangedCell(val tx: Int, val tz: Int, val cell: Int, val cells: Int, val hash: Int, val seenAt: Long, val changedAfter: Long)

    private sealed interface FetchResult<out T> {
        class Hit<T>(val value: T) : FetchResult<T>
        object NotModified : FetchResult<Nothing>
        object Empty : FetchResult<Nothing>
        object Failed : FetchResult<Nothing>
    }

    /**
     * What came of a tile: whether every chunk under it that is Voxy's to have was looked at and, where it changed,
     * written; whether it [failed] to download; and when to look again, as you were there too
     * recently to believe a tile without a date ([VoxySyncPolicy.lookAgainAt]), or 0.
     */
    internal class Looked(val settled: Boolean, val failed: Boolean = false, val againAt: Long = 0L) {
        /** Whether it may go on record as up to date: nothing is left to do, now or later. */
        val done: Boolean get() = settled && againAt == 0L

        /** Both, as one. */
        operator fun plus(other: Looked) = Looked(settled && other.settled, failed || other.failed, maxOf(againAt, other.againAt))
    }

    private class Job(
        val session: Session,
        val dimension: String,
        val map: String,
        val source: Config.TerrainFillSource,
        val target: VoxyTarget?,
        val factory: PalettedContainerFactory?,
        val registries: RegistryAccess,
        val standingBiome: Holder<Biome>?,
        val vanillaColors: ((BlockState) -> Int)?,
        val textureBlocks: TextureBlocks?,
        val minY: Int,
        val height: Int,
        val worldMapEnabled: Boolean,
        val level: ClientLevel,
        /** The names in [Config] of the copies wanted, those not [ready][copies] included. */
        val copiesWanted: List<String>,
        val copies: List<LiveCopy>,
        /** Why a copy wanted is not ready. */
        val copyNotes: List<String>,
        /** Voxy is to be synced, whether or not it could be opened ([voxyEnabled]). */
        val wantVoxy: Boolean,
    ) {
        val voxyEnabled: Boolean get() = target != null
        /** Whether Voxy gets 3D ground: [CopySync] uses the 3D tiles whatever Voxy's [source] is. */
        val voxy3d: Boolean get() = voxyEnabled && source != Config.TerrainFillSource.SURFACE
        val copySync = CopySync(dimension, copies, here = ::isHere, covered = { copy, at -> ServerData.covers(copy.name, dimension, at.x(), at.z()) }) { isLoadedNow(dimension, it.x(), it.z()) }

        /** The mods kept in sync, by the names [ServerRange] knows them by. */
        val farMods = listOfNotNull("Voxy".takeIf { voxyEnabled }) + copies.map { it.name }
        val mods = farMods + listOfNotNull(MapLand.NAME.takeIf { worldMapEnabled })

        /** What BlueMap's flat tiles looked like, for each of them. */
        val flats = listOfNotNull(session.flatRecord.takeIf { voxyEnabled }) + copies.map { it.flat } + listOfNotNull(session.records.mapFlat.takeIf { worldMapEnabled })

        /** Whether it still works for the level you are in; not once you changed dimension or left, before it is [stopped]. */
        fun isHere(): Boolean = !stopped && Minecraft.getInstance().level === level
        @Volatile var no3dTiles = false
        val blueMap = BlueMap(session.server.url)
        val liveQueue = VoxySyncIndex.DebounceQueue()
        val liveHiresQueue = VoxySyncIndex.DebounceQueue()
        val sharedUpdateQueue = ArrayDeque<Pair<Int, Int>>()

        /** The live 3D tile being dealt with, and when BlueMap told of it. */
        @Volatile var hiresInWork: Pair<Pair<Int, Int>, Long>? = null

        /** Whether BlueMap tells which 3D tiles it changes: it did. */
        @Volatile var hears3d = false

        /** The sizes of BlueMap's tiles, once known. */
        @Volatile var flatTileSize = 0
        @Volatile var hiresLayout: BlueMap.HiresLayout? = null
        /** Whether BlueMap sends its 3D tiles without a date, as its own web server does; null until one came. */
        @Volatile var hiresUndated: Boolean? = null

        /** From when until when BlueMap was listened to without a gap, not yet put on [FlatRecord]; 0 for neither. */
        @Volatile var heardSince = 0L
        @Volatile var heardUntil = 0L
        val startedAt = System.currentTimeMillis()
        val checkedNotNewerHires = lruMap<Pair<Int, Int>, Long>(MAX_CHECKED_TILES)
        val checkedNotNewerSurface = lruMap<Pair<Int, Int>, Long>(MAX_CHECKED_TILES)
        val syncedNow = AtomicInteger()
        /** Tiles that could not be had, tried again later rather than missed until the next full check. */
        val hiresRetry = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)
        val surfaceRetry = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)
        @Volatile var stopped = false
        /** It stopped on an error: not started again at once ([restarts]). */
        @Volatile var failed = false
        /** When Voxy, wanted, last could not be opened ([System.nanoTime]). Client thread. */
        var voxyTriedAt = System.nanoTime()
        @Volatile var thread: Thread? = null
        @Volatile var totalTiles = 0
        @Volatile var doneTiles = 0
        @Volatile var caughtUp = false
        @Volatile var totalSurfaceTiles = 0
        @Volatile var doneSurfaceTiles = 0
        @Volatile var worldMapCaughtUp = false
        @Volatile var revalidateRequested = false
        @Volatile var error: String? = null
    }

    @Volatile private var job: Job? = null
    /** Not started again at every tick while BlueMap cannot be read. */
    private val restarts = RestartWait()
    @Volatile private var playerChunkX = 0
    @Volatile private var playerChunkZ = 0
    @Volatile private var syncRadius = Config.voxySyncRadius
    @Volatile private var gameBusy = false
    private var copiesAskedAt = 0L

    private val sharedDecoded = lruMap<TileStore.Key, DecodedSurface>(MAX_SHARED_DECODED)

    /** Whether it has tiles left to go through, as against watching for changes. */
    val working: Boolean get() = job?.let { !it.stopped && !(it.caughtUp && it.worldMapCaughtUp) } ?: false

    /** Whether it has work to do in its turns while a fill runs ([WorkTurns]). */
    val wantsTurn: Boolean get() = job?.let { !it.stopped && (!it.worldMapCaughtUp || it.liveQueue.size() > 0) } ?: false

    /** Client thread, every tick. Starts, restarts on config change, or stops the background sync. */
    fun tick(session: Session?) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level
        val player = minecraft.player
        val farMods = if (Config.farLiveSync && !TerrainFill.running) FillTarget.chosen() else emptyList()
        val wantVoxy = "Voxy" in farMods
        val wantWorldMap = Config.worldMapLiveSync && MapMods.adapter?.canLiveSync == true
        val wantCopies = farMods - "Voxy"
        if ((!wantVoxy && !wantWorldMap && wantCopies.isEmpty()) || session == null || level == null || player == null) {
            if (job != null) forget()
            return
        }

        // Memory is [MemoryGuard]'s to judge: what is in use at one moment is mostly high in a small game.
        gameBusy = FramePacer.game.slow
        playerChunkX = player.chunkPosition().x()
        playerChunkZ = player.chunkPosition().z()
        syncRadius = Config.voxySyncRadius

        val dimension = level.dimension().identifier().toString()
        val map = session.server.mapFor(dimension)
        if (map == null || session.missingMaps.missing(map) || (SeaFloor.hasCeiling(dimension) && session.view(map) != MapLayers.View.ROOF)) {
            if (job != null) forget()
            return
        }

        forgetServersGround(session, dimension)
        val range = ServerData.range
        // The server stopped sending land, or some of it, so everything there is looked at again.
        if (ServerRange.shrank(serversRange, range)) job?.revalidateRequested = true
        serversRange = range
        val source = Config.terrainFillSource
        val current = job
        if (current != null && current.session === session && current.dimension == dimension &&
            current.map == map && current.wantVoxy == wantVoxy &&
            (!wantVoxy || current.source == source) &&
            current.worldMapEnabled == wantWorldMap &&
            current.copiesWanted == wantCopies && (wantCopies.isEmpty() || current.level === level) &&
            (!current.stopped || (current.failed && restarts.waiting(System.nanoTime()))) &&
            !voxyCameUp(current, level) && (current.stopped || !copiesChanged(current, level))
        ) {
            if (!current.stopped) current.copies.forEach { it.tick() }
            return
        }
        // Starting takes memory of its own: not while there is none to spare.
        if (MemoryGuard.game.low) return

        forget()
        val target = if (wantVoxy) VoxyTarget.create(level).getOrNull() else null
        val effectiveVoxy = target != null
        if (!effectiveVoxy && !wantWorldMap && wantCopies.isEmpty()) return
        val made = wantCopies.map { copyOf(it, level) }
        val copies = made.mapNotNull { it.getOrNull() }
        val notes = wantCopies.zip(made).mapNotNull { (name, copy) -> copy.exceptionOrNull()?.let { "$name: ${it.message}" } }
        val factory = if (effectiveVoxy || copies.isNotEmpty()) PalettedContainerFactory.create(level.registryAccess()) else null
        val wants3d = copies.isNotEmpty() || (effectiveVoxy && source != Config.TerrainFillSource.SURFACE)
        val textureBlocks = if (wants3d) TextureBlocks.build(minecraft) else null
        val started = Job(
            session, dimension, map, source, target, factory, level.registryAccess(),
            if (factory != null) level.getBiome(player.blockPosition()) else null,
            if (effectiveVoxy) VanillaBlockColors.build(minecraft) else null,
            textureBlocks, level.minY, level.height, wantWorldMap, level, wantCopies, copies, notes, wantVoxy,
        )
        copiesAskedAt = System.currentTimeMillis()
        job = started
        started.thread = background("SkysMapExposer live sync") { work(started) }
    }

    private var serverAskedAt = 0L
    private var serversRange: ServerRange? = null

    /** On a server that sends Distant Horizons its terrain, what was filled there may be the server's by now, and DH does not say so. */
    private fun forgetServersGround(session: Session, dimension: String) {
        val now = System.currentTimeMillis()
        if (now - serverAskedAt < COPY_READY_EVERY_MS || !FillTarget.isInstalled("distanthorizons")) return
        serverAskedAt = now
        // A DH without these insides is not kept up to date at all.
        if (try { DhTarget.serverSendsTerrain() } catch (_: LinkageError) { false }) session.dhGround.forgetAll(dimension)
    }

    private fun copyOf(name: String, level: ClientLevel): Result<LiveCopy> = try {
        if (name == "Bobby") BobbyTarget.create(level, PalettedContainerFactory.create(level.registryAccess())) else DhTarget.live(level)
    } catch (e: Exception) {
        Result.failure(e)
    } catch (e: LinkageError) {
        Result.failure(e)
    }

    /**
     * Whether a mod that was not ready when [job] started is by now, or one no longer is: asked now and then, as DH opens its
     * world after you join, and hears from the server after that.
     */
    private fun copiesChanged(job: Job, level: ClientLevel): Boolean {
        val now = System.currentTimeMillis()
        if (job.copiesWanted.isEmpty() || now - copiesAskedAt < COPY_READY_EVERY_MS) return false
        copiesAskedAt = now
        if (job.copies.any { it.unfit() != null }) return true
        return job.copiesWanted.filter { name -> job.copies.none { it.name == name } }.any { name -> copyOf(name, level).onSuccess { it.close() }.isSuccess }
    }

    /** Whether Voxy, wanted but not to be opened when [current] started, can be now; tried each [VOXY_RETRY_NS]. */
    private fun voxyCameUp(current: Job, level: ClientLevel): Boolean {
        if (!current.wantVoxy || current.voxyEnabled || System.nanoTime() - current.voxyTriedAt < VOXY_RETRY_NS) return false
        current.voxyTriedAt = System.nanoTime()
        val target = VoxyTarget.create(level).getOrNull() ?: return false
        target.close()
        return true
    }

    /** Called when BlueMap reports a live SSE lowres tile update. */
    fun onLiveTile(map: String, lod: Int, tileX: Int, tileZ: Int) {
        if (lod != 1) return
        val current = job ?: return
        if (!current.stopped && current.map == map) {
            val now = System.currentTimeMillis()
            current.flats.forEach { it.markChanged(current.dimension, tileX, tileZ, current.heardSince, now) }
            current.liveQueue.mark(tileX, tileZ, now)
        }
    }

    /** Called when BlueMap reports a live SSE 3D hires tile update. */
    fun onLiveHiresTile(map: String, tileX: Int, tileZ: Int) {
        val current = job ?: return
        if (!current.stopped && current.map == map && (current.voxy3d || current.copies.isNotEmpty())) {
            current.hears3d = true
            current.liveHiresQueue.mark(tileX, tileZ, System.currentTimeMillis())
        }
    }

    /** Keeps note of how long BlueMap has been listened to; [put] on the flat tiles' record when asked, or when there was a gap. */
    private fun noteHeard(job: Job, put: Boolean) = synchronized(job) {
        val heard = job.session.heardOf(job.map)
        val since = if (heard == null) 0L else maxOf(heard.first, job.startedAt)
        if (put || since != job.heardSince) {
            if (since == job.heardSince && heard != null) job.heardUntil = heard.second
            job.flats.forEach { it.heard(job.dimension, job.heardSince, job.heardUntil) }
        }
        job.heardSince = since
        job.heardUntil = heard?.second ?: 0L
    }

    /** Called when SSE may have dropped events or reconnected (`review-1.11.md` P2 #10). */
    fun onLiveEventsMissed(map: String) {
        val current = job ?: return
        if (!current.stopped && current.map == map) {
            current.revalidateRequested = true
        }
    }

    /**
     * Called by [TileStore.lowresArrived] with an already-decoded LOD-1 pixel array so live sync
     * reuses the decoded image instead of running `ImageIO.read` a second time.
     */
    fun onDecodedLowresTile(session: Session, key: TileStore.Key, tileSize: Int, source: IntArray, modifiedAtMs: Long) {
        if (key.lod != 1 || !Config.anyLiveSync) return
        val current = job ?: return
        if (current.stopped || current.session !== session || current.map != key.map) return
        val decoded = runCatching { BlueMapPicture.decode(key.x, key.z, tileSize, source) }.getOrNull() ?: return
        synchronized(sharedDecoded) {
            if (job !== current || current.stopped) return
            sharedDecoded[key] = DecodedSurface(decoded, modifiedAtMs)
        }
        if (!current.stopped && current.map == key.map) {
            val coord = key.x to key.z
            synchronized(current.sharedUpdateQueue) {
                if (current.sharedUpdateQueue.size < MAX_SHARED_UPDATES && coord !in current.sharedUpdateQueue) {
                    current.sharedUpdateQueue.addLast(coord)
                }
            }
        }
    }

    private fun isLoadedNow(dimension: String, cx: Int, cz: Int): Boolean {
        val level = Minecraft.getInstance().level ?: return true
        if (level.dimension().identifier().toString() != dimension) return true
        return runCatching { MapExposerClient.hasServersChunk(level, cx, cz) }.getOrDefault(true)
    }

    private fun isInDimension(dimension: String): Boolean =
        Minecraft.getInstance().level?.dimension()?.identifier()?.toString() == dimension

    /** Whether the game shows a chunk there, the server's or Bobby's: your map draws those itself, and live sync's writers leave them out. */
    private fun isShownNow(cx: Int, cz: Int): Boolean =
        runCatching { Minecraft.getInstance().level?.chunkSource?.hasChunk(cx, cz) }.getOrNull() ?: true

    /**
     * The change BlueMap told of at [saidAt] in 3D tile ([hx], [hz]) is not in [voxy], or not in the [copies]: its squares are
     * looked at again, also in a later session. Returns the flat tiles over it.
     */
    private fun leaveOpen(
        job: Job, hx: Int, hz: Int, saidAt: Long, voxy: Boolean = job.voxy3d, copies: Boolean = job.copies.isNotEmpty(),
    ): Set<Pair<Int, Int>> {
        val layout = job.hiresLayout ?: return emptySet()
        val x = layout.blockX(hx)
        val z = layout.blockZ(hz)
        val records = listOfNotNull(job.session.flatRecord.takeIf { voxy }) + if (copies) job.copies.map { it.flat } else emptyList()
        return records.flatMapTo(HashSet()) {
            it.lookAgain(job.dimension, x until x + layout.tileSize, z until z + layout.tileSize, job.flatTileSize, saidAt - VoxySyncPolicy.KNOWN_SLACK_MS)
        }
    }

    /** As the job ends: the live 3D changes it did not get to. Doing it twice changes nothing. */
    private fun leaveWaitingOpen(job: Job) {
        job.hiresInWork?.let { (tile, saidAt) -> leaveOpen(job, tile.first, tile.second, saidAt) }
        for ((tile, saidAt) in job.liveHiresQueue.waiting()) leaveOpen(job, tile.first, tile.second, saidAt)
    }

    /** Stops it if it works for [session], which ends. */
    fun forget(session: Session) {
        if (job?.session === session) forget()
    }

    fun forget() {
        val current = job ?: return
        noteHeard(current, put = true)
        job = null
        current.stopped = true
        current.target?.close()
        MapMods.adapter?.forgetLiveSync()
        runCatching { current.blueMap.close() }
        current.thread?.let { worker ->
            worker.interrupt()
            if (Thread.currentThread() !== worker) runCatching { worker.join(500) }
        }
        current.copies.forEach { runCatching { it.close() } }
        leaveWaitingOpen(current)
        current.session.saveVoxySync()
        current.session.records.saveMapSync()
        current.session.flatRecord.save()
        current.session.saveCopies()
        synchronized(sharedDecoded) { sharedDecoded.clear() }
    }

    fun status(): String? {
        val current = job ?: return null
        if (!current.voxyEnabled) return null
        if (MemoryGuard.game.low) return Ui.text("skysmapexposer.memory.sync_paused")
        current.error?.let { return Ui.text("skysmapexposer.voxy.sync_error", it) }
        return when {
            current.caughtUp -> Ui.text(
                "skysmapexposer.voxy.sync_watching",
                current.session.voxySyncIndex.count(current.dimension),
                current.liveHiresQueue.size() + current.liveQueue.size(),
            )
            current.totalTiles > 0 -> Ui.text(
                "skysmapexposer.voxy.sync_progress",
                current.doneTiles,
                current.totalTiles,
                current.session.voxySyncIndex.count(current.dimension),
            )
            else -> Ui.text("skysmapexposer.voxy.sync_starting")
        }
    }

    fun worldMapStatus(): String? {
        val current = job ?: return null
        if (!current.worldMapEnabled) return null
        if (MemoryGuard.game.low) return Ui.text("skysmapexposer.memory.sync_paused")
        if (!TerrainFill.syncMayWork() && wantsTurn) return Ui.text("skysmapexposer.worldmap.sync_fills_turn")
        current.error?.let { return Ui.text("skysmapexposer.worldmap.sync_error", it) }
        return when {
            current.worldMapCaughtUp -> Ui.text(
                "skysmapexposer.worldmap.sync_watching",
                current.session.worldMapSyncIndex.count(current.dimension),
                current.liveQueue.size(),
            )
            current.totalSurfaceTiles > 0 -> Ui.text(
                "skysmapexposer.worldmap.sync_progress",
                current.doneSurfaceTiles,
                current.totalSurfaceTiles,
                current.session.worldMapSyncIndex.count(current.dimension),
            )
            else -> Ui.text("skysmapexposer.worldmap.sync_starting")
        }
    }

    /** How it goes for Bobby and Distant Horizons, or null when neither is kept up to date. */
    fun copiesStatus(): String? {
        val current = job ?: return null
        if (current.copiesWanted.isEmpty()) return null
        if (MemoryGuard.game.low) return Ui.text("skysmapexposer.memory.sync_paused")
        if (current.copies.isEmpty()) return Ui.text("skysmapexposer.copies.sync_waiting", current.copyNotes.joinToString())
        val names = current.copies.joinToString(Ui.text("skysmapexposer.common.and")) { it.name }
        val status = when {
            current.no3dTiles -> Ui.text("skysmapexposer.copies.sync_no_3d", names)
            current.error != null -> Ui.text("skysmapexposer.copies.sync_error", names, current.error ?: "")
            else -> Ui.text("skysmapexposer.copies.sync_watching", names, current.copySync.written, current.copySync.cells.size + current.liveHiresQueue.size())
        }
        return (listOf(status) + current.copyNotes).joinToString(". ")
    }

    private fun work(job: Job) {
        try {
            val layout = job.blueMap.layout(job.map)
            val tileSize = layout.tileSize
            val hiresLayout = if (job.textureBlocks != null) runCatching { job.blueMap.hiresLayout(job.map) }.getOrNull() else null
            job.no3dTiles = hiresLayout == null

            job.flatTileSize = tileSize
            job.hiresLayout = hiresLayout

            val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
            val worldMapGuesses = lruMap<Long, BiomeGuide.Guess?>(8)
            val surfaceBuilder = if (job.voxyEnabled && job.factory != null && job.vanillaColors != null && job.standingBiome != null) {
                val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
                SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
            } else null

            val hiresTextures = hiresLayout?.let { ChunkRebuilder.Textures(job.blueMap.textures(job.map)) }
            val rebuilder = if (hiresLayout != null && job.textureBlocks != null && job.factory != null && job.standingBiome != null) {
                val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
                ChunkRebuilder(job.textureBlocks, biomes, job.factory, job.minY, job.height, filterDeepCaves = true)
            } else null

            val emptySection = if (job.voxyEnabled && job.factory != null) {
                LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
            } else null
            val minSectionY = Math.floorDiv(job.minY, 16)

            // `review-1.11.md` P2 #11: unified discovery helper shared with TerrainFill.
            val rendered = TerrainFill.discoverSurfaceTiles(
                job.blueMap, job.map, layout, playerChunkX * 16 + 8, playerChunkZ * 16 + 8, syncRadius,
            ) { job.stopped }.tiles.toMutableSet()
            if (job.stopped) return

            val tileCache = lruMap<Pair<Int, Int>, DecodedSurface?>(MAX_DECODED_TILES)
            val hiresCache = lruMap<Pair<Int, Int>, DecodedHires?>(MAX_DECODED_HIRES)
            var lastSurfaceFetchAt = 0L
            var lastHiresFetchAt = 0L
            var backoffMs = 0L
            var nextRetryAt = 0L
            var checkContentOnSpiral = false
            var checkedOnce = false
            // Whether a full check was ever begun: from then on, ground you come to is checked too.
            var checksBegun = false
            // While looking for changes, no copy kept somewhere between BlueMap and here will do.
            var looking = false

            fun recordTileSuccess() {
                backoffMs = 0L
                job.error = null
            }

            fun recordTileFailure(what: String, e: Exception) {
                if (job.stopped) return
                backoffMs = if (backoffMs == 0L) FIRST_BACKOFF_MS else minOf(backoffMs * 2, MAX_BACKOFF_MS)
                nextRetryAt = System.currentTimeMillis() + backoffMs
                job.error = e.message ?: e.javaClass.simpleName
                Log.warn("Live sync: temporary error for {} (retrying after {}s): {}", what, backoffMs / 1000, e.toString())
            }

            fun fetchSurfaceTile(tx: Int, tz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedSurface> {
                if (!forceNetwork) {
                    synchronized(tileCache) {
                        if (tileCache.containsKey(tx to tz)) {
                            val cached = tileCache[tx to tz]
                            return if (cached != null) FetchResult.Hit(cached) else FetchResult.Empty
                        }
                    }
                    val shared = synchronized(sharedDecoded) { sharedDecoded.remove(TileStore.Key(job.map, 1, tx, tz)) }
                    if (shared != null) {
                        rendered.add(tx to tz)
                        synchronized(tileCache) { tileCache[tx to tz] = shared }
                        return FetchResult.Hit(shared)
                    }
                }
                val wait = lastSurfaceFetchAt + SURFACE_HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return FetchResult.Empty
                val result: FetchResult<DecodedSurface> = try {
                    // `review-1.11.md` P2 #8: always send `Cache-Control: no-cache` on live SSE revalidation.
                    val askedAt = System.currentTimeMillis()
                    val reply = job.blueMap.fetchTile(job.map, 1, tx, tz, lastModified = ifModifiedSince, revalidate = forceNetwork || checkContentOnSpiral || looking)
                    lastSurfaceFetchAt = System.currentTimeMillis()
                    when (reply) {
                        is BlueMap.TileReply.Image -> {
                            val entry = DecodedSurface(BlueMapPicture.decode(tx, tz, tileSize, reply.bytes), reply.modifiedAtMs, askedAt)
                            rendered.add(tx to tz)
                            synchronized(tileCache) { tileCache[tx to tz] = entry }
                            recordTileSuccess()
                            FetchResult.Hit(entry)
                        }
                        is BlueMap.TileReply.NotModified -> {
                            recordTileSuccess()
                            FetchResult.NotModified
                        }
                        is BlueMap.TileReply.Empty -> {
                            synchronized(tileCache) { tileCache[tx to tz] = null }
                            recordTileSuccess()
                            FetchResult.Empty
                        }
                    }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    // `review-1.11.md` P2 #7: never let a single bad tile kill the live sync worker.
                    recordTileFailure("surface tile ($tx, $tz)", e)
                    FetchResult.Failed
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                    FetchResult.Failed
                }
                if (result !is FetchResult.Failed) job.surfaceRetry.done(tx to tz)
                else if (!forceNetwork) job.surfaceRetry.failed(tx to tz, System.currentTimeMillis())
                return result
            }

            fun fetchHiresTile(hx: Int, hz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedHires> {
                val hl = hiresLayout ?: return FetchResult.Empty
                if (!forceNetwork) {
                    synchronized(hiresCache) {
                        if (hiresCache.containsKey(hx to hz)) {
                            val cached = hiresCache[hx to hz]
                            return if (cached != null) FetchResult.Hit(cached) else FetchResult.Empty
                        }
                    }
                }
                val wait = lastHiresFetchAt + HIRES_HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return FetchResult.Empty
                val result: FetchResult<DecodedHires> = try {
                    val askedAt = System.currentTimeMillis()
                    val reply = job.blueMap.fetchHires(job.map, hx, hz, lastModified = ifModifiedSince, revalidate = forceNetwork || checkContentOnSpiral || looking)
                    lastHiresFetchAt = System.currentTimeMillis()
                    when (reply) {
                        is BlueMap.TileReply.Image -> {
                            job.hiresUndated = reply.modifiedAtMs == 0L
                            val faces = HiresTile.read(BlueMap.gunzipIfNeeded(reply.bytes, MAX_HIRES_BYTES))
                            val entry = DecodedHires(
                                ChunkRebuilder.Tile(faces, hl.blockX(hx), hl.blockZ(hz)),
                                VoxySyncIndex.bytesHash24(reply.bytes),
                                reply.modifiedAtMs,
                                askedAt,
                            )
                            synchronized(hiresCache) { hiresCache[hx to hz] = entry }
                            recordTileSuccess()
                            FetchResult.Hit(entry)
                        }
                        is BlueMap.TileReply.NotModified -> {
                            val cached = synchronized(hiresCache) { hiresCache[hx to hz] }
                            recordTileSuccess()
                            if (cached != null) FetchResult.Hit(cached) else FetchResult.NotModified
                        }
                        is BlueMap.TileReply.Empty -> {
                            synchronized(hiresCache) { hiresCache[hx to hz] = null }
                            recordTileSuccess()
                            FetchResult.Empty
                        }
                    }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    recordTileFailure("hires tile ($hx, $hz)", e)
                    FetchResult.Failed
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                    FetchResult.Failed
                }
                if (result !is FetchResult.Failed) job.hiresRetry.done(hx to hz)
                else if (!forceNetwork) job.hiresRetry.failed(hx to hz, System.currentTimeMillis())
                return result
            }

            val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
                if ((tx to tz) !in rendered) return@LowresSource null
                (fetchSurfaceTile(tx, tz, forceNetwork = false, ifModifiedSince = null) as? FetchResult.Hit)?.value?.tile
            }

            /**
             * A flat tile for [FlatRecord], or null when it could not be had. Apart from
             * [fetchSurfaceTile], which would use up a picture the map sync is still to write.
             */
            fun fetchFlat(tx: Int, tz: Int): DecodedSurface? {
                synchronized(tileCache) { tileCache[tx to tz] }?.let { return it }
                val wait = lastSurfaceFetchAt + SURFACE_HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return null
                return try {
                    val askedAt = System.currentTimeMillis()
                    val reply = job.blueMap.fetchTile(job.map, 1, tx, tz, revalidate = checkContentOnSpiral || looking)
                    lastSurfaceFetchAt = System.currentTimeMillis()
                    recordTileSuccess()
                    (reply as? BlueMap.TileReply.Image)?.let {
                        DecodedSurface(BlueMapPicture.decode(tx, tz, tileSize, it.bytes), it.modifiedAtMs, askedAt)
                    }?.also { synchronized(tileCache) { tileCache[tx to tz] = it } }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    recordTileFailure("surface tile ($tx, $tz)", e)
                    checkedOnce = false // looked at in another check
                    null
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                    checkedOnce = false
                    null
                }
            }

            // Tried once each between checks, so a flat tile that cannot be read never holds up the 3D ones.
            val flatTried = HashSet<Pair<Int, Int>>()

            /** Before 3D tile ([hx], [hz]) is downloaded: the flat tiles over it go on record, if they are not yet. */
            fun recordFlat(hx: Int, hz: Int) {
                val hl = hiresLayout ?: return
                val x = hl.blockX(hx)
                val z = hl.blockZ(hz)
                for (at in BlueMapPicture.tilesOver(x, z, x + hl.tileSize - 1, z + hl.tileSize - 1, tileSize)) {
                    val (tx, tz) = at
                    if (at !in rendered || job.session.flatRecord.has(job.dimension, tx, tz, tileSize) || !flatTried.add(at)) continue
                    val flat = fetchFlat(tx, tz) ?: continue
                    job.session.flatRecord.start(job.dimension, tx, tz, FlatRecord.hashes(flat.tile), flat.fetchedAt) { has3dGround(job, tx, tz, tileSize, it) }
                }
            }

            // The check's own work: flat tiles to compare with the record, then the squares that differ.
            val flatToCheck = ArrayDeque<Pair<Int, Int>>()
            val changedCells = ArrayDeque<ChangedCell>()

            // Compared since the check began; those with 3D ground changed that was out of its range then; and those
            // to compare again once you have been gone long enough. The world map's are apart, as it has no 3D ground.
            val flatChecked = CheckedTiles(tileSize)
            val flatLeft = HashSet<Pair<Int, Int>>()
            val surfaceChecked = CheckedTiles(tileSize)
            val flatHeld = HashMap<Pair<Int, Int>, Long>()

            /** Not all of a flat tile's 3D ground could be written: looked at again as you move, or once all of it is within the radius. */
            fun flatLeftOver(tile: Pair<Int, Int>) {
                val wasWhole = !flatChecked.due(tile, playerChunkX, playerChunkZ, syncRadius)
                if (wasWhole) flatChecked.changed(tile)
            }

            /** Whether what live sync may write there is 3D ground, not made from the flat tiles. */
            fun in3dRange(tx: Int, tz: Int): Boolean {
                if (hiresLayout == null || rebuilder == null || hiresTextures == null || !job.voxy3d) return false
                val radius = if (job.source != Config.TerrainFillSource.HYBRID) syncRadius
                else if (syncRadius == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(syncRadius, TerrainFill.HYBRID_3D_RADIUS)
                return tileInRadius(tx, tz, tileSize, playerChunkX, playerChunkZ, radius)
            }

            /** Whether the 3D tiles may write over ground you explored there: past the most 3D ground, the flat ones do. */
            fun exploredIn3d(tx: Int, tz: Int): Boolean = in3dRange(tx, tz) && !(
                job.source == Config.TerrainFillSource.HYBRID &&
                    job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
                )

            // How often in a row the ground of a copy under a flat tile could not be brought up to date.
            val copyTries = HashMap<Pair<Int, Int>, Int>()

            fun holdFlat(at: Pair<Int, Int>, again: Boolean) {
                if (!again) return
                val tries = copyTries.merge(at, 1, Int::plus) ?: 1
                flatHeld[at] = System.currentTimeMillis() + minOf(LIVE_RETRY_WAIT_MS shl minOf(tries - 1, 10), LIVE_RETRY_FOR_MS)
            }

            /**
             * Whether 3D [tile], as [kept], has all that a flat tile downloaded at [seenAt] shows: it was downloaded since, or since
             * BlueMap says without a gap which 3D tiles it changes, as it tells of the flat one last. What it told of and is still waiting is old.
             */
            fun hasChange(tile: Pair<Int, Int>, kept: DecodedHires, seenAt: Long): Boolean = !job.liveHiresQueue.contains(tile) &&
                (kept.fetchedAt >= seenAt || (job.hears3d && job.heardSince in 1L until kept.fetchedAt))

            /** Brings what [among] have of 3D tile ([hx], [hz]) up to date, from tiles that have what a flat one shows at [seenAt]. */
            fun syncCopies(among: List<LiveCopy>, hx: Int, hz: Int, seenAt: Long, oldUntil: Long): CopySync.Looked {
                if (hiresLayout == null || rebuilder == null || hiresTextures == null) return CopySync.Looked(true)
                return job.copySync.update(
                    among, hiresLayout, hx, hz,
                    tileAt = { tx, tz ->
                        val recent = synchronized(hiresCache) { hiresCache[tx to tz] }?.takeIf { hasChange(tx to tz, it, seenAt) }
                        when (val reply = if (recent != null) FetchResult.Hit(recent) else fetchHiresTile(tx, tz, forceNetwork = true, ifModifiedSince = null)) {
                            is FetchResult.Hit -> CopySync.Got(reply.value.tile)
                            is FetchResult.Failed -> CopySync.Got(null, failed = true)
                            is FetchResult.NotModified, is FetchResult.Empty -> CopySync.Got(null)
                        }
                    },
                    build = { chunks, tiles -> rebuilder.build(chunks, tiles, hiresTextures) },
                    stopped = { job.stopped },
                    oldUntil = oldUntil,
                )
            }

            // Tiles with land in them that the server sends now. BlueMap's changes there are looked at once it no longer does.
            val leftToServer = HashSet<Pair<Int, Int>>()

            fun compareFlat(tx: Int, tz: Int) {
                // Nothing to do there, so it is not downloaded, and stays unchecked for when you move on.
                if (serverHasAll(job, job.farMods, tx, tz, tileSize)) return
                if (serverHasSome(job, tx, tz, tileSize)) leftToServer += tx to tz
                val chunkX = playerChunkX
                val chunkZ = playerChunkZ
                val radius = syncRadius
                looking = true
                val flat = try {
                    fetchFlat(tx, tz)
                } finally {
                    looking = false
                }
                if (flat == null) return
                flatChecked.checked(tx to tz, chunkX, chunkZ, radius)
                flatLeft -= tx to tz
                if (job.copies.isNotEmpty() && rebuilder != null) {
                    val told = job.copySync.compare(tx, tz, tileSize, FlatRecord.hashes(flat.tile), flat.fetchedAt)
                    if (told && job.copySync.cells.none { it.tx == tx && it.tz == tz }) copyTries.remove(tx to tz)
                    holdFlat(tx to tz, again = !told)
                }
                if (!job.voxyEnabled) return
                val hashes = FlatRecord.hashes(flat.tile)
                val record = job.session.flatRecord
                val in3d = in3dRange(tx, tz)
                val explored3d = exploredIn3d(tx, tz)
                val fromFlat = HashMap<Int, Long>()
                for ((cell, known) in record.compare(job.dimension, tx, tz, hashes, flat.fetchedAt)) {
                    // A date says more than the record does.
                    val changedAfter = if (known > 0L && flat.modifiedAtMs == 0L) known + VoxySyncPolicy.KNOWN_SLACK_MS else 0L
                    val blueMaps = has3dGround(job, tx, tz, tileSize, cell)
                    val explored = changedAfter > 0L && hasOlderVisit(job, tx, tz, tileSize, cell, changedAfter)
                    if (explored && !explored3d) fromFlat[cell] = changedAfter
                    if (in3d && (blueMaps || (explored && explored3d))) {
                        changedCells += ChangedCell(tx, tz, cell, hashes.size, hashes[cell], flat.fetchedAt, changedAfter)
                    } else if (!blueMaps && cell !in fromFlat) {
                        record.set(job.dimension, tx, tz, hashes.size, cell, hashes[cell], flat.fetchedAt)
                    } else if (blueMaps) flatLeft += tx to tz
                }
                if (fromFlat.isEmpty()) return
                val looked = syncSurfaceTile(
                    job, tx, tz, tileSize, forceNetwork = false, checkContentHash = true,
                    minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                ) { changedAfterOver(it, tx, tz, tileSize, fromFlat) }
                if (looked.againAt > 0L) flatHeld[tx to tz] = looked.againAt
                if (looked.failed) flatChecked.changed(tx to tz)
                if (!looked.done || job.stopped) return
                for (cell in fromFlat.keys) {
                    if (!has3dGround(job, tx, tz, tileSize, cell)) record.set(job.dimension, tx, tz, hashes.size, cell, hashes[cell], flat.fetchedAt)
                }
            }

            /** The flat tiles over 3D ground, the nearest first. */
            fun flatOver3d(): List<Pair<Int, Int>> {
                if (rebuilder == null || hiresTextures == null) return emptyList()
                val radius = if (job.source != Config.TerrainFillSource.HYBRID || job.copies.isNotEmpty()) syncRadius
                else if (syncRadius == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(syncRadius, TerrainFill.HYBRID_3D_RADIUS)
                return buildSurfaceSpiral(rendered, tileSize, playerChunkX, playerChunkZ, radius)
            }

            fun rebuildQueues(centreCx: Int, centreCz: Int, radiusBlocks: Int): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
                // Bobby and Distant Horizons are not gone through: only what changes is looked at.
                if (!job.voxyEnabled && !job.worldMapEnabled) return emptyList<Pair<Int, Int>>() to emptyList()
                val surface = buildSurfaceSpiral(rendered, tileSize, centreCx, centreCz, radiusBlocks)
                val hl = hiresLayout
                if (!job.voxy3d || hl == null || rebuilder == null || hiresTextures == null) {
                    return emptyList<Pair<Int, Int>>() to surface
                }
                val hiresRadius = if (job.source == Config.TerrainFillSource.HYBRID) {
                    if (radiusBlocks == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(radiusBlocks, TerrainFill.HYBRID_3D_RADIUS)
                } else radiusBlocks
                val hires = buildHiresSpiral(rendered, tileSize, hl, centreCx, centreCz, hiresRadius)
                val overCap = job.source == Config.TerrainFillSource.HYBRID &&
                    job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
                val outerSurface = if (job.worldMapEnabled || overCap) {
                    surface
                } else if (job.source == Config.TerrainFillSource.HYBRID && (radiusBlocks == 0 || radiusBlocks > TerrainFill.HYBRID_3D_RADIUS)) {
                    surface.filter { (tx, tz) ->
                        val bx = centreCx * 16 + 8
                        val bz = centreCz * 16 + 8
                        abs(tx * tileSize + tileSize / 2 - bx) > TerrainFill.HYBRID_3D_RADIUS ||
                            abs(tz * tileSize + tileSize / 2 - bz) > TerrainFill.HYBRID_3D_RADIUS
                    }
                } else emptyList()
                return hires to outerSurface
            }

            var spiralCenterX = playerChunkX
            var spiralCenterZ = playerChunkZ
            var spiralRadius = syncRadius
            var discoveredAtX = spiralCenterX
            var discoveredAtZ = spiralCenterZ
            var discoveredRadius = spiralRadius
            fun rediscover() {
                val cx = playerChunkX
                val cz = playerChunkZ
                val radius = syncRadius
                rendered.addAll(TerrainFill.discoverSurfaceTiles(job.blueMap, job.map, layout, cx * 16 + 8, cz * 16 + 8, radius) { job.stopped }.tiles)
                discoveredAtX = cx
                discoveredAtZ = cz
                discoveredRadius = radius
            }
            var (hiresQueue, surfaceQueue) = rebuildQueues(spiralCenterX, spiralCenterZ, spiralRadius)
            var hiresIndex = 0
            var surfaceIndex = 0
            var budgetFull = job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
            // Checked soon after you join, for what changed while you were away; not again each time you change dimension.
            val startedAt = System.currentTimeMillis()
            var lastRevalidatedAt = FlatRecord.countFrom(startedAt, job.session.flatRecord.checkedAt[job.dimension])
            // Warm the active sync indexes on the worker thread so the settings screen never reads them from disk.
            if (job.voxyEnabled) job.session.voxySyncIndex.count(job.dimension)
            if (job.worldMapEnabled) job.session.worldMapSyncIndex.count(job.dimension)
            job.totalTiles = hiresQueue.size + surfaceQueue.size
            job.doneTiles = 0
            job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
            job.totalSurfaceTiles = surfaceQueue.size
            job.doneSurfaceTiles = 0
            job.worldMapCaughtUp = surfaceQueue.isEmpty()
            var spiralStep = 0
            var checkStep = 0
            var copyStep = 0
            var lastSavedAt = System.currentTimeMillis()
            var heardPutAt = lastSavedAt

            while (!job.stopped) {
                while (!job.stopped && (
                    gameBusy ||
                        MemoryGuard.game.low ||
                        !TerrainFill.syncMayWork() ||
                        job.session.tiles.busy.get() > 0 ||
                        System.currentTimeMillis() < nextRetryAt ||
                        (job.voxyEnabled && VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE) ||
                        (!job.voxyEnabled && job.worldMapEnabled && MapMods.adapter?.liveSyncQueueFull() == true)
                    )
                ) {
                    if (MemoryGuard.game.low) {
                        synchronized(tileCache) { tileCache.clear() }
                        synchronized(hiresCache) { hiresCache.clear() }
                        synchronized(sharedDecoded) { sharedDecoded.clear() }
                        lowresSource.clear()
                    }
                    Thread.sleep(200)
                }
                if (job.stopped) break

                val now = System.currentTimeMillis()
                // Seldom, as it touches the whole record and that is then written whole ([Session.saveRecords]).
                noteHeard(job, put = now - heardPutAt >= PUT_HEARD_EVERY_MS)
                if (now - heardPutAt >= PUT_HEARD_EVERY_MS) heardPutAt = now
                if (now - lastSavedAt >= SAVE_EVERY_MS) {
                    lastSavedAt = now
                    job.session.saveVoxySync()
                    job.session.records.saveMapSync()
                    job.session.dhGround.save()
                }
                // `review-1.11.md` P2 #10: catch-up after missed SSE events or periodic revalidation.
                if (FlatRecord.checkDue(now - lastRevalidatedAt, job.revalidateRequested, job.caughtUp, checkedOnce, job.session.hearsChangesOf(job.map))) {
                    checkedOnce = true
                    checksBegun = true
                    job.revalidateRequested = false
                    lastRevalidatedAt = now
                    job.session.flatRecord.checkedAt[job.dimension] = now
                    checkContentOnSpiral = true
                    // A missed event can mean both changed and newly rendered tiles. Drop cached
                    // revisions before checking content, otherwise the periodic pass compares old hashes.
                    synchronized(tileCache) { tileCache.clear() }
                    synchronized(hiresCache) { hiresCache.clear() }
                    synchronized(sharedDecoded) { sharedDecoded.clear() }
                    lowresSource.clear()
                    worldMapGuesses.clear()
                    if (now - startedAt >= SAVE_EVERY_MS) rediscover() // else just done
                    val updated = rebuildQueues(playerChunkX, playerChunkZ, syncRadius)
                    hiresQueue = updated.first
                    surfaceQueue = updated.second
                    hiresIndex = 0
                    surfaceIndex = 0
                    job.totalTiles = hiresQueue.size + surfaceQueue.size
                    job.doneTiles = 0
                    job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
                    job.totalSurfaceTiles = surfaceQueue.size
                    job.doneSurfaceTiles = 0
                    job.worldMapCaughtUp = surfaceQueue.isEmpty()
                    // The 3D ground is checked by the flat tiles over it, not by downloading all of it again.
                    flatTried.clear()
                    flatToCheck.clear()
                    changedCells.clear()
                    job.copySync.cells.clear()
                    copyTries.clear()
                    flatChecked.clear()
                    flatLeft.clear()
                    surfaceChecked.clear()
                    leftToServer.clear()
                    flatToCheck += flatOver3d()
                }

                val liveHires = if (hiresLayout != null && rebuilder != null && hiresTextures != null && (!job.voxy3d || emptySection != null)) {
                    job.liveHiresQueue.pollReady(now, HIRES_DEBOUNCE_MS, HIRES_MAX_DEBOUNCE_MS)
                } else null
                if (liveHires != null) {
                    val saidAt = job.liveHiresQueue.polledSaidAt
                    job.hiresInWork = liveHires to saidAt
                    var left = job.voxy3d
                    val effectiveLimit = if (job.source == Config.TerrainFillSource.HYBRID) {
                        if (syncRadius == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(syncRadius, TerrainFill.HYBRID_3D_RADIUS)
                    } else syncRadius
                    // Kept from before this change.
                    synchronized(hiresCache) { hiresCache[liveHires]?.let { if (it.fetchedAt <= saidAt) hiresCache.remove(liveHires) } }
                    var copiesLeft = job.copies.isNotEmpty()
                    if (job.voxy3d && hiresTileInRadius(liveHires.first, liveHires.second, hiresLayout!!, playerChunkX, playerChunkZ, effectiveLimit)) {
                        // Downloaded since, as a neighbour of another: it has the change already.
                        var kept = synchronized(hiresCache) { hiresCache[liveHires] }
                        val looked = syncHiresTile(
                            job, hiresLayout, hiresTextures!!, liveHires.first, liveHires.second,
                            forceNetwork = true, checkContentHash = true, minSectionY, rebuilder!!, emptySection!!, { x, z, force, since ->
                                val known = kept.takeIf { force && x to z == liveHires }
                                kept = null // once: asked again, it is not new enough
                                if (known != null) FetchResult.Hit(known) else fetchHiresTile(x, z, force, since)
                            },
                        ) { saidAt }
                        // Still the news of [saidAt], however late it is written: you may have been there since.
                        if (looked.failed && now - saidAt < LIVE_RETRY_FOR_MS) job.liveHiresQueue.again(liveHires.first, liveHires.second, saidAt, now + LIVE_RETRY_WAIT_MS)
                        else if (looked.againAt > 0L) job.liveHiresQueue.again(liveHires.first, liveHires.second, saidAt, looked.againAt)
                        left = !looked.done && !job.liveHiresQueue.contains(liveHires)
                    }
                    // After Voxy, whose download is used again.
                    if (job.copies.isNotEmpty() && hiresTileInRadius(liveHires.first, liveHires.second, hiresLayout!!, playerChunkX, playerChunkZ, syncRadius)) {
                        val looked = syncCopies(job.copies, liveHires.first, liveHires.second, seenAt = now, oldUntil = saidAt)
                        if ((looked.failed || looked.later) && now - saidAt < LIVE_RETRY_FOR_MS) {
                            job.liveHiresQueue.again(liveHires.first, liveHires.second, saidAt, now + LIVE_RETRY_WAIT_MS)
                        }
                        copiesLeft = !looked.settled && !job.liveHiresQueue.contains(liveHires)
                    }
                    // Out of range or not written: found again by its flat tile, when you get there.
                    if (left || copiesLeft) leaveOpen(job, liveHires.first, liveHires.second, saidAt, left, copiesLeft).forEach(flatChecked::changed)
                    if (!job.stopped) job.hiresInWork = null
                    continue
                }

                val worldMapQueueFull = job.worldMapEnabled && MapMods.adapter?.liveSyncQueueFull() == true
                if (!worldMapQueueFull) {
                    val live = job.liveQueue.pollReady(now, DEBOUNCE_MS, MAX_DEBOUNCE_MS)
                    if (live != null) {
                        // `review-1.11.md` P1 #2: expose tile in `rendered` & invalidate both caches BEFORE LowresSource reads it.
                        rendered.add(live)
                        synchronized(tileCache) { tileCache.remove(live) }
                        lowresSource.invalidate(live.first, live.second)
                        surfaceBuilder?.invalidateTile(live.first, live.second)
                        // Out of range it is checked when you get there.
                        flatChecked.changed(live)
                        surfaceChecked.changed(live)
                        val chunkX = playerChunkX
                        val chunkZ = playerChunkZ
                        val radius = syncRadius
                        if (tileInRadius(live.first, live.second, tileSize, chunkX, chunkZ, radius)) {
                            val saidAt = job.liveQueue.polledSaidAt
                            val looked = syncSurfaceTile(
                                job, live.first, live.second, tileSize, forceNetwork = true, checkContentHash = true,
                                minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                            )
                            if (serverHasSome(job, live.first, live.second, tileSize)) leftToServer += live
                            if (!looked.failed && !serverHasAll(job, job.mods, live.first, live.second, tileSize)) surfaceChecked.checked(live, chunkX, chunkZ, radius)
                            if (looked.failed && now - saidAt < LIVE_RETRY_FOR_MS) job.liveQueue.again(live.first, live.second, saidAt, now + LIVE_RETRY_WAIT_MS)
                            // Which of its squares changed: those may be ground you explored. And what it looks like
                            // now goes on record, so a change made while you are away stands out.
                            else if ((job.voxyEnabled || job.copies.isNotEmpty()) && live !in flatToCheck) flatToCheck += live
                        }
                        continue
                    }

                    val sharedCoord = synchronized(job.sharedUpdateQueue) { job.sharedUpdateQueue.removeFirstOrNull() }
                    if (sharedCoord != null) {
                        val key = TileStore.Key(job.map, 1, sharedCoord.first, sharedCoord.second)
                        val hasShared = synchronized(sharedDecoded) { sharedDecoded.containsKey(key) }
                        if (hasShared && tileInRadius(sharedCoord.first, sharedCoord.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                            rendered.add(sharedCoord)
                            synchronized(tileCache) { tileCache.remove(sharedCoord) }
                            lowresSource.invalidate(sharedCoord.first, sharedCoord.second)
                            surfaceBuilder?.invalidateTile(sharedCoord.first, sharedCoord.second)
                            syncSurfaceTile(
                                job, sharedCoord.first, sharedCoord.second, tileSize, forceNetwork = false, checkContentHash = true,
                                minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                            )
                        }
                        continue
                    }
                }

                // Tiles that failed a while ago, by content: a chunk may have been built without them.
                val hiresAgain = if (job.voxy3d && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null) {
                    job.hiresRetry.next(now)
                } else null
                if (hiresAgain != null) {
                    if (hiresTileInRadius(hiresAgain.first, hiresAgain.second, hiresLayout!!, playerChunkX, playerChunkZ, syncRadius)) {
                        syncHiresTile(
                            job, hiresLayout, hiresTextures!!, hiresAgain.first, hiresAgain.second,
                            forceNetwork = false, checkContentHash = true, minSectionY, rebuilder!!, emptySection!!, ::fetchHiresTile,
                        )
                    } else job.hiresRetry.done(hiresAgain)
                    continue
                }
                val surfaceAgain = if (worldMapQueueFull) null else job.surfaceRetry.next(now)
                if (surfaceAgain != null) {
                    if (tileInRadius(surfaceAgain.first, surfaceAgain.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                        syncSurfaceTile(
                            job, surfaceAgain.first, surfaceAgain.second, tileSize, forceNetwork = false, checkContentHash = true,
                            minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                        )
                    } else job.surfaceRetry.done(surfaceAgain)
                    continue
                }

                // In turns with new ground, so neither waits for all of the other.
                val cell = if (hiresIndex < hiresQueue.size && ++checkStep % 2 != 0) null else changedCells.removeFirstOrNull()
                if (cell != null && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null) {
                    synchronized(hiresCache) { hiresCache.entries.removeIf { (tile, kept) -> kept == null || !hasChange(tile, kept, cell.seenAt) } }
                    val (x, z) = FlatRecord.blocks(cell.tx, cell.tz, tileSize, cell.cell)
                    var looked = Looked(true)
                    looking = true
                    for ((hx, hz) in FlatRecord.hiresOver(x, z, hiresLayout)) {
                        looked += syncHiresTile(
                            job, hiresLayout, hiresTextures, hx, hz, forceNetwork = false, checkContentHash = true,
                            minSectionY, rebuilder, emptySection, ::fetchHiresTile,
                        ) { pos ->
                            // The square changed, not all that its 3D tiles cover.
                            if (pos.maxBlockX >= x.first && pos.minBlockX <= x.last && pos.maxBlockZ >= z.first && pos.minBlockZ <= z.last) cell.changedAfter else 0L
                        }
                    }
                    looking = false
                    if (looked.againAt > 0L) flatHeld[cell.tx to cell.tz] = looked.againAt
                    // Anything not looked at, held back or not written stays off the record, for the next check.
                    if (!looked.settled) flatLeftOver(cell.tx to cell.tz)
                    if (looked.done && !job.stopped) job.session.flatRecord.set(job.dimension, cell.tx, cell.tz, cell.cells, cell.cell, cell.hash, cell.seenAt)
                    continue
                }
                val copyCell = if (hiresIndex < hiresQueue.size && ++copyStep % 2 != 0) null else job.copySync.cells.removeFirstOrNull()
                if (copyCell != null && hiresLayout != null) {
                    val (x, z) = FlatRecord.blocks(copyCell.tx, copyCell.tz, tileSize, copyCell.cell)
                    var settled = true
                    var again = false
                    for ((hx, hz) in FlatRecord.hiresOver(x, z, hiresLayout)) {
                        val looked = syncCopies(listOf(copyCell.copy), hx, hz, seenAt = copyCell.seenAt, oldUntil = copyCell.oldUntil)
                        settled = looked.settled && settled
                        again = again || looked.failed || looked.later
                    }
                    holdFlat(copyCell.tx to copyCell.tz, again)
                    // As with Voxy's: what is not up to date stays off the record.
                    if (settled && job.isHere()) {
                        copyCell.copy.flat.set(job.dimension, copyCell.tx, copyCell.tz, copyCell.cells, copyCell.cell, copyCell.hash, copyCell.seenAt)
                    }
                    continue
                }
                flatHeld.entries.firstOrNull { it.value <= now }?.key?.let { due ->
                    flatHeld.remove(due)
                    synchronized(tileCache) { tileCache.remove(due) }
                    if (due !in flatToCheck) flatToCheck += due
                }
                val flat = flatToCheck.removeFirstOrNull()
                if (flat != null) {
                    if (tileInRadius(flat.first, flat.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) compareFlat(flat.first, flat.second)
                    else flatChecked.changed(flat)
                    continue
                }

                val reachedBudget = job.source == Config.TerrainFillSource.HYBRID && !budgetFull &&
                    job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
                if (reachedBudget || abs(playerChunkX - spiralCenterX) >= REORDER_CHUNKS || abs(playerChunkZ - spiralCenterZ) >= REORDER_CHUNKS || spiralRadius != syncRadius) {
                    if (reachedBudget) budgetFull = true
                    spiralCenterX = playerChunkX
                    spiralCenterZ = playerChunkZ
                    spiralRadius = syncRadius
                    if (discoveredRadius != spiralRadius || (spiralRadius > 0 && (
                            abs(spiralCenterX - discoveredAtX) >= maxOf(1, tileSize / 16) ||
                                abs(spiralCenterZ - discoveredAtZ) >= maxOf(1, tileSize / 16)
                            ))) rediscover()
                    val updated = rebuildQueues(spiralCenterX, spiralCenterZ, spiralRadius)
                    hiresQueue = updated.first
                    surfaceQueue = updated.second
                    hiresIndex = 0
                    surfaceIndex = 0
                    job.totalTiles = hiresQueue.size + surfaceQueue.size
                    job.doneTiles = 0
                    job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
                    job.totalSurfaceTiles = surfaceQueue.size
                    job.doneSurfaceTiles = 0
                    job.worldMapCaughtUp = surfaceQueue.isEmpty()
                    leftToServer.removeIf { tile ->
                        val out = !serverHasSome(job, tile.first, tile.second, tileSize)
                        if (out) {
                            flatChecked.changed(tile)
                            surfaceChecked.changed(tile)
                        }
                        out
                    }
                    // While BlueMap is listened to there is no other full check, so ground you come to is checked now.
                    if (checksBegun) {
                        val waiting = flatToCheck.toHashSet()
                        flatOver3d().filterTo(flatToCheck) {
                            it !in waiting && ((it in flatLeft && in3dRange(it.first, it.second)) || flatChecked.due(it, spiralCenterX, spiralCenterZ, spiralRadius))
                        }
                    }
                }

                val canHires = job.voxy3d && hiresIndex < hiresQueue.size && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null
                val canSurface = surfaceIndex < surfaceQueue.size && !worldMapQueueFull
                val pickSurface = canSurface && (!canHires || (++spiralStep % 2 == 0))
                if (pickSurface) {
                    val (tx, tz) = surfaceQueue[surfaceIndex++]
                    val chunkX = playerChunkX
                    val chunkZ = playerChunkZ
                    val radius = syncRadius
                    val check = checkContentOnSpiral || (checksBegun && surfaceChecked.due(tx to tz, chunkX, chunkZ, radius))
                    if (check && job.voxyEnabled && flatChecked.due(tx to tz, chunkX, chunkZ, radius)) compareFlat(tx, tz)
                    looking = check
                    val looked = syncSurfaceTile(
                        job, tx, tz, tileSize, forceNetwork = false, checkContentHash = check,
                        minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                    )
                    looking = false
                    if (serverHasSome(job, tx, tz, tileSize)) leftToServer += tx to tz
                    if (check && !looked.failed && !serverHasAll(job, job.mods, tx, tz, tileSize)) surfaceChecked.checked(tx to tz, chunkX, chunkZ, radius)
                    job.doneTiles = hiresIndex + surfaceIndex
                    job.doneSurfaceTiles = surfaceIndex
                    if (surfaceIndex >= surfaceQueue.size) job.worldMapCaughtUp = true
                    if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
                } else if (canHires) {
                    val (hx, hz) = hiresQueue[hiresIndex++]
                    syncHiresTile(
                        job, hiresLayout, hiresTextures, hx, hz, forceNetwork = false,
                        checkContentHash = false, minSectionY, rebuilder, emptySection, ::fetchHiresTile,
                        beforeFetch = { recordFlat(hx, hz) },
                    )
                    job.doneTiles = hiresIndex + surfaceIndex
                    if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
                } else {
                    if (!canHires && surfaceIndex >= surfaceQueue.size) {
                        job.caughtUp = true
                        job.worldMapCaughtUp = true
                        // Counted from the end of a check, so a long one is not followed at once by the next.
                        if (checkContentOnSpiral) {
                            lastRevalidatedAt = now
                            job.session.flatRecord.checkedAt[job.dimension] = now
                        }
                        checkContentOnSpiral = false
                    }
                    Thread.sleep(if (worldMapQueueFull) 150 else 500)
                }
            }
        } catch (_: InterruptedException) {
            // Stopped cleanly.
        } catch (e: Exception) {
            if (!job.stopped) {
                job.error = e.message ?: e.javaClass.simpleName
                restarts.failed(System.nanoTime())
                job.failed = true
                Log.warn("Live sync stopped: {}", e.toString())
            }
        } catch (e: OutOfMemoryError) {
            // Started again by [tick] once there is room.
            MemoryGuard.game.ranOut()
            Log.warn("Live sync ran out of memory; it starts again when there is room")
        } catch (e: LinkageError) {
            // Another version of a map mod than this was made for: every try ends so.
            job.error = e.toString()
            restarts.failed(System.nanoTime())
            job.failed = true
            Log.warn("Live sync stopped: {}", e.toString())
        } finally {
            // `review-1.11.md` P2 #7: always mark stopped so tick() can recover if the worker dies.
            job.stopped = true
            leaveWaitingOpen(job)
            job.session.saveVoxySync()
            job.session.records.saveMapSync()
            job.session.flatRecord.save()
            job.session.saveCopies()
        }
    }

    private class PlannedChunk(val pos: ChunkPos, val action: VoxySyncPolicy.ChunkAction, val syncedPacked: Int, val seenMs: Long)
    private class PlannedWorldMapChunk(val pos: ChunkPos, val action: WorldMapSyncPolicy.ChunkAction, val syncedPacked: Int)

    /** [changedAfter] says for a chunk when the tile is known to have changed after, or 0 ([VoxySyncPolicy.isNewer]). */
    private fun syncHiresTile(
        job: Job,
        layout: BlueMap.HiresLayout,
        textures: ChunkRebuilder.Textures,
        hx: Int,
        hz: Int,
        forceNetwork: Boolean,
        checkContentHash: Boolean,
        minSectionY: Int,
        rebuilder: ChunkRebuilder,
        emptySection: LevelChunkSection,
        fetchTile: (Int, Int, Boolean, String?) -> FetchResult<DecodedHires>,
        beforeFetch: () -> Unit = {},
        changedAfter: (ChunkPos) -> Long = { 0L },
    ): Looked {
        val minBx = layout.blockX(hx)
        val maxBx = minBx + layout.tileSize - 1
        val minBz = layout.blockZ(hz)
        val maxBz = minBz + layout.tileSize - 1
        val minCx = Math.floorDiv(minBx, 16)
        val maxCx = Math.floorDiv(maxBx, 16)
        val minCz = Math.floorDiv(minBz, 16)
        val maxCz = Math.floorDiv(maxBz, 16)

        val index = job.session.voxySyncIndex
        val visits = job.session.visits
        val coverBeforeMs = job.session.server.coverBefore[job.dimension] ?: 0L
        val radiusChunks = if (syncRadius == 0) Int.MAX_VALUE else syncRadius / 16
        val cxCentre = playerChunkX
        val czCentre = playerChunkZ
        val over3dCap = job.source == Config.TerrainFillSource.HYBRID &&
            index.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
        val nowMs = System.currentTimeMillis()
        val coord = hx to hz
        if (forceNetwork) synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires.remove(coord) }

        var skipped = false
        val candidates = ArrayList<ChunkPos>(4)
        for (cz in minCz..maxCz) for (cx in minCx..maxCx) {
            if ((syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) || ServerData.covers("Voxy", job.dimension, cx, cz)) {
                if (VoxySyncIndex.isHires3d(index.get(job.dimension, cx, cz)) || changedAfter(ChunkPos(cx, cz)) > 0L) skipped = true
                continue
            }
            // Loaded, the game keeps Voxy's own up to date.
            if (isLoadedNow(job.dimension, cx, cz)) {
                if (!isInDimension(job.dimension)) skipped = true
                continue
            }
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return Looked(!skipped)

        val target = job.target ?: return Looked(false)
        var againAt = 0L
        val planned = ArrayList<PlannedChunk>(candidates.size)
        for ((section, group) in candidates.groupBy { (it.x() shr 1) to (it.z() shr 1) }) {
            var mask = -1
            for (pos in group) {
                var synced = index.get(job.dimension, pos.x(), pos.z())
                if (over3dCap && !VoxySyncIndex.isHires3d(synced)) continue
                val emptyInVoxy = when {
                    synced > 0 -> false
                    index.isExternal(job.dimension, pos.x(), pos.z()) -> false
                    else -> {
                        if (mask == -1) mask = target.wantsSectionColumn(section.first, section.second)
                        val bit = ((pos.z() and 1) shl 1) or (pos.x() and 1)
                        val isAir = (mask and (1 shl bit)) != 0
                        if (!isAir) {
                            index.markExternal(job.dimension, pos.x(), pos.z())
                            synced = index.get(job.dimension, pos.x(), pos.z())
                        }
                        isAir
                    }
                }
                val seenMs = job.session.seenInVoxyMillis(job.dimension, pos.x(), pos.z())
                val action = VoxySyncPolicy.planChunk(
                    isLoadedNow = false,
                    emptyInVoxy = emptyInVoxy,
                    syncedPacked = synced,
                    visitSeenMs = seenMs,
                    coverBeforeMs = coverBeforeMs,
                    targetHires3d = true,
                    allowQualityDowngrade = false,
                    isLiveSse = forceNetwork,
                    checkContentHash = checkContentHash,
                    nowMs = nowMs,
                )
                if (synced <= 0 && !emptyInVoxy) againAt = maxOf(againAt, VoxySyncPolicy.lookAgainAt(seenMs, changedAfter(pos), nowMs))
                if (action != VoxySyncPolicy.ChunkAction.SKIP) planned += PlannedChunk(pos, action, synced, seenMs)
            }
        }
        fun looked(settled: Boolean, failed: Boolean = false) = Looked(settled, failed, if (job.hiresUndated == false) 0L else againAt)
        if (planned.isEmpty()) return looked(!skipped)

        val allTileNewer = planned.all { it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }
        // Without a date the tile would be thrown away once downloaded ([VoxySyncPolicy.shouldApplyTile]).
        if (job.hiresUndated == true && allTileNewer &&
            planned.all { it.seenMs > 0L && !VoxySyncPolicy.isNewer(it.seenMs, 0L, changedAfter(it.pos), nowMs) }
        ) return looked(!skipped)
        if (!forceNetwork && !checkContentHash && allTileNewer) {
            val lastChecked = synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] }
            if (lastChecked != null && nowMs - lastChecked < RECHECK_VISITED_MS) return Looked(true)
        }
        val ims = if (!forceNetwork && !checkContentHash && allTileNewer) {
            VoxySyncPolicy.ifModifiedSinceHeader(planned.minOf { it.seenMs }, job.blueMap.serverClockOffsetMs)
        } else null

        beforeFetch()
        var settled = !skipped
        var failed = false
        // For ground you explored, no tile kept from before you had been gone long enough.
        val downloadedFrom = planned.maxOf {
            if (it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER && it.seenMs > 0L && VoxySyncPolicy.isNewer(it.seenMs, 0L, changedAfter(it.pos), nowMs)) {
                it.seenMs + VoxySyncPolicy.UNDATED_GRACE_MS
            } else 0L
        }
        fun fetchRecent(tx: Int, tz: Int, force: Boolean, since: String?): FetchResult<DecodedHires> {
            val reply = fetchTile(tx, tz, force, since)
            return if (reply is FetchResult.Hit && reply.value.fetchedAt < downloadedFrom) fetchTile(tx, tz, true, null) else reply
        }
        val primary = when (val reply = fetchRecent(hx, hz, forceNetwork, ims)) {
            is FetchResult.Hit -> reply.value
            is FetchResult.NotModified -> {
                if (allTileNewer) synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] = nowMs }
                return looked(settled)
            }
            is FetchResult.Empty -> return looked(settled && !job.stopped)
            is FetchResult.Failed -> return looked(settled = false, failed = true)
        }

        val loaded = HashMap<Pair<Int, Int>, DecodedHires>(4).apply { put(hx to hz, primary) }
        val minTx = layout.tileX(minCx * 16)
        val maxTx = layout.tileX(maxCx * 16 + 15)
        val minTz = layout.tileZ(minCz * 16)
        val maxTz = layout.tileZ(maxCz * 16 + 15)
        for (tx in minTx..maxTx) for (tz in minTz..maxTz) {
            if (tx == hx && tz == hz) continue
            when (val extra = fetchRecent(tx, tz, false, null)) {
                is FetchResult.Hit -> loaded[tx to tz] = extra.value
                is FetchResult.Failed -> {
                    settled = false
                    failed = true
                }
                is FetchResult.NotModified, is FetchResult.Empty -> {}
            }
        }
        val allTiles = loaded.values.map { it.tile }

        val stage2Now = System.currentTimeMillis()
        var anyApplied = false
        for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
            if (job.stopped) return looked(false)
            while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
            if (job.stopped) return looked(false)

            val hashes = HashMap<ChunkPos, Int>(group.size)
            val oldMax = HashMap<ChunkPos, Int>(group.size)
            val actions = HashMap<ChunkPos, VoxySyncPolicy.ChunkAction>(group.size)
            val seenMap = HashMap<ChunkPos, Long>(group.size)
            val packedMap = HashMap<ChunkPos, Int>(group.size)
            val toBuild = ArrayList<ChunkPos>(group.size)
            for (item in group) {
                val overlapping = ArrayList<Pair<Int, Int>>(4)
                for (tx in layout.tileX(item.pos.minBlockX)..layout.tileX(item.pos.maxBlockX)) {
                    for (tz in layout.tileZ(item.pos.minBlockZ)..layout.tileZ(item.pos.maxBlockZ)) overlapping += tx to tz
                }
                // `review-1.11.md` P1 #4: never replace an existing chunk if any overlapping hires tile failed.
                val present = overlapping.mapNotNull { loaded[it] }
                if (present.isEmpty() || (item.action != VoxySyncPolicy.ChunkAction.FILL_EMPTY && present.size != overlapping.size)) continue
                // `review-1.11.md` P2 #9: deterministic combined hash across all overlapping hires tiles.
                val sortedHashes = overlapping.sortedWith(compareBy({ it.first }, { it.second })).mapNotNull { loaded[it]?.hash24 }.toIntArray()
                val combinedHash = VoxySyncIndex.combineHashes24(sortedHashes)
                val maxModMs = present.maxOf { it.modifiedAtMs }
                if (VoxySyncPolicy.shouldApplyTile(
                        action = item.action,
                        syncedPacked = item.syncedPacked,
                        targetHires3d = true,
                        visitSeenMs = item.seenMs,
                        tileModifiedMs = maxModMs,
                        tileHash24 = combinedHash,
                        isLiveSse = forceNetwork,
                        changedAfterMs = if (primary.modifiedAtMs == 0L) changedAfter(item.pos) else 0L,
                        nowMs = stage2Now,
                    )
                ) {
                    hashes[item.pos] = combinedHash
                    if (item.syncedPacked > 0) oldMax[item.pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(item.syncedPacked)
                    actions[item.pos] = item.action
                    seenMap[item.pos] = item.seenMs
                    packedMap[item.pos] = item.syncedPacked
                    toBuild += item.pos
                }
            }
            if (toBuild.isEmpty()) continue
            anyApplied = true
            val built = rebuilder.build(toBuild, allTiles, textures)
            for (chunk in built) {
                if (job.stopped) return looked(false)
                // `review-1.11.md` P1 #1: re-validate loaded state, visit grace, and index right before accept.
                if (isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z())) {
                    settled = false
                    continue
                }
                val plannedSeen = seenMap[chunk.pos] ?: 0L
                val action = actions[chunk.pos] ?: continue
                // `review-1.11.md` P1 #3: record index only after Voxy confirms all sections were accepted.
                if (target.deliver(job.session, job.dimension, chunk, action, packedMap.getValue(chunk.pos), plannedSeen,
                        hashes.getValue(chunk.pos), true, oldMax[chunk.pos], emptySection,
                        canStillIngest = { !job.stopped && !isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z()) && !ServerData.covers("Voxy", job.dimension, chunk.pos.x(), chunk.pos.z()) },
                    )) {
                    job.syncedNow.incrementAndGet()
                } else settled = false
            }
        }
        if (!anyApplied && !forceNetwork && !checkContentHash && allTileNewer) {
            synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] = stage2Now }
        }
        return looked(settled, failed)
    }

    /** Whether [mods] all get every chunk under flat tile ([tx], [tz]) from the server. */
    private fun serverHasAll(job: Job, mods: List<String>, tx: Int, tz: Int, tileSize: Int): Boolean {
        val range = ServerData.range ?: return false
        return mods.isNotEmpty() && mods.all { range.coversAll(it, job.dimension, (tx * tileSize) shr 4, (tz * tileSize) shr 4, (tx * tileSize + tileSize - 1) shr 4, (tz * tileSize + tileSize - 1) shr 4) }
    }

    /** Whether some mod gets some chunk under it from the server. */
    private fun serverHasSome(job: Job, tx: Int, tz: Int, tileSize: Int): Boolean {
        val range = ServerData.range ?: return false
        return job.mods.any { range.coversSome(it, job.dimension, (tx * tileSize) shr 4, (tz * tileSize) shr 4, (tx * tileSize + tileSize - 1) shr 4, (tz * tileSize + tileSize - 1) shr 4) }
    }

    /** Whether Voxy has a chunk from BlueMap's 3D tiles in square [cell] of flat tile ([tx], [tz]). */
    private fun has3dGround(job: Job, tx: Int, tz: Int, tileSize: Int, cell: Int): Boolean {
        val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
        for (cz in (z.first shr 4)..(z.last shr 4)) for (cx in (x.first shr 4)..(x.last shr 4)) {
            if (VoxySyncIndex.isHires3d(job.session.voxySyncIndex.get(job.dimension, cx, cz))) return true
        }
        return false
    }

    /** Whether you were in a chunk under a flat tile's square, not loaded now, by [until] at the latest and not since. */
    private fun hasOlderVisit(job: Job, tx: Int, tz: Int, tileSize: Int, cell: Int, until: Long): Boolean {
        val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
        for (cz in (z.first shr 4)..(z.last shr 4)) for (cx in (x.first shr 4)..(x.last shr 4)) {
            if (job.session.voxySyncIndex.get(job.dimension, cx, cz) > 0) continue
            if (job.session.seenInVoxyMillis(job.dimension, cx, cz) in 1L..until && !isLoadedNow(job.dimension, cx, cz)) return true
        }
        return false
    }

    /** The latest of the times in [cells], by square of a flat tile, whose square has some of chunk [pos]; 0 for none. */
    private fun changedAfterOver(pos: ChunkPos, tx: Int, tz: Int, tileSize: Int, cells: Map<Int, Long>): Long = cells.maxOf { (cell, at) ->
        val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
        if (pos.maxBlockX >= x.first && pos.minBlockX <= x.last && pos.maxBlockZ >= z.first && pos.minBlockZ <= z.last) at else 0L
    }

    private fun syncSurfaceTile(
        job: Job,
        tx: Int,
        tz: Int,
        tileSize: Int,
        forceNetwork: Boolean,
        checkContentHash: Boolean,
        minSectionY: Int,
        builder: SurfaceChunkBuilder?,
        source: LowresSource,
        emptySection: LevelChunkSection?,
        guide: BiomeGuide?,
        worldMapGuesses: MutableMap<Long, BiomeGuide.Guess?>,
        fetchTile: (Int, Int, Boolean, String?) -> FetchResult<DecodedSurface>,
        changedAfter: (ChunkPos) -> Long = { 0L },
    ): Looked {
        val originX = tx * tileSize
        val originZ = tz * tileSize
        val minCx = Math.floorDiv(originX, 16)
        val maxCx = Math.floorDiv(originX + tileSize - 1, 16)
        val minCz = Math.floorDiv(originZ, 16)
        val maxCz = Math.floorDiv(originZ + tileSize - 1, 16)

        val index = job.session.voxySyncIndex
        val wmIndex = job.session.worldMapSyncIndex
        val visits = job.session.visits
        val coverBeforeMs = job.session.server.coverBefore[job.dimension] ?: 0L
        val radiusChunks = if (syncRadius == 0) Int.MAX_VALUE else syncRadius / 16
        val cxCentre = playerChunkX
        val czCentre = playerChunkZ
        val centreBx = cxCentre * 16 + 8
        val centreBz = czCentre * 16 + 8
        val nowMs = System.currentTimeMillis()
        val coord = tx to tz
        if (forceNetwork) synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface.remove(coord) }

        // Ground changed that is too far away now is not dealt with.
        var skipped = false
        val candidates = ArrayList<ChunkPos>(16)
        for (cz in minCz..maxCz) for (cx in minCx..maxCx) {
            if (syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) {
                if (changedAfter(ChunkPos(cx, cz)) > 0L) skipped = true
                continue
            }
            if (isLoadedNow(job.dimension, cx, cz)) continue
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return Looked(!skipped)

        // `review-1.11.md` P2 #6: once 3D budget is full in HYBRID mode, allow surface fallback inside the core.
        val over3dCap = job.source == Config.TerrainFillSource.HYBRID &&
            index.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
        val voxyTarget = job.target
        val voxyWantsTile = job.voxyEnabled && voxyTarget != null && builder != null && emptySection != null && (
            job.source == Config.TerrainFillSource.SURFACE ||
                over3dCap ||
                forceNetwork ||
                checkContentHash ||
                (job.source == Config.TerrainFillSource.HYBRID &&
                    (abs(originX + tileSize / 2 - centreBx) > TerrainFill.HYBRID_3D_RADIUS ||
                        abs(originZ + tileSize / 2 - centreBz) > TerrainFill.HYBRID_3D_RADIUS))
            )
        var againAt = 0L
        val planned = ArrayList<PlannedChunk>(if (voxyWantsTile) candidates.size else 0)
        if (voxyWantsTile) {
            for ((section, group) in candidates.groupBy { (it.x() shr 1) to (it.z() shr 1) }) {
                var mask = -1
                for (pos in group) {
                    val cx = pos.x()
                    val cz = pos.z()
                    if (ServerData.covers("Voxy", job.dimension, cx, cz)) {
                        if (changedAfter(pos) > 0L) skipped = true
                        continue
                    }
                    var synced = index.get(job.dimension, cx, cz)
                    val emptyInVoxy = when {
                        synced > 0 -> false
                        index.isExternal(job.dimension, cx, cz) -> false
                        else -> {
                            if (mask == -1) mask = voxyTarget.wantsSectionColumn(section.first, section.second)
                            val bit = ((cz and 1) shl 1) or (cx and 1)
                            val isAir = (mask and (1 shl bit)) != 0
                            if (!isAir) {
                                index.markExternal(job.dimension, cx, cz)
                                synced = index.get(job.dimension, cx, cz)
                            }
                            isAir
                        }
                    }
                    val allowDowngrade = when (job.source) {
                        Config.TerrainFillSource.SURFACE -> true
                        Config.TerrainFillSource.DETAILED_3D -> false
                        Config.TerrainFillSource.HYBRID ->
                            abs(cx * 16 + 8 - centreBx) > TerrainFill.HYBRID_3D_RADIUS ||
                                abs(cz * 16 + 8 - centreBz) > TerrainFill.HYBRID_3D_RADIUS
                    }
                    val seenMs = job.session.seenInVoxyMillis(job.dimension, cx, cz)
                    val action = VoxySyncPolicy.planChunk(
                        isLoadedNow = false,
                        emptyInVoxy = emptyInVoxy,
                        syncedPacked = synced,
                        visitSeenMs = seenMs,
                        coverBeforeMs = coverBeforeMs,
                        targetHires3d = false,
                        allowQualityDowngrade = allowDowngrade,
                        isLiveSse = forceNetwork,
                        checkContentHash = checkContentHash,
                        nowMs = nowMs,
                    )
                    if (synced <= 0 && !emptyInVoxy) againAt = maxOf(againAt, VoxySyncPolicy.lookAgainAt(seenMs, changedAfter(pos), nowMs))
                    if (action != VoxySyncPolicy.ChunkAction.SKIP) planned += PlannedChunk(pos, action, synced, seenMs)
                }
            }
        }

        val wmPlanned = ArrayList<PlannedWorldMapChunk>(if (job.worldMapEnabled) candidates.size else 0)
        if (job.worldMapEnabled) {
            val preferBlueMap = Config.liveSyncPreferBlueMap
            for (pos in candidates) {
                val cx = pos.x()
                val cz = pos.z()
                if (isShownNow(cx, cz) || ServerData.covers(MapLand.NAME, job.dimension, cx, cz)) continue
                val synced = wmIndex.get(job.dimension, cx, cz)
                val isExternal = wmIndex.isExternal(job.dimension, cx, cz)
                val seenMs = visits.lastSeenMillis(job.dimension, cx, cz)
                val action = WorldMapSyncPolicy.planChunk(
                    isLoadedNow = false,
                    syncedPacked = synced,
                    isExternal = isExternal,
                    isBlueMaps = DownloadedGround.isBlueMaps(job.session, job.dimension, cx, cz),
                    visitSeenMs = seenMs,
                    coverBeforeMs = coverBeforeMs,
                    preferBlueMap = preferBlueMap,
                    isLiveSse = forceNetwork,
                    checkContentHash = checkContentHash,
                    nowMs = nowMs,
                    isServers = ServerGround.isServers(job.session.records, job.dimension, cx, cz),
                )
                if (action != WorldMapSyncPolicy.ChunkAction.SKIP) wmPlanned += PlannedWorldMapChunk(pos, action, synced)
            }
        }

        if (planned.isEmpty() && wmPlanned.isEmpty()) return Looked(!skipped, againAt = againAt)

        val allTileNewer = planned.all { it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER } &&
            wmPlanned.isEmpty()
        if (!forceNetwork && !checkContentHash && allTileNewer) {
            val lastChecked = synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] }
            if (lastChecked != null && nowMs - lastChecked < RECHECK_VISITED_MS) return Looked(true)
        }
        val ims = if (!forceNetwork && !checkContentHash && allTileNewer) {
            val minSeenMs = buildList {
                planned.forEach { add(it.seenMs) }
            }.minOrNull() ?: 0L
            VoxySyncPolicy.ifModifiedSinceHeader(minSeenMs, job.blueMap.serverClockOffsetMs)
        } else null

        // For ground you explored, no tile kept from before you had been gone long enough.
        val downloadedFrom = planned.maxOfOrNull {
            if (it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER && it.seenMs > 0L && VoxySyncPolicy.isNewer(it.seenMs, 0L, changedAfter(it.pos), nowMs)) {
                it.seenMs + VoxySyncPolicy.UNDATED_GRACE_MS
            } else 0L
        } ?: 0L
        fun fetchRecent(x: Int, z: Int, since: String?): FetchResult<DecodedSurface> {
            val reply = fetchTile(x, z, forceNetwork, since)
            return if (reply is FetchResult.Hit && reply.value.fetchedAt < downloadedFrom) fetchTile(x, z, true, null) else reply
        }
        var failed = false
        val fetched = when (val reply = fetchRecent(tx, tz, ims)) {
            is FetchResult.Hit -> reply.value
            is FetchResult.NotModified -> {
                if (allTileNewer) synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = nowMs }
                return Looked(!skipped, againAt = againAt)
            }
            is FetchResult.Empty -> return Looked(!skipped, againAt = againAt)
            is FetchResult.Failed -> return Looked(false, failed = true, againAt = againAt)
        }
        // Keep LowresSource consistent with the freshly fetched tile (`review-1.11.md` P1 #2).
        source.invalidate(tx, tz)
        builder?.invalidateTile(tx, tz)

        val stage2Now = System.currentTimeMillis()
        var anyApplied = false
        var settled = !skipped
        // A 500-block BlueMap tile can split a game chunk. Voxy and the map writer must use
        // the same fresh snapshots from every tile crossing that chunk.
        val snapshots = HashMap<Pair<Int, Int>, DecodedSurface?>()
        snapshots[tx to tz] = fetched
        fun snapshot(x: Int, z: Int): DecodedSurface? {
            val key = x to z
            if (!snapshots.containsKey(key)) {
                val reply = fetchRecent(x, z, null)
                if (reply is FetchResult.Failed) failed = true
                snapshots[key] = (reply as? FetchResult.Hit)?.value
                source.invalidate(x, z)
                builder?.invalidateTile(x, z)
            }
            return snapshots[key]
        }
        fun surfaceTiles(pos: ChunkPos): List<DecodedSurface> =
            BlueMapPicture.tilesOver(pos.minBlockX, pos.minBlockZ, pos.maxBlockX, pos.maxBlockZ, tileSize).mapNotNull { (x, z) ->
                snapshot(x, z)
            }

        if (planned.isNotEmpty() && builder != null && emptySection != null && voxyTarget != null) {
            for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
                if (job.stopped) return Looked(false)
                while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
                if (job.stopped) return Looked(false)

                val hashes = HashMap<ChunkPos, Int>(group.size)
                val oldMax = HashMap<ChunkPos, Int>(group.size)
                val actions = HashMap<ChunkPos, VoxySyncPolicy.ChunkAction>(group.size)
                val seenMap = HashMap<ChunkPos, Long>(group.size)
                val packedMap = HashMap<ChunkPos, Int>(group.size)
                val toBuild = ArrayList<ChunkPos>(group.size)
                for (item in group) {
                    val decoded = surfaceTiles(item.pos)
                    val tiles = decoded.map { it.tile }
                    if (item.action != VoxySyncPolicy.ChunkAction.FILL_EMPTY &&
                        !VoxySyncIndex.hasCompleteSurface(tiles, item.pos.x(), item.pos.z())) continue
                    val hash24 = VoxySyncIndex.chunkHash24(tiles, item.pos.x(), item.pos.z())
                    if (VoxySyncPolicy.shouldApplyTile(
                            action = item.action,
                            syncedPacked = item.syncedPacked,
                            targetHires3d = false,
                            visitSeenMs = item.seenMs,
                            tileModifiedMs = decoded.minOfOrNull { it.modifiedAtMs } ?: 0L,
                            tileHash24 = hash24,
                            isLiveSse = forceNetwork,
                            changedAfterMs = if (decoded.any { it.modifiedAtMs == 0L }) changedAfter(item.pos) else 0L,
                            nowMs = stage2Now,
                        )
                    ) {
                        hashes[item.pos] = hash24
                        if (item.syncedPacked > 0) oldMax[item.pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(item.syncedPacked)
                        actions[item.pos] = item.action
                        seenMap[item.pos] = item.seenMs
                        packedMap[item.pos] = item.syncedPacked
                        toBuild += item.pos
                    }
                }
                if (toBuild.isEmpty()) continue
                anyApplied = true
                val built = builder.build(toBuild, source)
                for (chunk in built) {
                    if (job.stopped) return Looked(false)
                    // `review-1.11.md` P1 #1: re-validate loaded state, visit grace, and index right before accept.
                    if (isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z())) {
                        if (!isInDimension(job.dimension)) settled = false
                        continue
                    }
                    val plannedSeen = seenMap[chunk.pos] ?: 0L
                    val action = actions[chunk.pos] ?: continue
                    // `review-1.11.md` P1 #3: update index only when Voxy accepted every section.
                    if (voxyTarget.deliver(job.session, job.dimension, chunk, action, packedMap.getValue(chunk.pos), plannedSeen,
                            hashes.getValue(chunk.pos), false, oldMax[chunk.pos], emptySection,
                            canStillIngest = { !job.stopped && !isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z()) && !ServerData.covers("Voxy", job.dimension, chunk.pos.x(), chunk.pos.z()) },
                        )) {
                        job.syncedNow.incrementAndGet()
                    } else settled = false
                }
            }
        }

        if (wmPlanned.isNotEmpty()) {
            // BlueMap's 500-block tiles often split a 16-block game chunk. Hash and write
            // that chunk from the same complete collection of source tiles, whichever tile
            // triggered this update. A temporarily missing tile cannot replace old terrain.
            val byRegion = HashMap<Pair<Int, Int>, ArrayList<Triple<ChunkPos, WorldMapSyncPolicy.WriteMode, Int>>>()
            val overServer = newerThanServer(job, fetched, tx, tz, tileSize, wmPlanned)
            for (item in wmPlanned) {
                if (item.action == WorldMapSyncPolicy.ChunkAction.REPLACE_IF_NEWER && item.pos !in overServer) continue
                val tiles = BlueMapPicture.tilesOver(item.pos.minBlockX, item.pos.minBlockZ, item.pos.maxBlockX, item.pos.maxBlockZ, tileSize)
                val complete = tiles.mapNotNull { (x, z) -> snapshot(x, z) }
                if (complete.size != tiles.size) continue
                val hash24 = VoxySyncIndex.chunkHash24(complete.map { it.tile }, item.pos.x(), item.pos.z())
                val mode = WorldMapSyncPolicy.resolveWrite(
                    action = item.action,
                    syncedPacked = item.syncedPacked,
                    tileHash24 = hash24,
                ) ?: continue
                val regionKey = (item.pos.x() shr 5) to (item.pos.z() shr 5)
                byRegion.getOrPut(regionKey) { ArrayList() }.add(Triple(item.pos, mode, hash24))
            }
            for ((regionCoord, items) in byRegion) {
                if (job.stopped) return Looked(false)
                val (rx, rz) = regionCoord
                val picture = BlueMapPicture.RegionPicture(rx, rz)
                val fillEmpty = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
                val replace = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
                val hashes = IntArray(WorldMapLivePatch.CHUNKS_PER_REGION)
                val ground = HashMap<Pair<Int, Int>, BlueMapPicture.Tile>()
                val servers = HashMap<Int, Int>()
                for ((pos, mode, hash24) in items) {
                    val minX = pos.minBlockX - 1
                    val maxX = pos.maxBlockX
                    val minZ = pos.minBlockZ - 1
                    val maxZ = pos.maxBlockZ
                    for ((ntx, ntz) in BlueMapPicture.tilesOver(minX, minZ, maxX, maxZ, tileSize)) {
                        val tile = snapshot(ntx, ntz)?.tile ?: continue
                        picture.fill(tile, minX, minZ, maxX, maxZ)
                        if (minX < picture.originX || minZ < picture.originZ) picture.fillRim(tile)
                    }
                    val idx = (pos.z() and 31) * 32 + (pos.x() and 31)
                    if (picture.countInChunk(idx and 31, idx shr 5) != 256) continue
                    if (mode == WorldMapSyncPolicy.WriteMode.REPLACE) replace.set(idx) else fillEmpty.set(idx)
                    hashes[idx] = hash24
                    overServer[pos]?.let { servers[idx] = it }
                    if (MapMods.adapter?.liveSyncWantsGround == true) WorldMapLivePatch.keepGround(ground, pos.x(), pos.z(), tileSize) { x, z -> snapshot(x, z)?.tile }
                }
                if (replace.isEmpty && fillEmpty.isEmpty) continue
                if (guide != null) {
                    val rKey = packXZ(rx, rz)
                    picture.guess = synchronized(worldMapGuesses) {
                        if (worldMapGuesses.containsKey(rKey)) worldMapGuesses[rKey]
                        else runCatching { guide.guess(source, rx, rz) }.getOrNull().also { worldMapGuesses[rKey] = it }
                    }
                }
                if (MapMods.adapter?.enqueueLiveSync(
                    WorldMapLivePatch(job.session, job.dimension, rx, rz, picture, fillEmpty, replace, hashes, ground, servers),
                ) == true) anyApplied = true
            }
        }

        if (!anyApplied && !forceNetwork && !checkContentHash && allTileNewer) {
            synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = stage2Now }
        }
        return Looked(settled && !failed, failed, againAt)
    }

    /**
     * Of [planned], the chunks with the server's land that flat tile ([tx], [tz]), just downloaded, has something newer for,
     * each with the record of the server's copy. Known by what the tile looked like before, so the first look at one only
     * writes that down. Squares with such chunks count as dealt with once their land is BlueMap's.
     */
    private fun newerThanServer(job: Job, fetched: DecodedSurface, tx: Int, tz: Int, tileSize: Int, planned: List<PlannedWorldMapChunk>): Map<ChunkPos, Int> {
        val servers = planned.filter { it.action == WorldMapSyncPolicy.ChunkAction.REPLACE_IF_NEWER }
        if (servers.isEmpty()) return emptyMap()
        val record = job.session.records.mapFlat
        val hashes = FlatRecord.hashes(fetched.tile)
        if (!record.has(job.dimension, tx, tz, tileSize)) record.start(job.dimension, tx, tz, hashes, fetched.fetchedAt) { false }
        val changed = record.compare(job.dimension, tx, tz, hashes, fetched.fetchedAt)
        if (changed.isEmpty()) return emptyMap()
        val newer = HashMap<ChunkPos, Int>()
        for (item in servers) {
            val served = job.session.records.mapServed.lastSeen(job.dimension, item.pos.x(), item.pos.z())
            if (Rules.blueMapIsNewer(abs(served.toLong()), changedAfterOver(item.pos, tx, tz, tileSize, changed))) newer[item.pos] = served
        }
        for (cell in changed.keys) {
            val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
            val open = ((z.first shr 4)..(z.last shr 4)).any { cz ->
                ((x.first shr 4)..(x.last shr 4)).any { cx -> ChunkPos(cx, cz) in newer || ServerData.covers(MapLand.NAME, job.dimension, cx, cz) }
            }
            if (!open) record.set(job.dimension, tx, tz, hashes.size, cell, hashes[cell], fetched.fetchedAt)
        }
        return newer
    }

    private fun buildSurfaceSpiral(
        rendered: Set<Pair<Int, Int>>,
        tileSize: Int,
        centreChunkX: Int,
        centreChunkZ: Int,
        radiusBlocks: Int,
    ): List<Pair<Int, Int>> {
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val midTx = Math.floorDiv(bx, tileSize)
        val midTz = Math.floorDiv(bz, tileSize)
        val candidates = rendered.filter { (tx, tz) -> tileInRadius(tx, tz, tileSize, centreChunkX, centreChunkZ, radiusBlocks) }
        return MapPrep.order(candidates, midTx, midTz)
    }

    private fun buildHiresSpiral(
        rendered: Set<Pair<Int, Int>>,
        lowresTileSize: Int,
        hires: BlueMap.HiresLayout,
        centreChunkX: Int,
        centreChunkZ: Int,
        radiusBlocks: Int,
    ): List<Pair<Int, Int>> {
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val midHx = hires.tileX(bx)
        val midHz = hires.tileZ(bz)
        val set = HashSet<Pair<Int, Int>>()
        val minBx = if (radiusBlocks == 0) Int.MIN_VALUE else bx - radiusBlocks
        val maxBx = if (radiusBlocks == 0) Int.MAX_VALUE else bx + radiusBlocks
        val minBz = if (radiusBlocks == 0) Int.MIN_VALUE else bz - radiusBlocks
        val maxBz = if (radiusBlocks == 0) Int.MAX_VALUE else bz + radiusBlocks
        for ((lx, lz) in rendered) {
            val x0 = maxOf(lx * lowresTileSize, minBx)
            val x1 = minOf((lx + 1) * lowresTileSize - 1, maxBx)
            val z0 = maxOf(lz * lowresTileSize, minBz)
            val z1 = minOf((lz + 1) * lowresTileSize - 1, maxBz)
            if (x0 > x1 || z0 > z1) continue
            for (hx in hires.tileX(x0)..hires.tileX(x1)) {
                for (hz in hires.tileZ(z0)..hires.tileZ(z1)) set += hx to hz
            }
        }
        return MapPrep.order(set, midHx, midHz)
    }

    private fun tileInRadius(tx: Int, tz: Int, tileSize: Int, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean {
        if (radiusBlocks == 0) return true
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val minX = tx * tileSize
        val maxX = minX + tileSize - 1
        val minZ = tz * tileSize
        val maxZ = minZ + tileSize - 1
        return maxX >= bx - radiusBlocks && minX <= bx + radiusBlocks && maxZ >= bz - radiusBlocks && minZ <= bz + radiusBlocks
    }

    private fun hiresTileInRadius(hx: Int, hz: Int, hires: BlueMap.HiresLayout, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean {
        if (radiusBlocks == 0) return true
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val minX = hires.blockX(hx)
        val maxX = minX + hires.tileSize - 1
        val minZ = hires.blockZ(hz)
        val maxZ = minZ + hires.tileSize - 1
        return maxX >= bx - radiusBlocks && minX <= bx + radiusBlocks && maxZ >= bz - radiusBlocks && minZ <= bz + radiusBlocks
    }

    private const val DEBOUNCE_MS = 15_000L
    private const val MAX_DEBOUNCE_MS = 30_000L
    private const val HIRES_DEBOUNCE_MS = 10_000L
    private const val HIRES_MAX_DEBOUNCE_MS = 25_000L
    private const val SURFACE_HTTP_GAP_MS = 350L
    private const val HIRES_HTTP_GAP_MS = 120L
    private const val SAVE_EVERY_MS = 60_000L
    private const val PUT_HEARD_EVERY_MS = 10 * 60_000L
    private const val VOXY_RETRY_NS = 30_000_000_000L
    private const val REORDER_CHUNKS = 8
    private const val MAX_INGEST_QUEUE = 400
    private const val MAX_HIRES_BYTES = 32 * 1024 * 1024
    private const val MAX_DECODED_TILES = 12
    private const val MAX_DECODED_HIRES = 32
    private const val MAX_SHARED_DECODED = 16
    private const val MAX_SHARED_UPDATES = 64
    private const val MAX_CHECKED_TILES = 16_384
    private const val RECHECK_VISITED_MS = 15 * 60_000L
    /** How long a change BlueMap told of is tried for while its tiles do not download. */
    private const val LIVE_RETRY_FOR_MS = 60 * 60_000L
    private const val LIVE_RETRY_WAIT_MS = 60_000L
    private const val COPY_READY_EVERY_MS = 10_000L
    private val RETRY_WAITS_MS = listOf(60_000L, 5 * 60_000L, 15 * 60_000L)
    private const val FIRST_BACKOFF_MS = 2_000L
    private const val MAX_BACKOFF_MS = 30_000L
}
