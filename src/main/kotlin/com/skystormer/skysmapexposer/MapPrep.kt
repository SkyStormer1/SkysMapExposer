package com.skystormer.skysmapexposer

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Background preparation of the whole map: after joining, every tile BlueMap has is downloaded and
 * made ready to draw ([TileStore.prepare]), so the map is ready before it is opened. On unless
 * switched off in the settings.
 *
 * - Only where BlueMap's coarsest tiles say there is anything ([CoarseScan]): beyond the world
 *   border and never-rendered areas cost nothing.
 * - From the middle outwards, ring by ring: BlueMap's start position if the map has one, else 0, 0.
 *   The map of the dimension you are in first, then the others. A dimension Xaero shows in cave
 *   mode is left to the end, and left out if it still is then, since the overlay does not draw
 *   there; judged by Xaero's own layer, not the dimension's name.
 * - Tiles already on disk and within their schedule are skipped, so leaving and joining again
 *   carries on where it was.
 * - Gentle: at most [Config.prepareTilesPerSecond] downloads a second, and none while tiles you are
 *   looking at are loading or the game is busy ([FramePacer.paused]).
 *
 * The same job can re-fetch an entire map on demand, including previously cached and empty tiles.
 * Progress appears at the top of the world map and in the settings ([status]).
 */
object MapPrep {

    private class Job(val session: Session, val maps: List<Pair<String, String>>, val refresh: Boolean, val manual: Boolean) {
        @Volatile var cancelled = false
        @Volatile var failed = false
        @Volatile var map = ""
        @Volatile var finding = true
        @Volatile var done = 0
        @Volatile var total = 0
        val downloadedBytes = AtomicLong()
        val fetchedTiles = AtomicInteger()
        @Volatile var ended: String? = null
        @Volatile var endedAt = 0L
        val left = ArrayList<String>()
        var thread: Thread? = null
        var lastRequestFinishedAt = 0L
        var failures = 0
        var consecutiveFailures = 0
    }

    @Volatile
    private var job: Job? = null

    /** The session it last started for, so it starts once per join. */
    private var startedFor: Session? = null

    // Set on the client thread each tick, read by the preparing thread.
    @Volatile private var gameBusy = false
    @Volatile private var caveDimension: String? = null

    val running: Boolean get() = job?.let { it.ended == null && !it.cancelled } ?: false
    val preparing: Boolean get() = running && job?.refresh != true

    /** Each client tick: what the preparing thread needs to know, and starting it after joining. */
    fun tick(session: Session?) {
        val map = MapMods.adapter
        // Nothing to prepare without a map to draw it on.
        if (session == null || map == null) {
            if (job != null) forget()
            startedFor = null
            return
        }
        val dimension = map.shownDimension()
        caveDimension = map.cavesShown(session)
        gameBusy = FramePacer.game.paused
        if (startedFor !== session && dimension != null) {
            startedFor = session
            if (Config.prepareMap || resume) start(session, dimension)
            resume = false
        }
    }

    /** Starts (again) for [session], the map of [here] first. Returns what to tell the player. */
    fun start(session: Session, here: String?, refresh: Boolean = false, manual: Boolean = false): String {
        statusAt = 0L
        if (running && job?.refresh == true) return Ui.text("skysmapexposer.prep.refresh_already_running")
        if (running && !refresh) return Ui.text("skysmapexposer.prep.already_preparing")
        if (MapMods.adapter == null) return Ui.text("skysmapexposer.prep.needs_map_mod")
        val dimensions = listOfNotNull(here) + session.server.maps.keys.filter { it != here }
        val maps = dimensions.mapNotNull { dimension -> session.server.mapFor(dimension)?.let { dimension to it } }.distinctBy { it.second }
        if (maps.isEmpty()) return Ui.text("skysmapexposer.prep.no_terrain_used")
        if (running) cancel()
        if (refresh) startedFor = session
        val started = Job(session, maps, refresh, manual || refresh)
        job = started
        started.thread = background("SkysMapExposer prepare") { work(started) }
        Log.info("{} BlueMap's maps in the background: {}", if (refresh) "Refreshing" else "Preparing", maps.joinToString { "'${it.second}'" })
        return Ui.text(if (refresh) "skysmapexposer.prep.refresh_in_background" else "skysmapexposer.prep.in_background")
    }

    /** Stops it; the tiles done so far stay on disk. */
    fun cancel(refreshOnly: Boolean = false): Boolean {
        statusAt = 0L
        val current = job ?: return false
        if (current.ended != null || current.cancelled || refreshOnly && !current.refresh) return false
        current.cancelled = true
        current.thread?.interrupt()
        return true
    }

    /**
     * Leaving the server: it stops, and starts again on the next join if the setting says so. With
     * [resume], the session is only being started again (the settings saved): one running carries on
     * with the new session.
     */
    fun forget(resume: Boolean = false) {
        statusAt = 0L
        this.resume = resume && running && job?.refresh != true
        cancel()
        job = null
    }

    /** Whether to start again with the next session, having been running when the last one was replaced. */
    private var resume = false

    /**
     * One line on how it is going, e.g. "Preparing map 'world': 1,240 / 3,180 tiles (39%)", or
     * null when there is nothing to say. "Map ready" shows for a few seconds at the end.
     */
    private var statusAt = 0L
    private var statusLine: String? = null

    /** The line for the map's status bar, worked out at most once a second, as it is asked for every frame. */
    fun status(): String? {
        val now = System.currentTimeMillis()
        if (now - statusAt < STATUS_EVERY_MS) return statusLine
        statusAt = now
        statusLine = makeStatus()
        return statusLine
    }

    fun bossBarSnapshot(): ProgressBossBar.Snapshot? {
        val current = job ?: return null
        if (!current.manual) return null
        val active = current.ended == null && !current.cancelled
        val fraction = when {
            !active && !current.failed && !current.cancelled -> 1f
            current.finding || current.total <= 0 -> 0f
            else -> current.done.toFloat() / current.total
        }
        val title = current.ended ?: run {
            val head = Ui.text(if (current.refresh) "skysmapexposer.prep.refreshing" else "skysmapexposer.prep.preparing", current.map)
            if (current.finding) Ui.text("skysmapexposer.prep.finding_tiles", head)
            else {
                val pct = (fraction.coerceIn(0f, 1f) * 100).toInt()
                val downloaded = current.downloadedBytes.get()
                val estTotal = ProgressBossBar.estimateSingleTypeTotalBytes(
                    current.done, current.total, current.fetchedTiles.get(), downloaded, DEFAULT_SURFACE_BYTES,
                )
                val transfer = ProgressBossBar.formatTransfer(downloaded, estTotal)
                Ui.text("skysmapexposer.bossbar.prep_progress", head, current.done, current.total, transfer, pct)
            }
        }
        return ProgressBossBar.Snapshot(
            title = title,
            fraction = fraction,
            active = active,
            done = current.ended != null && !current.cancelled && !current.failed,
            failed = current.failed || current.cancelled,
            endedAt = current.endedAt,
        )
    }

    private fun makeStatus(): String? {
        val current = job ?: return null
        current.ended?.let { ended ->
            return if (System.currentTimeMillis() - current.endedAt < SHOWN_AFTER) ended else null
        }
        if (current.cancelled) return null
        val head = Ui.text(if (current.refresh) "skysmapexposer.prep.refreshing" else "skysmapexposer.prep.preparing", current.map)
        val paused = if (gameBusy && (!current.finding || current.refresh)) Ui.text("skysmapexposer.prep.paused") else ""
        if (current.finding) return Ui.text("skysmapexposer.prep.finding_tiles", head) + paused
        val percent = if (current.total == 0) 0 else current.done * 100 / current.total
        return Ui.text("skysmapexposer.prep.tiles_progress", head, current.done, current.total, percent) + paused
    }

    // ---- the preparing thread ----

    private fun work(job: Job) {
        try {
            val later = ArrayList<Pair<String, String>>()
            for (target in job.maps) {
                if (job.cancelled) return
                if (!prepare(job, target)) later.add(target)
            }
            // Left for being in cave mode: once more, and left out if they still are.
            for (target in later) {
                if (job.cancelled) return
                if (!prepare(job, target)) job.left.add(Ui.dimensionName(target.first) ?: target.first)
            }
            val leftOut = if (job.left.isEmpty()) "" else Ui.text("skysmapexposer.prep.left_out_cave_mode", job.left.joinToString())
            if (job.cancelled) return
            val message = when {
                !job.refresh -> Ui.text("skysmapexposer.prep.ready", leftOut)
                job.failures != 0 -> Ui.text("skysmapexposer.prep.refresh_incomplete", job.failures)
                else -> Ui.text("skysmapexposer.prep.refresh_ready")
            }
            end(job, message)
        } catch (e: Exception) {
            if (job.cancelled) return
            job.failed = true
            Log.warn("Map preparation stopped: {}", e.toString())
            val key = if (job.refresh) "skysmapexposer.prep.refresh_stopped_because" else "skysmapexposer.prep.stopped_because"
            end(job, Ui.text(key, e.message ?: e.javaClass.simpleName))
        } finally {
            if (job.cancelled && job.ended == null) {
                job.failed = true
                end(job, Ui.text(if (job.refresh) "skysmapexposer.prep.refresh_stopped" else "skysmapexposer.prep.stopped"))
            }
        }
    }

    private fun end(job: Job, message: String) {
        job.endedAt = System.currentTimeMillis()
        job.ended = message
        if (!job.cancelled) Log.info("{}", message)
    }

    /** One map, from the middle outwards. False if left for later, its dimension being in cave mode. */
    private fun prepare(job: Job, target: Pair<String, String>): Boolean {
        val (dimension, map) = target
        if (!job.refresh && caveDimension == dimension) return false
        val blueMap = job.session.blueMap
        job.map = map
        job.finding = true
        job.done = 0
        job.downloadedBytes.set(0L)
        job.fetchedTiles.set(0)
        val layout = blueMap.layout(map)
        val (startX, startZ) = runCatching { blueMap.startPosition(map) }.getOrNull() ?: (0 to 0)
        val store = job.session.tiles
        val scanned = HashSet<TileStore.Key>()
        val scan = CoarseScan.scan(layout, startX, startZ, { job.cancelled }) { x, z ->
            if (!job.refresh) blueMap.tile(map, layout.lodCount, x, z)
            else {
                val key = TileStore.Key(map, layout.lodCount, x, z)
                scanned.add(key)
                refetch(job, key, layout, cacheEmpty = false)
            }
        } ?: return true
        Log.info("Preparing BlueMap map '{}': {}", map, scan)
        val middleX = Math.floorDiv(startX, layout.tileSize)
        val middleZ = Math.floorDiv(startZ, layout.tileSize)
        val known = if (job.refresh) store.knownKeys(map, layout.lodCount) { job.cancelled } else emptySet()
        val finest = scan.finest + known.filter { it.lod == 1 }.map { it.x to it.z }
        val tiles = order(finest, middleX, middleZ).map { (x, z) -> TileStore.Key(map, 1, x, z) } +
            known.filter { it.lod > 1 }.sortedByDescending { it.lod }
        val todo = tiles.filterNot(scanned::contains)
        job.total = todo.size
        job.finding = false
        var askedAt = 0L
        for (key in todo) {
            if (job.refresh) {
                if (job.cancelled) return true
                refetch(job, key, layout)
                job.done++
                continue
            }
            // Tiles you are looking at come first, and a busy game is left alone.
            while (gameBusy || job.session.tiles.busy.get() > 0) {
                if (job.cancelled) return true
                Thread.sleep(200)
            }
            if (job.cancelled) return true
            if (caveDimension == dimension) return false
            val asked = store.prepare(key, 1, layout.tileSize) { bytes ->
                job.downloadedBytes.addAndGet(bytes)
                job.fetchedTiles.incrementAndGet()
            }
            job.done++
            if (asked) {
                val gap = 1000L / Config.prepareTilesPerSecond.coerceAtLeast(1)
                val wait = askedAt + gap - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                askedAt = System.currentTimeMillis()
            }
        }
        return true
    }

    /** Rate-limit both the discovery scan and re-fetches, and yield to what the player is viewing. */
    private fun refetch(job: Job, key: TileStore.Key, layout: BlueMap.MapLayout, cacheEmpty: Boolean = true): ByteArray? {
        val rate = Config.prepareTilesPerSecond.coerceAtLeast(1)
        val gap = (1_000_000_000L + rate - 1) / rate
        while (!job.cancelled) {
            val remaining = job.lastRequestFinishedAt + gap - System.nanoTime()
            val wait = if (job.lastRequestFinishedAt == 0L) 0L else (remaining + 999_999L) / 1_000_000L
            if (wait <= 0 && !gameBusy && job.session.tiles.busy.get() == 0) break
            Thread.sleep(maxOf(wait, 50L))
        }
        if (job.cancelled) return null
        return try {
            val bytes = job.session.tiles.refreshForPreparation(key, layout.blocksPerPixel(key.lod), layout.tileSize, cacheEmpty) { job.cancelled }
            if (bytes != null) {
                job.downloadedBytes.addAndGet(bytes.size.toLong())
                job.fetchedTiles.incrementAndGet()
            }
            job.consecutiveFailures = 0
            bytes
        } catch (e: Exception) {
            if (job.cancelled) return null
            job.failures++
            if (++job.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) throw e
            Log.warn("Could not refresh BlueMap tile {}: {}", key, e.toString())
            null
        } finally {
            job.lastRequestFinishedAt = System.nanoTime()
        }
    }

    /** [tiles] ring by ring outwards from tile ([middleX], [middleZ]), nearest first within a ring. */
    fun order(tiles: Collection<Pair<Int, Int>>, middleX: Int, middleZ: Int): List<Pair<Int, Int>> =
        tiles.sortedWith(compareBy<Pair<Int, Int>>({ (x, z) -> maxOf(Math.abs(x - middleX), Math.abs(z - middleZ)) },
            { (x, z) -> (x - middleX).toLong() * (x - middleX) + (z - middleZ).toLong() * (z - middleZ) }))

    private const val SHOWN_AFTER = 10_000L
    private const val STATUS_EVERY_MS = 1_000L
    private const val MAX_CONSECUTIVE_FAILURES = 5
    private const val DEFAULT_SURFACE_BYTES = 64_000L
}
