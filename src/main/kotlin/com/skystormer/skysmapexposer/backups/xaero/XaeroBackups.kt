package com.skystormer.skysmapexposer.backups.xaero

import com.skystormer.skysmapexposer.sizeOrZero
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.backups.MapHome
import xaero.map.WorldMap
import com.skystormer.skysmapexposer.download.xaero.XaeroWait
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.Backups.Origin
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.backups.NotCopied
import com.skystormer.skysmapexposer.backups.RecordsThen
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.Ui
import xaero.map.WorldMapSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

/**
 * What of [Backups] is Xaero's own: its `x_z.zip` region files; asking Xaero to save what it holds
 * of a region in memory before the file is copied ([fileIsCurrent]); copying the whole layer on
 * screen ([backUpWholeMap]); and having Xaero read a region again once its file is put back ([restore]),
 * because Xaero holds regions open and would otherwise carry on drawing, and later saving, the copy
 * it already had.
 */
object XaeroBackups {

    /** The map the world map is showing, as where a copy without an [Origin] would go. */
    fun backupTarget(): Backups.Target? = XaeroWriter.shown().first?.let { Backups.Target(it.dimensionId, it.layer, it.folder) }

    /** Where Xaero keeps the map you are playing with ([MapHome]). */
    fun home(): MapHome = MapHome(WorldMap.saveFolder.toPath(), "xaero/world-map") { dimension ->
        // Not there yet as you join.
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor
        processor?.mapWorld?.mainId?.let { processor.mapSaveLoad.getMainFolder(it, processor.getDimensionName(levelKey(dimension))) }
    }

    /** What [keep] came to. */
    sealed interface Kept {
        object Yes : Kept
        /** Not copied, as it has no land you were in, and noted so. */
        object Noted : Kept
        /** Live sync's: there is no room for a copy of these chunks, so they must be left alone. */
        class Without(val chunks: BitSet) : Kept
        /** Xaero is saving the region first, or the copy is still being made; ask again on a later tick. */
        object Wait : Kept
        class No(val why: String) : Kept
    }

    /**
     * Copies region ([x], [z]) out of [origin]'s folder if it has not been copied already in this
     * batch, into this batch's folder for [label] — the dimension, so that two dimensions' regions
     * of the same name never land on each other. [Kept.Yes] means a copy exists afterwards, which
     * is also the case when there is no file yet: a region that does not exist is restored by
     * deleting whatever gets written, and [restore] does that. A region with no land you were in,
     * by [records], is only noted ([NotCopied]); [sure] is whether those are about this map
     * ([Backups.isSure]), and [takesOff] whether land is taken off rather than written. [what] is what
     * you want backed up; with all of it, it is copied whosever land it has. [copied] is told the batch's
     * name once a copy or note is in it, before the region is written to; on the copying thread.
     */
    fun keep(origin: Origin, label: String, x: Int, z: Int, records: ServerRecords?, sure: Boolean, takesOff: Boolean, what: Config.BackUp, copied: (String) -> Unit): Kept {
        val file = regionFile(x, z)
        val id = "${origin.folder}|$file"
        kept[id]?.let { return it }
        // The copy itself is made on a thread of its own (a disk that is slow or busy must not
        // hold up a frame); until it is done the region waits, so nothing is written before it.
        copying[id]?.let { copy ->
            if (!copy.isDone) return Kept.Wait
            copying.remove(id)
            val result = try { copy.get() } catch (e: Exception) { Kept.No(SkippedRegions.whyNotCopied(e)) }
            if (result === Kept.Yes || result === Kept.Noted) kept[id] = result
            return result
        }
        val worth = what != Config.BackUp.EXPLORED || isWorth(id, origin, x, z, records, sure) ?: return Kept.Wait
        val why = NotCopied.why(what, worth, takesOff)
        if (why != null) {
            return submit(id, x, z, Backups.batchFolder(label, origin)) { into ->
                if (records != null && sure) RecordsThen.of(records, origin.dimensionId, x, z, origin.folder).write(into, file)
                NotCopied.write(into, file, why)
                copied(into.fileName.toString())
                // Without a backup by your own choice, land you were in is changed like the rest.
                if (why == NotCopied.Why.NOT_WANTED) Kept.Yes else Kept.Noted
            }
        }
        val current = fileIsCurrent(origin, x, z) ?: return Kept.Wait
        // What you explored since the file was saved would be in no copy, and nothing could give it back.
        if (!current && holdsLand(origin.layer, x, z)) return Kept.No(Ui.text("skysmapexposer.skipped.not_saved_yet"))
        return submit(id, x, z, Backups.batchFolder(label, origin)) { into ->
            // Before the copy, as you may come there while it is made.
            val then = if (records != null && sure) RecordsThen.of(records, origin.dimensionId, x, z, origin.folder) else null
            val size = origin.folder.resolve(file).sizeOrZero()
            if (Backups.withoutRoom(size)) NotCopied.write(into, file, NotCopied.Why.NO_ROOM)
            else try {
                Backups.copyAside(origin.folder, into, file)
            } catch (e: Throwable) {
                Backups.releaseRoom(size)
                throw e
            }
            then?.write(into, file)
            copied(into.fileName.toString())
            Kept.Yes
        }
    }

    /**
     * The same for live sync and the server's land, which have copies of their own ([LiveCopies]): region ([x], [z]) is
     * copied if land you were in is among the chunks [touched] and in no copy yet. [land] is where the map has any.
     * [asker] is the patch it is for: an answer for another, or for fewer chunks, says nothing of these, and is asked for anew.
     */
    fun keepLive(asker: Any, origin: Origin, x: Int, z: Int, copies: LiveCopies?, records: ServerRecords?, sure: Boolean, touched: BitSet, land: BitSet?): Kept {
        val file = regionFile(x, z)
        val id = "live|${origin.folder}|$file"
        copies ?: return Kept.No(Ui.text("skysmapexposer.edit.no_copies_folder_lower"))
        copying[id]?.let { copy ->
            if (!copy.isDone) return Kept.Wait
            copying.remove(id)
            val result = try { copy.get() } catch (e: Exception) { Kept.No(SkippedRegions.whyNotCopied(e)) }
            val asked = liveAsked.remove(id)
            // It needs a copy: Xaero saves what it holds first, as for a job.
            if (result === Kept.Wait) toCopy.add(id)
            else if (asked != null && asked.first === asker && (touched.clone() as BitSet).apply { andNot(asked.second) }.isEmpty) return result
        }
        fun visited() = VisitedLand.of(records, origin.dimensionId, x, z, origin.folder, sure)
        fun ask(make: () -> Kept) = submit(id, x, z, origin.folder) { make() }.also { liveAsked[id] = asker to touched }
        if (id !in toCopy) return ask { if (copies.needed(origin, file, visited(), land, touched)) Kept.Wait else Kept.Yes }
        val current = fileIsCurrent(origin, x, z) ?: return Kept.Wait
        toCopy.remove(id)
        if (!current && holdsLand(origin.layer, x, z)) return Kept.No(Ui.text("skysmapexposer.skipped.not_saved_yet"))
        return ask {
            val minute = Clock.nowMinutes()
            val leave = copies.before(origin, file, visited(), land, touched, minute)
            if (leave.isEmpty) Kept.Yes else Kept.Without(leave)
        }
    }

    /** Has [make] done on the copying thread, given [into]; asked for again once it is ([copying]). */
    private fun submit(id: String, x: Int, z: Int, into: Path?, make: (Path) -> Kept): Kept {
        into ?: return Kept.No(Ui.text("skysmapexposer.edit.no_copies_folder_lower"))
        copying[id] = COPIER.submit<Kept> {
            try {
                make(into)
            } catch (e: Throwable) {
                notCopied(x, z, e)
            }
        }
        return Kept.Wait
    }

    // ---- whose land a region has ----

    /** A region being looked at: what the records say, and how long Xaero is given to open it. */
    private class Looking(val visited: java.util.concurrent.Future<VisitedLand>) {
        val given = XaeroWait(LOOK_WAIT)
    }

    /**
     * Whether region ([x], [z]) may have land you were in, so it needs a copy; null while that is being found out. Where the
     * records don't know every chunk, Xaero opens the region to see if there is any land in those. If that takes too long
     * the region is copied, as it is wherever this can't be told.
     */
    private fun isWorth(id: String, origin: Origin, x: Int, z: Int, records: ServerRecords?, sure: Boolean): Boolean? {
        worth[id]?.let { return it }
        // With no file there is nothing to copy: that is what gets noted then.
        if (records == null || !sure || Files.notExists(origin.folder.resolve(regionFile(x, z)))) return true
        val asked = looking.getOrPut(id) { Looking(COPIER.submit(java.util.concurrent.Callable { VisitedLand.of(records, origin.dimensionId, x, z, origin.folder) })) }
        if (!asked.visited.isDone) return null
        val answer = try {
            val visited = asked.visited.get()
            if (!visited.yours.isEmpty || visited.notKnown.isEmpty) visited.worthCopying(null)
            else {
                val land = landNow(origin, x, z)
                if (land == null && !asked.given.over) return null
                visited.worthCopying(land)
            }
        } catch (e: Exception) {
            Log.warn("Could not tell whose land region {}_{} has, so it is copied: {}", x, z, e.toString())
            true
        }
        looking.remove(id)
        worth[id] = answer
        return answer
    }

    /** The chunks Xaero has of region ([x], [z]); null until it has the region open. */
    private fun landNow(origin: Origin, x: Int, z: Int): BitSet? {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return null
        val region = XaeroWriter.loaded(processor, origin.folder, x, z, origin.layer) ?: return null
        return XaeroWriter.landIn(region).also { XaeroWriter.release(region) }
    }

    private const val LOOK_WAIT = 20_000L
    private val looking = HashMap<String, Looking>()
    private val worth = HashMap<String, Boolean>()

    /** Whose question live sync's copies under way answer, and the chunks it was about. */
    private val liveAsked = HashMap<String, Pair<Any, BitSet>>()

    /** Live sync's regions that need a copy, once Xaero has saved them. */
    private val toCopy = HashSet<String>()

    /** Region ([x], [z]) could not be copied before writing to it: logged, and why for the player. */
    private fun notCopied(x: Int, z: Int, e: Throwable): Kept.No {
        Log.error("Could not copy region ${x}_$z before writing to it", e)
        return Kept.No(SkippedRegions.whyNotCopied(e))
    }

    /** Whether Xaero holds any chunk of region ([x], [z]) of [layer] of the map it shows. */
    private fun holdsLand(layer: Int, x: Int, z: Int): Boolean {
        val region = WorldMapSession.getCurrentSession()?.mapProcessor?.mapWorld?.currentDimension?.layeredMapRegions?.getLeaf(layer, x, z) ?: return false
        return XaeroWriter.holdsLand(region)
    }

    /** Copies under way, by region; client thread only. */
    private val copying = HashMap<String, java.util.concurrent.Future<Kept>>()
    private val COPIER = java.util.concurrent.Executors.newSingleThreadExecutor(com.skystormer.skysmapexposer.daemonThreads("SkysMapExposer region copies"))

    /** Regions copied or noted in this batch, as [keep] has seen them; cleared with the batch ([forget]). */
    private val kept = HashMap<String, Kept>()

    // ---- Xaero's unsaved exploring ----

    private class SaveAsked(val save: XaeroWriter.Save) {
        val given = XaeroWait(SAVE_FIRST_WAIT)

        /** Given up on part way (its job gone) by then: it says nothing of what was explored since. */
        val old = XaeroWait(SAVE_FIRST_WAIT * 3)
    }

    /** What Xaero was asked to save before it is copied, by region. */
    private val saveAsked = HashMap<String, SaveAsked>()
    private const val SAVE_FIRST_WAIT = 10_000L

    /**
     * Whether region ([x], [z]) of [origin] can be copied now: true when Xaero has nothing newer of
     * it in memory than its file, or has just saved it; null when it has been asked to save it and
     * that is under way; false when it could not save it, or did not in time.
     */
    private fun fileIsCurrent(origin: Origin, x: Int, z: Int): Boolean? {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return true
        val dimension = processor.mapWorld?.currentDimension ?: return true
        if (!XaeroWriter.isShowing(processor, origin.dimensionId, origin.layer, origin.folder)) return true
        val region = dimension.layeredMapRegions.getLeaf(origin.layer, x, z) ?: return true
        val id = "${origin.folder}|${regionFile(x, z)}"
        val asked = saveAsked[id]?.takeIf { !it.old.over }
        if (asked == null) {
            if (!XaeroWriter.mayBeUnsaved(region)) return true
            saveAsked[id] = SaveAsked(XaeroWriter.Save(region, origin.folder))
            XaeroWriter.finish(processor, region)
            return null
        }
        when (asked.save.state()) {
            XaeroWriter.SaveState.SAVED -> return true.also { saveAsked.remove(id) }
            XaeroWriter.SaveState.FAILED -> return false.also { saveAsked.remove(id) }
            XaeroWriter.SaveState.WAITING -> {}
        }
        if (asked.given.over) {
            saveAsked.remove(id)
            Log.warn("Xaero did not save region {}_{} within {} s, so its file is without the newest exploring", x, z, SAVE_FIRST_WAIT / 1000)
            return false
        }
        return null
    }

    // ---- saving first ----

    /**
     * Regions of [origin] waiting for Xaero to save what it holds of them in memory, so that a copy
     * of their files is of the map as you see it; then [then], given [origin] with the regions Xaero
     * did not save in time noted ([Origin.unsaved]). [failed] if anything goes wrong on the way.
     */
    private class Waiting(var origin: Origin, val regions: MutableList<Pair<Int, Int>>, val then: (Origin) -> Unit, val failed: (Throwable) -> Unit)

    /** A copy waiting for Xaero to save ([afterSaving]); [Backups.copying] meanwhile, so nothing else writes. */
    @Volatile private var waiting: Waiting? = null

    /**
     * Has Xaero save the [regions] of [origin] it holds newer exploring of, then runs [then]: at
     * once if it holds none, else on a later tick ([tick]). The same wait for a whole-map copy and
     * for the copy a restore makes of what it puts back over. Returns how many regions it waits for.
     */
    private fun afterSaving(origin: Origin, regions: List<Pair<Int, Int>>, failed: (Throwable) -> Unit, then: (Origin) -> Unit): Int {
        val unsaved = regions.filter { (x, z) -> fileIsCurrent(origin, x, z) == null }.toMutableList()
        waiting = Waiting(origin, unsaved, then, failed)
        Backups.copying = true
        step()
        return unsaved.size
    }

    /** Each client tick: carries on with a copy waiting for Xaero to save. */
    fun tick() {
        step()
        XaeroRegionReturn.tick()
    }

    /** Runs the waiting copy's [Waiting.then] once Xaero has saved its regions, or given up on them. */
    private fun step() {
        val taking = waiting ?: return
        try {
            taking.regions.removeAll { (x, z) ->
                when (fileIsCurrent(taking.origin, x, z)) {
                    true -> true
                    false -> true.also { taking.origin = taking.origin.withUnsaved(regionFile(x, z)) }
                    null -> false
                }
            }
            if (taking.regions.isNotEmpty()) return
            waiting = null
            // Everything Xaero holds is saved by now: the files are copied off the game thread.
            Backups.copying = false
            taking.then(taking.origin)
        } catch (e: Throwable) {
            waiting = null
            Backups.copying = false
            Log.error("Could not copy the map once Xaero had saved it", e)
            taking.failed(e)
        }
    }

    // ---- /mapexposer backup ----

    /**
     * Copies every region of the layer on screen (in the Nether usually a cave layer, not the
     * roof), once Xaero has saved what it holds of them in memory. The other layers and the
     * derived caches are left out: they are the great bulk of the folder. Copied as JourneyMap's
     * is ([Backups.copyWholeMap]), and told in chat as on JourneyMap: it is the answer to the
     * command. Returns what to say now (empty when it has been said).
     */
    fun backUpWholeMap(): String {
        val (shown, why) = XaeroWriter.shown()
        shown ?: return why!!
        // Checked now, not once Xaero has saved: by then nobody is waiting on an answer.
        Backups.backupRoot() ?: return Ui.text("skysmapexposer.common.no_copies_folder")
        return try {
            val origin = Origin(shown.dimensionId, shown.layer, shown.folder, Backups.server())
            // Those Xaero has not saved once yet too: new land has no file for its first minute.
            val regions = XaeroWriter.regions(shown)
            val saving = afterSaving(origin, regions, { Ui.tell(Ui.text("skysmapexposer.backup.could_not_copy_map")) }) { saved ->
                Ui.tell(Backups.copyWholeMap(saved, Backups.regionsIn(saved.folder).map { (x, z) -> regionFile(x, z) }))
            }
            if (saving == 0) "" else Ui.plural("skysmapexposer.edit.having_xaero_save_region", saving)
        } catch (e: Throwable) {
            Log.error("Could not take a copy of the map", e)
            Ui.text("skysmapexposer.backup.could_not_copy_map")
        }
    }

    // ---- restoring ----

    /**
     * Restores [preview] and has Xaero read its regions again: [done] is told what was done, and how
     * to see it; or why not. First Xaero saves what it holds of those regions, as
     * before any copy ([afterSaving]), so the copy of what is put back over, which undoes the
     * restore, has your newest exploring. Returns why it cannot start, or null.
     */
    fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? {
        // Asked now, before any wait: nobody would hear it later.
        RegionJob.busy()?.let { return it }
        val target = preview.target
        val regions = preview.regions.mapNotNull { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) }
        val origin = Origin(target.dimensionId, target.layer, target.folder, Backups.server())
        afterSaving(origin, regions, { e -> done(null, Ui.text("skysmapexposer.edit.could_not_put_back", e.said)) }) { saved ->
            XaeroRegionReturn.putBack(preview, regions, saved.unsaved, done)
        }
        return null
    }

    /** Starts a new batch: the next write to any region copies it again, into a new folder. */
    fun forget() {
        Backups.forget()
        kept.clear()
        copying.clear()
        looking.clear()
        worth.clear()
        toCopy.clear()
        saveAsked.clear()
    }

    /**
     * Leaving the server: a copy waiting for Xaero is not taken, nor the restore waiting on it. What was put back
     * and Xaero has not let go of yet is looked after from here ([XaeroRegionReturn.leave]).
     */
    fun leave() {
        forget()
        XaeroRegionReturn.leave()
        if (waiting != null) Backups.copying = false
        waiting = null
    }

    /** Joined a server ([XaeroRegionReturn.join]). */
    fun join() = XaeroRegionReturn.join()

    /** Season dates for [dimensionId]'s map, whose regions (of the layer being read or written) are in [folder] ([MapAge]). */
    fun age(dimensionId: String, folder: Path): MapAge? = MapAge.of(dimensionId) { x, z -> folder.resolve(regionFile(x, z)) }

    /** `0_-2.zip` for region 0, -2 — the name Xaero uses. */
    fun regionFile(x: Int, z: Int): String = "${x}_$z.zip"

    /** Matches a [regionFile] name; its groups are the region's x and z. */
    val REGION_FILE = Regex("""(-?\d{1,8})_(-?\d{1,8})\.zip""")
}
