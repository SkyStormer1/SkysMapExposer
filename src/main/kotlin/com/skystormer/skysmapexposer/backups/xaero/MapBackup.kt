package com.skystormer.skysmapexposer.backups.xaero

import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.Backups.Origin
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import xaero.map.WorldMapSession
import xaero.map.file.RegionDetection
import xaero.map.world.MapDimension
import java.nio.file.Files
import java.nio.file.Path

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

    /** What [keep] came to. */
    sealed interface Kept {
        object Yes : Kept
        /** Xaero is saving the region first, or the copy is still being made; ask again on a later tick. */
        object Wait : Kept
        class No(val why: String) : Kept
    }

    /**
     * Copies region ([x], [z]) out of [origin]'s folder if it has not been copied already in this
     * batch, into this batch's folder for [label] — the dimension, so that two dimensions' regions
     * of the same name never land on each other. [Kept.Yes] means a copy exists afterwards, which
     * is also the case when there is no file yet: a region that does not exist is restored by
     * deleting whatever gets written, and [restore] does that. With [live], a copy for that
     * session's live sync, in its own folder ([Backups.LiveCopies]). [copied] is told the batch's
     * name once a copy is in it, before the region is written to; on the copying thread.
     */
    fun keep(origin: Origin, label: String, x: Int, z: Int, live: Session? = null, copied: ((String) -> Unit)? = null): Kept {
        val file = regionFile(x, z)
        val id = if (live != null) "live|${origin.folder}|$file" else "${origin.folder}|$file"
        if (id in kept) return Kept.Yes
        // The copy itself is made on a thread of its own (a disk that is slow or busy must not
        // hold up a frame); until it is done the region waits, so nothing is written before it.
        copying[id]?.let { copy ->
            if (!copy.isDone) return Kept.Wait
            copying.remove(id)
            val result = try { copy.get() } catch (e: Exception) { Kept.No(SkippedRegions.whyNotCopied(e)) }
            if (result === Kept.Yes) kept.add(id)
            return result
        }
        val current = fileIsCurrent(origin, x, z) ?: return Kept.Wait
        // What you explored since the file was saved would be in no copy, and nothing could give it back.
        if (!current && holdsLand(origin.layer, x, z)) return Kept.No(Ui.text("skysmapexposer.skipped.not_saved_yet"))
        return try {
            val into = (if (live != null) Backups.LiveCopies.folder(live, origin) else Backups.batchFolder(label, origin)) ?: return Kept.No(Ui.text("skysmapexposer.edit.no_copies_folder_lower"))
            copying[id] = COPIER.submit<Kept> {
                try {
                    if (live != null) Backups.LiveCopies.copy(origin.folder, into, file) else Backups.copyAside(origin.folder, into, file)
                    copied?.invoke(into.fileName.toString())
                    Kept.Yes
                } catch (e: Throwable) {
                    notCopied(x, z, e)
                }
            }
            Kept.Wait
        } catch (e: Throwable) {
            notCopied(x, z, e)
        }
    }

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

    /** Regions copied in this batch, as [keep] has seen them; cleared with the batch ([forget]). */
    private val kept = HashSet<String>()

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
        if (toLetGo.isNotEmpty()) letGo()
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
            // The files go back off the game thread; Xaero is told on it once they are in.
            try {
                Backups.putBackInBackground(preview, saved.unsaved, putBackOne = ::putBackOne, after = { reread(preview, it) }, done = { restored, said ->
                    holding = null
                    done(restored, said)
                })?.let {
                    holding = null
                    done(null, it)
                }
            } catch (e: Throwable) {
                holding = null
                throw e
            }
        }
        return null
    }

    private fun putBackOne(batch: Path, folder: Path, entry: String) {
        Backups.putBackFile(batch, folder, entry)
        forgetPicture(folder, entry.removeSuffix(Backups.ABSENT).removeSuffix(".zip"))
    }

    /** Client thread: has Xaero read the restored regions again; the note for the player. */
    private fun reread(preview: Backups.Preview, restored: Backups.Restored): String {
        return try {
            // Of another world by now (moved on by a network, or left): the files are back, and Xaero reads them once it
            // has that world's map again. Told now, it would take them for this world's, and save this one into them.
            dimensionShowing(preview.target)?.let { dimension ->
                val entries = preview.regions.associateBy { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) }
                for (region in restored.regions) toLetGo += LetGo(dimension, preview.target.layer, region.first, region.second, preview.batch, preview.target.folder, entries[region] ?: continue)
                letGoSince = System.currentTimeMillis()
                letGoLast = letGoSince
                letGo()
            }
            Ui.text("skysmapexposer.edit.zoom_in_over_them")
        } catch (e: Throwable) {
            Log.error("Could not have Xaero read the restored regions of '${preview.name}' again", e)
            Ui.text("skysmapexposer.edit.back_after_restart")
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
    private class LetGo(val dimension: MapDimension, val layer: Int, val x: Int, val z: Int, val batch: Path, val folder: Path, val entry: String) {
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
    private fun forgetPicture(folder: Path, region: String) {
        try {
            Files.list(folder).use { entries ->
                for (cache in entries.toList()) {
                    if (!Files.isDirectory(cache) || !cache.fileName.toString().startsWith("cache")) continue
                    Files.deleteIfExists(cache.resolve("$region.xwmc"))
                    Files.deleteIfExists(cache.resolve("$region.xwmc.outdated"))
                }
            }
        } catch (e: Exception) {
            Log.error("Could not take away Xaero's cached picture of region $region", e)
        }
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
        return if (processor == null) true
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
        putBackOne(batch, folder, entry)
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
        saveAsked.clear()
    }

    /** Leaving the server: a copy waiting for Xaero is not taken, nor the restore waiting on it. */
    fun leave() {
        forget()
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
