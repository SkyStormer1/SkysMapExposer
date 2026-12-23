package com.skystormer.skysmapexposer.backups.xaero

import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.skystormer.skysmapexposer.backups.View
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import xaero.map.WorldMapSession
import xaero.map.file.RegionDetection
import xaero.map.world.MapDimension
import java.nio.file.Files
import java.nio.file.Path

/**
 * Getting a region that was put back into Xaero's map to stay there: Xaero holds regions open and would go on
 * drawing them, and later saving, as they were. So it is made to let go of each and read its file again
 * ([letGo]); and where it is showing another world by then, or you left, its last save is waited out and the file
 * put back once more if it was saved over ([PutBackWatch]). JourneyMap's is `JourneyMapRegionReturn`.
 *
 * Restores start in [XaeroBackups.restore], which has Xaero save what it holds first.
 */
internal object XaeroRegionReturn {

    /** Puts the files of [preview] back, its [regions], and has Xaero read them; [unsaved] are those Xaero could not save first. Client thread. */
    fun putBack(preview: Backups.Preview, regions: List<Pair<Int, Int>>, unsaved: Set<String>, done: (Backups.Restored?, String?) -> Unit) {
        val target = preview.target
        // Until Xaero is told, it must not save what it holds of them over the files put back.
        holding = target to regions
        hold()
        val putting = Putting(target, Backups.backupRoot(), System.currentTimeMillis(), viewIn(target.dimensionId)).also { this.putting = it }
        // The files go back off the game thread; Xaero is told on it once they are in.
        try {
            Backups.putBackInBackground(preview, unsaved, putBackOne = { batch, _, entry -> putting.putBackOne(batch, entry) }, after = { restored ->
                if (restored.needless.isNotEmpty()) background("SkysMapExposer copies") { putting.root?.let { Backups.slim(it.resolve(restored.before), restored) } }
                afterRestore(preview, restored, putting)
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

    /** Each client tick: carries on with what was put back. */
    fun tick() {
        hold()
        putting?.look()
        if (toLetGo.isNotEmpty()) letGo()
        watching()
    }

    /**
     * Leaving the server: what Xaero has not let go of yet it saves as you go, over the files put back: those are put
     * back once more after that ([PutBackWatch]).
     */
    fun leave() {
        left = true
        if (watch != null || toLetGo.isNotEmpty()) Backups.withdrawing = false
        toLetGo.firstOrNull()?.let { first -> watch(first.putting, first.batch, toLetGo.map { it.entry }) }
        // One still putting its files back goes on, and is looked after once they are in ([afterRestore]).
        putting = null
        holding = null
        if (toLetGo.isNotEmpty()) Backups.withdrawing = false
        toLetGo.clear()
        notStayed = 0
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
    private fun afterRestore(preview: Backups.Preview, restored: Backups.Restored, putting: Putting): String {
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
            val unfinished = PutBackWatch.read(root)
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
        val file: Path = folder.resolve(XaeroBackups.regionFile(x, z))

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
}
