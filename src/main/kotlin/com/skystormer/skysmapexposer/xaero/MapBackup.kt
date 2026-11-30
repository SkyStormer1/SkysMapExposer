package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.Backups
import com.skystormer.skysmapexposer.Backups.Origin
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAge
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import xaero.map.WorldMapSession
import xaero.map.region.MapRegion
import xaero.map.world.MapDimension
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime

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
        /** Xaero is saving the region first; ask again on a later tick. */
        object Wait : Kept
        class No(val why: String) : Kept
    }

    /**
     * Copies region ([x], [z]) out of [origin]'s folder if it has not been copied already in this
     * batch, into this batch's folder for [label] — the dimension, so that two dimensions' regions
     * of the same name never land on each other. [Kept.Yes] means a copy exists afterwards, which
     * is also the case when there is no file yet: a region that does not exist is restored by
     * deleting whatever gets written, and [restore] does that.
     */
    fun keep(origin: Origin, label: String, x: Int, z: Int): Kept {
        val file = regionFile(x, z)
        val id = "${origin.folder}|$file"
        if (id in kept) return Kept.Yes
        val current = fileIsCurrent(origin, x, z) ?: return Kept.Wait
        return try {
            val into = Backups.batchFolder(label, origin) ?: return Kept.No("this server has no folder for copies")
            if (!current) Backups.noteUnsaved(origin, label, file)
            Backups.copyAside(origin.folder, into, file)
            kept.add(id)
            Kept.Yes
        } catch (e: Throwable) {
            Log.error("Could not copy region ${x}_$z before writing to it", e)
            Kept.No(com.skystormer.skysmapexposer.SkippedRegions.whyNotCopied(e))
        }
    }

    /** Regions copied in this batch, as [keep] has seen them; cleared with the batch ([forget]). */
    private val kept = HashSet<String>()

    // ---- Xaero's unsaved exploring ----

    /** When Xaero was asked to save each region before it is copied. */
    private val saveAsked = HashMap<String, Long>()
    private const val SAVE_FIRST_WAIT = 10_000L

    /**
     * Whether region ([x], [z]) of [origin] can be copied now: true when Xaero has nothing newer of
     * it in memory than its file, or has just saved it; null when it has been asked to save it and
     * that is under way; false when it did not save it in time, and the copy goes ahead without.
     */
    private fun fileIsCurrent(origin: Origin, x: Int, z: Int): Boolean? {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return true
        val dimension = processor.mapWorld?.currentDimension ?: return true
        if (dimension.dimId?.identifier()?.toString() != origin.dimensionId) return true
        val region = dimension.layeredMapRegions.getLeaf(origin.layer, x, z) ?: return true
        val id = "${origin.folder}|${regionFile(x, z)}"
        val now = System.currentTimeMillis()
        val asked = saveAsked[id]
        if (asked == null) {
            if (!unsavedIn(region)) return true
            saveAsked[id] = now
            XaeroWriter.finish(processor, region)
            return null
        }
        if (XaeroWriter.saved(region)) return true.also { saveAsked.remove(id) }
        if (now - asked > SAVE_FIRST_WAIT) {
            saveAsked.remove(id)
            Log.warn("Xaero did not save region {}_{} within {} s; copied its file without the newest exploring", x, z, SAVE_FIRST_WAIT / 1000)
            return false
        }
        return null
    }

    /** Whether Xaero holds changes to [region] that are not in its file yet. */
    private fun unsavedIn(region: MapRegion): Boolean = synchronized(region) {
        if (region.loadState.toInt() != 2) return false
        for (tx in 0 until 8) for (tz in 0 until 8) if (region.getChunk(tx, tz)?.wasChanged() == true) return true
        false
    }

    // ---- /mapexposer backup ----

    private class Snapshot(val origin: Origin, val name: String, val into: Path, val waiting: MutableList<Pair<Int, Int>>, val done: (String) -> Unit)

    private var snapshot: Snapshot? = null

    /** Whether a whole-map copy is waiting for Xaero to save or being written: no download starts meanwhile. */
    val taking: Boolean get() = snapshot != null

    /**
     * Copies every region of the layer on screen (in the Nether usually a cave layer, not the
     * roof), once Xaero has saved what it holds of them in memory. The other layers and the
     * derived caches are left out: they are the great bulk of the folder. [done] is told the
     * outcome. Returns what to say now.
     */
    fun snapshot(done: (String) -> Unit): String {
        if (snapshot != null) return "A copy of the map is already being taken"
        if (BlueMapDownload.running) return "Something is being written into your map; wait for it to finish, or cancel it, first"
        val (shown, why) = XaeroWriter.shown()
        shown ?: return why!!
        return try {
            val origin = Origin(shown.dimensionId, shown.layer, shown.folder, Backups.server())
            val name = LocalDateTime.now().format(Backups.STAMP) + "-full-" + SafeFiles.name(Backups.label(shown.name, shown.layer))
            val into = Backups.backupRoot()?.resolve(name) ?: return "This server has no folder for copies"
            val regions = Backups.regionsIn(shown.folder)
            val waiting = regions.filter { (x, z) -> fileIsCurrent(origin, x, z) == null }.toMutableList()
            snapshot = Snapshot(origin, name, into, waiting, done)
            tick()
            if (snapshot == null) "" else "Having Xaero save ${waiting.size} region(s) it is holding first…"
        } catch (e: Throwable) {
            Log.error("Could not take a copy of the map", e)
            "Could not copy the map; the log says why"
        }
    }

    /** Each client tick: carries on with a copy of the map waiting for Xaero to save. */
    fun tick() {
        val taking = snapshot ?: return
        try {
            val unsaved = ArrayList<String>()
            taking.waiting.removeAll { (x, z) ->
                when (fileIsCurrent(taking.origin, x, z)) {
                    true -> true
                    false -> true.also { unsaved.add(regionFile(x, z)) }
                    null -> false
                }
            }
            var origin = taking.origin
            for (region in unsaved) origin = origin.withUnsaved(region)
            snapshot = Snapshot(origin, taking.name, taking.into, taking.waiting, taking.done)
            if (taking.waiting.isNotEmpty()) return
            snapshot = null
            // Everything Xaero holds is saved by now: the files are copied off the game thread.
            val regions = Backups.regionsIn(origin.folder).map { (x, z) -> regionFile(x, z) }
            Backups.copyInBackground(origin.folder, taking.into, regions, origin) { copied, error ->
                taking.done(error ?: ("Copied $copied regions of the ${Ui.dimensionName(origin.dimensionId) ?: origin.dimensionId} as ${taking.name}" +
                    if (origin.unsaved.isEmpty()) "" else "; ${origin.unsaved.size} without Xaero's newest exploring, which it did not save in time"))
            }
        } catch (e: Throwable) {
            snapshot = null
            Log.error("Could not take a copy of the map", e)
            taking.done("Could not copy the map; the log says why")
        }
    }

    // ---- restoring ----

    /** Whether region ([x], [z]) comes within [reach] blocks of block ([px], [pz]), at its nearest edge. */
    internal fun reaches(px: Int, pz: Int, regionX: Int, regionZ: Int, reach: Int): Boolean {
        val dx = maxOf(regionX * 512 - px, 0, px - (regionX * 512 + 511))
        val dz = maxOf(regionZ * 512 - pz, 0, pz - (regionZ * 512 + 511))
        return dx <= reach && dz <= reach
    }

    /**
     * Restores [preview] and has Xaero read its regions again. Returns what was done, and a note on
     * regions around you; or why not.
     */
    fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? {
        if (BlueMapDownload.running) return "Something is being written into your map; wait for it to finish, or cancel it, first"
        val root = Backups.backupRoot() ?: return "This server has no folder for copies"
        // The files go back off the game thread; Xaero is told on it once they are in.
        Backups.putBackInBackground(root, preview, Backups.server(), putBackOne = { batch, target, entry ->
            Backups.putBackFile(batch, target, entry)
            forgetPicture(target, entry.removeSuffix(Backups.ABSENT).removeSuffix(".zip"))
        }) { restored, error ->
            if (restored == null) {
                Log.error("Could not put the copy '${preview.name}' back", error ?: IllegalStateException("no reason given"))
                done(null, "Could not put the copy back: ${error?.message ?: error?.javaClass?.simpleName}. The log says more.")
            } else {
                done(restored, reread(preview, restored))
            }
        }
        return null
    }

    /** Client thread: has Xaero read the restored regions again; the note for the player. */
    private fun reread(preview: Backups.Preview, restored: Backups.Restored): String {
        return try {
            var nearYou = 0
            val minecraft = Minecraft.getInstance()
            val player = minecraft.player
            val here = minecraft.level?.dimension()?.identifier()?.toString() == preview.target.dimensionId
            val dimension = dimensionOf(preview.target.dimensionId)
            // Xaero maps what is within your render distance, so only regions that reaches count.
            val reach = (minecraft.options.renderDistance().get() + 1) * 16
            for ((x, z) in restored.regions) {
                dimension?.let { reread(it, x, z, preview.target.layer) }
                if (here && player != null && reaches(player.blockX, player.blockZ, x, z, reach)) nearYou++
            }
            Log.info("Put back {} regions of {} into {}; what was there is in {}", restored.regions.size, preview.name, preview.target.folder, restored.before)
            (if (nearYou > 0) "$nearYou of them are right around you, where Xaero is mapping what you see; " +
                "they show as put back once you move a few regions away, or after a restart. " else "") +
                "Zoom in over them to have Xaero read them again"
        } catch (e: Throwable) {
            Log.error("Could not have Xaero read the restored regions of '${preview.name}' again", e)
            "They are back in the files; Xaero shows them after a restart"
        }
    }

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
     * Has Xaero read region ([x], [z]) of [layer] of [dimension] from its file again, the next time
     * it is on screen. The region stays where Xaero keeps it (taking it out leaves a hole Xaero does
     * not fill until the game restarts); instead its picture is marked as made under other
     * settings, which is Xaero's own cue to reload a region, as after a resource pack change.
     */
    private fun reread(dimension: MapDimension, x: Int, z: Int, layer: Int) {
        try {
            val region = dimension.layeredMapRegions.getLeaf(layer, x, z) ?: return
            synchronized(region) {
                region.setHasHadTerrain()
                region.cacheHashCode = region.cacheHashCode + 1
            }
        } catch (e: Throwable) {
            Log.error("Could not have Xaero read region ${x}_$z again after putting it back", e)
        }
    }

    /** Starts a new batch: the next write to any region copies it again, into a new folder. */
    fun forget() {
        Backups.forget()
        kept.clear()
        saveAsked.clear()
    }

    /** Leaving the server: a copy waiting for Xaero is not taken. */
    fun leave() {
        forget()
        snapshot = null
    }

    /** Season dates for [dimensionId]'s map, whose regions (of the layer being read or written) are in [folder] ([MapAge]). */
    fun age(dimensionId: String, folder: Path): MapAge? = MapAge.of(dimensionId) { x, z -> folder.resolve(regionFile(x, z)) }

    /** `0_-2.zip` for region 0, -2 — the name Xaero uses. */
    fun regionFile(x: Int, z: Int): String = "${x}_$z.zip"
}
