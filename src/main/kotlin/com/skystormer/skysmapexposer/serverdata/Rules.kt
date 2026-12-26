package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.terrain.SyncPolicy

/** Where the land a mod has at a chunk came from, the least worth keeping first. */
enum class Origin {
    NOTHING,

    /** Rebuilt from BlueMap by this mod. */
    BLUEMAP,

    /** Sent by the server. */
    SERVER,

    /** Sent by the server over a chunk you saw yourself. The blocks the server hides were kept. */
    SERVER_OVER_SEEN,

    /** You were there, and what BlueMap showed differently since was put in. */
    BLUEMAP_OVER_SEEN,

    /** You were there. */
    SEEN,

    /** There is land, but it can't be read, or nothing says whose it is. It may be yours, so it is never touched. */
    UNKNOWN,
}

/** What a mod has at a chunk, and the second it is from (0: not known). */
data class Held(val origin: Origin, val time: Long) {
    companion object {
        val NOTHING = Held(Origin.NOTHING, 0L)
        val UNKNOWN = Held(Origin.UNKNOWN, 0L)
    }
}

/**
 * What happens to a chunk the server sent, given what a mod already has there. In short: land you never saw is replaced
 * freely. Land you saw is only changed by something newer, and keeps what the server hides. Land we can't tell about is
 * left alone.
 */
object Rules {
    enum class Action {
        /** The mod's own copy stays as it is. */
        KEEP,

        /** The server's chunk replaces it completely. */
        REPLACE,

        /** The server's chunk replaces it, except for the blocks you saw there that the server seems to hide ([KeepSeen]). */
        MERGE,
    }

    /** [sentTime] is the second the server's copy is from. */
    fun action(held: Held, sentTime: Long): Action = when (held.origin) {
        Origin.NOTHING, Origin.BLUEMAP -> Action.REPLACE
        // You never saw this land, so the newer copy wins.
        Origin.SERVER -> if (isOlder(sentTime, held.time)) Action.KEEP else Action.REPLACE
        // Some of it is yours, kept from before. Replacing it completely would lose that on the second update.
        Origin.SERVER_OVER_SEEN -> if (isOlder(sentTime, held.time)) Action.KEEP else Action.MERGE
        // Yours. An older copy from the server would undo changes you saw, and one from the same second is no better.
        Origin.SEEN, Origin.BLUEMAP_OVER_SEEN -> if (sentTime <= held.time) Action.KEEP else Action.MERGE
        Origin.UNKNOWN -> Action.KEEP
    }

    /**
     * Whether the server's copy from second [sent] is older than its copy from second [held] that is there. One from the
     * future says nothing: the server's clock was ahead then, and once it is right nothing would seem newer until that time.
     */
    fun isOlder(sent: Long, held: Long, now: Long = System.currentTimeMillis() / 1000L): Boolean = sent < held && held <= now + CLOCK_SLACK_S

    /** How far two computers' clocks may be apart without one being wrong. */
    private const val CLOCK_SLACK_S = 10 * 60L

    /**
     * What to ask the server with, when several mods have [held] a chunk: the second of the oldest copy, or null to leave
     * the chunk alone. Mods we can't tell about don't count, and one that has nothing means asking for the chunk whole.
     */
    fun askWith(held: List<Held>, now: Long = System.currentTimeMillis() / 1000L): Long? =
        // Never with a time still to come ([isOlder]): the server would have nothing newer.
        held.filter { it.origin != Origin.UNKNOWN }.minOfOrNull { if (it.origin <= Origin.BLUEMAP) 0L else if (it.time > now + CLOCK_SLACK_S) now else it.time }

    /**
     * Whether BlueMap may write over the server's copy of a chunk, which is from [serverSecond]. BlueMap still drew the old
     * picture at [oldUntil] (ms), and a new one after that, so that picture has to be from after the server's copy. BlueMap
     * draws what the server has saved, which can be some minutes behind, so it counts only from ten minutes later on. Not
     * if one of the two is not known: 0, or 1 for a copy that may not have been taken in.
     */
    fun blueMapIsNewer(serverSecond: Long, oldUntil: Long): Boolean =
        serverSecond > 1L && oldUntil >= serverSecond * 1000L + SyncPolicy.UNDATED_GRACE_MS

    /**
     * What Voxy or Distant Horizons has at a chunk. Neither writes down where its land came from, so this mod's own
     * records have to say it.
     *
     * [empty]: the mod has nothing but air there. [blueMaps]: our record says this mod put BlueMap's land there.
     * [visited] and [kept] are when you were there and when BlueMap's or the server's land was written over yours.
     * [served] is when the server last sent the chunk, all three in minutes, 0 for never. [servedTime] is the second the
     * server's copy is from: negative if that copy was all air, 0 if not known.
     */
    fun heldByRecords(empty: Boolean, blueMaps: Boolean, visited: Int, kept: Int, served: Int, servedTime: Int): Held {
        // An empty chunk with a record means the mod's files were deleted, unless the server really sent an empty one.
        if (empty) return if (servedTime < 0 && visited == 0) Held(Origin.SERVER, -servedTime.toLong()) else Held.NOTHING
        // A minute early, because clocks differ.
        val seenAt = if (visited == 0) 0L else visited * 60L - 60L
        val sentAt = kotlin.math.abs(servedTime.toLong())
        val seen = visited != 0 || kept != 0
        return when {
            // Taking the server's chunk clears that record, so if it is there, BlueMap's land was written later.
            blueMaps && !seen -> Held(Origin.BLUEMAP, 0L)
            !blueMaps && servedTime != 0 && !seen -> Held(Origin.SERVER, sentAt)
            !blueMaps && servedTime != 0 && seenAt <= sentAt -> Held(Origin.SERVER_OVER_SEEN, sentAt)
            seen -> Held(Origin.SEEN, seenAt)
            // Sent before this mod wrote down the exact time, so the minute it arrived has to do.
            served != 0 -> Held(Origin.SERVER, served * 60L - 60L)
            else -> Held.UNKNOWN
        }
    }
}
