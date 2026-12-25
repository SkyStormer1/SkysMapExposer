package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedSurface
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.ServerRange
import com.skystormer.skysmapexposer.tiles.FramePacer
import com.skystormer.skysmapexposer.tiles.TileStore
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.chunk.PalettedContainerFactory

/**
 * Client-only Voxy & Worldmap live sync powered by BlueMap, and the loop Bobby's and Distant Horizons' share ([CopySync]):
 *  - Zero-double-decode bridge via [TileStore.lowresArrived] (`onDecodedLowresTile`).
 *  - Looks once more right before it writes, so land you just walked into stays as it is.
 *  - Notes a chunk as written only once Voxy took all of it, and replaces one only with all its 3D tiles in hand.
 *  - One bad tile is tried again later and never stops the rest.
 *  - Goes over everything again now and then, for changes BlueMap told of while it was not heard.
 */
object LiveSync {

    @Volatile private var job: LiveSyncJob? = null

    /** Not started again at every tick while BlueMap cannot be read. */
    private val restarts = RestartWait()

    @Volatile internal var playerChunkX = 0

    @Volatile internal var playerChunkZ = 0

    @Volatile internal var syncRadius = Config.voxySyncRadius

    @Volatile internal var gameBusy = false

    private var copiesAskedAt = 0L

    /** Whether it has tiles left to go through, as against watching for changes. */
    val working: Boolean get() = job?.let { !it.stopped && !(it.caughtUp && it.worldMapCaughtUp) } ?: false

    /** Whether it is on here, at work or watching. */
    val running: Boolean get() = job?.stopped == false

    /** Whether it keeps your map of [dimension] up to date, so it is switched on and BlueMap has that map. */
    fun keepsMap(dimension: String): Boolean = Config.worldMapLiveSync && job?.let { !it.stopped && it.worldMapEnabled && it.dimension == dimension } ?: false

    /** Whether it has work to do in its turns while a fill runs ([WorkTurns]). */
    val wantsTurn: Boolean get() = job?.let { !it.stopped && !ServerData.diskFull && (!it.worldMapCaughtUp || it.liveQueue.size() > 0) } ?: false

    /** Client thread, every tick. Starts, restarts on config change, or stops the background sync. */
    fun tick(session: Session?) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level
        val player = minecraft.player
        val farMods = if (Config.farLiveSync && !TerrainFill.running) FillTarget.chosen() else emptyList()
        val wantVoxy = "Voxy" in farMods
        val wantWorldMap = Config.worldMapLiveSync && MapMods.adapter?.canLiveSync == true
        val wantCopies = farMods - "Voxy"
        if ((!wantVoxy && !wantWorldMap && wantCopies.isEmpty()) || session == null || level == null || player == null || Worlds.waiting) {
            if (job != null) forget()
            return
        }

        // Memory is [MemoryGuard]'s to judge: what is in use at one moment is mostly high in a small game.
        gameBusy = FramePacer.game.slow
        playerChunkX = player.chunkPosition().x()
        playerChunkZ = player.chunkPosition().z()
        syncRadius = Config.voxySyncRadius

        val dimension = MapExposerClient.dimensionOf(level)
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
            if (!current.stopped) {
                current.copies.forEach { it.tick() }
                openVoxyAnew(current, level)
            }
            return
        }
        // First, or the world you left would stay in memory just when there is little of it.
        forget()
        // Starting takes memory of its own: not while there is none to spare.
        if (MemoryGuard.game.low) return

        val target = if (wantVoxy) FillTarget.opening { VoxyTarget.create(level) }.getOrNull() else null
        val effectiveVoxy = target != null
        if (!effectiveVoxy && !wantWorldMap && wantCopies.isEmpty()) return
        val made = wantCopies.map { copyOf(it, level) }
        val copies = made.mapNotNull { it.getOrNull() }
        val notes = wantCopies.zip(made).mapNotNull { (name, copy) -> copy.exceptionOrNull()?.let { "$name: ${it.message}" } }
        val factory = if (effectiveVoxy || copies.isNotEmpty()) PalettedContainerFactory.create(level.registryAccess()) else null
        val wants3d = copies.isNotEmpty() || (effectiveVoxy && source != Config.TerrainFillSource.SURFACE)
        val textureBlocks = if (wants3d) TextureBlocks.build(minecraft) else null
        val started = LiveSyncJob(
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

    private fun copyOf(name: String, level: ClientLevel): Result<LiveCopy> = FillTarget.opening {
        if (name == "Bobby") BobbyTarget.create(level, PalettedContainerFactory.create(level.registryAccess())) else DhTarget.live(level)
    }

    /**
     * Whether a mod that was not ready when [job] started is by now, or one no longer is: asked now and then, as DH opens its
     * world after you join, and hears from the server after that.
     */
    private fun copiesChanged(job: LiveSyncJob, level: ClientLevel): Boolean {
        val now = System.currentTimeMillis()
        if (job.copiesWanted.isEmpty() || now - copiesAskedAt < COPY_READY_EVERY_MS) return false
        copiesAskedAt = now
        if (job.copies.any { it.unfit() != null }) return true
        return job.copiesWanted.filter { name -> job.copies.none { it.name == name } }.any { name -> copyOf(name, level).onSuccess { it.close() }.isSuccess }
    }

    /** Whether Voxy, wanted but not to be opened when [current] started, can be now; tried each [VOXY_RETRY_NS]. */
    private fun voxyCameUp(current: LiveSyncJob, level: ClientLevel): Boolean {
        if (!current.wantVoxy || current.voxyEnabled || System.nanoTime() - current.voxyTriedAt < VOXY_RETRY_NS) return false
        current.voxyTriedAt = System.nanoTime()
        val target = FillTarget.opening { VoxyTarget.create(level) }.getOrNull() ?: return false
        target.close()
        return true
    }

    /** Opens Voxy again for [current] after errors in a row, as it may have closed the world it had ([VoxyGuard.reopen]). */
    private fun openVoxyAnew(current: LiveSyncJob, level: ClientLevel) {
        if (!current.voxy.reopen || System.nanoTime() - current.voxyTriedAt < VOXY_RETRY_NS) return
        current.voxyTriedAt = System.nanoTime()
        val target = FillTarget.opening { VoxyTarget.create(level) }.getOrNull() ?: return
        current.voxy.reopen = false
        // The one before is not closed: closed, it says of all land that it is there, and live sync may be asking it just now.
        current.target = target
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
    internal fun noteHeard(job: LiveSyncJob, put: Boolean) = synchronized(job) {
        val heard = job.session.heardOf(job.map)
        val since = if (heard == null) 0L else maxOf(heard.first, job.startedAt)
        if (put || since != job.heardSince) {
            if (since == job.heardSince && heard != null) job.heardUntil = heard.second
            job.flats.forEach { it.heard(job.dimension, job.heardSince, job.heardUntil) }
        }
        job.heardSince = since
        job.heardUntil = heard?.second ?: 0L
    }

    /** Called when SSE may have dropped events or reconnected, so changes were missed. */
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
        if (!current.stopped) current.shared.add(key.x to key.z, DecodedSurface(decoded, modifiedAtMs))
    }

    /**
     * The change BlueMap told of at [saidAt] in 3D tile ([hx], [hz]) is not in [voxy], or not in the [copies]: its squares are
     * looked at again, also in a later session. Returns the flat tiles over it.
     */
    internal fun leaveOpen(
        job: LiveSyncJob, hx: Int, hz: Int, saidAt: Long, voxy: Boolean = job.voxy3d, copies: Boolean = job.copies.isNotEmpty(),
    ): Set<Pair<Int, Int>> {
        val layout = job.hiresLayout ?: return emptySet()
        val x = layout.blockX(hx)
        val z = layout.blockZ(hz)
        val records = listOfNotNull(job.session.flatRecord.takeIf { voxy }) + if (copies) job.copies.map { it.flat } else emptyList()
        return records.flatMapTo(HashSet()) {
            it.lookAgain(job.dimension, x until x + layout.tileSize, z until z + layout.tileSize, job.flatTileSize, saidAt - VoxySyncPolicy.KNOWN_SLACK_MS)
        }
    }

    /** As the job ends: notes the live 3D changes it did not get to, and saves its records. Doing it twice changes nothing. */
    private fun saveAll(job: LiveSyncJob) {
        job.hiresInWork?.let { (tile, saidAt) -> leaveOpen(job, tile.first, tile.second, saidAt) }
        for ((tile, saidAt) in job.liveHiresQueue.waiting()) leaveOpen(job, tile.first, tile.second, saidAt)
        job.session.saveVoxySync()
        job.session.records.saveMapSync()
        job.session.flatRecord.save()
        job.session.saveCopies()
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
        saveAll(current)
        current.shared.freeMemory()
    }

    /** Why all of it waits now, or null. */
    private fun paused(): String? = when {
        MemoryGuard.game.low -> Ui.text("skysmapexposer.memory.sync_paused")
        ServerData.diskFull -> Ui.text("skysmapexposer.serverdata.sync_paused")
        else -> null
    }

    fun status(): String? {
        val current = job ?: return null
        if (!current.voxyEnabled) return null
        paused()?.let { return it }
        current.voxy.error?.let { return Ui.text("skysmapexposer.voxy.sync_trouble", it) }
        return VOXY_LINE.say(
            current, current.caughtUp, current.doneTiles, current.totalTiles, waiting = current.liveHiresQueue.size() + current.liveQueue.size(),
        ) { current.session.voxySyncIndex.count(current.dimension) }
    }

    fun worldMapStatus(): String? {
        val current = job ?: return null
        if (!current.worldMapEnabled) return null
        paused()?.let { return it }
        if (!TerrainFill.syncMayWork() && wantsTurn) return Ui.text("skysmapexposer.worldmap.sync_fills_turn")
        return MAP_LINE.say(
            current, current.worldMapCaughtUp, current.doneSurfaceTiles, current.totalSurfaceTiles, waiting = current.liveQueue.size(),
        ) { current.session.worldMapSyncIndex.count(current.dimension) }
    }

    /** A status line, by the names of its texts. */
    private class StatusLine(private val error: String, private val watching: String, private val progress: String, private val starting: String) {
        /** How far [job] is with it: [done] of [total] tiles until [caughtUp], and then how many changes are [waiting]. [chunks] counts those written. */
        fun say(job: LiveSyncJob, caughtUp: Boolean, done: Int, total: Int, waiting: Int, chunks: () -> Int): String {
            job.error?.let { return Ui.text(error, it) }
            return when {
                caughtUp -> Ui.text(watching, chunks(), waiting)
                total > 0 -> Ui.text(progress, done, total, chunks())
                else -> Ui.text(starting)
            }
        }
    }

    private val VOXY_LINE = StatusLine(
        "skysmapexposer.voxy.sync_error", "skysmapexposer.voxy.sync_watching", "skysmapexposer.voxy.sync_progress", "skysmapexposer.voxy.sync_starting",
    )
    private val MAP_LINE = StatusLine(
        "skysmapexposer.worldmap.sync_error", "skysmapexposer.worldmap.sync_watching", "skysmapexposer.worldmap.sync_progress", "skysmapexposer.worldmap.sync_starting",
    )

    /** How it goes for Bobby and Distant Horizons, or null when neither is kept up to date. */
    fun copiesStatus(): String? {
        val current = job ?: return null
        if (current.copiesWanted.isEmpty()) return null
        paused()?.let { return it }
        if (current.copies.isEmpty()) return Ui.text("skysmapexposer.copies.sync_waiting", current.copyNotes.joinToString())
        val names = current.copies.joinToString(Ui.text("skysmapexposer.common.and")) { it.name }
        val status = when {
            current.no3dTiles -> Ui.text("skysmapexposer.copies.sync_no_3d", names)
            current.error != null -> Ui.text("skysmapexposer.copies.sync_error", names, current.error ?: "")
            else -> Ui.text("skysmapexposer.copies.sync_watching", names, current.copySync.written, current.copySync.cells.size + current.liveHiresQueue.size())
        }
        return (listOf(status) + current.copyNotes).joinToString(". ")
    }

    private fun work(job: LiveSyncJob) {
        try {
            val tools = LiveSyncTools(job)
            val tiles = LiveSyncTiles(job, tools)
            if (job.stopped) return
            LiveSyncLoop(job, tools, tiles, LiveSyncChecks(job, tools, tiles)).run()
        } catch (_: InterruptedException) {
            // Stopped cleanly.
        } catch (e: Exception) {
            if (!job.stopped) {
                job.error = e.said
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
            // However it ended, so tick() sees it and can start a new one.
            job.stopped = true
            saveAll(job)
        }
    }

    private const val VOXY_RETRY_NS = 30_000_000_000L
    internal const val MAX_INGEST_QUEUE = 400
    internal const val RECHECK_VISITED_MS = 15 * 60_000L

    /** How long a change BlueMap told of is tried for while its tiles do not download. */
    internal const val LIVE_RETRY_FOR_MS = 60 * 60_000L
    internal const val LIVE_RETRY_WAIT_MS = 60_000L
    private const val COPY_READY_EVERY_MS = 10_000L
}
