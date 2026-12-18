package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Ui

/**
 * The regions a download, clear or terrain file import left out, and why, so the end message can
 * name them rather than point at the log. Each region is named once, with its last reason. Added
 * to from the finding and writing threads too.
 */
class SkippedRegions {

    private val regions = LinkedHashMap<Pair<Int, Int>, String>()

    val size: Int @Synchronized get() = regions.size

    @Synchronized
    fun add(x: Int, z: Int, why: String) {
        regions.remove(x to z)
        regions[x to z] = why
    }

    /** One region, in region and block coordinates, and why. */
    private fun line(region: Pair<Int, Int>, why: String) =
        "${region.first},${region.second} at ${region.first * 512}, ${region.second * 512} ($why)"

    /** "2 regions skipped: -3,5 at -1536, 2560 (…), …", the first [SHOWN] of them; empty for none. */
    @Synchronized
    fun summary(): String {
        if (regions.isEmpty()) return ""
        val named = regions.entries.take(SHOWN).joinToString(", ") { line(it.key, it.value) }
        val more = regions.size - SHOWN
        return Ui.plural("skysmapexposer.skipped.regions_skipped", regions.size, named) +
            (if (more > 0) Ui.text("skysmapexposer.skipped.and_more", more) else "") +
            (if (NOT_LOADED in regions.values) ". $ADVICE" else "")
    }

    /** Every one, a line each. */
    @Synchronized
    fun all(): List<String> = regions.entries.map { line(it.key, it.value) }

    companion object {
        const val SHOWN = 5
        val NOT_LOADED get() = Ui.text("skysmapexposer.skipped.xaero_did_not_load")
        val ADVICE get() = Ui.text("skysmapexposer.skipped.advice")

        /** A region of a terrain file that could not be read, on every map ([UnreadableRegion]). */
        val UNREADABLE get() = Ui.text("skysmapexposer.skipped.couldnt_read_from_file")

        fun notBackedUp(why: String) = Ui.text("skysmapexposer.skipped.couldnt_back_up", why)

        /** A region that could not be changed, after an error the log has in full. */
        fun notChanged(e: Throwable) = Ui.text("skysmapexposer.skipped.couldnt_change", e.message?.takeIf { it.length <= 80 } ?: e.javaClass.simpleName)

        /** Why a copy could not be made, in a few words; the full error, file names and all, is in the log. */
        fun whyNotCopied(e: Throwable): String = when (e) {
            is java.nio.file.AccessDeniedException -> Ui.text("skysmapexposer.skipped.copies_not_writable")
            is java.nio.file.FileAlreadyExistsException, is java.nio.file.NotDirectoryException -> Ui.text("skysmapexposer.skipped.file_in_way")
            is java.nio.file.NoSuchFileException -> Ui.text("skysmapexposer.skipped.file_went_away")
            is java.nio.file.FileSystemException -> e.reason?.takeIf { it.isNotBlank() } ?: Ui.text("skysmapexposer.skipped.drive_refused")
            else -> e.message?.takeIf { it.length <= 80 } ?: e.javaClass.simpleName
        }
    }
}

/** A region of a terrain file that could not be read: skipped and named at the end ([SkippedRegions.UNREADABLE]). */
class UnreadableRegion(cause: Throwable) : Exception(cause)

/** Runs a tick's work, turning an error into [stop] instead of a crash. */
object TickGuard {
    fun run(what: String, stop: (String) -> Unit, work: () -> Unit) {
        try {
            work()
        } catch (e: Throwable) {
            Log.error("$what hit an error and stopped", e)
            try {
                stop(Ui.text("skysmapexposer.skipped.stopped_after_error", what, e.message ?: e.javaClass.simpleName))
            } catch (again: Throwable) {
                Log.error("Could not stop $what cleanly", again)
            }
        }
    }
}
