package com.skystormer.skysmapexposer

import java.util.concurrent.ConcurrentHashMap

/*
 * When to try again what failed, or to ask again what was asked: everything at once ([FailurePause]) or each thing by itself ([AskAgain]).
 */

/**
 * Failures in a row: after [limit] of them, nothing is tried for [firstPause] nanoseconds, then
 * once; each failure of that one try doubles the pause, up to [longestPause]. A success starts
 * over. So a server that is really down is asked once in a while, not for every region, and one
 * that comes back is used again. One thread at a time.
 */
internal class FailurePause(
    private val limit: Int, private val firstPause: Long, private val longestPause: Long, private val clock: () -> Long,
) {
    private var inARow = 0
    private var pause = firstPause
    private var until = 0L
    private var paused = false

    fun mayTry(): Boolean = !paused || clock() - until >= 0

    /** Whether the next try is the one that tells whether it is over. */
    val isPaused: Boolean get() = paused

    fun succeeded() {
        inARow = 0
        pause = firstPause
        paused = false
    }

    /** [all]: nothing at all can be tried (the layer's settings did not read), so the pause starts at once. */
    fun failed(all: Boolean = false) {
        if (paused && clock() - until < 0) return
        if (++inARow < limit && !all && !paused) return
        if (paused) pause = minOf(pause * 2, longestPause)
        until = clock() + pause
        paused = true
    }
}

/**
 * When each key was last asked about, or last failed: not again before [wait] milliseconds of [clock] (or whatever [clock]
 * counts in) are over. Safe from any thread.
 */
internal class AskAgain<K : Any>(private val clock: () -> Long = System::currentTimeMillis, private val wait: () -> Long) {
    private val askedAt = ConcurrentHashMap<K, Long>()

    val size: Int get() = askedAt.size

    /** Whether [key] was never [note]d, or that is long enough ago by [now]. */
    fun due(key: K, now: Long = clock()): Boolean = askedAt[key]?.let { over(it, now) } ?: true

    /** [key] was asked about, or failed, at [now]. */
    fun note(key: K, now: Long = clock()) {
        askedAt[key] = now
    }

    /** Whether to ask about [key] now ([due], but only the first time if not [retry]); if so, it is [note]d. Of two threads at once only one gets a yes. */
    fun claim(key: K, retry: Boolean = true, now: Long = clock()): Boolean {
        var yes = false
        askedAt.compute(key) { _, asked ->
            yes = asked == null || (retry && over(asked, now))
            if (yes) now else asked
        }
        return yes
    }

    /** [key] may be asked about at once. */
    fun forget(key: K) {
        askedAt.remove(key)
    }

    /** Lets go of every key that is [due] by [now], as nothing is known of those any more. */
    fun forgetDue(now: Long = clock()) {
        askedAt.values.removeIf { over(it, now) }
    }

    fun clear() = askedAt.clear()

    private fun over(asked: Long, now: Long): Boolean = now - asked >= wait()
}
