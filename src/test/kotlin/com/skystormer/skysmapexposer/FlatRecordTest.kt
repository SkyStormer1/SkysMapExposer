package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.terrain.FlatRecord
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
        record.start(Config.OVERWORLD, -1, 2, FlatRecord.hashes(tile())) { false }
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
        reloaded.set(Config.OVERWORLD, -1, 2, now.size, 18, now[18])
        assertEquals(listOf(255), reloaded.differing(Config.OVERWORLD, -1, 2, now))
    }

    @Test
    fun `3D ground from before the record is checked once, and a tile never recorded wholly`(@TempDir folder: Path) {
        val record = FlatRecord(folder, direct)
        val hashes = FlatRecord.hashes(tile())
        assertEquals(hashes.size, record.differing(Config.OVERWORLD, 0, 0, hashes).size)
        record.start(Config.OVERWORLD, 0, 0, hashes) { it == 7 }
        assertEquals(listOf(7), record.differing(Config.OVERWORLD, 0, 0, hashes))
        // Starting again never takes later ground for checked.
        record.start(Config.OVERWORLD, 0, 0, hashes) { false }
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
            hires += FlatRecord.hiresOver(xs, zs, layout)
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
        assertFalse(dueAfter(10_000, now - 5 * minute))
        assertTrue(dueAfter(10 * minute, now - 5 * minute))
        assertTrue(dueAfter(10_000, now - 60 * minute))
    }
}
