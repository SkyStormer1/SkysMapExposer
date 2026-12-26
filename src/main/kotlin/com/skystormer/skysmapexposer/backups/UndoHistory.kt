package com.skystormer.skysmapexposer.backups

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * The changes to each map ([Step.map]: Xaero's `.zip` or JourneyMap's `.png`), oldest first, for
 * `undo` and `redo` ([Backups]). A change is a download, clear, shared map or restore; each keeps
 * the copy of the map from before it ([Step.batch]), which undoing puts back, and undoing keeps
 * the copy from before the undo ([Step.redo]), which redoing puts back. As in any editor: undo goes
 * back one change at a time, redo forward again in order, and a new change after undoing drops what
 * could have been redone. Its copies stay, for `restore` by name.
 *
 * Of a server with several worlds only the changes that are `here` count, in the one you are in: another's are left for when you are there.
 */
class UndoHistory(private val steps: MutableList<Step> = ArrayList()) {

    class Step(val map: String, val what: String, var batch: String, var undone: Boolean = false, var redo: String? = null) {
        /** The copy that undoing or redoing it now would put back. */
        val next: String? get() = if (undone) redo else batch
    }

    /**
     * A change to [map] ([what]), whose copy from before is [batch]: the newest to undo. With
     * [keepRedo] (an undo or redo that stopped part way), what could be redone stays: the change
     * goes in before it, so it is undone first and redo still finds the step it was redoing.
     */
    fun changed(map: String, what: String, batch: String, keepRedo: Boolean = false, here: (Step) -> Boolean = { true }) {
        val step = Step(map, what, batch)
        if (keepRedo) {
            val firstUndone = steps.indexOfFirst { it.map == map && it.undone && here(it) }
            if (firstUndone >= 0) steps.add(firstUndone, step) else steps.add(step)
        } else {
            steps.removeAll { it.map == map && it.undone && here(it) }
            steps.add(step)
        }
        while (steps.size > MAX_STEPS) steps.removeAt(0)
    }

    /** The change `undo` would take back on [map]: its newest not undone. */
    fun toUndo(map: String, here: (Step) -> Boolean = { true }): Step? = steps.lastOrNull { it.map == map && !it.undone && here(it) }

    /** All the changes to [map] that could be undone, the newest first. */
    fun undoable(map: String): List<Step> = steps.filter { it.map == map && !it.undone }.reversed()

    /** [step] was undone, the copy from before that being [redo]. */
    fun undone(step: Step, redo: String) {
        step.undone = true
        step.redo = redo
    }

    /** The change `redo` would put back on [map]: the one undone last, which comes first of those undone. */
    fun toRedo(map: String, here: (Step) -> Boolean = { true }): Step? = steps.firstOrNull { it.map == map && it.undone && here(it) }

    /** [step] was redone, the copy from before that being [batch]: undoing it again puts that back. */
    fun redone(step: Step, batch: String) {
        step.undone = false
        step.redo = null
        step.batch = batch
    }

    /** [step] of a history read before, in this one, if it is still what `undo`, or a [redo], comes to; else null. */
    fun still(step: Step, redo: Boolean, here: (Step) -> Boolean = { true }): Step? =
        (if (redo) toRedo(step.map, here) else toUndo(step.map, here))?.takeIf { it.batch == step.batch && it.redo == step.redo }

    /** Leaves [step] out, its copy being gone: undo and redo go on past it. */
    fun drop(step: Step) {
        steps.remove(step)
    }

    /**
     * Leaves out every step that can't be undone or redone any more, as the copy it needs next is not [there]. The steps
     * before it stay. Whether any went.
     */
    fun dropGone(there: (String) -> Boolean): Boolean = steps.removeAll { !there(it.next ?: return@removeAll true) }

    fun toJson(): String {
        val array = JsonArray()
        for (step in steps) array.add(JsonObject().apply {
            addProperty("map", step.map)
            addProperty("what", step.what)
            addProperty("batch", step.batch)
            addProperty("undone", step.undone)
            step.redo?.let { addProperty("redo", it) }
        })
        return array.toString()
    }

    companion object {
        /** Changes kept per server: undo reaches back this far. */
        const val MAX_STEPS = 50

        fun fromJson(json: String): UndoHistory = UndoHistory(JsonParser.parseString(json).asJsonArray.mapTo(ArrayList()) { element ->
            val o = element.asJsonObject
            Step(o.get("map").asString, o.get("what").asString, o.get("batch").asString, o.get("undone")?.asBoolean ?: false, o.get("redo")?.asString)
        })
    }
}
