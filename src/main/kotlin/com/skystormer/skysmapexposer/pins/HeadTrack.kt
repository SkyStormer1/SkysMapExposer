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
 *   head never slides back. Two ways to draw them ([exact]):
 *   - **Exact path** (the default): the head goes along the reported positions in straight lines,
 *     drawn as far behind as the next report takes to come ([pathDelay]), so there is always a
 *     next one to go towards: it runs at the player's speed, stops where they stopped and turns
 *     where they turned, never past. Seconds behind, as BlueMap's own web map is.
 *   - **Up to date** (Experimental): between reports the head keeps going the way the last two
 *     put it, for about as long as the next report takes to come ([horizon]), then waits for it:
 *     where the player most likely is now, running on a little past a stop or a turn.
 *
 * Whenever what the head follows changes (a report comes, the player leaves or comes back into
 * range), the head eases from where it was drawn to the new place over a fraction of a second
 * ([EASE_S]) instead of jumping: no jump forward when they come back into range, no slide back
 * when they leave it. A teleport ([SNAP_BLOCKS]) jumps.
 *
 * Times are [System.nanoTime] values. Not thread safe; client thread only.
 */
internal class HeadTrack(x: Double, y: Double, z: Double, at: Long, lag: Lag, exact: Boolean = true) {

    /** Exact path (true) or up to date (false); see the class. Changed at any time ([setExact]), the head eases over. */
    var exact = exact
        private set

    /** How late the reports are, for where they come from now: a player can go from the server's to BlueMap's and back. */
    var lag = lag

    /** Until when a change of mode's slower ease holds: later changes within it ease as slowly, after it as usual. */
    private var modeEaseUntil = Long.MIN_VALUE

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

    /** Exact path: the known positions out of range, seconds and x, y, z, oldest first; and the time drawn, which never goes back. */
    private val path = ArrayDeque<DoubleArray>()
    private var pathShown = Double.NEGATIVE_INFINITY
    /** When [pathShown] was last moved on, seconds. */
    private var pathMovedAt = Double.NaN

    /** Seconds for the ease under way: longer for a change of mode, which may be many blocks. */
    private var easeS = EASE_S

    /** Switches between exact path and up to date ([exact]), easing from where the head is. */
    fun setExact(exact: Boolean, now: Long) {
        if (exact == this.exact) return
        modeEaseUntil = now + nanos(MODE_EASE_S * 3)
        follow(now, MODE_EASE_S) {
            if (exact) {
                // On from where it is drawn: held there until the path has somewhere to go.
                val at = followed(now)
                path.clear()
                startPath(seconds(now), at[0], at[1], at[2])
            } else {
                val last = path.lastOrNull()
                if (last != null) {
                    val before = path.elementAtOrNull(path.size - 2)
                    val dt = if (before != null) last[0] - before[0] else 0.0
                    if (dt > 0) anchor(last[1], last[2], last[3], nanos(last[0]), (last[1] - before!![1]) / dt, (last[2] - before[2]) / dt, (last[3] - before[3]) / dt, reportedHorizon())
                    else anchor(last[1], last[2], last[3], nanos(last[0]), 0.0, 0.0, 0.0, 0.0)
                }
            }
            this.exact = exact
        }
    }

    /** The player as the game has them now: drawn here, eased in if they just came into range. */
    fun live(x: Double, y: Double, z: Double, now: Long): DoubleArray {
        if (!live) {
            live = true
            history.clear()
            path.clear()
            // From an exact path a couple of seconds behind, many blocks: eased over longer the further.
            val dx = x - drawnX
            val dz = z - drawnZ
            val ease = (sqrt(dx * dx + dz * dz) / COME_IN_BLOCKS_A_SECOND).coerceIn(EASE_S, COME_IN_EASE_MAX_S)
            follow(now, ease) { anchor(x, y, z, now, 0.0, 0.0, 0.0, 0.0) }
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
            // One slow one (a hitch, a slow answer) moves the measured gap only a little.
            if (gap in MIN_GAP_S..MAX_GAP_S) reportGap += (minOf(gap, reportGap * GAP_MAX_STEP) - reportGap) * GAP_WEIGHT
        }
        reportedAt = now
        if (live) {
            learnLag(x, y, z, now)
            return
        }
        val at = now - nanos(lag.seconds)
        if (exact) {
            pathReported(x, y, z, now, at)
            return
        }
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
        // Up to date: a report putting the head right is taken quicker, so a stop or turn drifts back less.
        follow(now, AHEAD_EASE_S) {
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
        follow(now) {
            horizon = reportedHorizon()
            // Exact path: from where the game last had them, held there until a report newer than that comes.
            if (exact) {
                startPath(seconds(anchoredAt), ax, ay, az)
            }
        }
    }

    /** Exact path: a report, dated [at], onto the path; a teleport or one long after the last known position starts it afresh. */
    private fun pathReported(x: Double, y: Double, z: Double, now: Long, at: Long) {
        val t = seconds(at)
        val last = path.lastOrNull()
        // Older than the last known position (the game's, just after they left range): not news.
        if (last != null && t <= last[0]) return
        if (last == null) {
            follow(now) { startPath(t, x, y, z) }
            return
        }
        val since = t - last[0]
        val dx = x - last[1]
        val dy = y - last[2]
        val dz = z - last[3]
        when {
            dx * dx + dz * dz > SNAP_BLOCKS * SNAP_BLOCKS -> {
                startPath(t, x, y, z)
                ox = 0.0; oy = 0.0; oz = 0.0
                easedFrom = now
            }
            // As for up to date: long after (the map was closed), or faster than anyone runs: there, at once.
            since > maxOf(MAX_HEADING_S, reportGap * HEADING_GAPS) || (since >= MIN_GAP_S && sqrt(dx * dx + dy * dy + dz * dz) / since > MAX_SPEED) ->
                follow(now) { startPath(t, x, y, z) }
            else -> path.addLast(doubleArrayOf(t, x, y, z))
        }
    }

    private fun startPath(t: Double, x: Double, y: Double, z: Double) {
        path.clear()
        path.addLast(doubleArrayOf(t, x, y, z))
        pathShown = t
        pathMovedAt = Double.NaN
    }

    /** Exact path: how far behind the head is drawn: the report's own lag and the wait for the next, so there is one to go towards. */
    private fun pathDelay() = lag.seconds + reportGap + PATH_MARGIN_S

    /** Exact path: where the head is on the path [now], the time drawn moved on but never back. */
    private fun onPath(now: Long): DoubleArray {
        if (path.isEmpty()) return doubleArrayOf(ax, ay, az)
        // The time drawn runs with the clock, a little faster or slower to settle at [pathDelay]
        // behind: never back, and never in steps when the measured gap between reports changes.
        val t = seconds(now)
        val behind = (t - pathDelay()) - pathShown
        if (pathMovedAt.isNaN()) {
            pathShown = maxOf(pathShown, t - pathDelay())
        } else if (t > pathMovedAt) {
            val rate = (1.0 + behind * PATH_CATCH_UP).coerceIn(PATH_MIN_RATE, PATH_MAX_RATE)
            pathShown += (t - pathMovedAt) * rate
        }
        pathMovedAt = t
        // Waiting at the newest known position, the time drawn waits too: when the next report comes
        // the head goes on from there at the player's speed, not with a jump to catch up.
        pathShown = minOf(pathShown, path.last()[0])
        // What has been passed is let go, keeping the point before the time drawn.
        while (path.size > 2 && path.elementAt(1)[0] <= pathShown) path.removeFirst()
        val a = path.first()
        if (pathShown <= a[0] || path.size == 1) return doubleArrayOf(a[1], a[2], a[3])
        val b = path.elementAt(1)
        if (pathShown >= b[0]) return doubleArrayOf(b[1], b[2], b[3])
        val f = (pathShown - a[0]) / (b[0] - a[0])
        return doubleArrayOf(a[1] + (b[1] - a[1]) * f, a[2] + (b[2] - a[2]) * f, a[3] + (b[3] - a[3]) * f)
    }

    private fun reportedHorizon() = (lag.seconds + reportGap * HORIZON_GAPS).coerceIn(MIN_HORIZON_S, MAX_HORIZON_S)

    private fun anchor(x: Double, y: Double, z: Double, at: Long, vx: Double, vy: Double, vz: Double, horizon: Double) {
        ax = x; ay = y; az = z; anchoredAt = at
        this.vx = vx; this.vy = vy; this.vz = vz
        this.horizon = horizon
    }

    /** Changes what is followed, easing from where the head was drawn (unless that was long ago or far). */
    private inline fun follow(now: Long, ease: Double = EASE_S, change: () -> Unit) {
        val recent = drawnAt != NEVER && now - drawnAt <= nanos(EASE_MEMORY_S)
        // How much of the ease under way is still to go, in blocks: a big one is not sped up by the next change.
        val left = exp(-seconds(now - easedFrom).coerceAtLeast(0.0) / easeS)
        val toGo = sqrt(ox * ox + oz * oz) * left
        val slower = easeS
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
        // Just after a change of mode (many blocks to ease over), the next changes are not sped up.
        easeS = when {
            now < modeEaseUntil -> maxOf(ease, MODE_EASE_S)
            toGo > EASE_KEEP_BLOCKS -> maxOf(ease, slower)
            else -> ease
        }
    }

    private fun jump(x: Double, y: Double, z: Double, now: Long, at: Long) {
        anchor(x, y, z, at, 0.0, 0.0, 0.0, 0.0)
        ox = 0.0; oy = 0.0; oz = 0.0
        easedFrom = now
    }

    /** The position followed [now], before easing. */
    private fun followed(now: Long): DoubleArray {
        if (exact && !live) return onPath(now)
        val ahead = seconds(now - anchoredAt).coerceIn(0.0, horizon)
        return doubleArrayOf(ax + vx * ahead, ay + vy * ahead, az + vz * ahead)
    }

    private fun drawn(now: Long): DoubleArray {
        val out = followed(now)
        val left = exp(-seconds(now - easedFrom).coerceAtLeast(0.0) / easeS)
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
        /** Up to date, out of range: a report putting the head right is taken quicker, so a stop or turn drifts back less. */
        private const val AHEAD_EASE_S = 0.1
        /** Exact path: a little more behind than the reports need, for one that comes late. */
        private const val PATH_MARGIN_S = 0.25
        /** Exact path: how quickly the time drawn settles at its delay (per second off), and its fastest. */
        private const val PATH_CATCH_UP = 0.5
        private const val PATH_MAX_RATE = 2.0
        /**
         * Exact path: its slowest, while less behind than it should be (just after leaving range, or
         * a path started afresh): it keeps moving and falls back to its delay over a few seconds,
         * rather than standing still until it is there.
         */
        private const val PATH_MIN_RATE = 0.75
        /** Coming into range from an exact path: eased over at about this speed, between [EASE_S] and [COME_IN_EASE_MAX_S]. */
        private const val COME_IN_BLOCKS_A_SECOND = 20.0
        private const val COME_IN_EASE_MAX_S = 0.8
        /** A change of mode eases over this long, as the head may move many blocks. */
        private const val MODE_EASE_S = 0.5
        /** More than this many blocks of an ease still to go: the next change keeps its pace if slower. */
        private const val EASE_KEEP_BLOCKS = 1.0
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
        private const val GAP_MAX_STEP = 1.5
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
