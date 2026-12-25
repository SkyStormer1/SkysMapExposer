package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.UndoHistory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Undo and redo in the order any editor has them, kept apart for each map. */
class UndoHistoryTest {

    /** Undoes on [map] as the command does: the copy put back, and the copy from before the undo. */
    private fun UndoHistory.undo(map: String, aside: String): String? {
        val step = toUndo(map) ?: return null
        undone(step, aside)
        return step.batch
    }

    private fun UndoHistory.redo(map: String, aside: String): String? {
        val step = toRedo(map) ?: return null
        val put = step.redo
        redone(step, aside)
        return put
    }

    @Test
    fun `undo twice goes back two changes, redo twice forward again`() {
        val h = UndoHistory()
        h.changed(".zip", "download A", "before-A")
        h.changed(".zip", "download B", "before-B")
        assertEquals("before-B", h.undo(".zip", "aside-1"))
        assertEquals("before-A", h.undo(".zip", "aside-2"))
        assertNull(h.undo(".zip", "aside-3"))
        // Redo puts back the one undone last first.
        assertEquals("aside-2", h.redo(".zip", "aside-4"))
        assertEquals("aside-1", h.redo(".zip", "aside-5"))
        assertNull(h.redo(".zip", "aside-6"))
    }

    @Test
    fun `undo, redo, undo ends where the first undo did`() {
        val h = UndoHistory()
        h.changed(".png", "download", "before")
        assertEquals("before", h.undo(".png", "after"))
        assertEquals("after", h.redo(".png", "before-again"))
        // Undoing it again puts back the map as it was just before the redo.
        assertEquals("before-again", h.undo(".png", "after-again"))
    }

    @Test
    fun `a new change after undoing drops what could have been redone`() {
        val h = UndoHistory()
        h.changed(".zip", "download A", "before-A")
        h.changed(".zip", "download B", "before-B")
        h.undo(".zip", "aside")
        h.changed(".zip", "clear C", "before-C")
        assertNull(h.toRedo(".zip"))
        assertEquals("before-C", h.undo(".zip", "x"))
        assertEquals("before-A", h.undo(".zip", "y"))
    }

    @Test
    fun `each map has its own history`() {
        val h = UndoHistory()
        h.changed(".zip", "Xaero's download", "x-before")
        h.changed(".png", "JourneyMap download", "j-before")
        assertEquals("x-before", h.undo(".zip", "x-aside"))
        assertEquals("j-before", h.toUndo(".png")!!.batch)
        assertNull(h.toRedo(".png"))
        assertEquals("x-aside", h.toRedo(".zip")!!.redo)
    }

    @Test
    fun `it keeps its place across a save`() {
        val h = UndoHistory()
        h.changed(".zip", "download A", "before-A")
        h.changed(".zip", "download B", "before-B")
        h.undo(".zip", "aside-B")
        val back = UndoHistory.fromJson(h.toJson())
        assertEquals("download A", back.toUndo(".zip")!!.what)
        assertEquals("aside-B", back.toRedo(".zip")!!.redo)
    }

    @Test
    fun `a change whose copy is gone is left out, and undo goes on to the one before`() {
        val h = UndoHistory()
        h.changed(".png", "download A", "before-A")
        h.changed(".png", "download B", "deleted")
        h.drop(h.toUndo(".png")!!)
        assertEquals("before-A", h.undo(".png", "aside"))
        assertNull(h.undo(".png", "x"))
    }

    @Test
    fun `only so many changes are kept`() {
        val h = UndoHistory()
        repeat(UndoHistory.MAX_STEPS + 10) { h.changed(".zip", "job $it", "before-$it") }
        var undone = 0
        while (h.undo(".zip", "a$undone") != null) undone++
        assertEquals(UndoHistory.MAX_STEPS, undone)
    }

    @Test
    fun `a change that came while an undo was worked out is seen`() {
        val before = UndoHistory().apply { changed(".zip", "download A", "before-A") }
        val step = before.toUndo(".zip")!!
        val now = UndoHistory.fromJson(before.toJson())
        assertEquals("before-A", now.still(step, redo = false)?.batch)
        now.changed(".png", "download on the other map", "before-other")
        assertEquals("before-A", now.still(step, redo = false)?.batch)
        now.changed(".zip", "download B", "before-B")
        assertNull(now.still(step, redo = false))

        before.undone(step, "aside")
        val after = UndoHistory.fromJson(before.toJson())
        assertEquals("aside", after.still(step, redo = true)?.redo)
        after.changed(".zip", "download B", "before-B")
        assertNull(after.still(step, redo = true), "it can't be redone any more")
    }
}
