package com.skystormer.skysmapexposer.serverdata

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.function.LongPredicate
import kotlin.math.abs

/**
 * Which chunks around you to ask the server for. The nearest come first. Each is asked for until it is answered, and
 * again once the server says it changed. The server only remembers the last list, so every list has everything that is
 * still wanted. Not safe to use from two threads at once. Positions are as in [Protocol.pack].
 */
class Wanted {
    /** The second our copy of a chunk is from. No entry until it has been looked up. */
    private val held = Long2LongOpenHashMap()
    private val lookingUp = LongOpenHashSet()

    /** Answered, and not changed since then. */
    private val settled = LongOpenHashSet()

    /** Sent to us and being saved. */
    private val saving = LongOpenHashSet()

    /** Changed on the server after we asked. What arrives may be older than the change, so it is asked for once more. */
    private val changedMeanwhile = LongOpenHashSet()

    /**
     * Sent, but not saved. The server thinks we have it, and would answer that ours is up to date. So it is asked for
     * as if we had nothing.
     */
    private val lost = LongOpenHashSet()

    /** The ones in [waiting] that were asked for as if we had nothing. */
    private val askedAsNothing = LongOpenHashSet()

    /** Asked for and not answered yet. */
    private val waiting = LongOpenHashSet()
    private val failures = Long2LongOpenHashMap()

    /** Not to be asked for again before this many [ticks] ([notRead]). */
    private val notBefore = Long2LongOpenHashMap()
    private var ticks = 0L

    /** Passed over by [next] as none of our business just then, so their ring may count as done. Looked at again once they are. */
    private val passedOver = LongOpenHashSet()

    /** Every chunk in this many rings around you is done, so they are not gone through again each time. */
    private var doneRings = 0
    private var centreX = 0
    private var centreZ = 0

    private var lastAsked = 0
    private var sinceAsked = Int.MAX_VALUE / 2

    val waitingFor: Int get() = waiting.size
    val done: Int get() = settled.size

    class Next(val lookUp: LongArray, val chunks: LongArray, val times: LongArray)

    /**
     * Every tick: what to look up in your mods and what to ask for, or null when it is not time yet. That is once a
     * second, or four times a second when nearly all of the last list was answered, like LOD Server Support's own client.
     * [skip] says which chunks are none of our business right now.
     */
    fun next(centreX: Int, centreZ: Int, distance: Int, skip: (Long) -> Boolean): Next? {
        ticks++
        sinceAsked++
        val soon = sinceAsked >= FAST_TICKS && waiting.size <= lastAsked / 20
        if (!soon && sinceAsked < SLOW_TICKS) return null
        val lookUp = LongArrayList()
        val chunks = LongArrayList()
        val times = LongArrayList()
        doneRings = minOf(doneRings - maxOf(abs(centreX - this.centreX), abs(centreZ - this.centreZ)), distance + 1).coerceAtLeast(0)
        this.centreX = centreX
        this.centreZ = centreZ
        passedOver.removeIf(LongPredicate { at ->
            if (skip(at)) return@LongPredicate false
            if (!settled.contains(at)) doneRings = minOf(doneRings, ringOf(at))
            true
        })
        var firstOpen = distance + 1
        nearestFirst(centreX, centreZ, distance, doneRings) { at ->
            if (settled.contains(at)) return@nearestFirst true
            if (skip(at)) {
                passedOver.add(at)
                return@nearestFirst true
            }
            firstOpen = minOf(firstOpen, ringOf(at))
            when {
                saving.contains(at) || notBefore.get(at) > ticks -> {}
                held.containsKey(at) -> {
                    chunks.add(at)
                    times.add(if (lost.contains(at)) 0L else held.get(at))
                }
                lookingUp.contains(at) -> {}
                // Enough for now. Anything further away has to wait.
                lookingUp.size >= MAX_LOOKING_UP -> return@nearestFirst false
                else -> {
                    lookingUp.add(at)
                    lookUp.add(at)
                }
            }
            chunks.size < Protocol.MAX_ASKED
        }
        doneRings = maxOf(doneRings, firstOpen)
        sinceAsked = 0
        lastAsked = chunks.size
        waiting.clear()
        waiting.addAll(chunks)
        askedAsNothing.clear()
        for (i in chunks.indices) if (times.getLong(i) == 0L) askedAsNothing.add(chunks.getLong(i))
        return Next(lookUp.toLongArray(), chunks.toLongArray(), times.toLongArray())
    }

    private fun ringOf(at: Long) = maxOf(abs(Protocol.x(at) - centreX), abs(Protocol.z(at) - centreZ))

    /** The chunk is not done any more, so its ring has to be gone through again. */
    private fun reopen(at: Long) {
        settled.remove(at)
        doneRings = minOf(doneRings, ringOf(at))
    }

    /** How much is remembered, for all chunks together. */
    val remembered: Int get() = held.size + settled.size + failures.size + lost.size + changedMeanwhile.size

    private var forgotAtX = Int.MIN_VALUE
    private var forgotAtZ = Int.MIN_VALUE

    /**
     * Forgets what is known about chunks further than [distance] away. Without this it would keep growing as you travel. They
     * are looked up again when you come back. Only done after you moved [FORGET_EVERY] chunks; false if it was not done.
     */
    fun forgetFar(centreX: Int, centreZ: Int, distance: Int): Boolean {
        fun away(x: Int, z: Int) = maxOf(abs(x.toLong() - centreX), abs(z.toLong() - centreZ))
        if (away(forgotAtX, forgotAtZ) < FORGET_EVERY) return false
        // Rings count from where [next] last looked, which may be somewhere else.
        doneRings = minOf(doneRings.toLong(), distance + 1 - away(this.centreX, this.centreZ)).coerceAtLeast(0L).toInt()
        forgotAtX = centreX
        forgotAtZ = centreZ
        val far = LongPredicate { away(Protocol.x(it), Protocol.z(it)) > distance }
        held.keys.removeIf(far)
        settled.removeIf(far)
        failures.keys.removeIf(far)
        notBefore.keys.removeIf(far)
        changedMeanwhile.removeIf(far)
        passedOver.removeIf(far)
        // Not [lost]: the server remembers what it sent until you leave, so we have to remember what we lost of it.
        // There are never many of those.
        return true
    }

    /** A chunk was looked up: our copy is from [time]. With [keep] it must not be touched. */
    fun lookedUp(at: Long, time: Long, keep: Boolean) {
        lookingUp.remove(at)
        held.put(at, time)
        if (keep) settled.add(at)
    }

    /** The lookup was dropped before it had an answer, so it is done again. */
    fun notLookedUp(at: Long) {
        lookingUp.remove(at)
    }

    /** Looks everything up again, because the mods to save to changed. */
    fun lookAgain() {
        doneRings = 0
        held.clear()
        settled.clear()
        failures.clear()
        notBefore.clear()
    }

    /** The same for one chunk. */
    fun lookAgain(at: Long) {
        held.remove(at)
        reopen(at)
    }

    /** False if it can't be saved now because another copy of it is being saved. It is asked for again then. */
    fun arrived(at: Long): Boolean {
        waiting.remove(at)
        if (saving.add(at)) return true
        changedMeanwhile.add(at)
        lost.add(at)
        return false
    }

    /** What arrived was saved, or left alone on purpose, and our copy is from [time] now. Null if saving failed. */
    fun saved(at: Long, time: Long?) {
        saving.remove(at)
        val again = changedMeanwhile.remove(at)
        if (time != null) {
            held.put(at, time)
            failures.remove(at)
            notBefore.remove(at)
            // Unless a second copy came in between: that one was not saved.
            if (!again) lost.remove(at)
        } else {
            lost.add(at)
            reopen(at)
            if (failures.addTo(at, 1L) + 1L < MAX_TRIES) return
        }
        if (!again) settled.add(at)
    }

    /** A mod can't say what it has there, so it was left alone. Asked for again after a while, and after [MAX_TRIES] only once it changes. Whether that was the last try. */
    fun notRead(at: Long): Boolean {
        saved(at, null)
        if (!settled.contains(at)) notBefore.put(at, ticks + UNREAD_TICKS * failures.get(at))
        return failures.get(at) >= MAX_TRIES
    }

    /** It was sent, but we had to drop it. Nothing is wrong with the chunk itself, so it is asked for again. */
    fun notSaved(at: Long) {
        waiting.remove(at)
        saving.remove(at)
        lost.add(at)
        reopen(at)
    }

    /** The server was told to send nothing more for now. */
    fun withdraw() {
        waiting.clear()
        lastAsked = 0
    }

    /** The server has nothing to send: ours is up to date, or there is no such chunk. */
    fun answered(at: Long) {
        waiting.remove(at)
        // If we asked again while the chunk was on its way, the server says it was delivered. We don't know that yet, or it is not true.
        if (saving.contains(at) || (lost.contains(at) && !askedAsNothing.contains(at))) return
        lost.remove(at)
        if (!changedMeanwhile.remove(at)) settled.add(at)
    }

    fun changed(at: Long) {
        if (saving.contains(at) || waiting.contains(at)) changedMeanwhile.add(at)
        reopen(at)
        failures.remove(at)
        notBefore.remove(at)
    }

    /** You had the real chunk until [time]. Your mods save that one themselves. */
    fun leftRealChunk(at: Long, time: Long) {
        held.put(at, time)
        waiting.remove(at)
        settled.add(at)
    }

    companion object {
        const val FAST_TICKS = 5
        const val SLOW_TICKS = 20
        const val MAX_LOOKING_UP = 2048
        const val MAX_TRIES = 3L

        /** 20 seconds, longer after each try. */
        const val UNREAD_TICKS = 400L
        const val FORGET_EVERY = 8

        /** Calls [visit] for the square of [distance] chunks around a chunk, ring by ring from ring [from], until it says false. */
        inline fun nearestFirst(centreX: Int, centreZ: Int, distance: Int, from: Int = 0, visit: (Long) -> Boolean) {
            if (from == 0 && !visit(Protocol.pack(centreX, centreZ))) return
            for (ring in maxOf(1, from)..distance) for (i in -ring until ring) {
                if (!visit(Protocol.pack(centreX + i, centreZ - ring))) return
                if (!visit(Protocol.pack(centreX + ring, centreZ + i))) return
                if (!visit(Protocol.pack(centreX - i, centreZ + ring))) return
                if (!visit(Protocol.pack(centreX - ring, centreZ - i))) return
            }
        }
    }
}
