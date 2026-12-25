package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.FailurePause
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import java.io.IOException
import java.util.BitSet

/**
 * Background preparation of the whole map: after joining, every tile BlueMap has is downloaded and
 * made ready to draw ([TileStore.prepare]), so the map is ready before it is opened. On unless
 * switched off in the settings.
 *
 * - Only where BlueMap's coarsest tiles say there is anything ([CoarseScan]): beyond the world
 *   border and never-rendered areas cost nothing.
 * - From the middle outwards, ring by ring: BlueMap's start position if the map has one, else 0, 0.
 *   The map of the dimension you are in first, then the others. A dimension your map shows in cave
 *   mode is only scanned (so its biomes are guessed all the same); its tiles are left to the end,
 *   and left out if it still is then, since the overlay does not draw there; judged by the map's
 *   own layer, not the dimension's name.
 * - Tiles already on disk and within their schedule are skipped, so leaving and joining again
 *   carries on where it was.
 * - Gentle: at most [Config.prepareTilesPerSecond] requests a second, the coarsest tiles read to
 *   find them included, and none while tiles you are looking at are loading or the game is busy
 *   ([FramePacer.paused]) ([waitTurn]). The coarsest tiles go through the [TileStore] like any
 *   other, so the map's own index ([TileIndex]) does not ask for them again.
 *
 * Refreshing (`/mapexposer refresh all`) is a job of its own that fetches every tile again, cached
 * and empty ones too. Preparing waits while it runs, rather than both asking BlueMap at once, and
 * carries on where it was when it ends. Each is stopped on its own ([cancel], [cancelRefresh]).
 * Progress appears at the top of the world map and in the settings ([status]), refreshing's first.
 */
object MapPrep {

    private class Job(val session: Session, val maps: List<Pair<String, String>>, val refresh: Boolean, val manual: Boolean) {
        @Volatile var cancelled = false
        /** Preparing only: waiting for a refresh to end. */
        @Volatile var paused = false
        @Volatile var map = ""
        @Volatile var finding = true
        @Volatile var done = 0
        @Volatile var total = 0
        @Volatile var fetchedTiles = 0
        @Volatile var downloadedBytes = 0L
        @Volatile var ended: String? = null
        @Volatile var endedAt = 0L
        val left = ArrayList<String>()
        /** Maps whose settings BlueMap could not give (a map the server's settings name that it does not have), and the first reason. Its own thread. */
        val failedMaps = ArrayList<String>()
        var failedWhy: String? = null
        /** Maps this job has scanned (said once in the log). Its own thread. */
        val scanned = HashSet<String>()
        /** Maps whose biomes this job has set guessing, or that have none to guess ([OverlayBiomes.sweep]); one refused is tried again when the map is come back to. Its own thread. */
        val swept = HashSet<String>()
        var thread: Thread? = null
        /** When this job last asked BlueMap for anything ([System.nanoTime]), 0 before it has. */
        var askedAt = 0L
        var failures = 0
        var consecutiveFailures = 0
        /** Tiles there was no room for in the cache ([Session.cacheIsFull]). */
        var noRoom = 0
        @Volatile var failed = false
    }

    @Volatile private var prep: Job? = null
    @Volatile private var refreshJob: Job? = null

    private fun Job?.active(): Boolean = this != null && ended == null && !cancelled

    /** The job [status] is about: a running refresh, else running preparation, else the one that ended last. */
    private val job: Job?
        get() {
            val prep = prep
            val refresh = refreshJob
            return when {
                refresh.active() -> refresh
                prep.active() -> prep
                prep == null -> refresh
                refresh == null -> prep
                else -> if (refresh.endedAt >= prep.endedAt) refresh else prep
            }
        }

    /** The session it last started for, so it starts once per join. */
    private var startedFor: Session? = null

    // Set on the client thread each tick, read by the preparing thread.
    @Volatile private var gameBusy = false

    /** Whether the game is busy just now, so background work waits ([OverlayBiomes]). Any thread. */
    val gameBusyNow: Boolean get() = gameBusy
    @Volatile private var caveDimension: String? = null

    /** Preparing, even while it waits for a refresh. */
    val preparing: Boolean get() = prep.active()
    val refreshing: Boolean get() = refreshJob.active()

    /** Each client tick: what the preparing thread needs to know, and starting it after joining. */
    fun tick(session: Session?) {
        val map = MapMods.adapter
        // Nothing to prepare without a map to draw it on.
        if (session == null || map == null) {
            if (prep != null || refreshJob != null) forget()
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
    fun start(session: Session, here: String?, refresh: Boolean = false, manual: Boolean = refresh): String {
        statusAt = 0L
        if (refresh && refreshing) return Ui.text("skysmapexposer.prep.refresh_already_running")
        if (!refresh && preparing) return Ui.text("skysmapexposer.prep.already_preparing")
        if (MapMods.adapter == null) return Ui.text("skysmapexposer.prep.needs_map_mod")
        val dimensions = listOfNotNull(here) + session.server.maps.keys.filter { it != here }
        val maps = dimensions.mapNotNull { dimension -> session.server.mapFor(dimension)?.let { dimension to it } }.distinctBy { it.second }
        if (maps.isEmpty()) return Ui.text("skysmapexposer.prep.no_terrain_used")
        if (refresh) startedFor = session
        val started = Job(session, maps, refresh, manual)
        if (refresh) {
            refreshJob = started
            prep?.paused = true
        } else {
            started.paused = refreshing
            prep = started
        }
        started.thread = background("SkysMapExposer prepare") { work(started) }
        Log.info("{} BlueMap's maps in the background: {}", if (refresh) "Refreshing" else "Preparing", maps.joinToString { "'${it.second}'" })
        return Ui.text(if (refresh) "skysmapexposer.prep.refresh_in_background" else "skysmapexposer.prep.in_background")
    }

    /** Stops preparing; the tiles done so far stay on disk. A refresh carries on. */
    fun cancel(): Boolean = stop(prep)

    /** Stops refreshing; preparing, if it was waiting, carries on. */
    fun cancelRefresh(): Boolean = stop(refreshJob)

    /** Stops both, as when the tile cache is emptied. */
    fun cancelAll() {
        cancelRefresh()
        cancel()
    }

    private fun stop(current: Job?): Boolean {
        statusAt = 0L
        if (current == null || !current.active()) return false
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
        this.resume = resume && preparing
        cancelAll()
        prep = null
        refreshJob = null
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

    /** Snapshot for [ProgressBossBar]; only non-null for manually started prepare/refresh jobs. */
    fun bossBarSnapshot(): ProgressBossBar.Snapshot? {
        val current = job?.takeIf { it.manual } ?: return null
        val done = current.ended != null
        val active = !done && !current.cancelled
        val fraction = if (current.total == 0) 0f else (current.done.toFloat() / current.total).coerceIn(0f, 1f)
        val title = when {
            done -> current.ended ?: ""
            current.finding -> Ui.text("skysmapexposer.prep.finding_tiles", Ui.text(if (current.refresh) "skysmapexposer.prep.refreshing" else "skysmapexposer.prep.preparing", current.map))
            else -> {
                val estTotal = ProgressBossBar.estimateTotalBytes(
                    doneTiles = current.done,
                    totalTiles = current.total,
                    fetchedTiles = current.fetchedTiles,
                    downloadedBytes = current.downloadedBytes,
                    seedAvgBytes = SEED_SURFACE_BYTES,
                )
                val transfer = ProgressBossBar.formatTransfer(current.downloadedBytes, estTotal)
                val pct = (fraction * 100f).toInt().coerceIn(0, 100)
                val head = Ui.text(if (current.refresh) "skysmapexposer.prep.refreshing" else "skysmapexposer.prep.preparing", current.map)
                Ui.text("skysmapexposer.bossbar.tiles_transfer", head, current.done, current.total, transfer, pct)
            }
        }
        return ProgressBossBar.Snapshot(title, fraction, active, done && !current.cancelled && !current.failed, current.failed, current.endedAt)
    }

    private fun makeStatus(): String? {
        val current = job ?: return null
        current.ended?.let { ended ->
            return if (System.currentTimeMillis() - current.endedAt < SHOWN_AFTER) ended else null
        }
        if (current.cancelled) return null
        val head = Ui.text(if (current.refresh) "skysmapexposer.prep.refreshing" else "skysmapexposer.prep.preparing", current.map)
        val paused = if (gameBusy) Ui.text("skysmapexposer.prep.paused") else ""
        if (current.finding) return Ui.text("skysmapexposer.prep.finding_tiles", head) + paused
        val percent = if (current.total == 0) 0 else current.done * 100 / current.total
        return Ui.text("skysmapexposer.prep.tiles_progress", head, Ui.number(current.done), Ui.number(current.total), percent) + paused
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
                if (!prepare(job, target)) job.left.add(Ui.nameOf(target.first))
            }
            if (job.cancelled) return
            // Not one map's settings: BlueMap is not answering, not missing a map. Said as a stop.
            if (job.failedMaps.size == job.maps.size) {
                val key = if (job.refresh) "skysmapexposer.prep.refresh_stopped_because" else "skysmapexposer.prep.stopped_because"
                return end(job, Ui.text(key, job.failedWhy))
            }
            val leftOut = (if (job.left.isEmpty()) "" else Ui.text("skysmapexposer.prep.left_out_cave_mode", job.left.joinToString())) +
                if (job.failedMaps.isEmpty()) "" else Ui.plural("skysmapexposer.prep.left_out_failed", job.failedMaps.size, job.failedMaps.joinToString())
            if (job.cancelled) return
            end(job, finished(job.refresh, job.failures, leftOut, job.noRoom))
        } catch (e: Exception) {
            if (job.cancelled) return
            Log.warn("Map preparation stopped: {}", e.toString())
            job.failed = true
            val key = if (job.refresh) "skysmapexposer.prep.refresh_stopped_because" else "skysmapexposer.prep.stopped_because"
            end(job, Ui.text(key, e.said))
        } finally {
            // Preparing waited for this refresh: it carries on, unless another refresh started since
            // (cancelled and run again), which it waits for in turn.
            if (job.refresh && (refreshJob === job || !refreshing)) prep?.paused = false
            if (job.cancelled && job.ended == null) {
                end(job, Ui.text(if (job.refresh) "skysmapexposer.prep.refresh_stopped" else "skysmapexposer.prep.stopped"))
            }
        }
    }

    private fun end(job: Job, message: String) {
        job.endedAt = System.currentTimeMillis()
        job.ended = message
        if (!job.cancelled) Log.info("{}", message)
    }

    /**
     * One map, from the middle outwards. False if left for later, its dimension being in cave mode:
     * then only scanned, so that its biomes are guessed in the background all the same (guessing has
     * nothing to do with caves), and its tiles are read when it is come back to. A map whose settings
     * BlueMap cannot give (a name it does not have) is left out, the reason logged, and true returned,
     * so the other maps are still prepared.
     */
    private fun prepare(job: Job, target: Pair<String, String>): Boolean {
        val (dimension, map) = target
        // Come back to, still in cave mode, its biomes already set going: nothing more to do yet.
        if (!job.refresh && map in job.swept && caveDimension == dimension) return false
        val blueMap = job.session.blueMap
        job.map = map
        job.finding = true
        job.done = 0
        val layout = try {
            blueMap.layout(map)
        } catch (e: IOException) {
            if (job.cancelled) throw e
            Log.warn("Preparing BlueMap map '{}' left out: {}", map, e.toString())
            job.failedMaps.add(map)
            if (job.failedWhy == null) job.failedWhy = e.said
            return true
        }
        val (startX, startZ) = runCatching { blueMap.startPosition(map) }.getOrNull() ?: (0 to 0)
        val store = job.session.tiles
        val scanned = HashSet<TileStore.Key>()
        val scan = CoarseScan.scan(layout, startX, startZ, { job.cancelled }) { x, z ->
            val key = TileStore.Key(map, layout.lodCount, x, z)
            scanned.add(key)
            // Preparing reads them from disk, asking BlueMap only as the schedule says; refreshing fetches them again.
            if (job.refresh) refetch(job, key, layout, cacheEmpty = false) else inTurn(job, key) { store.prepareIndex(key, layout.blocksPerPixel(key.lod), layout.tileSize) }
        } ?: return true
        if (job.scanned.add(map)) Log.info("Preparing BlueMap map '{}': {}", map, scan)
        if (!job.refresh && !job.cancelled && map !in job.swept &&
            OverlayBiomes.sweep(job.session, dimension, map, layout.tileSize, scan.finest, startX, startZ)
        ) {
            job.swept.add(map)
        }
        if (!job.refresh && caveDimension == dimension) return false
        val middleX = Math.floorDiv(startX, layout.tileSize)
        val middleZ = Math.floorDiv(startZ, layout.tileSize)
        val known = if (job.refresh) store.knownKeys(map, layout.lodCount) { job.cancelled } else emptySet()
        val finest = scan.finest + known.filter { it.lod == 1 }.map { it.x to it.z }
        val tiles = order(finest, middleX, middleZ).map { (x, z) -> TileStore.Key(map, 1, x, z) } +
            known.filter { it.lod > 1 }.sortedByDescending { it.lod }
        val todo = tiles.filterNot(scanned::contains)
        job.total = todo.size
        job.finding = false
        // BlueMap down or restarting: after a few failures in a row, wait, then one try, waiting
        // longer each time it still fails, rather than failing through every tile left.
        val failing = FailurePause(FAILURES_BEFORE_PAUSE, FIRST_PAUSE_NS, LONGEST_PAUSE_NS, System::nanoTime)
        var saidPaused = false
        for (key in todo) {
            if (job.refresh) {
                if (job.cancelled) return true
                refetch(job, key, layout)
                job.done++
                continue
            }
            if (isFull(job) && !store.isOnDisk(key)) {
                job.noRoom++
                job.done++
                continue
            }
            // A BlueMap that is not answering is left alone a while.
            while (!failing.mayTry()) {
                if (job.cancelled) return true
                if (!saidPaused) {
                    saidPaused = true
                    Log.warn("BlueMap is not answering; preparing the map waits and tries again")
                }
                Thread.sleep(200)
            }
            if (!waitTurn(job)) return true
            if (caveDimension == dimension) return false
            val prepared = store.prepare(key, 1, layout.tileSize) { bytes ->
                job.downloadedBytes += bytes
                job.fetchedTiles++
            }
            if (prepared != TileStore.Prepared.NOT_ASKED) job.askedAt = System.nanoTime()
            job.done++
            if (prepared == TileStore.Prepared.FAILED) {
                failing.failed()
                job.failures++
                continue
            }
            // A tile on disk says nothing about BlueMap.
            if (prepared == TileStore.Prepared.NOT_ASKED) continue
            if (saidPaused) Log.info("BlueMap is answering again; preparing the map goes on")
            saidPaused = false
            failing.succeeded()
        }
        return true
    }

    /** Whether the cache is full, waiting until that is known. */
    private fun isFull(job: Job): Boolean {
        while (!job.cancelled) job.session.cacheIsFull()?.let { return it } ?: Thread.sleep(200)
        return false
    }

    /**
     * What is said when preparing ([refresh] false) or refreshing is done, with [failures] tiles
     * BlueMap did not give and [leftOut] naming dimensions left out. Tiles missed while BlueMap was
     * down are not ready, nor those there was [noRoom] for: said, not passed off as ready.
     */
    internal fun finished(refresh: Boolean, failures: Int, leftOut: String, noRoom: Int = 0): String = when {
        !refresh && noRoom != 0 -> Ui.text("skysmapexposer.prep.ready", leftOut) + Ui.plural("skysmapexposer.prep.no_room", noRoom, TileCache.megabytes(Config.tileCacheMb * 1024L * 1024L)) +
            (if (failures == 0) "" else Ui.plural("skysmapexposer.prep.nor_given", failures))
        !refresh && failures != 0 -> Ui.text("skysmapexposer.prep.ready", leftOut) + Ui.plural("skysmapexposer.prep.tiles_not_ready", failures)
        !refresh -> Ui.text("skysmapexposer.prep.ready", leftOut)
        failures != 0 -> Ui.text("skysmapexposer.prep.refresh_incomplete", failures, leftOut)
        else -> Ui.text("skysmapexposer.prep.refresh_ready", leftOut)
    }

    /**
     * Waits until [job] may ask BlueMap again: at most [Config.prepareTilesPerSecond] requests a
     * second, and none while a refresh runs (preparing only), tiles you are looking at are loading
     * or the game is busy. Every request either job makes waits here. False if cancelled meanwhile.
     */
    private fun waitTurn(job: Job): Boolean {
        val rate = Config.prepareTilesPerSecond.coerceAtLeast(1)
        val gap = (1_000_000_000L + rate - 1) / rate
        while (!job.cancelled) {
            val wait = if (job.askedAt == 0L) 0L else (job.askedAt + gap - System.nanoTime() + 999_999L) / 1_000_000L
            if (wait <= 0 && !job.paused && !gameBusy && job.session.tiles.busy.get() == 0) return true
            Thread.sleep(maxOf(wait, 50L))
        }
        return false
    }

    /**
     * Fetches [key] again through the store ([TileStore.refreshForPreparation]) in its turn
     * ([inTurn]): where BlueMap's picture has anything, or null.
     */
    private fun refetch(job: Job, key: TileStore.Key, layout: BlueMap.MapLayout, cacheEmpty: Boolean = true): BitSet? =
        inTurn(job, key) {
            job.session.tiles.refreshForPreparation(
                key, layout.blocksPerPixel(key.lod), layout.tileSize, cacheEmpty,
                onBytes = { bytes ->
                    job.downloadedBytes += bytes
                    job.fetchedTiles++
                },
            ) { job.cancelled } to true
        }

    /**
     * Gets [key] from the store by [ask] in its turn ([waitTurn]): where the tile has anything, or
     * null where it has nothing or the request failed (counted; too many in a row stop the job).
     * [ask] also says whether BlueMap was asked, which the next request keeps its distance from.
     */
    private fun inTurn(job: Job, key: TileStore.Key, ask: () -> Pair<BitSet?, Boolean>): BitSet? {
        if (!waitTurn(job)) return null
        var asked = true
        return try {
            val (present, askedNow) = ask()
            asked = askedNow
            job.consecutiveFailures = 0
            present
        } catch (e: Exception) {
            if (job.cancelled) return null
            job.failures++
            if (++job.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) throw e
            Log.warn("Could not get BlueMap tile {}: {}", key, e.toString())
            null
        } finally {
            if (asked) job.askedAt = System.nanoTime()
        }
    }

    /** [tiles] ring by ring outwards from tile ([middleX], [middleZ]), nearest first within a ring. */
    fun order(tiles: Collection<Pair<Int, Int>>, middleX: Int, middleZ: Int): List<Pair<Int, Int>> =
        tiles.sortedWith(compareBy<Pair<Int, Int>>({ (x, z) -> maxOf(Math.abs(x - middleX), Math.abs(z - middleZ)) },
            { (x, z) -> (x - middleX).toLong() * (x - middleX) + (z - middleZ).toLong() * (z - middleZ) }))

    private const val SHOWN_AFTER = 10_000L
    private const val STATUS_EVERY_MS = 1_000L
    private const val MAX_CONSECUTIVE_FAILURES = 5
    private const val FAILURES_BEFORE_PAUSE = 5
    private const val SEED_SURFACE_BYTES = 180L * 1024L
    private val FIRST_PAUSE_NS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
    private val LONGEST_PAUSE_NS = java.util.concurrent.TimeUnit.MINUTES.toNanos(5)
}
