package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session

/**
 * When BlueMap's picture is drawn over ground your map has, the same on Xaero's map and JourneyMap's
 * ([TerrainRules]), and when a clear, download or share takes ground for an old season's ([MapAge]):
 * ground dated ([chunkDate]) before the dimension's "Cover map before" date ([coverBefore], 0 if
 * none), or longer ago than [staleMinutes] when BlueMap's picture is newer. Minutes as [Clock]
 * counts them; [now] is when this is asked.
 */
class CoverDates(val coverBefore: Int, val staleMinutes: Int, val now: Int) {

    /** Dated ([chunkDate]) before the cover date. Ground with no date at all (0) never is. */
    fun beforeCoverDate(date: Int): Boolean = coverBefore != 0 && date != 0 && date < coverBefore

    /** Dated long enough ago, and BlueMap's picture made since ([blueMapMinute]). [date] must not be 0. */
    fun outOfDate(date: Int, blueMapMinute: Int): Boolean = now - date >= staleMinutes && blueMapMinute > date

    /** [beforeCoverDate], or [outOfDate]: ground with no date ([date] 0) counts as current. */
    fun covers(date: Int, blueMapMinute: Int): Boolean =
        date != 0 && (beforeCoverDate(date) || outOfDate(date, blueMapMinute))

    companion object {
        /**
         * A chunk's date, the one rule for every map and every use: when you last had it loaded
         * ([seen], kept since this mod was installed), else when the map last wrote the file of its
         * region ([regionMinute]), the newest thing anywhere in its 512 × 512 blocks; 0 if neither.
         */
        fun chunkDate(seen: Int, regionMinute: Int): Int = if (seen != 0) seen else regionMinute

        /** The "Cover map before" date of [dimensionId] on [session]'s server, in [Clock] minutes; 0 if none. */
        fun coverBefore(session: Session, dimensionId: String): Int = session.server.coverBefore[dimensionId]?.let(Clock::minutesOf) ?: 0

        /** The dates for [dimensionId] on [session]'s server, at minute [now] (by default, now). */
        fun of(session: Session, dimensionId: String, now: Int = Clock.nowMinutes()) =
            CoverDates(coverBefore(session, dimensionId), Config.staleMinutes, now)
    }
}
