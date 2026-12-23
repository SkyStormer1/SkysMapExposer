package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.Backups.ABSENT
import com.skystormer.skysmapexposer.backups.Backups.Preview
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.overlay.ClearRules
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

/**
 * What putting a batch back does, worked out before anything changes: the regions whose copies go back, and, for those
 * with no copy, the chunks written there since, which are cleared so they can be downloaded again. Land you were in is
 * never cleared.
 */
class UndoPlan(
    val preview: Preview,
    /** The entries put back as files: copies, and notes of regions that had no file, which take the file away. */
    val files: List<String>,
    /** The chunks to clear, by region. */
    val clear: Map<Pair<Int, Int>, BitSet>,
    /** Regions with a copy. */
    val back: Int,
    /** Regions that end up without what was written there. */
    val cleared: Int,
    /** Regions only downloaded land was taken off, or that a redo has no copy of: nothing to put back. */
    val lost: Int,
    /** Regions with land you were in, but no room for a copy. */
    val noRoom: Int,
    /** The bytes the copy of what is there now takes. */
    val copySize: Long,
    /** The bytes there are for it, or null if there is no limit. */
    val room: Long? = null,
) {
    /** Whether it would change anything. */
    val any: Boolean get() = files.isNotEmpty() || clear.isNotEmpty()

    /** In plain words what goes back and what does not. Each part ends in a space. */
    fun describe(redo: Boolean, limit: Long? = room): String = buildString {
        if (back > 0) append(Ui.plural("skysmapexposer.backup.part_back", back))
        if (cleared > 0) append(Ui.plural("skysmapexposer.backup.part_cleared", cleared))
        if (lost > 0) append(Ui.plural(if (redo) "skysmapexposer.backup.part_not_redone" else "skysmapexposer.backup.part_lost", lost))
        if (noRoom > 0) append(Ui.plural("skysmapexposer.backup.part_no_room", noRoom))
        if (BackupLimit.isOver(copySize, limit)) append(Ui.text("skysmapexposer.backup.part_not_back"))
    }

    /** What was done, for the end message. */
    fun done(): String = Ui.text("skysmapexposer.backup.part_done", Ui.number(back), Ui.number(cleared))

    /** Clears [clear] as a job of the map in use, then tells [ended] why it stopped too early, or null. Client thread. */
    fun rule(records: ServerRecords, ended: (String?) -> Unit): ClearRules.Rule {
        val dimension = preview.target.dimensionId
        fun chunks(x: Int, z: Int) = clear[x to z]?.stream()?.toArray()?.map { x * 32 + (it and 31) to z * 32 + (it shr 5) }.orEmpty()
        return ClearRules.Rule(
            Ui.text("skysmapexposer.backup.what_was_added"),
            { x, z -> x to z in clear },
            // Asked once more as it is cleared: you may have come there since.
            { x, z -> clear[(x shr 5) to (z shr 5)]?.get((z and 31) * 32 + (x and 31)) == true && VisitedLand.mayTakeOff(records, dimension, x, z) },
            undo = ClearRules.Undo(
                // Nobody's any more, so a download or live sync fills it again.
                { x, z -> DownloadedGround.clear(records, dimension, chunks(x, z).filter { (cx, cz) -> VisitedLand.mayTakeOff(records, dimension, cx, cz) }, preview.target.folder) },
                ended,
            ),
        )
    }

    companion object {
        /**
         * For [preview]. [records] are this server's, [sure] whether they are about this map ([Backups.isSure]). A [redo]
         * clears nothing: what has no copy there was downloaded, and can only be downloaded again. Not on the client thread.
         */
        fun of(preview: Preview, records: ServerRecords?, sure: Boolean, redo: Boolean): UndoPlan {
            val dimension = preview.target.dimensionId
            val files = ArrayList<String>()
            val clear = LinkedHashMap<Pair<Int, Int>, BitSet>()
            var back = 0
            var cleared = 0
            fun clearSince(region: Pair<Int, Int>, at: Long, map: Path? = preview.target.folder): Boolean {
                if (records == null || !sure) return false
                val chunks = VisitedLand.writtenSince(records, dimension, region.first, region.second, map, Clock.minutesOf(at))
                if (!chunks.isEmpty) clear[region] = chunks
                return true
            }
            for (entry in preview.regions) {
                if (!entry.endsWith(ABSENT)) {
                    files += entry
                    back++
                    continue
                }
                cleared++
                val region = Backups.regionOf(entry.removeSuffix(ABSENT)) ?: continue
                // It had no file, so its file goes. Unless you were there since: then only what was written goes.
                val yours = sure && records != null && VisitedLand.hasYourOwn(records, dimension, region.first, region.second)
                val at = preview.origin?.created
                if (!yours || at == null || !clearSince(region, at, map = null)) files += entry
            }
            var lost = 0
            var noRoom = 0
            for (note in preview.notCopied) {
                val region = Backups.regionOf(note.region) ?: continue
                when {
                    redo || note.why == NotCopied.Why.TAKEN_OFF || note.at == null -> lost++
                    !clearSince(region, note.at) -> lost++
                    note.why == NotCopied.Why.NO_ROOM -> noRoom++
                    region in clear -> cleared++
                    // Written before this mod noted which map it went into, so it can't be told what may go.
                    !VisitedLand.writtenSince(checkNotNull(records), dimension, region.first, region.second, map = null, Clock.minutesOf(note.at)).isEmpty -> lost++
                    // Else nothing was written there after all.
                }
            }
            val size = files.sumOf { entry -> preview.target.folder.resolve(entry.removeSuffix(ABSENT)).let { if (Files.isRegularFile(it)) Files.size(it) else 0L } }
            return UndoPlan(preview, files, clear, back, cleared, lost, noRoom, size, BackupLimit.room(preview.batch.parent, except = listOf(preview.batch)))
        }
    }
}
