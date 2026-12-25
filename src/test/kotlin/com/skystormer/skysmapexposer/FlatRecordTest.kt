package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.terrain.CheckedTiles
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.Executor

class FlatRecordTest {

    private val direct = Executor { it.run() }
    private val size = 500
    private val minute = 60_000L

    private fun tile(change: (IntArray, ShortArray) -> Unit = { _, _ -> }): BlueMapPicture.Tile {
        val colour = IntArray(size * size) { 0xFF558844.toInt() }
        val height = ShortArray(size * size) { 64 }
        change(colour, height)
        return BlueMapPicture.Tile(-1, 2, size, colour, height, ByteArray(size * size))
    }

    @Test
    fun `an unchanged flat tile asks for no 3D tiles, and a changed one only for those under the change`(@TempDir folder: Path) {
        val record = FlatRecord(folder, direct)
        record.start(Config.OVERWORLD, -1, 2, FlatRecord.hashes(tile()), 1_000L) { false }
        record.save()

        val reloaded = FlatRecord(folder, direct)
        assertTrue(reloaded.has(Config.OVERWORLD, -1, 2, size))
        assertEquals(emptyList<Int>(), reloaded.differing(Config.OVERWORLD, -1, 2, FlatRecord.hashes(tile())))

        val now = FlatRecord.hashes(tile { colour, height ->
            colour[40 * size + 70] = 0xFFAA0000.toInt()
            height[499 * size + 499] = 65
        })
        val changed = reloaded.differing(Config.OVERWORLD, -1, 2, now)
        assertEquals(listOf(18, 255), changed)
        // Only what was dealt with goes on record: the other is found again by the next check.
        reloaded.set(Config.OVERWORLD, -1, 2, now.size, 18, now[18], 2_000L)
        assertEquals(listOf(255), reloaded.differing(Config.OVERWORLD, -1, 2, now))
    }

    @Test
    fun `3D ground from before the record is checked once, and a tile never recorded wholly`(@TempDir folder: Path) {
        val record = FlatRecord(folder, direct)
        val hashes = FlatRecord.hashes(tile())
        assertEquals(hashes.size, record.differing(Config.OVERWORLD, 0, 0, hashes).size)
        record.start(Config.OVERWORLD, 0, 0, hashes, 1_000L) { it == 7 }
        assertEquals(listOf(7), record.differing(Config.OVERWORLD, 0, 0, hashes))
        // Starting again never takes later ground for checked.
        record.start(Config.OVERWORLD, 0, 0, hashes, 1_000L) { false }
        assertEquals(listOf(7), record.differing(Config.OVERWORLD, 0, 0, hashes))
        assertFalse(record.has(Config.OVERWORLD, 0, 0, 256))
    }

    @Test
    fun `the squares cover a flat tile exactly, and every 3D tile over it`() {
        val seen = IntArray(size * size)
        val hires = HashSet<Pair<Int, Int>>()
        val layout = BlueMap.HiresLayout(32, 2, 2)
        for (cell in 0 until FlatRecord.cells(size)) {
            val (xs, zs) = FlatRecord.blocks(-1, 2, size, cell)
            for (z in zs) for (x in xs) seen[(z - 1000) * size + x + 500]++
            hires += layout.tilesOver(xs.first, zs.first, xs.last, zs.last)
        }
        assertTrue(seen.all { it == 1 })
        val all = HashSet<Pair<Int, Int>>()
        for (z in 1000..1499) for (x in -500..-1) all += layout.tileX(x) to layout.tileZ(z)
        assertEquals(all, hires)
    }

    @Test
    fun `while BlueMap says what changes, everything is checked once and then only after a gap`() {
        fun due(minutes: Long, missed: Boolean = false, caughtUp: Boolean = true, once: Boolean = true, listening: Boolean = true) =
            FlatRecord.checkDue(minutes * minute, missed, caughtUp, once, listening)
        assertTrue(due(15, once = false))
        assertFalse(due(600))
        assertTrue(due(15, listening = false))
        assertFalse(due(14, listening = false))
        assertFalse(due(600, caughtUp = false, listening = false))
        // The first does not wait for a long download of new ground to end.
        assertTrue(due(15, caughtUp = false, once = false))
        assertTrue(due(5, missed = true, caughtUp = false))
        assertFalse(due(4, missed = true))
    }

    @Test
    fun `what changed while you were away is looked for right after joining, not at every change of dimension`() {
        val now = 1_000 * minute
        fun dueAfter(ms: Long, checkedAt: Long?) =
            FlatRecord.checkDue(now + ms - FlatRecord.countFrom(now, checkedAt), missed = false, caughtUp = false, checkedOnce = false, listening = true)
        assertFalse(dueAfter(9_000, null))
        assertTrue(dueAfter(10_000, null))
        assertFalse(dueAfter(10_000, now - 2 * minute))
        assertTrue(dueAfter(3 * minute, now - 2 * minute))
        assertTrue(dueAfter(10_000, now - 60 * minute))
    }

    private val changedAt18 = FlatRecord.hashes(tile { colour, _ -> colour[40 * size + 70] = 0xFFAA0000.toInt() })

    private fun recorded(folder: Path, at: Long) = FlatRecord(folder, direct).apply {
        start(Config.OVERWORLD, 0, 0, FlatRecord.hashes(tile()), at) { false }
    }

    private fun FlatRecord.changedAfter(hashes: IntArray, at: Long) = compare(Config.OVERWORLD, 0, 0, hashes, at)

    @Test
    fun `nothing remembered proves nothing, and is remembered for the next time`(@TempDir folder: Path) {
        val record = FlatRecord(folder, direct)
        assertTrue(record.changedAfter(changedAt18, 10 * minute).values.all { it == 0L })
        record.set(Config.OVERWORLD, 0, 0, changedAt18.size, 18, changedAt18[18], 10 * minute)
        assertEquals(10 * minute, record.changedAfter(FlatRecord.hashes(tile()), 90 * minute)[18])
    }

    @Test
    fun `while BlueMap is listened to a square stays known until the last sign of it, also after a restart`(@TempDir folder: Path) {
        val record = recorded(folder, 10 * minute)
        record.heard(Config.OVERWORLD, 5 * minute, 60 * minute)
        record.save()
        assertEquals(mapOf(18 to 60 * minute), FlatRecord(folder, direct).changedAfter(changedAt18, 500 * minute))
        // A gap in listening: what was known before it says nothing about after.
        record.heard(Config.OVERWORLD, 70 * minute, 80 * minute)
        assertEquals(mapOf(18 to 60 * minute), record.changedAfter(changedAt18, 500 * minute))
    }

    @Test
    fun `a flat tile BlueMap says it changed is known until then and no longer, until it is looked at`(@TempDir folder: Path) {
        val record = recorded(folder, 10 * minute)
        record.markChanged(Config.OVERWORLD, 0, 0, since = 5 * minute, at = 30 * minute)
        record.heard(Config.OVERWORLD, 5 * minute, 60 * minute)
        // Downloaded before it changed: that settles nothing.
        record.changedAfter(FlatRecord.hashes(tile()), 29 * minute)
        record.heard(Config.OVERWORLD, 5 * minute, 61 * minute)
        assertEquals(mapOf(18 to 30 * minute), record.changedAfter(changedAt18, 62 * minute))
        // Found, not written yet: still not known to be as recorded, though the rest is.
        record.heard(Config.OVERWORLD, 5 * minute, 90 * minute)
        assertEquals(mapOf(18 to 30 * minute), record.changedAfter(changedAt18, 91 * minute))
        record.set(Config.OVERWORLD, 0, 0, changedAt18.size, 18, changedAt18[18], 91 * minute)
        record.heard(Config.OVERWORLD, 5 * minute, 120 * minute)
        assertEquals(120 * minute, record.changedAfter(FlatRecord.hashes(tile()), 130 * minute)[18])
    }

    @Test
    fun `a change held back or out of reach is not on record as done, also after a restart`(@TempDir folder: Path) {
        assertTrue(LiveSyncJobs.Looked(true).done)
        // Written nothing yet, only because you were there minutes ago.
        assertFalse(LiveSyncJobs.Looked(true, againAt = 20 * minute).done)
        assertFalse((LiveSyncJobs.Looked(true, againAt = 20 * minute) + LiveSyncJobs.Looked(true)).done)
        assertFalse((LiveSyncJobs.Looked(true) + LiveSyncJobs.Looked(false)).done)

        // One that cannot be seen from above: the flat tile looks the same before and after.
        val record = recorded(folder, 10 * minute)
        record.heard(Config.OVERWORLD, 5 * minute, 60 * minute)
        repeat(2) {
            assertEquals(setOf(0 to 0), record.lookAgain(Config.OVERWORLD, 64..95, 32..63, size, 40 * minute))
        }
        record.heard(Config.OVERWORLD, 5 * minute, 70 * minute)
        record.save()
        val reloaded = FlatRecord(folder, direct)
        assertEquals(mapOf(18 to 40 * minute), reloaded.changedAfter(FlatRecord.hashes(tile()), 90 * minute))
        reloaded.set(Config.OVERWORLD, 0, 0, changedAt18.size, 18, FlatRecord.hashes(tile())[18], 90 * minute)
        assertEquals(emptyMap<Int, Long>(), reloaded.changedAfter(FlatRecord.hashes(tile()), 95 * minute))
    }

    @Test
    fun `a changed 3D tile over the corner of four flat tiles opens a square in each`(@TempDir folder: Path) {
        val record = FlatRecord(folder, direct)
        val hashes = FlatRecord.hashes(tile())
        for (x in -1..0) for (z in -1..0) record.start(Config.OVERWORLD, x, z, hashes, minute) { false }
        assertEquals(setOf(-1 to -1, -1 to 0, 0 to -1, 0 to 0), record.lookAgain(Config.OVERWORLD, -2..29, -2..29, size, 2 * minute))
        assertEquals(listOf(0), record.differing(Config.OVERWORLD, 0, 0, hashes))
        assertEquals(listOf(255), record.differing(Config.OVERWORLD, -1, -1, hashes))
        // Not on record: nothing to open, and nothing made up.
        record.lookAgain(Config.OVERWORLD, 5000..5031, 0..31, size, 2 * minute)
        assertFalse(record.has(Config.OVERWORLD, 10, 0, size))
    }

    @Test
    fun `hearing that nothing changed writes no file when there is nothing on record`(@TempDir folder: Path) {
        var writes = 0
        val record = FlatRecord(folder, { writes++; it.run() })
        record.heard(Config.OVERWORLD, 5 * minute, 60 * minute)
        record.save()
        assertEquals(0, writes)
    }

    @Test
    fun `ground you come to is checked once, and a tile partly out of range again when it is all in`() {
        val checked = CheckedTiles(size)
        val far = 20 to 0 // blocks 10000 to 10499
        assertTrue(checked.due(0 to 0, 0, 0, 1000))
        checked.checked(0 to 0, 0, 0, 1000)
        assertFalse(checked.due(0 to 0, 40, 0, 1000))
        assertTrue(checked.due(far, 625, 0, 1000))

        // From x 9200 the radius ends at 10200, in the middle of the tile.
        checked.checked(far, 575, 16, 1000)
        assertFalse(checked.due(far, 576, 16, 1000))
        assertTrue(checked.due(far, 640, 16, 1000))
        checked.checked(far, 640, 16, 1000)
        assertFalse(checked.due(far, 575, 16, 1000))

        // BlueMap changes it while you are elsewhere.
        checked.changed(far)
        assertTrue(checked.due(far, 640, 16, 1000))
        // Never wholly within a small radius: looked at each time.
        checked.checked(far, 640, 16, 128)
        assertTrue(checked.due(far, 640, 16, 128))
        checked.checked(far, 0, 0, 0)
        assertFalse(checked.due(far, 640, 16, 0))
    }
}
