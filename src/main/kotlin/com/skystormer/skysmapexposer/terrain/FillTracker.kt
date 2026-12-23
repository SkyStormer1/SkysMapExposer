package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.terrain.TerrainFill.DEFAULT_SURFACE_BYTES
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillEstimate.checkedHere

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

/** How far a fill is, and how much it has downloaded, for the bar at the top ([TransferTracker]). */
internal object FillTracker {

    internal fun updateFillMessage(job: FillJob) {
        val pct = (job.progressValue.coerceIn(0f, 1f) * 100).toInt()
        val transfer = ProgressBossBar.formatTransfer(job.downloadedBytes.get(), job.estimatedTotalBytes)
        job.message = Ui.text("skysmapexposer.fill.progress", job.doneTiles.get(), job.totalTiles, transfer, pct, summary(job))
    }

    internal class Counts(var built: Int = 0, var empty: Int = 0, var asked: Int = 0, var found: Int = 0)

    internal class TransferTracker(
        private val job: FillJob,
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

    internal fun seedAverages(job: FillJob): Pair<Long, Long> {
        val known = checkedHere(job.session)
        val hiresAvg = known["${job.map}:${job.source.name}"]?.typicalBytes?.takeIf { it > 0L } ?: DEFAULT_HIRES_BYTES
        val surfaceAvg = known["${job.map}:${Config.TerrainFillSource.SURFACE.name}"]?.typicalBytes?.takeIf { it > 0L } ?: DEFAULT_SURFACE_BYTES
        return hiresAvg to surfaceAvg
    }

    internal fun finishMessage(job: FillJob, built: Int, empty: Int, asked: Int, found: Int, is3d: Boolean) {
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

    internal fun summary(job: FillJob): String = synchronized(job.sent) {
        job.sent.entries.joinToString(", ") { Ui.text("skysmapexposer.fill.chunks", it.value, it.key) }
    }

    private const val DEFAULT_HIRES_BYTES = 200_000L
}
