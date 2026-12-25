package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.WorkBell
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Timeout(20)
class WorkBellTest {
    private val bell = WorkBell<String>()

    @Test
    fun `ringing does not wait for a search under way`() {
        val searching = CountDownLatch(1)
        val rung = CountDownLatch(1)
        val found = CompletableFuture.supplyAsync {
            bell.next {
                searching.countDown()
                // Only goes on once it was rung: with the search inside the lock it never would be.
                if (rung.await(10, TimeUnit.SECONDS)) "found" else "rung too late"
            }
        }
        searching.await()
        bell.ring()
        rung.countDown()
        assertEquals("found", found.get())
    }

    @Test
    fun `work added during a search is found at once, not a second later`() {
        val searches = AtomicInteger()
        val started = System.nanoTime()
        val found = bell.next {
            if (searches.incrementAndGet() == 1) {
                bell.ring()
                null
            } else {
                "new"
            }
        }
        assertEquals("new", found)
        assertEquals(2, searches.get())
        assertTrue(System.nanoTime() - started < 900_000_000L)
    }

    @Test
    fun `closing wakes one asleep, and there is no work after it`() {
        val searched = CountDownLatch(1)
        val asleep = CompletableFuture.supplyAsync {
            bell.next {
                searched.countDown()
                null
            }
        }
        searched.await()
        bell.close()
        assertNull(asleep.get(10, TimeUnit.SECONDS))
        assertNull(bell.next { "late" })
    }
}
