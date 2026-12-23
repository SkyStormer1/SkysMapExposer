package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.FrameBudget
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType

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

    /** Client thread, each tick. */
    fun tick() {
        val took = frameTime().toDouble()
        average = if (average < 0) took else average * 0.9 + took * 0.1
        val now = clock()
        if (judgedAt == 0L) judgedAt = now
        if (now - judgedAt >= JUDGE_NANOS) {
            judgedAt = now
            slow = average > SLOW_NANOS
            heapLow = freeHeap() < LOW_HEAP
        }
    }

    /** The texture memory budget, halved while the heap is low. */
    fun budgetBytes(): Long = Config.textureBudgetMb * 1024L * 1024L / (if (heapLow) 2 else 1)

    data class HeapSnapshot(val used: Long, val max: Long) {
        val usedShare: Double get() = if (max <= 0L) 0.0 else (used.toDouble() / max).coerceIn(0.0, 1.0)
        val freeShare: Double get() = (1.0 - usedShare).coerceIn(0.0, 1.0)
    }

    internal class PoolSample(val name: String, val used: Long, val max: Long)

    companion object {
        /** Frames taking longer than this to work out (fewer than 40 a second could be drawn) are slow. */
        const val SLOW_NANOS = 25_000_000L
        const val LOW_HEAP = 0.15
        private const val JUDGE_NANOS = 1_000_000_000L

        /** The one the client ticks. */
        val game = FramePacer()

        private fun isYoungPool(name: String): Boolean {
            val lower = name.lowercase()
            return "eden" in lower || "survivor" in lower || "young" in lower || "nursery" in lower
        }

        /**
         * On generational GCs (G1GC, Generational ZGC, Parallel, Serial), judges the fullest
         * tenured/old-gen pool so routine Eden churn does not trigger false low-memory pauses.
         * Falls back to total runtime heap on non-generational GCs or when pools are unavailable.
         */
        internal fun tenuredSnapshot(pools: List<PoolSample>, runtimeUsed: Long, runtimeMax: Long): HeapSnapshot {
            val hasYoung = pools.any { isYoungPool(it.name) }
            if (hasYoung) {
                var best: HeapSnapshot? = null
                var bestShare = -1.0
                for (pool in pools) {
                    if (isYoungPool(pool.name) || pool.used < 0L) continue
                    val effectiveMax = if (pool.max > 0L) pool.max else runtimeMax
                    if (effectiveMax <= 0L) continue
                    val share = pool.used.toDouble() / effectiveMax
                    if (share > bestShare) {
                        bestShare = share
                        best = HeapSnapshot(pool.used, effectiveMax)
                    }
                }
                if (best != null) return best
            }
            return HeapSnapshot(runtimeUsed.coerceAtLeast(0L), runtimeMax.coerceAtLeast(1L))
        }

        fun heapSnapshot(): HeapSnapshot {
            val runtime = Runtime.getRuntime()
            val runtimeUsed = runtime.totalMemory() - runtime.freeMemory()
            val runtimeMax = runtime.maxMemory()
            val pools = runCatching {
                ManagementFactory.getMemoryPoolMXBeans()
                    .filter { it.type == MemoryType.HEAP }
                    .mapNotNull { bean ->
                        val usage = bean.usage ?: return@mapNotNull null
                        PoolSample(bean.name.orEmpty(), usage.used, usage.max)
                    }
            }.getOrDefault(emptyList())
            return tenuredSnapshot(pools, runtimeUsed, runtimeMax)
        }

        fun freeHeapShare(): Double = heapSnapshot().freeShare
    }
}
