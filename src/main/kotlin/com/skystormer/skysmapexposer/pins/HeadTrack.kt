package com.skystormer.skysmapexposer.pins

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Where one player's head is drawn, over time, from two kinds of position ([PlayerMotion] feeds it):
 *
 * - **Live**, while the game has the player loaded: drawn there, as the game has them.
 * - **Reported**, by BlueMap or Sky's Map Sync, about every second and already a little old
 *   when they come ([Lag]). Each is dated by that lag, and one older than what is already known
 *   (the game's last position for them, just after they leave your range) is not used, so the
 *   head never slides back. Between reports the head keeps going the way the last two put it, for
 *   about as long as the next report takes to come ([horizon]), then waits for it.
 *
 * Whenever what the head follows changes (a report comes, the player leaves or comes back into
 * range), the head eases from where it was drawn to the new place over a fraction of a second
 * ([EASE_S]) instead of jumping: no jump forward when they come back into range, no slide back
 * when they leave it. A teleport ([SNAP_BLOCKS]) jumps.
 *
 * Times are [System.nanoTime] values. Not thread safe; client thread only.
 */
internal class HeadTrack(x: Double, y: Double, z: Double, at: Long, private val lag: Lag) {

    /** How long a reported position takes to reach the maps, learned while the player is also loaded. */
    class Lag(private val first: Double) {
        /** Seconds. */
        var seconds = first
            private set

        fun learn(observed: Double) {
            if (observed.isNaN() || observed < 0.0 || observed > MAX_LAG_S) return
            seconds += (observed - seconds) * LAG_WEIGHT
        }

        fun reset() {
            seconds = first
        }
    }

    private var live = false

    /** The last known position and when the player was there. */
    private var ax = x
    private var ay = y
    private var az = z
    private var anchoredAt = at

    /** Blocks a second, as the last two known positions put it. */
    private var vx = 0.0
    private var vy = 0.0
    private var vz = 0.0

    /** Seconds past [anchoredAt] the head keeps moving at [vx], [vy], [vz]. */
    private var horizon = 0.0

    /**
     * Where the head was drawn last, and when: what the next change eases from. [NEVER] until it
     * is first drawn, so a head that starts out on a stale report does not ease from there.
     */
    private var drawnX = x
    private var drawnY = y
    private var drawnZ = z
    private var drawnAt = NEVER

    /** What is eased away: drawn = followed + offset, the offset shrinking from [easedFrom]. */
    private var ox = 0.0
    private var oy = 0.0
    private var oz = 0.0
    private var easedFrom = at

    /** The last report taken, by identity: the same one again is not news. */
    private var lastReport: Any? = null
    private var reportedAt = 0L

    /** Seconds between reports, as they have come. */
    private var reportGap = FIRST_GAP_S

    /** The game's positions while loaded, for [lag] and [vx]: time, x, y, z, oldest first. */
    private val history = ArrayDeque<DoubleArray>()

    /** The player as the game has them now: drawn here, eased in if they just came into range. */
    fun live(x: Double, y: Double, z: Double, now: Long): DoubleArray {
        if (!live) {
            live = true
            history.clear()
            follow(now) { anchor(x, y, z, now, 0.0, 0.0, 0.0, 0.0) }
        } else {
            anchor(x, y, z, now, vx, vy, vz, 0.0)
        }
        remember(x, y, z, now)
        return drawn(now)
    }

    /**
     * A position BlueMap or Map Sync reported, [report] being the object it came in (a new one for
     * each report, the same one until then). While the player is live it only teaches [lag].
     */
    fun reported(report: Any, x: Double, y: Double, z: Double, now: Long) {
        if (report === lastReport) return
        lastReport = report
        if (reportedAt != 0L) {
            val gap = seconds(now - reportedAt)
            if (gap in MIN_GAP_S..MAX_GAP_S) reportGap += (gap - reportGap) * GAP_WEIGHT
        }
        reportedAt = now
        if (live) {
            learnLag(x, y, z, now)
            return
        }
        val at = now - nanos(lag.seconds)
        // Older than the last known position (the game's, just after they left range): not news.
        if (at <= anchoredAt) return
        val since = seconds(at - anchoredAt)
        val dx = x - ax
        val dy = y - ay
        val dz = z - az
        if (dx * dx + dz * dz > SNAP_BLOCKS * SNAP_BLOCKS) {
            jump(x, y, z, now, at)
            return
        }
        follow(now) {
            when {
                // Too soon after the last known position to tell a direction: the same way on from here.
                since < MIN_GAP_S -> anchor(x, y, z, at, vx, vy, vz, reportedHorizon())
                // Long after the last known position (the map was closed, or they were out of range
                // a long time) the way between says little about where they are heading; and a speed
                // no player runs at is a teleport within range. Either way: there, and still. "Long"
                // is measured against how often this source reports, so one that is slow every time
                // (a slow relay or web server) still glides between its reports.
                since > maxOf(MAX_HEADING_S, reportGap * HEADING_GAPS) || sqrt(dx * dx + dy * dy + dz * dz) / since > MAX_SPEED ->
                    anchor(x, y, z, at, 0.0, 0.0, 0.0, 0.0)
                else -> anchor(x, y, z, at, dx / since, dy / since, dz / since, reportedHorizon())
            }
        }
    }

    /**
     * One frame's news, in the order that matters, and where to draw the head [now]: the latest
     * report ([report] at [x], [y], [z], as for [reported]) and where the game has the player
     * ([loadedAt], x, y, z; null if out of range). Out of range is heard before the report, or a
     * report that came while the map was closed would be taken as one of a live player (only
     * teaching the lag), and the head would carry on from where they left range, then slide when
     * the next report came.
     */
    fun update(report: Any, x: Double, y: Double, z: Double, loadedAt: DoubleArray?, now: Long): DoubleArray {
        if (loadedAt == null) outOfRange(now)
        reported(report, x, y, z, now)
        return if (loadedAt != null) live(loadedAt[0], loadedAt[1], loadedAt[2], now) else at(now, loaded = false)
    }

    /** Where to draw the head [now]. Hands over from live to reported when the game no longer has the player. */
    fun at(now: Long, loaded: Boolean): DoubleArray {
        if (!loaded) outOfRange(now)
        return drawn(now)
    }

    /**
     * The game no longer has the player: from here the head keeps going as the game last saw them
     * until a report newer than that comes. Draws nothing, so a head last drawn long ago (the map
     * was closed) is not eased from there.
     */
    fun outOfRange(now: Long) {
        if (!live) return
        live = false
        follow(now) { horizon = reportedHorizon() }
    }

    private fun reportedHorizon() = (lag.seconds + reportGap * HORIZON_GAPS).coerceIn(MIN_HORIZON_S, MAX_HORIZON_S)

    private fun anchor(x: Double, y: Double, z: Double, at: Long, vx: Double, vy: Double, vz: Double, horizon: Double) {
        ax = x; ay = y; az = z; anchoredAt = at
        this.vx = vx; this.vy = vy; this.vz = vz
        this.horizon = horizon
    }

    /** Changes what is followed, easing from where the head was drawn (unless that was long ago or far). */
    private inline fun follow(now: Long, change: () -> Unit) {
        val recent = drawnAt != NEVER && now - drawnAt <= nanos(EASE_MEMORY_S)
        val fromX = drawnX
        val fromY = drawnY
        val fromZ = drawnZ
        change()
        val to = followed(now)
        ox = fromX - to[0]
        oy = fromY - to[1]
        oz = fromZ - to[2]
        if (!recent || ox * ox + oz * oz > SNAP_BLOCKS * SNAP_BLOCKS) ox = 0.0.also { oy = 0.0; oz = 0.0 }
        easedFrom = now
    }

    private fun jump(x: Double, y: Double, z: Double, now: Long, at: Long) {
        anchor(x, y, z, at, 0.0, 0.0, 0.0, 0.0)
        ox = 0.0; oy = 0.0; oz = 0.0
        easedFrom = now
    }

    /** The position followed [now], before easing. */
    private fun followed(now: Long): DoubleArray {
        val ahead = seconds(now - anchoredAt).coerceIn(0.0, horizon)
        return doubleArrayOf(ax + vx * ahead, ay + vy * ahead, az + vz * ahead)
    }

    private fun drawn(now: Long): DoubleArray {
        val out = followed(now)
        val left = exp(-seconds(now - easedFrom).coerceAtLeast(0.0) / EASE_S)
        if (left > EASE_DONE) {
            out[0] += ox * left
            out[1] += oy * left
            out[2] += oz * left
        }
        drawnX = out[0]; drawnY = out[1]; drawnZ = out[2]; drawnAt = now
        return out
    }

    /** Keeps the game's positions a few seconds back, and the speed they make. */
    private fun remember(x: Double, y: Double, z: Double, now: Long) {
        val t = seconds(now)
        val last = history.lastOrNull()
        if (last != null && t - last[0] < HISTORY_STEP_S) return
        history.addLast(doubleArrayOf(t, x, y, z))
        while (history.size > 1 && t - history.first()[0] > HISTORY_S) history.removeFirst()
        // Speed over the last half second or so: for heading on when they leave range.
        val from = history.lastOrNull { t - it[0] >= SPEED_SPAN_S } ?: return
        val dt = t - from[0]
        vx = (x - from[1]) / dt
        vy = (y - from[2]) / dt
        vz = (z - from[3]) / dt
    }

    /** A report while the game also has the player: how far back the game had them there is the lag. */
    private fun learnLag(x: Double, y: Double, z: Double, now: Long) {
        if (history.size < 2 || vx * vx + vz * vz < MIN_LEARN_SPEED * MIN_LEARN_SPEED) return
        var best: DoubleArray? = null
        var bestDistance = Double.MAX_VALUE
        for (h in history) {
            val dx = h[1] - x
            val dy = h[2] - y
            val dz = h[3] - z
            val d = dx * dx + dy * dy + dz * dz
            if (d < bestDistance) {
                bestDistance = d
                best = h
            }
        }
        // Too far from anywhere they were (rounded to blocks, or a jump): nothing learned.
        if (best == null || bestDistance > MATCH_BLOCKS * MATCH_BLOCKS) return
        lag.learn(seconds(now) - best[0])
    }

    companion object {
        /** Further than this from where the head is, a report is a teleport: no easing. */
        const val SNAP_BLOCKS = 128.0
        /** Seconds for most of an ease (about 95% after three times this). */
        const val EASE_S = 0.2
        private const val EASE_DONE = 0.001
        /** A head not drawn for this long starts where it is, with no ease from then. */
        private const val EASE_MEMORY_S = 4.0
        /** Faster than this between reports (blocks a second) is a teleport within range, not running. */
        const val MAX_SPEED = 80.0
        /**
         * Longer than this between two known positions, the way from one to the other is not taken
         * as the way the player is going: over a few reports they may have turned, stopped or gone
         * round a corner, and the head would be pushed on along an average of all that.
         */
        private const val MAX_HEADING_S = 4.0
        /** A source that reports less often than [MAX_HEADING_S] keeps a heading for this many of its usual gaps. */
        private const val HEADING_GAPS = 3.0
        private const val MIN_GAP_S = 0.2
        private const val MAX_GAP_S = 10.0
        /** Until learned from the reports, the gap BlueMap's are asked at. */
        private const val FIRST_GAP_S = PlayerMotion.BLUEMAP_EVERY_MS / 1000.0
        private const val GAP_WEIGHT = 0.3
        private const val HORIZON_GAPS = 1.0
        private const val MIN_HORIZON_S = 0.5
        private const val MAX_HORIZON_S = 6.0
        private const val MAX_LAG_S = 5.0
        private const val LAG_WEIGHT = 0.3
        private const val HISTORY_S = 8.0
        private const val HISTORY_STEP_S = 0.05
        private const val SPEED_SPAN_S = 0.4
        private const val MIN_LEARN_SPEED = 2.0
        private const val MATCH_BLOCKS = 1.5
        /** [drawnAt] before the head is first drawn. */
        private const val NEVER = Long.MIN_VALUE

        private fun seconds(nanos: Long) = nanos / 1e9
        private fun nanos(seconds: Double) = (seconds * 1e9).toLong()
    }
}
