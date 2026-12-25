package com.skystormer.skysmapexposer.sharing

/**
 * Trust notes that went out and may still be refused by the server (muted, no `/msg`), whose answer comes a moment later:
 * each counts as sent only after [wait] ticks without one. After a refusal no new ones go for [pause] ticks, as they
 * would be refused as well, and the server would say so each time. Client thread.
 */
internal class SentNotes(private val wait: Int, private val pause: Int) {
    private class Sent(val to: String, val body: String, val at: Int, val counts: () -> Unit)

    private val open = ArrayDeque<Sent>()
    private var refusedAt: Int? = null

    /** Note [body] just went to [to], at tick [now]; [counts] is called once it is taken as sent. */
    fun sent(to: String, body: String, now: Int, counts: () -> Unit) {
        open.addLast(Sent(to, body, now, counts))
    }

    /** Whether the same note may still be refused. */
    fun isOpen(to: String, body: String): Boolean = open.any { it.to == to && it.body == body }

    /** Whether notes may go at tick [now]: not soon after some were refused. */
    fun mayGo(now: Int): Boolean = refusedAt?.let { now - it >= pause } ?: true

    /** Each tick. */
    fun tick(now: Int) {
        while (open.isNotEmpty() && now - open.first().at > wait) open.removeFirst().counts()
    }

    /** The server refused what was sent last: none that are open went. */
    fun refused(now: Int) {
        open.clear()
        refusedAt = now
    }

    /** Leaving the server: what was not taken as sent goes again the next time. */
    fun forget() {
        open.clear()
        refusedAt = null
    }
}
