package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.core.Holder
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import com.skystormer.skysmapexposer.terrain.TerrainFill.liveDimension
import com.skystormer.skysmapexposer.terrain.TerrainFill.livePlayerChunkX
import com.skystormer.skysmapexposer.terrain.TerrainFill.livePlayerChunkZ
import com.skystormer.skysmapexposer.terrain.TerrainFill.nowIn
import com.skystormer.skysmapexposer.terrain.TerrainFill.syncMayWork
import com.skystormer.skysmapexposer.terrain.FillTracker.updateFillMessage

/** A terrain fill under way ([FillJob]), and waiting its turn: for BlueMap to come back ([Outage]), for memory, for live sync, and for what failed to be tried again. */
internal object FillJobs {

    internal class FillJob(
        val session: Session,
        val map: String,
        val dimension: String,
        val centre: ChunkPos,
        val radiusChunks: Int,
        val source: Config.TerrainFillSource,
        factory: PalettedContainerFactory,
        registries: net.minecraft.core.RegistryAccess,
        standingBiome: Holder<Biome>,
        val vanillaColors: (BlockState) -> Int,
        val textureBlocks: TextureBlocks?,
        minY: Int,
        height: Int,
        val targets: List<FillTarget>,
    ) {
        val makers = ChunkMakers(dimension, factory, registries, standingBiome, minY, height)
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
        val progress = FillProgress(targets, Ui.nameOf(dimension))
        /** How many chunks of 3D ground there may be; the rest is made from flat tiles. */
        var most3d = if (source == Config.TerrainFillSource.HYBRID) HybridCore.MOST_CHUNKS else Int.MAX_VALUE
        /** The pieces made from 3D tiles ([FillPlan]): the flat tiles only fill what is missing there. */
        var pieces3d: Set<Pair<Int, Int>> = emptySet()
        /** Those of [pieces3d] gone through again for the flat tiles, at the edge of a Hybrid fill's 3D ground. */
        var bothWays: Set<Pair<Int, Int>> = emptySet()
        /** What each mod got from 3D tiles in [bothWays]: a mod may take a while to say it has it, and is not given flat ground for it. */
        val from3d = HashMap<FillTarget, HashSet<ChunkPos>>()
        @Volatile var endedAt = 0L
        @Volatile var thread: Thread? = null
        /** Once what it wrote is on the session's records, and those are handed over to be saved. */
        val noted = java.util.concurrent.CountDownLatch(1)
        @Volatile var blueMap: BlueMap? = null
    }

    /**
     * Asks BlueMap for tiles, waiting out a restart or a dropped connection ([OUTAGE_NS]). One or two
     * tiles that keep failing are no outage (the fill waits behind them, so no other comes in
     * meanwhile): they give up on their own. Shared by the downloads of 3D and surface tiles.
     */
    internal class Outage(private val job: FillJob) {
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
                        if (job.blueMapGone == null) job.blueMapGone = e.said
                        throw e
                    }
                    if (now - mine > OUTAGE_NS) throw e
                    Thread.sleep(RETRY_MS)
                }
            }
        }
    }

    /** Counts a piece's tiles, and ends the fill if BlueMap has gone or every tile so far failed ([allFailed] says so). */
    internal fun checkBatch(job: FillJob, asked: Int, failed: List<String>, again: Boolean, allFailed: (String?) -> String) {
        job.progress.batch(asked, failed, again)
        job.blueMapGone?.let { throw IOException(Ui.text("skysmapexposer.fill.bluemap_stopped_answering", it)) }
        if (job.progress.hopeless) throw IOException(allFailed(job.progress.firstReasons().firstOrNull()))
    }

    /** Why the fill should start nothing new just now: memory is low, or it is live sync's turn; null when it can go on. */
    internal fun holdUp(): String? = when {
        MemoryGuard.game.low -> Ui.text("skysmapexposer.memory.fill_paused")
        LiveSync.wantsTurn && syncMayWork() -> Ui.text("skysmapexposer.fill.live_syncs_turn")
        else -> null
    }

    /** Waits out [holdUp], saying why. */
    private fun waitForRoom(job: FillJob) {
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
    internal fun nextPiece(job: FillJob, left: PiecesLeft, retries: RetryLater<Pair<Int, Int>>): Pair<Int, Int>? {
        if (liveDimension == job.dimension) {
            job.aroundX = livePlayerChunkX
            job.aroundZ = livePlayerChunkZ
        }
        return retries.next(System.currentTimeMillis()) ?: left.next(job.aroundX, job.aroundZ)
    }

    /** Nothing left but pieces waiting for another try: a moment's wait, saying so; false when none is waiting. */
    internal fun waitForRetries(job: FillJob, retries: RetryLater<Pair<Int, Int>>): Boolean {
        val waiting = retries.waiting
        if (waiting == 0) return false
        job.message = Ui.plural("skysmapexposer.fill.trying_again", waiting)
        Thread.sleep(500)
        return true
    }

    /** Between two worlds nobody can say what you have loaded, and all of it would count as loaded, so as done: waited out before a piece is planned, and before it is handed over. */
    internal fun waitForWorld(job: FillJob) {
        while (!job.cancelled && liveDimension == null) Thread.sleep(250)
    }

    /** Before each piece: waits while memory is low or a mod is behind, and stops before the drive is full, as the mods and the spare tiles write to it. */
    internal fun beforePiece(job: FillJob) {
        waitForWorld(job)
        waitForRoom(job)
        waitWhileBusy(job)
        if (job.cancelled) return
        DownloadCheck.room(job.session.folder).first?.let { free ->
            if (DownloadCheck.noRoom(0, free)) throw IOException(Ui.text("skysmapexposer.download.drive_nearly_full", SharedTerrain.size(free)))
        }
    }

    /** Waits while a mod is still taking what it was given; one that can no longer say drops out ([FillProgress.use]). */
    internal fun waitWhileBusy(job: FillJob) {
        val progress = job.progress
        while (!job.cancelled && progress.active.toList().any { target -> progress.use(target, nowIn()) { target.busy() } == true }) Thread.sleep(250)
    }

    /**
     * BlueMap going quiet part way (a restart, a dropped connection): a tile that gets no answer, or a
     * server error, is asked for again every [RETRY_MS] for up to [OUTAGE_NS]. When at least
     * [OUTAGE_TILES] different tiles, and no tile at all, have come in for that long, BlueMap is taken
     * to be gone and the fill stops, saying to run it again.
     */
    private val OUTAGE_NS = TimeUnit.SECONDS.toNanos(60)
    private const val RETRY_MS = 5_000L
    private const val OUTAGE_TILES = 3
}
