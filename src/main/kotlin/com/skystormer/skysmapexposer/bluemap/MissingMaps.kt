package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Which maps set for a server its BlueMap does not have (taken off it, or renamed). Nobody is ever
 * shown on such a map, so it does not decide who is seen ([com.skystormer.skysmapexposer.pins.SharedPlayers]),
 * and nothing of it can be fetched.
 *
 * Only believed when BlueMap itself says so ([BlueMap.lacks]) twice, [CONFIRM_MS] apart: one that is
 * down, restarting or not known yet counts as having the map, since a player it hides must not be
 * shown because it did not answer. Asked of a map once it is asked about; not again once BlueMap has
 * it, each [RETRY_MS] while it does not or cannot say.
 */
class MissingMaps(
    private val lacks: (map: String) -> Boolean,
    private val work: (() -> Unit) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Known(val nextAt: Long, val saidMissing: Int, val has: Boolean)

    private val known = ConcurrentHashMap<String, Known>()

    /** Whether BlueMap is known not to have [map]; asks it in the background when it is time to. Any thread. */
    fun missing(map: String): Boolean {
        val now = nowMs()
        var ask = false
        val at = known.compute(map) { _, k ->
            if (k == null || (!k.has && now >= k.nextAt)) {
                ask = true
                Known(now + RETRY_MS, k?.saidMissing ?: 0, false)
            } else {
                k
            }
        }!!
        if (ask) work { ask(map) }
        return at.saidMissing >= CONFIRMATIONS
    }

    private fun ask(map: String) {
        val lacking = try {
            lacks(map)
        } catch (e: IOException) {
            null
        }
        val now = nowMs()
        known.compute(map) { _, k ->
            val said = k?.saidMissing ?: 0
            when (lacking) {
                false -> Known(now, 0, true)
                true -> {
                    if (said + 1 == CONFIRMATIONS) Log.warn("BlueMap has no map '{}': choose another for that dimension in the settings, or clear it", map)
                    val next = minOf(said + 1, CONFIRMATIONS)
                    Known(now + if (next < CONFIRMATIONS) CONFIRM_MS else RETRY_MS, next, false)
                }
                // Did not say: what was known for sure stands, a first "missing" does not.
                null -> Known(now + RETRY_MS, if (said >= CONFIRMATIONS) said else 0, false)
            }
        }
    }

    companion object {
        const val CONFIRMATIONS = 2
        const val CONFIRM_MS = 15_000L
        const val RETRY_MS = 60_000L
    }
}
