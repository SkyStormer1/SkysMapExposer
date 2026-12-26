package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.BackupCommands
import com.skystormer.skysmapexposer.backups.UndoHistory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Undo and redo in the order any editor has them, kept apart for each map. */
class UndoHistoryTest {

    @TempDir
    lateinit var folder: Path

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
    fun `still matches only while the step remains next on its map`() {
        val h = UndoHistory()
        h.changed(".zip", "download A", "before-A")
        h.changed(".zip", "download B", "before-B")
        val undoStep = h.toUndo(".zip")!!

        val unchanged = UndoHistory.fromJson(h.toJson())
        assertEquals("before-B", unchanged.still(undoStep, redo = false)?.batch)
        assertNull(unchanged.still(undoStep, redo = true))

        // A change on the other map leaves this map's next step intact.
        unchanged.changed(".png", "JourneyMap download", "jm-before")
        assertEquals("before-B", unchanged.still(undoStep, redo = false)?.batch)

        // A newer change on the same map (including an unfinished undo entry) invalidates it.
        val newer = UndoHistory.fromJson(h.toJson())
        newer.changed(".zip", "the unfinished undo of download B", "aside-B", keepRedo = true)
        assertNull(newer.still(undoStep, redo = false))

        // Redo matching across reload, invalidated by a new change or another undo.
        h.undone(undoStep, "aside-B")
        val redoStep = h.toRedo(".zip")!!
        val redoUnchanged = UndoHistory.fromJson(h.toJson())
        assertEquals("aside-B", redoUnchanged.still(redoStep, redo = true)?.redo)
        redoUnchanged.changed(".png", "other map", "jm-2")
        assertNotNull(redoUnchanged.still(redoStep, redo = true))

        val redoReplaced = UndoHistory.fromJson(h.toJson())
        redoReplaced.undone(redoReplaced.toUndo(".zip")!!, "aside-A")
        assertNull(redoReplaced.still(redoStep, redo = true))

        val redoDropped = UndoHistory.fromJson(h.toJson())
        redoDropped.changed(".zip", "download C", "before-C")
        assertNull(redoDropped.still(redoStep, redo = true))
    }

    @Test
    fun `saving the history read before an undo or redo drops the temporary unfinished entry`() {
        val file = folder.resolve("history.json")
        BackupCommands.changed(".zip", "download A", "before-A", root = folder)
        BackupCommands.changed(".zip", "download B", "before-B", root = folder)

        // Undo B: beginning() writes an unfinished entry mid-restore; finishing saves the pre-undo history.
        val beforeUndo = UndoHistory.fromJson(Files.readString(file))
        val stepB = beforeUndo.toUndo(".zip")!!
        BackupCommands.beginning(folder, ".zip", stepB.what, redo = false)("aside-B")
        assertNull(UndoHistory.fromJson(Files.readString(file)).still(stepB, redo = false))

        beforeUndo.undone(stepB, "aside-B")
        Files.writeString(file, beforeUndo.toJson())

        val afterUndo = UndoHistory.fromJson(Files.readString(file))
        assertEquals("before-A", afterUndo.toUndo(".zip")?.batch)
        assertEquals("aside-B", afterUndo.toRedo(".zip")?.redo)

        // Redo B: beginning() writes an unfinished redo entry; finishing drops it and restores undo order.
        val redoStep = afterUndo.toRedo(".zip")!!
        BackupCommands.beginning(folder, ".zip", redoStep.what, redo = true)("aside-redo-B")
        afterUndo.redone(redoStep, "aside-redo-B")
        Files.writeString(file, afterUndo.toJson())

        val afterRedo = UndoHistory.fromJson(Files.readString(file))
        assertEquals("aside-redo-B", afterRedo.toUndo(".zip")?.batch)
        assertNull(afterRedo.toRedo(".zip"))
    }

    @Test
    fun `of a server with several worlds only the changes of the one you are in are undone`() {
        val h = UndoHistory()
        val inA = { step: UndoHistory.Step -> step.next!!.startsWith("A") }
        val inB = { step: UndoHistory.Step -> !inA(step) }
        h.changed(".zip", "download 1", "A1", here = inA)
        h.changed(".zip", "download 2", "B1", here = inB)
        h.changed(".zip", "download 3", "A2", here = inA)
        assertEquals("A2", h.toUndo(".zip", inA)?.batch)
        assertEquals("B1", h.toUndo(".zip", inB)?.batch)
        h.undone(h.toUndo(".zip", inB)!!, "B-aside")
        assertNull(h.toUndo(".zip", inB))
        assertNull(h.toRedo(".zip", inA))
        assertEquals("B-aside", h.still(h.toRedo(".zip", inB)!!, redo = true, inB)?.redo)
        // A new change drops what could be redone in its own world only.
        h.changed(".zip", "download 4", "A3", here = inA)
        assertEquals("B-aside", h.toRedo(".zip", inB)?.redo)
        h.changed(".zip", "download 5", "B2", here = inB)
        assertNull(h.toRedo(".zip", inB))
        assertEquals(listOf("B2", "A3", "A2", "A1"), h.undoable(".zip").map { it.batch })
    }
}
