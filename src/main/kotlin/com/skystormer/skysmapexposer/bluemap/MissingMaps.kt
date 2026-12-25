package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Which maps set for a server its BlueMap does not have (taken off it, or renamed): nothing of one
 * can be fetched ([missing]), and as nobody is ever shown on it, it does not decide who is seen
 * ([hidesNobody], for [com.skystormer.skysmapexposer.pins.SharedPlayers]), unless BlueMap has
 * another map that looks like the same dimension's: then who is hidden there is still BlueMap's to
 * say, and you are told to choose that one ([renamed]).
 *
 * Only believed when BlueMap itself says so ([BlueMap.othersIfLacking]) twice, [CONFIRM_MS] apart:
 * one that is down, restarting or not known yet counts as having the map, since a player it hides
 * must not be shown because it did not answer. Asked of a map once it is asked about; not again once
 * BlueMap has it, each [RETRY_MS] while it does not or cannot say, and never twice at once.
 *
 * @property others the other maps (id, name) of a BlueMap that lacks this one, null if it has it; throws when it cannot say.
 * @property insteadOf of those, the one that looks like it took the place of a map, if any.
 */
class MissingMaps(
    private val others: (map: String) -> List<Pair<String, String>>?,
    private val insteadOf: (map: String, others: List<Pair<String, String>>) -> String?,
    private val work: (() -> Unit) -> Unit,
    private val renamed: (map: String, now: String) -> Unit = { _, _ -> },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Known(val nextAt: Long, val saidMissing: Int, val has: Boolean, val asking: Boolean, val instead: String?)

    private val known = ConcurrentHashMap<String, Known>()

    /** Whether BlueMap is known not to have [map]; asks it in the background when it is time to. Any thread. */
    fun missing(map: String): Boolean = look(map).saidMissing >= CONFIRMATIONS

    /** Whether [map] is [missing] and BlueMap has no other that could be the same dimension's. Any thread. */
    fun hidesNobody(map: String): Boolean = look(map).let { it.saidMissing >= CONFIRMATIONS && it.instead == null }

    private fun look(map: String): Known {
        val now = nowMs()
        var ask = false
        val at = known.compute(map) { _, k ->
            if (k == null || (!k.has && !k.asking && now >= k.nextAt)) {
                ask = true
                Known(now, k?.saidMissing ?: 0, false, true, k?.instead)
            } else {
                k
            }
        }!!
        if (ask) work { ask(map) }
        return at
    }

    private fun ask(map: String) {
        var said = false
        var lacking = false
        var instead: String? = null
        try {
            val others = others(map)
            lacking = others != null
            instead = others?.let { insteadOf(map, it) }
            said = true
        } catch (e: Exception) {
            // It could not say.
        }
        val now = nowMs()
        var before: Known? = null
        val after = known.compute(map) { _, k ->
            before = k
            val times = k?.saidMissing ?: 0
            when {
                // What was known for sure stands, a first "missing" does not.
                !said -> Known(now + RETRY_MS, if (times >= CONFIRMATIONS) times else 0, false, false, k?.instead)
                !lacking -> Known(now, 0, true, false, null)
                times + 1 < CONFIRMATIONS -> Known(now + CONFIRM_MS, times + 1, false, false, instead)
                else -> Known(now + RETRY_MS, CONFIRMATIONS, false, false, instead)
            }
        }!!
        val sure = after.saidMissing >= CONFIRMATIONS
        if (sure && ((before?.saidMissing ?: 0) < CONFIRMATIONS || before?.instead != after.instead)) {
            Log.warn("BlueMap has no map '{}'{}", map, after.instead?.let { "; '$it' looks like it instead" } ?: ": choose another for that dimension in the settings, or clear it")
            after.instead?.let { renamed(map, it) }
        }
    }

    companion object {
        const val CONFIRMATIONS = 2
        const val CONFIRM_MS = 15_000L
        const val RETRY_MS = 60_000L
    }
}
