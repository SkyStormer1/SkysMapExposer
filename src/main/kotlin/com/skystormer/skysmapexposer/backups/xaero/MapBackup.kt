package com.skystormer.skysmapexposer.backups.xaero

import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.Backups.Origin
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.NotCopied
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.skystormer.skysmapexposer.backups.RecordsThen
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.backups.View
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import xaero.map.WorldMap
import xaero.map.WorldMapSession
import xaero.map.file.RegionDetection
import xaero.map.world.MapDimension
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

/**
 * What of [Backups] is Xaero's own: its `x_z.zip` region files; asking Xaero to save what it holds
 * of a region in memory before the file is copied ([fileIsCurrent]); copying the whole layer on
 * screen ([snapshot]); and having Xaero read a region again once its file is put back ([restore]),
 * because Xaero holds regions open and would otherwise carry on drawing, and later saving, the copy
 * it already had.
 */
object MapBackup {

    /** The map the world map is showing, as where a copy without an [Origin] would go. */
    fun shownTarget(): Backups.Target? = XaeroWriter.shown().first?.let { Backups.Target(it.dimensionId, it.layer, it.folder) }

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
            val size = origin.folder.resolve(file).let { if (Files.isRegularFile(it)) Files.size(it) else 0L }
            if (Backups.withoutRoom(size)) NotCopied.write(into, file, NotCopied.Why.NO_ROOM) else Backups.copyAside(origin.folder, into, file)
            then?.write(into, file)
            copied(into.fileName.toString())
            Kept.Yes
        }
    }

    /**
     * The same for live sync and the server's land, which have copies of their own ([LiveCopies]): region ([x], [z]) is
     * copied if land you were in is among the chunks [touched] and in no copy yet. [land] is where the map has any.
     */
    fun keepLive(origin: Origin, x: Int, z: Int, copies: LiveCopies?, records: ServerRecords?, sure: Boolean, touched: BitSet, land: BitSet?): Kept {
        val file = regionFile(x, z)
        val id = "live|${origin.folder}|$file"
        copies ?: return Kept.No(Ui.text("skysmapexposer.edit.no_copies_folder_lower"))
        copying[id]?.let { copy ->
            if (!copy.isDone) return Kept.Wait
            copying.remove(id)
            val result = try { copy.get() } catch (e: Exception) { Kept.No(SkippedRegions.whyNotCopied(e)) }
            // It needs a copy: Xaero saves what it holds first, as for a job.
            if (result === Kept.Wait) toCopy.add(id) else return result
        }
        fun visited() = VisitedLand.of(records, origin.dimensionId, x, z, origin.folder, sure)
        if (id !in toCopy) return submit(id, x, z, origin.folder) { if (copies.needed(origin, file, visited(), land, touched)) Kept.Wait else Kept.Yes }
        val current = fileIsCurrent(origin, x, z) ?: return Kept.Wait
        toCopy.remove(id)
        if (!current && holdsLand(origin.layer, x, z)) return Kept.No(Ui.text("skysmapexposer.skipped.not_saved_yet"))
        return submit(id, x, z, origin.folder) {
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

    /** A region being looked at: what the records say, and since when Xaero was asked to open it. */
    private class Looking(val visited: java.util.concurrent.Future<VisitedLand>) {
        val since = System.currentTimeMillis()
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
                if (land == null && System.currentTimeMillis() - asked.since < LOOK_WAIT) return null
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

    /** What Xaero was asked to save before it is copied, by region. */
    private val saveAsked = HashMap<String, XaeroWriter.Save>()
    private const val SAVE_FIRST_WAIT = 10_000L

    /**
     * Whether region ([x], [z]) of [origin] can be copied now: true when Xaero has nothing newer of
     * it in memory than its file, or has just saved it; null when it has been asked to save it and
     * that is under way; false when it could not save it, or did not in time.
     */
    private fun fileIsCurrent(origin: Origin, x: Int, z: Int): Boolean? {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return true
        val dimension = processor.mapWorld?.currentDimension ?: return true
        if (dimension.dimId?.identifier()?.toString() != origin.dimensionId || !XaeroWriter.isFolderNow(dimension, origin.layer, origin.folder)) return true
        val region = dimension.layeredMapRegions.getLeaf(origin.layer, x, z) ?: return true
        val id = "${origin.folder}|${regionFile(x, z)}"
        val now = System.currentTimeMillis()
        // One given up on part way (its job gone) says nothing of what was explored since.
        val asked = saveAsked[id]?.takeIf { now - it.asked <= SAVE_FIRST_WAIT * 3 }
        if (asked == null) {
            if (!XaeroWriter.mayBeUnsaved(region)) return true
            saveAsked[id] = XaeroWriter.Save(region, origin.folder)
            XaeroWriter.finish(processor, region)
            return null
        }
        when (asked.state()) {
            XaeroWriter.SaveState.SAVED -> return true.also { saveAsked.remove(id) }
            XaeroWriter.SaveState.FAILED -> return false.also { saveAsked.remove(id) }
            XaeroWriter.SaveState.WAITING -> {}
        }
        if (now - asked.asked > SAVE_FIRST_WAIT) {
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
        hold()
        putting?.look()
        if (toLetGo.isNotEmpty()) letGo()
        watching()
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
    fun snapshot(): String {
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
        afterSaving(origin, regions, { e -> done(null, Ui.text("skysmapexposer.edit.could_not_put_back", e.message ?: e.javaClass.simpleName)) }) { saved ->
            // Until Xaero is told, it must not save what it holds of them over the files put back.
            holding = target to regions
            hold()
            val putting = Putting(target, Backups.backupRoot(), System.currentTimeMillis(), viewIn(target.dimensionId)).also { this.putting = it }
            // The files go back off the game thread; Xaero is told on it once they are in.
            try {
                Backups.putBackInBackground(preview, saved.unsaved, putBackOne = { batch, _, entry -> putting.putBackOne(batch, entry) }, after = { restored ->
                    reread(preview, restored, putting)
                }, done = { restored, said ->
                    holding = null
                    if (restored == null) this.putting = null
                    done(restored, said)
                })?.let {
                    holding = null
                    this.putting = null
                    done(null, it)
                }
            } catch (e: Throwable) {
                holding = null
                this.putting = null
                throw e
            }
        }
        return null
    }

    /** One restore into [target], begun at [since], with the backups folder ([root]) it is noted in should you leave ([PutBackWatch]). */
    private class Putting(val target: Backups.Target, val root: Path?, val since: Long, private val view: View?) {
        /** Xaero's folders of cached pictures, looked for once: in a big map that takes far longer than putting a region back. */
        private val caches by lazy { cacheFolders(target.folder) }

        /** Regions with land you have come to since it began: nothing is put back over them once you have left. */
        val explored = HashSet<Pair<Int, Int>>()
        private var last = view

        fun putBackOne(batch: Path, entry: String) {
            Backups.putBackFile(batch, target.folder, entry)
            forgetPicture(caches, entry.removeSuffix(Backups.ABSENT).removeSuffix(".zip"))
        }

        /** Each tick while it is under way: notes where you have come to. */
        fun look() {
            val now = viewIn(target.dimensionId) ?: return
            if (now != last) explored += now.regionsBeyond(view)
            last = now
        }
    }

    /** The restore under way, until Xaero has dropped its old picture of all of it. */
    private var putting: Putting? = null

    /** The land around you, if you are in [dimension]. */
    private fun viewIn(dimension: String): View? {
        val minecraft = Minecraft.getInstance()
        val player = minecraft.player ?: return null
        if (minecraft.level?.dimension()?.identifier()?.toString() != dimension) return null
        return View(player.blockX shr 4, player.blockZ shr 4, minecraft.options.effectiveRenderDistance + 1)
    }

    /** Client thread: has Xaero read the restored regions again; the note for the player. */
    private fun reread(preview: Backups.Preview, restored: Backups.Restored, putting: Putting): String {
        return try {
            // Of another world by now (moved on by a network, or left): the files are back, and Xaero reads them once it
            // has that world's map again. Told now, it would take them for this world's, and save this one into them.
            // It may still save it over them as it leaves it, though: looked after until it has ([PutBackWatch]).
            val byRegion = preview.regions.associateBy { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) }
            val entries = restored.regions.mapNotNull(byRegion::get)
            val dimension = if (left) null else dimensionShowing(preview.target)
            if (dimension != null) letGo(dimension, putting, preview.batch, entries) else watch(putting, preview.batch, entries)
            Ui.text("skysmapexposer.edit.zoom_in_over_them")
        } catch (e: Throwable) {
            Log.error("Could not have Xaero read the restored regions of '${preview.name}' again", e)
            Ui.text("skysmapexposer.edit.back_after_restart")
        }
    }

    /** Has Xaero drop what it holds of [entries] of [batch], put back by [putting], a few a tick. */
    private fun letGo(dimension: MapDimension, putting: Putting, batch: Path, entries: List<String>) {
        this.putting = putting
        for (entry in entries) {
            val (x, z) = Backups.regionOf(entry.removeSuffix(Backups.ABSENT)) ?: continue
            toLetGo += LetGo(dimension, x, z, batch, entry, putting)
        }
        letGoSince = System.currentTimeMillis()
        letGoLast = letGoSince
        letGo()
    }

    // ---- putting back in a world you left ----

    /** Regions put back in a world you left, or Xaero is not showing: looked after until its last save is over. */
    private var watch: PutBackWatch? = null

    /** Between leaving a server and joining the next: Xaero's map may still be there, but is on its way out. */
    private var left = false

    private fun watch(putting: Putting, batch: Path, entries: List<String>) {
        this.putting = null
        val root = putting.root ?: return
        val still = entries.filter { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) !in putting.explored }
        if (still.isEmpty()) return
        val watch = PutBackWatch(root, putting.target, batch, still, putting.since, System.currentTimeMillis() + PutBackWatch.LAST_SAVE_MS)
        this.watch = watch
        if (!left) Backups.withdrawing = true
        // Here, not on its thread: closing the game as you leave would not wait for that.
        Log.guarded("Could not note an undo you left during") { watch.write() }
        watch.start { putting.putBackOne(batch, it) }
    }

    /** Joined a server: an undo of this one's that you left during is seen to its end before anything else is written. */
    fun join() {
        left = false
        val root = Backups.backupRoot() ?: return
        val here = watch?.takeIf { it.root == root && !it.over }
        if (here != null) {
            here.cameBack()
        } else {
            val unfinished = PutBackWatch.read(root, ".zip", home())
            watch = unfinished ?: return
            unfinished.cameBack()
            val putting = Putting(unfinished.target, root, unfinished.since, null)
            unfinished.start { putting.putBackOne(unfinished.batch, it) }
        }
        Backups.withdrawing = true
    }

    /**
     * Each tick: once Xaero shows the map of what is looked after again, it is Xaero's to read once more, as after any
     * undo. Only the regions that were put back since you came: the rest it has read as they should be.
     */
    private fun watching() {
        val watch = watch ?: return
        val dimension = if (left) null else dimensionShowing(watch.target)
        if (!watch.over) {
            if (dimension != null && watch.looked) watch.stop()
            return
        }
        this.watch = null
        if (left) return
        Backups.withdrawing = false
        val again = watch.toReread()
        if (dimension != null && again.isNotEmpty()) {
            val putting = Putting(watch.target, watch.root, watch.since, viewIn(watch.target.dimensionId))
            Backups.withdrawing = true
            letGo(dimension, putting, watch.batch, again)
        } else if (watch.gaveUp) {
            Ui.notice(Ui.text("skysmapexposer.edit.did_not_stay"))
        }
    }

    /** The regions being put back, and where: what Xaero holds of them is kept from being saved meanwhile ([hold]). */
    private var holding: Pair<Backups.Target, List<Pair<Int, Int>>>? = null

    private fun hold() {
        val (target, regions) = holding ?: return
        val dimension = dimensionShowing(target) ?: return
        for ((x, z) in regions) dimension.layeredMapRegions.getLeaf(target.layer, x, z)?.let(XaeroWriter::holdSave)
    }

    /** A region put back that Xaero is still to let go of ([XaeroWriter.letGo]). */
    private class LetGo(val dimension: MapDimension, val x: Int, val z: Int, val batch: Path, val entry: String, val putting: Putting) {
        val layer: Int = putting.target.layer
        val folder: Path = putting.target.folder
        val file: Path = folder.resolve(regionFile(x, z))

        /** How often its file may still be put back once more: one that never comes out as its copy must not keep the map busy for good. */
        var triesLeft = 5

        /** Not to be tried again before: a program that has the file open for a moment is given time. */
        var notBefore = 0L

        /** In another world meanwhile: since when its file has been as it was put back. */
        var rightSince = 0L
    }

    private val toLetGo = ArrayDeque<LetGo>()
    private var letGoSince = 0L
    private var letGoLast = 0L
    private var notStayed = 0
    private const val LET_GO_WAIT = 30_000L

    /** With not one region let go of for this long, Xaero is not waited for any more. */
    private const val LET_GO_GIVE_UP = 120_000L
    private const val TRY_AGAIN_MS = 1_000L

    /** How long a world Xaero has just left may still be saved. */
    private const val SETTLED_MS = 10_000L
    private const val LET_GO_BUDGET = 5_000_000L

    /** Client thread, each tick while any are left: Xaero may be loading or redrawing one just now. */
    private fun letGo() {
        val until = System.nanoTime() + LET_GO_BUDGET
        repeat(toLetGo.size) {
            if (System.nanoTime() > until) return@repeat
            val next = toLetGo.removeFirst()
            if (next.reread()) letGoLast = System.currentTimeMillis() else toLetGo.addLast(next)
        }
        if (toLetGo.isNotEmpty() && System.currentTimeMillis() - letGoLast > LET_GO_GIVE_UP) {
            Log.warn("Gave up on Xaero letting go of {} regions put back", toLetGo.size)
            notStayed += toLetGo.size
            toLetGo.clear()
        }
        if (toLetGo.isEmpty() && notStayed > 0) {
            Ui.notice(Ui.text("skysmapexposer.edit.did_not_stay"))
            notStayed = 0
        }
        if (toLetGo.isEmpty()) putting = null
        // Nothing else reads or writes them until then: Xaero would still give what was there before. Said once if it takes long.
        Backups.withdrawing = toLetGo.isNotEmpty()
        if (Backups.withdrawing && letGoSince != 0L && System.currentTimeMillis() - letGoSince > LET_GO_WAIT) {
            letGoSince = 0L
            Log.warn("Xaero has not let go of {} regions put back, {}_{} the first", toLetGo.size, toLetGo.first().x, toLetGo.first().z)
            Ui.notice(Ui.text("skysmapexposer.edit.back_after_restart"))
        }
    }

    /** Xaero's map of [target]'s dimension, if it is of [target]'s world just now. */
    private fun dimensionShowing(target: Backups.Target): MapDimension? =
        dimensionOf(target.dimensionId)?.takeIf { XaeroWriter.isFolderNow(it, target.layer, target.folder) }

    /** Xaero's map of dimension [id], whether or not the world map is showing it. */
    private fun dimensionOf(id: String): MapDimension? = try {
        WorldMapSession.getCurrentSession()?.mapProcessor?.mapWorld?.getDimension(levelKey(id))
    } catch (e: Throwable) {
        null
    }

    /**
     * Takes away Xaero's cached picture of a region put back. The file put back is older than that
     * picture, so Xaero would otherwise go on showing the picture (of what was there before the
     * restore) as if it were up to date. Xaero draws it again from the file.
     */
    internal fun forgetPicture(caches: List<Path>, region: String) {
        try {
            for (cache in caches) {
                Files.deleteIfExists(cache.resolve("$region.xwmc"))
                Files.deleteIfExists(cache.resolve("$region.xwmc.outdated"))
            }
        } catch (e: Exception) {
            Log.error("Could not take away Xaero's cached picture of region $region", e)
        }
    }

    /** The folders of cached pictures in map folder [folder]. By name first: asking the drive about every region's file takes long. */
    internal fun cacheFolders(folder: Path): List<Path> = try {
        Files.list(folder).use { entries -> entries.toList().filter { it.fileName.toString().startsWith("cache") && Files.isDirectory(it) } }
    } catch (e: Exception) {
        Log.error("Could not look for Xaero's cached pictures in $folder", e)
        emptyList()
    }

    /**
     * Has Xaero read the region from its file again. What it holds of it in memory is let go of: it would go on
     * drawing that, and where you stand, or mapped a moment ago, save it over the file put back within a minute.
     * Its picture is marked as made under other settings besides, which is Xaero's own cue to reload one.
     *
     * A region looked at while it had no file (a download undone) Xaero has let go of by itself, and
     * it only looks for files as you join: it is told that this one has its [LetGo.file] again.
     * False if it is to be asked again.
     */
    private fun LetGo.reread(): Boolean {
        val now = System.currentTimeMillis()
        if (now < notBefore) return false
        val tries = triesLeft
        return try {
            readAgain(now)
        } catch (e: Throwable) {
            // In full once: a file another program has open fails the same way each time.
            if (notBefore == 0L) Log.error("Could not have Xaero read region ${x}_$z again after putting it back", e)
            else Log.warn("Region {}_{} again: {}", x, z, e.toString())
            // Putting it back has counted itself already.
            if (triesLeft == tries) triesLeft--
            notBefore = now + TRY_AGAIN_MS
            (triesLeft < 0).also { if (it) notStayed++ }
        }
    }

    private fun LetGo.readAgain(now: Long): Boolean {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor
        val region = dimension.layeredMapRegions.getLeaf(layer, x, z)
        // Xaero's map is on its way out: what is left is looked after once you have left ([leave]).
        return if (processor == null) false
        // A network moved you to another of its worlds meanwhile: what Xaero holds now is that one's, and not to be let go of.
        else if (!XaeroWriter.isFolderNow(dimension, layer, folder)) putBackAgain(now) && settled(now)
        else if (region == null) putBackAgain(now).also { if (it) found(dimension, x, z, layer, file) }
        else if (!XaeroWriter.letGo(processor, region, Files.exists(file))) false.also { XaeroWriter.holdSave(region) }
        // Xaero may have been saving it as it was put back, too slow to wait for: put back again now it holds nothing of it.
        else putBackAgain(now)
    }

    /** Whether the file has been right for a while: Xaero saves a world it has just left a moment later. */
    private fun LetGo.settled(now: Long): Boolean {
        if (rightSince == 0L) rightSince = now
        return triesLeft < 0 || now - rightSince >= SETTLED_MS
    }

    /** Whether this is done with: the region's file is the copy's, or no tries are left. Put back once more if not. */
    private fun LetGo.putBackAgain(now: Long): Boolean {
        if (Backups.isPutBack(batch, folder, entry)) return true
        rightSince = 0L
        if (triesLeft-- <= 0) {
            Log.warn("Region {}_{} did not stay as it was put back", x, z)
            notStayed++
            return true
        }
        putting.putBackOne(batch, entry)
        notBefore = now + TRY_AGAIN_MS
        return false
    }

    /** Notes [file] with Xaero as it does each file it finds on joining, for a region it holds nothing of. */
    private fun found(dimension: MapDimension, x: Int, z: Int, layer: Int, file: Path) {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return
        val regions = dimension.layeredMapRegions.getLayer(layer)
        // Another dimension's files Xaero looks for when you go there.
        if (dimension !== processor.mapWorld?.currentDimension || !Files.isRegularFile(file) || regions.regionDetectionExists(x, z)) return
        regions.addRegionDetection(
            RegionDetection(processor.currentWorldId, processor.currentDimId, processor.currentMWId, x, z, file.toFile(), processor.globalVersion, true),
        )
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
     * Leaving the server: a copy waiting for Xaero is not taken, nor the restore waiting on it. What Xaero has not let
     * go of yet it saves as you go, over the files put back: those are put back once more after that ([PutBackWatch]).
     */
    fun leave() {
        forget()
        left = true
        if (watch != null || toLetGo.isNotEmpty()) Backups.withdrawing = false
        toLetGo.firstOrNull()?.let { first -> watch(first.putting, first.batch, toLetGo.map { it.entry }) }
        // One still putting its files back goes on, and is looked after once they are in ([reread]).
        putting = null
        if (waiting != null) Backups.copying = false
        waiting = null
        holding = null
        if (toLetGo.isNotEmpty()) Backups.withdrawing = false
        toLetGo.clear()
        notStayed = 0
    }

    /** Season dates for [dimensionId]'s map, whose regions (of the layer being read or written) are in [folder] ([MapAge]). */
    fun age(dimensionId: String, folder: Path): MapAge? = MapAge.of(dimensionId) { x, z -> folder.resolve(regionFile(x, z)) }

    /** `0_-2.zip` for region 0, -2 — the name Xaero uses. */
    fun regionFile(x: Int, z: Int): String = "${x}_$z.zip"

    /** Matches a [regionFile] name; its groups are the region's x and z. */
    val REGION_FILE = Regex("""(-?\d{1,8})_(-?\d{1,8})\.zip""")
}
