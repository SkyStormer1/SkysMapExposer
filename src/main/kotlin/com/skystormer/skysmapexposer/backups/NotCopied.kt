package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import java.nio.file.Files
import java.nio.file.Path

/**
 * The note in a batch that a region was changed without a copy, `<region>.notcopied`: when, and [why]. Undoing clears what
 * was written there since, where it can be downloaded again ([VisitedLand.writtenSince]).
 */
class NotCopied(
    /** The region's file name, as a copy of it would have. */
    val region: String,
    val why: Why,
    /** When, in milliseconds. Null if the note can't be read: then nothing is cleared. */
    val at: Long?,
) {
    enum class Why {
        /** It had no land you were in. */
        NOT_VISITED,

        /** The same, but land was taken off, not added. There is nothing to clear. */
        TAKEN_OFF,

        /** It had land you were in, but you said to go on without room for its copy. */
        NO_ROOM,

        /** You chose to back up nothing. It can't be undone. */
        NOT_WANTED,
    }

    companion object {
        /**
         * Why a region is not copied, given [what] is to be backed up, whether it is [worth] a copy by the rule for explored
         * land, and whether land is taken off it rather than written; null if it is.
         */
        fun why(what: Config.BackUp, worth: Boolean, takesOff: Boolean): Why? = when {
            what == Config.BackUp.NONE -> Why.NOT_WANTED
            what == Config.BackUp.ALL || worth -> null
            else -> if (takesOff) Why.TAKEN_OFF else Why.NOT_VISITED
        }

        const val SUFFIX = ".notcopied"

        /** Notes it in [batch]. Before the region is changed, so a crash in between leaves nothing undo does not know of. */
        fun write(batch: Path, region: String, why: Why, now: Long = System.currentTimeMillis()) {
            Files.createDirectories(batch)
            SafeFiles.writeString(batch.resolve(region + SUFFIX), "$why $now")
        }

        /** The notes among [names], the files in [batch]. */
        fun readAll(batch: Path, names: List<String>): List<NotCopied> = names.filter { it.endsWith(SUFFIX) }.mapNotNull { name ->
            val region = name.removeSuffix(SUFFIX)
            if (Backups.regionOf(region) == null) return@mapNotNull null
            try {
                val (why, at) = Files.readString(batch.resolve(name)).trim().split(" ")
                NotCopied(region, Why.valueOf(why), at.toLong())
            } catch (e: Exception) {
                Log.warn("Could not read the note {}, so that region is left as it is: {}", name, e.toString())
                NotCopied(region, Why.NOT_VISITED, null)
            }
        }
    }
}
