package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.terrain.TerrainFill.DEFAULT_SURFACE_BYTES
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillEstimate.checkedHere

/**
 * How far a fill is with one kind of tile, 3D or flat. [pieces] has the tiles each piece needs, and [seedAverage] is how big a
 * tile is taken to be until one came. [changed] is called after each step.
 */
internal class TileProgress(pieces: Collection<Set<Pair<Int, Int>>>, private val seedAverage: Long, private val changed: () -> Unit) {
    /** How many pieces still need each tile. */
    private val remaining = HashMap<Pair<Int, Int>, Int>()

    init {
        for (tiles in pieces) for (t in tiles) remaining.merge(t, 1, Int::plus)
    }

    private val planned: Set<Pair<Int, Int>> = remaining.keys.toSet()
    private val completed = HashSet<Pair<Int, Int>>()

    /** Those asked for or done with. Kept as it goes: counted at each step, a big fill would spend minutes on it. */
    private val accounted = HashSet<Pair<Int, Int>>()
    private var fetched = 0

    val totalPieces: Int = pieces.size
    val totalTiles: Int = planned.size

    var donePieces = 0
        @Synchronized get
        private set

    val doneTiles: Int
        @Synchronized get() = completed.size

    var bytes = 0L
        @Synchronized get
        private set

    val estimatedTotalBytes: Long
        @Synchronized get() = ProgressBossBar.estimateSingleTypeTotalBytes(
            doneTiles = accounted.size,
            totalTiles = totalTiles,
            fetchedTiles = fetched,
            downloadedBytes = bytes,
            seedAvgBytes = seedAverage,
        )

    /** Tile [coord] was asked for, and came as [size] bytes; 0 if there is none. */
    fun record(coord: Pair<Int, Int>, size: Long) {
        synchronized(this) {
            if (size > 0L) {
                fetched++
                bytes += size
            }
            if (coord in planned) accounted.add(coord)
        }
        changed()
    }

    /** A piece that needed the tiles [coords] is over. A tile is done with once all its pieces are. */
    fun finishPiece(coords: Set<Pair<Int, Int>>) {
        synchronized(this) {
            if (donePieces < totalPieces) donePieces++
            for (c in coords) {
                val left = remaining[c] ?: continue
                if (left <= 1) {
                    remaining.remove(c)
                    completed.add(c)
                    accounted.add(c)
                } else {
                    remaining[c] = left - 1
                }
            }
        }
        changed()
    }
}

/**
 * How far a fill is with both kinds of tile together. Free of Minecraft classes, so it can be tested by itself.
 * [changed] is called after each step, one at a time.
 */
internal class TransferTracker(
    hiresPieceTiles: Collection<Set<Pair<Int, Int>>>,
    surfacePieceTiles: Collection<Set<Pair<Int, Int>>>,
    seedHiresAvg: Long,
    seedSurfaceAvg: Long,
    private val changed: (TransferTracker) -> Unit = {},
) {
    val hires = TileProgress(hiresPieceTiles, seedHiresAvg, ::tell)
    val surface = TileProgress(surfacePieceTiles, seedSurfaceAvg, ::tell)

    private val totalPieces = hires.totalPieces + surface.totalPieces
    val totalTiles: Int = hires.totalTiles + surface.totalTiles
    val doneTiles: Int get() = hires.doneTiles + surface.doneTiles
    val downloadedBytes: Long get() = hires.bytes + surface.bytes
    val estimatedTotalBytes: Long get() = hires.estimatedTotalBytes + surface.estimatedTotalBytes
    val progress: Float
        get() = if (totalPieces > 0) ((hires.donePieces + surface.donePieces).toFloat() / totalPieces).coerceIn(0f, 1f) else 0f

    @Synchronized
    private fun tell() = changed(this)
}

/** How far a fill is, and how much it has downloaded, for the bar at the top ([trackerFor]). */
internal object FillTracker {

    internal fun updateFillMessage(job: FillJob) {
        val pct = (job.progressValue.coerceIn(0f, 1f) * 100).toInt()
        val transfer = ProgressBossBar.formatTransfer(job.downloadedBytes.get(), job.estimatedTotalBytes)
        job.message = Ui.text("skysmapexposer.fill.progress", job.doneTiles.get(), job.totalTiles, transfer, pct, summary(job))
    }

    internal class Counts(var built: Int = 0, var empty: Int = 0, var asked: Int = 0, var found: Int = 0)

    /** Follows how far [job] is with these tiles, for its bar and its message. */
    internal fun trackerFor(job: FillJob, hiresPieceTiles: Collection<Set<Pair<Int, Int>>>, surfacePieceTiles: Collection<Set<Pair<Int, Int>>>): TransferTracker {
        fun show(tracker: TransferTracker) {
            job.doneTiles.set(tracker.doneTiles)
            job.downloadedBytes.set(tracker.downloadedBytes)
            job.estimatedTotalBytes = tracker.estimatedTotalBytes
            job.progressValue = tracker.progress
        }
        val known = checkedHere(job.session)
        fun typical(source: Config.TerrainFillSource, otherwise: Long) = known["${job.map}:${source.name}"]?.typicalBytes?.takeIf { it > 0L } ?: otherwise
        val tracker = TransferTracker(
            hiresPieceTiles, surfacePieceTiles, typical(job.source, DEFAULT_HIRES_BYTES), typical(Config.TerrainFillSource.SURFACE, DEFAULT_SURFACE_BYTES), ::show,
        )
        job.totalTiles = tracker.totalTiles
        show(tracker)
        job.finding = false
        return tracker
    }

    internal fun finishMessage(job: FillJob, counts: Counts, is3d: Boolean) {
        val progress = job.progress
        job.message = if (!job.cancelled && progress.active.isEmpty()) {
            job.failed = true
            Ui.text("skysmapexposer.fill.stopped_no_mod_can", summary(job), progress.afterword())
        } else if (!job.cancelled && counts.asked > 0 && counts.found == 0 && progress.unreadable == 0) {
            val key = if (is3d) "skysmapexposer.fill.nothing_build_bluemap_map" else "skysmapexposer.fill.nothing_build_bluemap_surface"
            Ui.text(key, job.map, job.targets.joinToString(", ") { it.name })
        } else {
            Ui.text(if (job.cancelled) "skysmapexposer.fill.stopped" else "skysmapexposer.fill.done", summary(job)) +
                (if (counts.empty > 0) Ui.plural("skysmapexposer.fill.chunks_bluemap_never_drew", counts.empty) else "") + progress.afterword()
        }
        if (job.leftToServer) job.message += " " + Ui.text("skysmapexposer.fill.left_to_server")
        Log.info("Terrain fill ({}): {} chunks built in {} s; {}; {} of {} BlueMap tiles found for map '{}'", job.source, counts.built, (System.nanoTime() - job.startedAt) / 1_000_000_000L, summary(job), counts.found, counts.asked, job.map)
    }

    internal fun summary(job: FillJob): String = synchronized(job.sent) {
        job.sent.entries.joinToString(", ") { Ui.text("skysmapexposer.fill.chunks", it.value, it.key) }
    }

    private const val DEFAULT_HIRES_BYTES = 200_000L
}
