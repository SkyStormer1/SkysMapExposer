package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.pins.HeadTrack
import com.skystormer.skysmapexposer.pins.PlayerMotion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.hypot

/** Players' heads: no sliding back, no jumps, kept moving between reports, straight when running diagonally. */
class HeadTrackTest {

    /**
     * A player running along [path] (seconds to x, y, z), drawn every frame; the game has them while
     * [loaded] says so, and a report comes every [gap] seconds of where they were [lag] seconds before.
     */
    private class Run(
        val path: (Double) -> DoubleArray,
        val loaded: (Double) -> Boolean,
        val lag: Double = 1.0,
        /** As often as BlueMap is asked. */
        val gap: Double = PlayerMotion.BLUEMAP_EVERY_MS / 1000.0,
        val learned: HeadTrack.Lag = HeadTrack.Lag(1.0),
        /** Exact path (the default) or up to date (Experimental). */
        val exact: Boolean = true,
    ) {
        val drawn = ArrayList<Pair<Double, DoubleArray>>()
        private var report: Any = Any()
        private var reported = path(0.0)
        private var nextReport = gap

        fun go(until: Double, from: Double = 0.0, start: HeadTrack? = null): HeadTrack {
            val first = path(from)
            val track = start ?: HeadTrack(first[0], first[1], first[2], ns(from - lag), learned, exact)
            var t = from
            while (t <= until) {
                if (t >= nextReport) {
                    reported = path((t - lag).coerceAtLeast(0.0))
                    report = Any()
                    nextReport += gap
                }
                track.reported(report, reported[0], reported[1], reported[2], ns(t))
                val at = if (loaded(t)) path(t).let { track.live(it[0], it[1], it[2], ns(t)) } else track.at(ns(t), loaded = false)
                drawn += t to at
                t += FRAME
            }
            return track
        }
    }

    @Test
    fun aHeadNeverSlidesBackWhenThePlayerLeavesRange() {
        // Running east at sprinting speed, out of range from 3 s on.
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 0.0) }, loaded = { t -> t < 3.0 })
        run.go(until = 12.0)
        var previous = Double.NEGATIVE_INFINITY
        for ((t, at) in run.drawn) {
            assertTrue(at[0] >= previous - 0.05, "went back at ${"%.2f".format(t)} s: ${at[0]} after $previous")
            previous = at[0]
        }
    }

    @Test
    fun upToDateOutOfRangeTheHeadKeepsUpWithThePlayer() {
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 0.0) }, loaded = { t -> t < 3.0 }, exact = false)
        run.go(until = 12.0)
        // Running on steadily: where they really are, not a couple of seconds behind as before.
        for ((t, at) in run.drawn.filter { it.first > 3.0 }) {
            val off = 5.6 * t - at[0]
            assertTrue(abs(off) < 0.5, "${"%.1f".format(off)} blocks behind at ${"%.2f".format(t)} s")
        }
    }

    @Test
    fun upToDateAHeadOvershootsAStopByNoMoreThanOneReportsWorth() {
        // Stops at 7 s. Heard of 1 s late, and reports come 1 s apart: at most 2 s of running too far.
        val run = Run(path = { t -> doubleArrayOf(5.6 * minOf(t, 7.0), 64.0, 0.0) }, loaded = { false }, exact = false)
        run.go(until = 14.0)
        val furthest = run.drawn.maxOf { it.second[0] }
        assertTrue(furthest <= 5.6 * 7.0 + 5.6 * 2.0 + 0.1, "ran on to $furthest")
    }

    @Test
    fun noJumpsOnLeavingOrComingBackIntoRange() {
        // In and out of range every 1.5 s, as when chasing someone at the edge of it.
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 0.0) }, loaded = { t -> (t / 1.5).toInt() % 2 == 0 })
        run.go(until = 15.0)
        for (i in 1 until run.drawn.size) {
            val (t, at) = run.drawn[i]
            val step = abs(at[0] - run.drawn[i - 1].second[0])
            // A sprinting player covers 0.09 blocks a frame; easing may take a few times that.
            assertTrue(step < 1.0, "jumped ${"%.2f".format(step)} blocks at ${"%.2f".format(t)} s")
        }
    }

    @Test
    fun runningDiagonallyStaysOnTheDiagonal() {
        // North-east at sprinting speed, never in range: reports only.
        val speed = 5.6 / Math.sqrt(2.0)
        val run = Run(path = { t -> doubleArrayOf(speed * t, 64.0, -speed * t) }, loaded = { false })
        run.go(until = 20.0)
        for ((t, at) in run.drawn) {
            assertTrue(abs(at[0] + at[2]) < 0.01, "off the diagonal at ${"%.2f".format(t)} s: ${at[0]}, ${at[2]}")
        }
    }

    @Test
    fun aPlayerWhoStopsIsShownWhereTheyStopped() {
        // Runs east for 6 s, then stands at x = 33.6.
        val run = Run(path = { t -> doubleArrayOf(5.6 * minOf(t, 6.0), 64.0, 0.0) }, loaded = { false })
        run.go(until = 14.0)
        val last = run.drawn.last().second
        assertEquals(33.6, last[0], 0.01)
    }

    @Test
    fun aTeleportJumpsStraightThere() {
        val run = Run(path = { t -> if (t < 4.0) doubleArrayOf(0.0, 64.0, 0.0) else doubleArrayOf(5000.0, 64.0, 5000.0) }, loaded = { false }, lag = 0.0)
        run.go(until = 8.0)
        val after = run.drawn.filter { it.first > 6.0 }
        assertTrue(after.isNotEmpty() && after.all { it.second[0] == 5000.0 && it.second[2] == 5000.0 })
        // Nothing drawn anywhere in between.
        assertTrue(run.drawn.none { it.second[0] in 1.0..4999.0 })
    }

    @Test
    fun theLagIsLearnedWhileThePlayerIsInRange() {
        val lag = HeadTrack.Lag(1.0)
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 2.0 * t) }, loaded = { true }, lag = 2.5, learned = lag)
        run.go(until = 40.0)
        assertEquals(2.5, lag.seconds, 0.15)
    }

    @Test
    fun upToDateWithTheLagLearnedTheHeadIsCloseOutOfRange() {
        // Learned in range for 30 s, then out of range: within about a block of where they really are.
        val lag = HeadTrack.Lag(1.0)
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 0.0) }, loaded = { t -> t < 30.0 }, lag = 2.5, learned = lag, exact = false)
        run.go(until = 45.0)
        val late = run.drawn.filter { it.first > 33.0 }
        for ((t, at) in late) {
            val off = hypot(5.6 * t - at[0], at[2])
            assertTrue(off < 1.5, "${"%.1f".format(off)} blocks off at ${"%.2f".format(t)} s")
        }
    }

    @Test
    fun exactPathNeverRunsPastAStop() {
        val run = Run(path = { t -> doubleArrayOf(5.6 * minOf(t, 7.0), 64.0, 0.0) }, loaded = { false })
        run.go(until = 14.0)
        val furthest = run.drawn.maxOf { it.second[0] }
        assertTrue(furthest <= 5.6 * 7.0 + 0.01, "ran on to $furthest")
        assertEquals(5.6 * 7.0, run.drawn.last().second[0], 0.01)
    }

    @Test
    fun exactPathRunsAtThePlayersSpeedACoupleOfSecondsBehind() {
        // Reported 1 s late, 1 s apart: drawn a little over 2 s behind, moving every frame at their speed.
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 0.0) }, loaded = { false })
        run.go(until = 20.0)
        val steady = run.drawn.filter { it.first > 6.0 }
        for ((t, at) in steady) {
            val behind = (5.6 * t - at[0]) / 5.6
            assertTrue(behind in 1.9..2.5, "${"%.2f".format(behind)} s behind at ${"%.2f".format(t)} s")
        }
        for (i in 1 until steady.size) {
            val step = steady[i].second[0] - steady[i - 1].second[0]
            assertTrue(abs(step - 5.6 * FRAME) < 0.02, "moved ${"%.3f".format(step)} in a frame at ${"%.2f".format(steady[i].first)} s")
        }
    }

    @Test
    fun exactPathTurnsWhereThePlayerTurned() {
        // East for 5 s, then north: the head goes round the same corner, never cutting or overshooting it.
        val corner = 5.6 * 5.0
        val run = Run(path = { t -> if (t < 5.0) doubleArrayOf(5.6 * t, 64.0, 0.0) else doubleArrayOf(corner, 64.0, -5.6 * (t - 5.0)) }, loaded = { false })
        run.go(until = 14.0)
        for ((t, at) in run.drawn) {
            // Distance from the two legs of the run.
            val offPath = minOf(abs(at[2]), abs(at[0] - corner))
            // A report may land a frame past the corner, so the line between two may cut it by that much.
            assertTrue(offPath < 5.6 * FRAME + 0.01 && at[0] <= corner + 0.01, "off the path at ${"%.2f".format(t)} s: ${at[0]}, ${at[2]}")
        }
    }

    @Test
    fun exactPathLeavingRangeKeepsMovingAndSettles() {
        // Sprinting east, out of range from 3 s: moving again within a report or two, then its usual distance behind.
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 0.0) }, loaded = { t -> t < 3.0 })
        run.go(until = 20.0)
        val stillFrom = run.drawn.filter { it.first in 3.0..20.0 }
        var stoodStill = 0.0
        for (i in 1 until stillFrom.size) if (stillFrom[i].second[0] - stillFrom[i - 1].second[0] < 1e-6) stoodStill += FRAME
        assertTrue(stoodStill < 2.2, "stood still ${"%.2f".format(stoodStill)} s after leaving range")
        for ((t, at) in run.drawn.filter { it.first > 15.0 }) {
            val behind = (5.6 * t - at[0]) / 5.6
            assertTrue(behind in 1.9..2.6, "${"%.2f".format(behind)} s behind at ${"%.2f".format(t)} s")
        }
    }

    @Test
    fun exactPathDoesNotStallWhenReportsComeUnevenly() {
        // Reports 0.85 to 1.15 s apart, at random: the head keeps moving every frame once settled.
        val random = java.util.Random(7)
        val track = HeadTrack(0.0, 64.0, 0.0, ns(-1.0), HeadTrack.Lag(1.0))
        var next = 1.0
        var report = Any()
        var reported = 0.0
        var t = 0.0
        var last = 0.0
        var stalls = 0
        while (t < 60.0) {
            if (t >= next) { report = Any(); reported = 5.6 * (t - 1.0); next = t + 0.85 + random.nextDouble() * 0.3 }
            track.reported(report, reported, 64.0, 0.0, ns(t))
            val x = track.at(ns(t), loaded = false)[0]
            if (t > 15.0 && x - last < 1e-6) stalls++
            last = x
            t += FRAME
        }
        assertTrue(stalls == 0, "stood still $stalls frames")
    }

    @Test
    fun switchingModesEasesOverWithoutAJump() {
        val run = Run(path = { t -> doubleArrayOf(5.6 * t, 64.0, 0.0) }, loaded = { false })
        val track = run.go(until = 8.0)
        track.setExact(false, ns(8.0 + FRAME))
        run.go(until = 12.0, from = 8.0 + FRAME, start = track)
        for (i in 1 until run.drawn.size) {
            val step = abs(run.drawn[i].second[0] - run.drawn[i - 1].second[0])
            assertTrue(step < 1.0, "jumped ${"%.2f".format(step)} blocks at ${"%.2f".format(run.drawn[i].first)} s")
        }
    }

    private companion object {
        const val FRAME = 1.0 / 60
        fun ns(seconds: Double) = (seconds * 1e9).toLong() + 1_000_000_000_000L
    }

    @Test
    fun `a map opened again after a player walked off is not drawn at the old spot`() {
        // Near you and standing still, then the map is closed for 30 s while they walk 60 blocks off.
        val track = HeadTrack(0.0, 64.0, 0.0, ns(-1.0), HeadTrack.Lag(1.0))
        var t = 0.0
        while (t <= 2.0) { track.live(0.0, 64.0, 0.0, ns(t)); t += 0.05 }
        // Opened again: out of range now, so the track hears so first (as PlayerMotion tells it), then the report.
        val now = ns(32.0)
        track.outOfRange(now)
        track.reported(Any(), 60.0, 64.0, 0.0, now)
        val drawn = track.at(now, loaded = false)
        assertTrue(drawn[0] > 55.0, "drawn at x ${drawn[0]}, not where they were reported")
    }

    @Test
    fun aReportThatCameWhileTheMapWasClosedIsTakenAsOneOfAPlayerOutOfRange() {
        // Running east until 3 s, when they leave range and stop; the map is closed from then on.
        val lag = HeadTrack.Lag(1.0)
        val track = HeadTrack(0.0, 64.0, 0.0, ns(-1.0), lag)
        var report = Any()
        var reported = 0.0
        var t = 0.0
        while (t < 3.0) {
            if (t - reported >= 2.0) { report = Any(); reported = t }
            track.update(report, 5.6 * (reported - 1.0).coerceAtLeast(0.0), 64.0, 0.0, doubleArrayOf(5.6 * t, 64.0, 0.0), ns(t))
            t += FRAME
        }
        // Opened again at 20 s with a report of them standing where they stopped: drawn there, not
        // carried on east as the game last saw them.
        val stopped = Any()
        t = 20.0
        while (t < 22.0) {
            val at = track.update(stopped, 16.8, 64.0, 0.0, null, ns(t))
            assertTrue(abs(at[0] - 16.8) < 1.0, "drawn at ${at[0]} at ${"%.2f".format(t)} s, not where reported")
            t += FRAME
        }
    }
}
