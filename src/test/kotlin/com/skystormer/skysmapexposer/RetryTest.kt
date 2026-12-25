package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.xaero.LookAhead
import com.skystormer.skysmapexposer.download.xaero.XaeroOpening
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
        val opening = XaeroOpening(Path.of("map"), 0, 1, 2, wait = 30, since = 100)
        assertFalse(opening.late(130))
        assertTrue(opening.late(131))
        opening.startAgain(120)
        assertFalse(opening.late(150))
        assertTrue(opening.late(151))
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
}
