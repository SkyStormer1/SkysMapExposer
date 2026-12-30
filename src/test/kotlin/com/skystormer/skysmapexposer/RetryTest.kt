package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.xaero.LookAhead
import com.skystormer.skysmapexposer.download.xaero.XaeroOpening
import com.skystormer.skysmapexposer.download.xaero.XaeroWait
import com.skystormer.skysmapexposer.tiles.FramePacer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

/** When something that failed or was asked is tried again. */
class RetryTest {

    private var now = 1000L

    @Test
    fun aKeyIsNotAskedAboutAgainBeforeItsWaitIsOver() {
        val asked = AskAgain<String>({ now }) { 60 }
        assertTrue(asked.due("a"))
        asked.note("a")
        assertFalse(asked.due("a"))
        assertTrue(asked.due("b"), "another key has its own wait")
        now += 59
        assertFalse(asked.due("a"))
        now += 1
        assertTrue(asked.due("a"))
        asked.note("a")
        asked.forget("a")
        assertTrue(asked.due("a"))
    }

    @Test
    fun aClaimIsGivenOnceForEachWait() {
        val asked = AskAgain<String>({ now }) { 60 }
        assertTrue(asked.claim("a"))
        assertFalse(asked.claim("a"))
        now += 60
        assertFalse(asked.claim("a", retry = false), "asked once and not to be tried again")
        assertTrue(asked.claim("a"))
        assertFalse(asked.claim("a"), "the wait starts over")
    }

    @Test
    fun onlyKeysPastTheirWaitAreLetGoOf() {
        val asked = AskAgain<String>({ now }) { 60 }
        asked.note("old")
        now += 30
        asked.note("new")
        now += 30
        asked.forgetDue()
        assertEquals(1, asked.size)
        assertFalse(asked.due("new"))
    }

    @Test
    fun liveUpdatesWaitTwiceAsLongEachTimeUpToAMinute() {
        val second = 1_000_000_000L
        val pause = FailurePause(1, 2 * second, 60 * second) { now }
        for (seconds in listOf(2, 4, 8, 16, 32, 60, 60)) {
            pause.failed()
            now += seconds * second - 1
            assertFalse(pause.mayTry(), "$seconds")
            now++
            assertTrue(pause.mayTry(), "$seconds")
        }
        pause.succeeded()
        pause.failed()
        now += 2 * second
        assertTrue(pause.mayTry(), "it starts over")
    }

    @Test
    fun xaeroIsGivenItsTimeToLoadARegionAgainFromWhenItIsToldTo() {
        now = 100
        val opening = XaeroOpening(Path.of("map"), 0, 1, 2, XaeroWait(30) { now })
        now = 130
        assertFalse(opening.late)
        now = 131
        assertTrue(opening.late)
        now = 120
        opening.startAgain()
        now = 150
        assertFalse(opening.late)
        now = 151
        assertTrue(opening.late)
    }

    @Test
    fun `a region of a download that failed is looked at again, with the others still ahead`() {
        val regions = (0 until 6).map { it to 0 }
        val begun = ArrayList<Int>()
        val ahead = LookAhead(regions, 4) { x, _ -> x.also(begun::add) }
        assertEquals(0, ahead.take(0, 0))
        assertEquals(listOf(0, 1, 2, 3), begun)
        for (x in 1..5) assertEquals(x, ahead.take(x, 0))
        assertEquals(listOf(0, 1, 2, 3, 4, 5), begun)
        assertEquals(2, ahead.take(2, 0), "again, after all the others")
        assertEquals(0, ahead.take(0, 0))
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 2, 0), begun)
    }

    /** Ticks as the game has them with [fps] frames a second, for [seconds]: at most ten in one frame, one after the other. */
    private fun play(pacer: FramePacer, fps: Int, seconds: Int, clock: LongArray) {
        val frame = 1_000_000_000L / fps
        var due = 0L
        repeat(fps * seconds) {
            clock[0] += frame
            due += frame
            repeat(minOf(due / 50_000_000L, 10L).toInt()) { pacer.tick() }
            due %= 50_000_000L
        }
    }

    @Test
    fun `Xaero is waited for as long as the game gets on for, so longer in the background`() {
        val clock = longArrayOf(1L)
        val pacer = FramePacer(frameTime = { 5_000_000L }, clock = { clock[0] }, freeHeap = { 0.5 })
        pacer.tick()
        fun playedIn(fps: Int, seconds: Int) = pacer.played.let { before -> play(pacer, fps, seconds, clock); pacer.played - before }
        for (fps in listOf(240, 60, 30, 10)) assertTrue(playedIn(fps, 20) in 19_800L..20_000L, "all of it at $fps a second")
        assertTrue(playedIn(1, 20) in 1_900L..2_000L, "a tenth of it at one a second")

        val wait = XaeroWait(120_000) { pacer.played }
        play(pacer, 1, 600, clock)
        assertFalse(wait.over, "ten minutes in the background are one")
        play(pacer, 60, 70, clock)
        assertTrue(wait.over)
        wait.startAgain()
        assertFalse(wait.over)
    }
}
