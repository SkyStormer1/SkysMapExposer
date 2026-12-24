package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.sizeOrZero
import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.Backups.ABSENT
import com.skystormer.skysmapexposer.backups.Backups.Preview
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.overlay.ClearRules
import java.nio.file.Path
import java.util.BitSet
import kotlin.math.abs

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
    /** Regions of [cleared] where you were since, so what you saw stays and only the rest goes. */
    val stays: Int = 0,
    /** Regions of [back] where you were since. They go back whole, with what your map drew there since. */
    val newer: Int = 0,
    /** The bytes the copies it puts back take. */
    val batchSize: Long = 0L,
    /** Regions of [cleared], but not of [stays], where land from a friend's map is taken off: BlueMap doesn't have that. */
    val friendsOff: Int = 0,
    /** Regions where a friend's land was written over or taken off without a copy, so it can't be put back. */
    val friendsGone: Int = 0,
    /** Regions changed without a backup, as you chose. */
    val notWanted: Int = 0,
) {
    /** Whether it would change anything. */
    val any: Boolean get() = files.isNotEmpty() || clear.isNotEmpty()

    /** Whether its copies are more than there is room for, so they are deleted once nothing is written any more. */
    val goesSoon: Boolean get() = BackupLimit.isOver(batchSize, room)

    /** In plain words what goes back and what does not. Each part ends in a space. */
    fun describe(redo: Boolean, limit: Long? = room): String = buildString {
        if (back > 0) append(Ui.plural("skysmapexposer.backup.part_back", back))
        if (newer > 0) append(Ui.plural("skysmapexposer.backup.part_newer", newer))
        if (cleared > stays + friendsOff) append(Ui.plural("skysmapexposer.backup.part_cleared", cleared - stays - friendsOff))
        if (friendsOff > 0) append(Ui.plural("skysmapexposer.backup.part_friends_off", friendsOff))
        if (stays > 0) append(Ui.plural("skysmapexposer.backup.part_stays", stays))
        if (lost > 0) append(Ui.plural(if (redo) "skysmapexposer.backup.part_not_redone" else "skysmapexposer.backup.part_lost", lost))
        if (noRoom > 0) append(Ui.plural("skysmapexposer.backup.part_no_room", noRoom))
        if (notWanted > 0) append(Ui.plural("skysmapexposer.backup.part_not_wanted", notWanted))
        if (friendsGone > 0) append(Ui.plural("skysmapexposer.backup.part_friends_gone", friendsGone))
        if (BackupLimit.isOver(copySize, limit)) append(Ui.text("skysmapexposer.backup.part_not_back"))
    }

    /** What was done, for the end message. */
    fun done(): String = Ui.text("skysmapexposer.backup.part_done", Ui.number(back), Ui.number(cleared)) +
        if (friendsGone > 0) Ui.text("skysmapexposer.backup.part_done_friends") else ""

    /** Clears [clear] as a job of the map in use, then tells [ended] why it stopped too early, or null. Client thread. */
    fun rule(records: ServerRecords, ended: (String?) -> Unit): ClearRules.Rule {
        val dimension = preview.target.dimensionId
        fun chunks(x: Int, z: Int) = clear[x to z]?.stream()?.toArray()?.map { InRegion.x(x, it) to InRegion.z(z, it) }.orEmpty()
        return ClearRules.Rule(
            Ui.text("skysmapexposer.backup.what_was_added"),
            { x, z -> x to z in clear },
            // Asked once more as it is cleared: you may have come there since.
            { x, z -> clear[(x shr 5) to (z shr 5)]?.get(InRegion.index(x, z)) == true && VisitedLand.mayTakeOff(records, dimension, x, z) },
            undo = ClearRules.Undo(
                // Nobody's any more, so a download or live sync fills it again.
                { x, z -> DownloadedGround.clear(records, dimension, chunks(x, z).filter { (cx, cz) -> VisitedLand.mayTakeOff(records, dimension, cx, cz) }, preview.target.folder) },
                ended,
            ),
        )
    }

    companion object {
        /** From here on everything a record has a time for counts. What has none is not known, and stays. */
        private const val FIRST_MINUTE_MS = 60_000L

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
            var stays = 0
            var newer = 0
            var friendsOff = 0
            var friendsGone = 0
            var notWanted = 0
            val created = preview.origin?.created
            fun given(region: Pair<Int, Int>, chunk: Int) = records?.givenLand?.lastSeen(dimension, InRegion.x(region.first, chunk), InRegion.z(region.second, chunk)) ?: 0
            fun hasFriends(region: Pair<Int, Int>, chunks: BitSet?) =
                (0 until VisitedLand.CHUNKS).any { (chunks == null || chunks[it]) && ServerRecords.isFriends(given(region, it)) }
            fun wasThereSince(region: Pair<Int, Int>) =
                records != null && created != null && VisitedLand.visitedSince(records, dimension, region.first, region.second, Clock.minutesOf(created))
            fun clearSince(region: Pair<Int, Int>, at: Long, map: Path? = preview.target.folder, keep: (BitSet) -> Unit = {}): Boolean {
                if (records == null) return false
                val chunks = VisitedLand.writtenSince(records, dimension, region.first, region.second, map, Clock.minutesOf(at))
                keep(chunks)
                if (!chunks.isEmpty) clear[region] = chunks
                return true
            }
            for (entry in preview.regions) {
                val region = Backups.regionOf(entry.removeSuffix(ABSENT))
                if (!entry.endsWith(ABSENT)) {
                    files += entry
                    back++
                    if (region != null && wasThereSince(region)) newer++
                    continue
                }
                cleared++
                region ?: continue
                // It had no file, so its file goes. Unless you were there since: then only what was written goes. In the Nether
                // and in caves the records don't say which layer you were on, so there only a visit since then counts.
                val yours = records != null && if (sure) VisitedLand.hasYourOwn(records, dimension, region.first, region.second) else wasThereSince(region)
                // All that was written there came since, also what a redo brought back with its older notes.
                if (yours && created != null && clearSince(region, at = FIRST_MINUTE_MS, map = null)) stays++
                else {
                    files += entry
                    if (sure && hasFriends(region, chunks = null)) friendsOff++
                }
            }
            var lost = 0
            var noRoom = 0
            for (note in preview.notCopied) {
                val region = Backups.regionOf(note.region) ?: continue
                if (note.why == NotCopied.Why.NOT_WANTED) {
                    notWanted++
                    continue
                }
                val then = if (redo || !sure) null else RecordsThen.read(preview.batch, note.region)
                var kept = false
                // A friend's land that was there before and still is stays, though it came in that same minute.
                val keepFriends = { chunks: BitSet ->
                    val same = BitSet(VisitedLand.CHUNKS)
                    for (i in chunks.stream().toArray()) {
                        val now = given(region, i)
                        if (ServerRecords.isFriends(now) && (if (then == null) abs(now) == Clock.minutesOf(note.at ?: 0L) else then.given(i) == now)) same.set(i)
                    }
                    // A note from before that was kept: if there is only a friend's land since, that is what was added.
                    if (then != null || same != chunks) {
                        chunks.andNot(same)
                        kept = !same.isEmpty
                    }
                }
                val gone = then != null && (0 until VisitedLand.CHUNKS).any {
                    val was = then.given(it)
                    was < 0 && ServerRecords.isFriends(was) && (note.why == NotCopied.Why.TAKEN_OFF || given(region, it) != was)
                }
                if (gone) friendsGone++
                when {
                    gone && note.why == NotCopied.Why.TAKEN_OFF -> Unit
                    redo || note.why == NotCopied.Why.TAKEN_OFF || note.at == null -> lost++
                    !sure || !clearSince(region, note.at, keep = keepFriends) -> lost++
                    note.why == NotCopied.Why.NO_ROOM -> noRoom++
                    region in clear -> {
                        cleared++
                        if (hasFriends(region, clear[region])) friendsOff++
                    }
                    gone || kept -> Unit
                    // Written before this mod noted which map it went into, so it can't be told what may go.
                    !VisitedLand.writtenSince(checkNotNull(records), dimension, region.first, region.second, map = null, Clock.minutesOf(note.at)).isEmpty -> lost++
                    // Else nothing was written there after all.
                }
            }
            // What it clears chunks in is copied too.
            val touched = files.map { it.removeSuffix(ABSENT) } +
                (preview.regions.map { it.removeSuffix(ABSENT) } + preview.notCopied.map { it.region }).filter { Backups.regionOf(it) in clear }
            val size = touched.distinct().sumOf { region -> preview.target.folder.resolve(region).sizeOrZero() }
            return UndoPlan(preview, files, clear, back, cleared, lost, noRoom, size, BackupLimit.room(preview.batch.parent, except = listOf(preview.batch)), stays, newer, BackupLimit.sizeOf(preview.batch), friendsOff, friendsGone, notWanted)
        }
    }
}
