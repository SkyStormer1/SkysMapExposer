package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.FrameBudget

/**
 * Which tiles to let go of ([TileStore.trim]). Both maps draw from one store, so closing the world
 * map must not throw its tiles away (the minimap alone draws a few): a tile goes only once it has
 * not been drawn for [IDLE_MS], or, while the textures held are over the memory budget, the least
 * recently drawn first. A tile on screen is never dropped, nor one being fetched; if the tiles on
 * screen alone are over the budget, [Result.inViewOverBudget] says so and they are drawn coarser.
 */
object Eviction {
    const val IDLE_MS = 5 * 60_000L
    /** Drawn this recently counts as on screen: every frame draws what is on screen. */
    const val IN_VIEW_MS = 2_000L

    class Entry<K>(val key: K, val bytes: Long, val lastUsed: Long, val busy: Boolean)

    class Result<K>(val drop: List<K>, val kept: Long, val inViewOverBudget: Boolean)

    fun <K> choose(entries: Collection<Entry<K>>, now: Long, budget: Long): Result<K> {
        val drop = ArrayList<K>()
        val keep = ArrayList<Entry<K>>()
        var total = 0L
        for (entry in entries) {
            if (!entry.busy && now - entry.lastUsed > IDLE_MS) drop.add(entry.key)
            else {
                keep.add(entry)
                total += entry.bytes
            }
        }
        if (total > budget) {
            for (entry in keep.sortedBy { it.lastUsed }) {
                if (total <= budget) break
                if (entry.busy || entry.bytes == 0L || now - entry.lastUsed <= IN_VIEW_MS) continue
                drop.add(entry.key)
                total -= entry.bytes
            }
        }
        return Result(drop, total, total > budget)
    }

    /**
     * How many zoom factors coarser to draw: one more while the tiles on screen are over the
     * budget, one fewer once they are well under it.
     */
    fun coarser(current: Int, inViewOverBudget: Boolean, kept: Long, budget: Long): Int = when {
        inViewOverBudget -> minOf(current + 1, MAX_COARSER)
        kept < budget * 6 / 10 -> maxOf(current - 1, 0)
        else -> current
    }

    const val MAX_COARSER = 4
}

/**
 * Keeps background work out of the way of a struggling game. Each client tick it reads how long the
 * game's last frame took to work out (Minecraft's own measure, which leaves out any wait for a
 * frame limit, so a game capped at 30 fps, or slowed while you are away, is not counted as busy)
 * and keeps a rolling average: while that is over [SLOW_NANOS], background work is paused
 * ([paused]). With little Java heap left ([LOW_HEAP]), the memory budget is halved ([budgetBytes]).
 * What the maps do inside a frame has a time limit of its own ([FrameBudget]).
 */
class FramePacer(
    /** How long the last frame took to work out, in nanoseconds. */
    private val frameTime: () -> Long = { net.minecraft.client.Minecraft.getInstance().frameTimeNs },
    private val clock: () -> Long = System::nanoTime,
    /** The share of the Java heap still free, 0 to 1. */
    private val freeHeap: () -> Double = ::freeHeapShare,
) {
    @Volatile
    var slow = false
        private set
    @Volatile
    var heapLow = false
        private set

    /** Whether background work should wait: the game is busy or short of memory. */
    val paused: Boolean get() = slow || heapLow

    private var average = -1.0
    private var judgedAt = 0L

    /**
     * Milliseconds the game has got on for: as the clock goes while it draws ten frames a second or more, and slower with fewer
     * (a tenth of it at one a second, as in the background with Dynamic FPS). For waits on what is done frame by frame.
     */
    @Volatile
    var played = 0L
        private set
    private var playedNanos = 0L
    private var tickedAt = 0L

    /** Client thread, each tick. */
    fun tick() {
        val now = clock()
        // With few frames the ticks come several at once, after a long gap: only so much of that gap counts.
        if (tickedAt != 0L) playedNanos += (now - tickedAt).coerceIn(0L, COUNTED_NANOS)
        tickedAt = now
        played = playedNanos / 1_000_000L
        val took = frameTime().toDouble()
        average = if (average < 0) took else average * 0.9 + took * 0.1
        if (judgedAt == 0L) judgedAt = now
        if (now - judgedAt >= JUDGE_NANOS) {
            judgedAt = now
            slow = average > SLOW_NANOS
            heapLow = freeHeap() < LOW_HEAP
        }
    }

    /** The texture memory budget, halved while the heap is low. */
    fun budgetBytes(): Long = Config.textureBudgetMb * 1024L * 1024L / (if (heapLow) 2 else 1)

    companion object {
        /** Frames taking longer than this to work out (fewer than 40 a second could be drawn) are slow. */
        const val SLOW_NANOS = 25_000_000L
        const val LOW_HEAP = 0.15
        private const val JUDGE_NANOS = 1_000_000_000L
        /** The most of the time between two ticks that counts as [played]. */
        private const val COUNTED_NANOS = 100_000_000L

        /** The one the client ticks. */
        val game = FramePacer()

        fun freeHeapShare(): Double {
            val runtime = Runtime.getRuntime()
            val used = runtime.totalMemory() - runtime.freeMemory()
            return (runtime.maxMemory() - used).toDouble() / runtime.maxMemory()
        }
    }
}
