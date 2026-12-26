package com.skystormer.skysmapexposer.terrain
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.Ui

/**
 * What a terrain fill has met on its way: BlueMap 3D tiles that could not be downloaded or read
 * (skipped, never the end of the fill), and mods that could no longer take chunks (dropped, and the
 * fill goes on with the others). No Minecraft classes, so it can be tested.
 *
 * @param startedIn the name of the dimension the fill started in, for the notes.
 */
internal class FillProgress(targets: List<FillTarget>, private val startedIn: String) {

    /** Every mod the fill started with, dropped or not: each is told when the fill ends ([FillTarget.finished]). */
    val all: List<FillTarget> = targets.toList()

    /** The mods still being filled. */
    val active: MutableList<FillTarget> = targets.toMutableList()

    /** Why each dropped mod was dropped, e.g. "Bobby: stopped when you left the Overworld". */
    val notes = ArrayList<String>()

    var unreadable = 0
        private set

    private val reasons = ArrayList<String>()
    private var earlyBatches = 0
    private var earlyAsked = 0
    private var earlyFailed = 0

    /** One batch's tiles: [asked] were tried, and these [failed] (one reason each), counted as unreadable unless they get another try ([again]). */
    fun batch(asked: Int, failed: List<String>, again: Boolean = false) {
        if (!again) unreadable += failed.size
        for (reason in failed) if (reasons.size < SHOWN_REASONS) reasons.add(reason)
        if (asked > 0 && earlyBatches < EARLY_BATCHES) {
            earlyBatches++
            earlyAsked += asked
            earlyFailed += failed.size
        }
    }

    /**
     * Whether every tile of the first few batches failed: then the server or its format is the
     * problem, not one tile, and going on would only fail the same way.
     */
    val hopeless: Boolean get() = earlyBatches >= EARLY_BATCHES && earlyFailed == earlyAsked

    /** The first few reasons, for the log. */
    fun firstReasons(): List<String> = reasons.toList()

    /**
     * Runs [action] for [target], unless it has been dropped. If it fails, the mod is dropped with
     * a note: after a change of dimension its storage for this one is usually closed. [nowIn] is
     * the name of the dimension you are in now.
     */
    fun <T> use(target: FillTarget, nowIn: String?, action: () -> T): T? {
        if (target !in active) return null
        return try {
            action()
        } catch (e: Throwable) {
            // Another version of the mod than this fits drops out too; running out of memory is the fill's own.
            if (e !is Exception && e !is LinkageError) throw e
            active.remove(target)
            notes.add(
                if (nowIn != null && nowIn != startedIn) Ui.text("skysmapexposer.fill.stopped_when_you_left", target.name, startedIn)
                else Ui.text("skysmapexposer.fill.target_stopped", target.name, e.said),
            )
            null
        }
    }

    /** Added to the end message: ", 12 tiles couldn't be read (see the log)", and the dropped mods. */
    fun afterword(): String =
        (if (unreadable > 0) Ui.plural("skysmapexposer.fill.unreadable", unreadable) else "") +
            (if (notes.isNotEmpty()) ". " + notes.joinToString("; ") else "")

    companion object {
        const val EARLY_BATCHES = 3
        private const val SHOWN_REASONS = 5
    }
}
