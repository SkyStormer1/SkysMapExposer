package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.tiles.FramePacer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How close the game is to running out of memory, for the terrain fill and live sync: they slow down
 * at [Level.CLOSE] and wait at [Level.LOW].
 *
 * What is in use at one moment counts rubbish Java has not cleared yet, so it is the least in use over
 * the last few seconds ([BUCKET_MS]) that is judged: about what is left after a clear-out.
 */
class MemoryGuard(
    /** The share of the memory the game may have that is in use, 0 to 1. */
    private val used: () -> Double = { FramePacer.heapSnapshot().usedShare },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /**
     * Called when stuck in [Level.LOW] so idle old-gen garbage can be collected. Whether it did: only
     * then does [RECLAIM_COOLDOWN_MS] begin, otherwise it is called again the next tick.
     */
    private val onStuckLow: () -> Boolean = { false },
) {
    enum class Level { FINE, CLOSE, LOW }

    @Volatile
    var level = Level.FINE
        private set

    val low: Boolean get() = level == Level.LOW

    private var bucketAt = 0L
    private var started = false
    private var least = 1.0
    private var leastBefore: Double? = null
    private var lowSince: Long? = null
    private var lastReclaimAt = Long.MIN_VALUE / 4

    /** When memory last ran out altogether; [Level.LOW] for [RAN_OUT_MS] after it, whatever is measured. */
    @Volatile
    private var lowUntil: Long? = null

    /** Something ran out of memory: wait from now on, without waiting to measure it. Any thread. */
    fun ranOut() {
        lowUntil = clock() + RAN_OUT_MS
        level = Level.LOW
    }

    /** Client thread, each tick. */
    fun tick() {
        val now = clock()
        if (!started) {
            started = true
            bucketAt = now
        }
        if (level == Level.LOW) {
            val since = lowSince ?: now.also { lowSince = it }
            if (now - since >= RECLAIM_AFTER_MS && now - lastReclaimAt >= RECLAIM_COOLDOWN_MS) {
                if (onStuckLow()) lastReclaimAt = now
            }
        }
        least = minOf(least, used())
        if (now - bucketAt < BUCKET_MS) return
        val lasting = minOf(least, leastBefore ?: least)
        leastBefore = least
        least = 1.0
        bucketAt = now
        if (lowUntil?.let { now < it } == true) return
        lowUntil = null
        level = judge(level, lasting)
        lowSince = if (level == Level.LOW) lowSince ?: now else null
    }

    companion object {
        const val CLOSE_AT = 0.80
        const val CLOSE_UNTIL = 0.75
        const val LOW_AT = 0.90
        const val LOW_UNTIL = 0.80
        const val BUCKET_MS = 3_000L
        const val RAN_OUT_MS = 30_000L
        const val RECLAIM_AFTER_MS = 10_000L
        const val RECLAIM_COOLDOWN_MS = 2 * 60_000L

        /** The level [lasting] memory use means, coming from [now]: each is left further down than it is reached, so it does not flicker. */
        fun judge(now: Level, lasting: Double): Level = when {
            lasting >= LOW_AT || (now == Level.LOW && lasting >= LOW_UNTIL) -> Level.LOW
            lasting >= CLOSE_AT || (now != Level.FINE && lasting >= CLOSE_UNTIL) -> Level.CLOSE
            else -> Level.FINE
        }

        /** The game's own. */
        val game = MemoryGuard(onStuckLow = ::reclaimIfWorking)

        private val reclaiming = AtomicBoolean(false)

        /** When to say in chat that memory ran short. */
        private val notices = MemoryNotices()

        private fun working() = TerrainFill.running || VoxyLiveSync.working || VoxyLiveSync.waitingForMemory

        /** False when nothing is waiting for the memory, or the last one is still going. */
        private fun reclaimIfWorking(): Boolean {
            if (!(working() || OverlayBiomes.working) || !reclaiming.compareAndSet(false, true)) return false
            background("SkysMapExposer memory reclaim") {
                try {
                    System.gc()
                } finally {
                    reclaiming.set(false)
                }
            }
            return true
        }

        /** Client thread, each tick: measures, and says in chat, seldom, that the fill or live sync ran short of memory ([MemoryNotices]). */
        fun tickGame() {
            game.tick()
            val worst = notices.tick(game.level, TerrainFill.running, VoxyLiveSync.working || VoxyLiveSync.waitingForMemory) ?: return
            val key = when (worst) {
                Level.LOW -> "skysmapexposer.memory.was_low"
                else -> "skysmapexposer.memory.was_close"
            }
            val text = Ui.text(key, SharedTerrain.size(Runtime.getRuntime().maxMemory()))
            Log.warn("{}", text)
            Ui.notice(text)
        }

        /** For the bar at the top, while live sync alone waits; the fill's own bar says it itself. */
        fun bossBarSnapshot(): ProgressBossBar.Snapshot? {
            if (!game.low || TerrainFill.running || !(VoxyLiveSync.working || VoxyLiveSync.waitingForMemory)) return null
            return ProgressBossBar.Snapshot(
                title = Ui.text("skysmapexposer.memory.sync_paused"),
                fraction = FramePacer.heapSnapshot().usedShare.toFloat(),
                active = true,
                done = false,
                failed = false,
                endedAt = 0L,
            )
        }
    }
}

/**
 * When to say in chat that memory ran short: once, as a terrain fill ends, for the worst of it, never
 * while it runs (the bar at the top says when it is paused). Live sync has no end, so with no fill
 * it is said the first time only, and not again until the game is started again.
 */
class MemoryNotices {
    private var worst = MemoryGuard.Level.FINE
    private var filling = false
    private var saidForSync = false

    /** Each tick. The level to tell of now, or null for nothing to say. */
    fun tick(level: MemoryGuard.Level, fillRunning: Boolean, syncWorking: Boolean): MemoryGuard.Level? {
        if (fillRunning) {
            if (!filling) worst = MemoryGuard.Level.FINE
            filling = true
            worst = maxOf(worst, level)
            return null
        }
        if (filling) {
            filling = false
            if (worst == MemoryGuard.Level.FINE) return null
            saidForSync = true
            return worst
        }
        if (level != MemoryGuard.Level.LOW || !syncWorking || saidForSync) return null
        saidForSync = true
        return level
    }
}
