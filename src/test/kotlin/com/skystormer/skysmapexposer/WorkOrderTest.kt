package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.GapChecks
import com.skystormer.skysmapexposer.overlay.GapStore
import com.skystormer.skysmapexposer.terrain.FillProgress
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import com.skystormer.skysmapexposer.terrain.MemoryGuard.Level
import com.skystormer.skysmapexposer.terrain.PiecesLeft
import com.skystormer.skysmapexposer.terrain.RetryLater
import com.skystormer.skysmapexposer.terrain.WorkTurns
import com.skystormer.skysmapexposer.terrain.orderPiecesByDistance
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.BitSet

/** The fill's and live sync's order of work: nearest first, tries again later, and waits when memory is low. */
class WorkOrderTest {

    private var now = 0L
    private var used = 0.5
    private val guard = MemoryGuard({ used }, { now })

    private fun after(ms: Long, use: (Long) -> Double) {
        repeat((ms / 50).toInt()) {
            now += 50
            used = use(now)
            guard.tick()
        }
    }

    @Test
    fun `memory that Java clears again is not taken for a full one`() {
        after(30_000) { if (it % 2_000 == 0L) 0.5 else 0.97 }
        assertEquals(Level.FINE, guard.level)
    }

    @Test
    fun `memory that stays full slows the work, then stops it, and lets go further down`() {
        after(10_000) { 0.82 }
        assertEquals(Level.CLOSE, guard.level)
        after(10_000) { 0.93 }
        assertEquals(Level.LOW, guard.level)
        after(10_000) { 0.85 }
        assertEquals(Level.LOW, guard.level)
        after(10_000) { 0.77 }
        assertEquals(Level.CLOSE, guard.level)
        after(10_000) { 0.6 }
        assertEquals(Level.FINE, guard.level)
    }

    @Test
    fun `running out stops the work at once, for a while`() {
        after(5_000) { 0.5 }
        guard.ranOut()
        assertTrue(guard.low)
        after(20_000) { 0.5 }
        assertTrue(guard.low)
        after(20_000) { 0.5 }
        assertFalse(guard.low)
    }

    @Test
    fun `a failed piece is tried again after each wait, then given up`() {
        val retries = RetryLater<String>(listOf(10L, 20L))
        assertTrue(retries.failed("a", 0))
        assertNull(retries.next(9))
        assertEquals("a", retries.next(10))
        assertFalse(retries.lastTry("a"))
        assertTrue(retries.failed("a", 10))
        assertEquals(1, retries.waiting)
        assertEquals("a", retries.next(30))
        assertTrue(retries.lastTry("a"))
        assertFalse(retries.failed("a", 30))
        assertEquals(0, retries.waiting)
        assertFalse(retries.again("a"))
    }

    @Test
    fun `one that worked starts afresh`() {
        val retries = RetryLater<String>(listOf(10L))
        retries.failed("a", 0)
        retries.next(10)
        retries.done("a")
        assertTrue(retries.failed("a", 20))
    }

    @Test
    fun `pieces come nearest first, around where you have moved to`() {
        val row = (0..100).map { it to 0 }.shuffled(java.util.Random(1))
        val left = PiecesLeft(row, 2, 2, ::orderPiecesByDistance)
        assertEquals(listOf(0, 1, 2), List(3) { left.next(2, 2)!!.first })
        assertEquals(50, left.next(202, 2)!!.first)
        assertEquals(setOf(49, 51), setOf(left.next(203, 2)!!.first, left.next(202, 2)!!.first))
        assertEquals(101 - 6, generateSequence { left.next(202, 2) }.count())
    }

    @Test
    fun `the fill and live sync are never both on turn`() {
        assertTrue(WorkTurns.fills(0))
        assertFalse(WorkTurns.fills(WorkTurns.FILL_MS))
        assertTrue(WorkTurns.fills(WorkTurns.FILL_MS + WorkTurns.SYNC_MS))
    }

    @Test
    fun `a tile that gets another try is not counted as unreadable`() {
        val progress = FillProgress(emptyList(), "Overworld")
        progress.batch(4, listOf("timed out"), again = true)
        assertEquals(0, progress.unreadable)
        progress.batch(4, listOf("timed out"))
        assertEquals(1, progress.unreadable)
    }

    @Test
    fun `a region filled in part keeps the rest as gaps, until they are filled too`(@TempDir folder: Path) {
        val store = GapStore(folder, Runnable::run)
        val empty = BitSet().apply { set(0, 1024); clear(33) }
        store.learnRegion("minecraft:overworld", -1, 2, empty)
        val gaps = store.gapsIn("minecraft:overworld")
        assertEquals(1023, gaps.size)
        assertFalse(gaps.contains(chunkKey(-31, 65)))
        assertTrue(gaps.contains(chunkKey(-32, 64)))
        store.save()
        assertEquals(gaps, GapStore(folder, Runnable::run).gapsIn("minecraft:overworld"))
        store.learnRegion("minecraft:overworld", -1, 2, BitSet())
        assertTrue(gaps.isEmpty())
    }

    @Test
    fun `each region in view is looked at for gaps once, nearest first, and again when its file changes`(@TempDir folder: Path) {
        val file = folder.resolve("gap-checks.json")
        val checks = GapChecks(file, Runnable::run)
        val minutes = mutableMapOf((0 to 0) to 5, (-1 to 0) to 5, (3 to 3) to 5)
        fun next(from: GapChecks) = from.nearest("minecraft:overworld", -4..4, -4..4, 200.0, 200.0) { x, z -> minutes[x to z] ?: 0 }
        assertEquals(0 to 0, next(checks))
        checks.done("minecraft:overworld", 0, 0, 5)
        assertEquals(-1 to 0, next(checks))
        checks.giveUp("minecraft:overworld", -1, 0, 5)
        assertEquals(3 to 3, next(checks))
        checks.done("minecraft:overworld", 3, 3, 5)
        assertNull(next(checks))
        assertTrue(checks.needs("minecraft:overworld cave 3", 0, 0, 5))
        minutes[0 to 0] = 6
        assertEquals(0 to 0, next(checks))
        checks.done("minecraft:overworld", 0, 0, 6)
        checks.save()
        // Next session only the one that would not open is tried again.
        assertEquals(-1 to 0, next(GapChecks(file, Runnable::run)))
    }

    @Test
    fun `low memory is told of once, as the fill ends, and once for live sync`() {
        val notices = com.skystormer.skysmapexposer.terrain.MemoryNotices()
        fun tick(level: Level, fill: Boolean, sync: Boolean = false) = notices.tick(level, fill, sync)
        // However often it comes and goes, nothing is said until the fill ends: then the worst of it, once.
        for (level in listOf(Level.FINE, Level.CLOSE, Level.LOW, Level.FINE, Level.LOW, Level.CLOSE)) assertEquals(null, tick(level, fill = true))
        assertEquals(Level.LOW, tick(Level.FINE, fill = false))
        assertEquals(null, tick(Level.LOW, fill = false, sync = true))
        // A fill with room enough says nothing.
        assertEquals(null, tick(Level.FINE, fill = true))
        assertEquals(null, tick(Level.FINE, fill = false))

        val syncOnly = com.skystormer.skysmapexposer.terrain.MemoryNotices()
        assertEquals(null, syncOnly.tick(Level.LOW, false, false))
        assertEquals(Level.LOW, syncOnly.tick(Level.LOW, false, true))
        assertEquals(null, syncOnly.tick(Level.FINE, false, true))
        assertEquals(null, syncOnly.tick(Level.LOW, false, true))
    }

    @Test
    fun `live sync starts again soon, then not so soon`() {
        val s = 1_000_000_000L
        val wait = com.skystormer.skysmapexposer.terrain.RestartWait()
        assertFalse(wait.waiting(0))
        wait.failed(0)
        assertTrue(wait.waiting(s)); assertFalse(wait.waiting(2 * s))
        wait.failed(3 * s)
        assertTrue(wait.waiting(32 * s)); assertFalse(wait.waiting(33 * s))
        wait.failed(200 * s)
        assertFalse(wait.waiting(202 * s))
    }
}
