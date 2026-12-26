package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.SyncGuard
import com.skystormer.skysmapexposer.terrain.SyncTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Live sync goes on without a far terrain mod while that has trouble, and finds it again. */
class SyncGuardTest {

    private var now = 0L
    private var back = 0
    private val said = ArrayList<String>()
    private val guard = SyncGuard("Voxy", { now }, { said += it }) { back++ }

    private fun fail(e: Throwable = IllegalStateException("gone")) = assertNull(guard.ask<Int> { throw e })

    @Test
    fun `one error is told and tried again, no more`() {
        fail()
        assertEquals("gone", guard.error)
        assertFalse(guard.reopen)
        assertEquals(7, guard.ask { 7 })
        assertNull(guard.error)
        assertEquals(0, back, "nothing was missed for long")
        assertEquals(1, said.size)
    }

    @Test
    fun `after three in a row it is left alone, and opened anew`() {
        repeat(2) { fail() }
        // An insides of Voxy's that is not there any more is no more than an error either.
        fail(NoSuchMethodError("rawIngest"))
        assertTrue(guard.reopen)
        var asked = 0
        assertNull(guard.ask { ++asked })
        assertEquals(0, asked)
        now = 29_000_000_000L
        assertNull(guard.ask { ++asked })
        now = 30_000_000_000L
        assertEquals(1, guard.ask { ++asked })
        assertEquals(1, back)
        assertEquals(2, guard.ask { ++asked })
        assertEquals(1, back, "once")
    }

    @Test
    fun `it waits longer each time it is still broken`() {
        repeat(3) { fail() }
        now = 30_000_000_000L
        fail()
        now += 59_000_000_000L
        assertNull(guard.ask { 1 })
        now += 1_000_000_000L
        assertEquals(1, guard.ask { 1 })
    }

    @Test
    fun `it is looked for once it was left alone long enough, and left alone longer if it can't be written to`() {
        var asked = 0
        guard.lookAgain { ++asked }
        assertEquals(0, asked, "nothing is wrong")
        repeat(3) { fail() }
        guard.lookAgain { ++asked }
        assertEquals(0, asked, "too soon")
        now = 30_000_000_000L
        guard.lookAgain { throw IllegalStateException("still gone") }
        assertEquals(0, back)
        now += 60_000_000_000L
        guard.lookAgain { ++asked }
        guard.lookAgain { ++asked }
        assertEquals(1, asked, "once")
        assertEquals(1, back)
        assertEquals("still gone", guard.error, "not known to work yet")
        fail()
        now += 119_000_000_000L
        assertNull(guard.ask { 1 })
        now += 1_000_000_000L
        assertEquals(1, guard.ask { 1 })
        assertEquals(2, back)
        assertNull(guard.error)
    }

    @Test
    fun `that it can be read does not show that it can be written to`() {
        repeat(2) {
            assertEquals(5, guard.ask({ false }) { 5 })
            fail()
        }
        assertEquals("gone", guard.error)
        assertEquals(5, guard.ask({ false }) { 5 })
        fail()
        assertTrue(guard.reopen)
    }

    @Test
    fun `the log is not filled, and being stopped is no error`() {
        repeat(40) {
            fail()
            now += 10 * 60_000_000_000L
        }
        assertEquals(5, said.size)
        assertThrows(InterruptedException::class.java) { guard.ask<Int> { throw InterruptedException() } }
        assertEquals(5, said.size)
    }

    @Test
    fun `a mod that closed its world as you leave is not warned of`() {
        fail(SyncTarget.Closed("has no world loaded"))
        assertNull(guard.error)
        assertTrue(said.isEmpty(), said.toString())
    }
}
