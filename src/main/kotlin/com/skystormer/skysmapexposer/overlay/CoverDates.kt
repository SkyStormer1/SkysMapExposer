package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session

/**
 * When BlueMap's picture is drawn over ground your map has, the same on Xaero's map
 * ([com.skystormer.skysmapexposer.overlay.xaero.Backfill]) and JourneyMap's
 * ([com.skystormer.skysmapexposer.overlay.journeymap.TerrainPicture]): ground last seen before the
 * dimension's "Cover map before" date ([coverBefore], 0 if none), or longer ago than
 * [staleMinutes] when BlueMap's picture is newer. Minutes as [Clock] counts them; [now] is when
 * this is asked.
 */
class CoverDates(val coverBefore: Int, val staleMinutes: Int, val now: Int) {

    /** Seen before the cover date, or never: covered whatever BlueMap's picture is. */
    fun beforeCoverDate(seen: Int): Boolean = coverBefore != 0 && seen < coverBefore

    /** Seen long enough ago, and BlueMap's picture made since ([blueMapMinute]). [seen] must not be 0. */
    fun outOfDate(seen: Int, blueMapMinute: Int): Boolean = now - seen >= staleMinutes && blueMapMinute > seen

    /** [beforeCoverDate], or [outOfDate]: ground never seen ([seen] 0) otherwise counts as current. */
    fun covers(seen: Int, blueMapMinute: Int): Boolean =
        beforeCoverDate(seen) || seen != 0 && outOfDate(seen, blueMapMinute)

    companion object {
        /** The dates for [dimensionId] on [session]'s server, at minute [now] (by default, now). */
        fun of(session: Session, dimensionId: String, now: Int = Clock.nowMinutes()) = CoverDates(
            session.server.coverBefore[dimensionId]?.let(Clock::minutesOf) ?: 0, Config.staleMinutes, now,
        )
    }
}
