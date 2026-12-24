package com.skystormer.skysmapexposer.backups.journeymap

import net.minecraft.client.Minecraft
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.finishing
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.left
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.lookAfter
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.noteFor
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.over
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.settle
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.settling
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn.tell
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLights
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.Ui
import java.nio.file.Files
import java.nio.file.Path

/**
 * Copies of JourneyMap's map, made and put back the same way as Xaero's ([Backups]): a whole-map
 * copy, and restores, undo and redo. Files are copied off the game thread; what JourneyMap holds
 * in memory is read and told on it. Nothing here runs while an edit ([JourneyMapRegionJob]) does.
 */
object JourneyMapBackups {

    /** The map JourneyMap shows ([JourneyMapAdapter.shownDimension]), where a copy that does not say where it came from goes. */
    fun backupTarget(): Backups.Target? {
        val dimension = JourneyMapAdapter.shownDimension() ?: return null
        return Backups.Target(dimension, MapLayers.SURFACE, JourneyMapFiles.dayFolder(dimension) ?: return null)
    }

    /** Where JourneyMap keeps the map you are playing with ([MapHome]); null before it has a folder for it. */
    fun home(): MapHome? {
        // `journeymap/data/mp/<server>`, or `sp/<world>` in single player.
        val data = JourneyMapFiles.worldFolder()?.parent?.parent ?: return null
        val single = MapExposerClient.addressOf(Minecraft.getInstance()) == MapExposerClient.SINGLE_PLAYER
        return MapHome(data, "journeymap/data", otherWorlds = !single, JourneyMapFiles::dimensionFolder)
    }

    /**
     * Copies JourneyMap's map of the dimension it shows (`/mapexposer backup`), as Xaero's is copied
     * ([Backups.copyWholeMap]): the regions JourneyMap holds are read from its memory here, on the
     * game thread, and everything is written off it. Returns what to say now.
     */
    fun backUpWholeMap(): String {
        val target = backupTarget() ?: return Ui.text("skysmapexposer.edit.journeymap_has_no_map")
        val regions = JourneyMapFiles.regions(target.dimensionId, target.folder)
        val files = regions.map { (rx, rz) -> JourneyMapFiles.regionFile(target.folder, rx, rz).fileName.toString() }
        val held = heldPixels(target.folder.parent, target.dimensionId, files.zip(regions))
        return Backups.copyWholeMap(Backups.Origin(target.dimensionId, MapLayers.SURFACE, target.folder, Backups.server()), files, held, JourneyMapFiles::write)
    }

    /**
     * Puts copy [preview] back into JourneyMap's map: a region JourneyMap holds in memory is put back
     * there, as a download changes it, the rest as files; and the chunks the edit put in JourneyMap's
     * chunk cache are taken back out. What was done and a note, or why not.
     */
    fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? {
        val dimension = preview.target.dimensionId
        val folder = preview.target.folder
        // What JourneyMap holds of the regions is read here, on the game thread; the files are copied
        // aside and put back off it, and JourneyMap is told once they are in. Keyed by the copy's own
        // file name, as that is the name `current` is given below.
        val named = preview.regions.mapNotNull { entry ->
            val region = entry.removeSuffix(Backups.ABSENT)
            Backups.regionOf(region)?.let { region to it }
        }
        val holding = heldPixels(folder.parent, dimension, named, preview.target.layer)
        val current = { from: Path, into: Path, region: String ->
            val pixels = holding[region]
            if (pixels == null) {
                Backups.copyAside(from, into, region)
            } else {
                Files.createDirectories(into)
                JourneyMapFiles.write(into.resolve(region), pixels)
            }
        }
        val root = Backups.backupRoot()
        val since = System.currentTimeMillis()
        val told = preview.started
        // Noted from the first region on, as the game may close before JourneyMap has let go of its old pictures.
        preview.started = { before ->
            told?.invoke(before)
            root?.let { noteFor(it, preview, before, preview.regions, since).write() }
        }
        return Backups.putBackInBackground(preview, current = current, after = { afterRestore(preview, it, root, since) }, done = done)
    }

    /**
     * Client thread: the pixels JourneyMap holds in memory of [regions] of [dimension], whose folders
     * are in [dimensionFolder], by the file name each region is paired with. Regions it does not hold
     * are left out.
     */
    private fun heldPixels(dimensionFolder: Path, dimension: String, regions: List<Pair<String, Pair<Int, Int>>>, layer: Int = MapLayers.SURFACE): Map<String, IntArray> {
        // What it let go of but did not save yet is in neither its memory nor the file.
        JourneyMapFiles.saveLetGo()
        val held = HashMap<String, IntArray>()
        for ((name, region) in regions) {
            val (rx, rz) = region
            if (!JourneyMapFiles.held(dimensionFolder, rx, rz)) continue
            val holder = JourneyMapFiles.heldLayer(dimensionFolder, dimension, layer, rx, rz) ?: continue
            // A copy of the pixels, as JourneyMap keeps drawing into its own while the files are written.
            JourneyMapFiles.pixelsOf(holder)?.let { held[name] = it.copyOf() }
        }
        return held
    }

    /**
     * Client thread: the regions a restore put back seen to, off it; the note for the player, if any. All by the
     * folders the copy came from: a network can have several worlds with the same dimensions, and the one you
     * are in now may be another ([JourneyMapFiles.isShown]).
     */
    private fun afterRestore(preview: Backups.Preview, restored: Backups.Restored, root: Path?, since: Long): String? {
        val dimension = preview.target.dimensionId
        val folder = preview.target.folder
        val layer = preview.target.layer
        return try {
            val shown = JourneyMapFiles.isShown(dimension, layer, folder)
            // Those JourneyMap has open and would not take another picture of.
            val stuck = restored.regions.filter { (rx, rz) -> JourneyMapFiles.heldLayer(folder.parent, dimension, layer, rx, rz)?.let(JourneyMapFiles::canReplace) == false }.toSet()
            if (shown) for ((rx, rz) in restored.regions) tell(preview.target, rx, rz)
            // Nothing of a cave layer goes in its chunk cache, and the biomes kept for one are the server's own.
            val isDay = layer == MapLayers.SURFACE
            val place = if (isDay) JourneyMapCacheFiles.placeOf(dimension, folder.parent) else null
            if (restored.regions.isNotEmpty()) {
                val before = preview.batch.resolveSibling(restored.before)
                val byRegion = preview.regions.associateBy { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) }
                val entries = restored.regions.filter { it !in stuck }.mapNotNull(byRegion::get)
                // Its files must never have two writers: no edit starts until this is done ([begin]).
                Backups.withdrawing = true
                val biomes = if (isDay) JourneyMapImportedBiomes.folder(dimension) else null
                val noted = noteFor(root ?: before.parent, preview, restored.before, entries, since)
                // You left, or a network moved you to another server, while its files were still going back.
                val gone = left || root != Backups.backupRoot()
                if (gone) lookAfter(noted)
                else {
                    settling = noted
                    Log.guarded("Could not note an undo") { noted.write() }
                }
                val here = { settling === noted }
                background("SkysMapExposer JourneyMap restore") {
                    try {
                        settle(preview.target, preview.batch, before, entries, rounds = 1, here)
                        // Its chunk cache made to match too: the chunks the edit put in taken back, and those
                        // it took out put back, in the regions that were put back.
                        if (place != null) restoreCache(place, preview, before, restored.regions)
                        Log.guarded("Could not take guessed biomes back out") {
                            biomes?.let {
                                // Kept with the copy of before, for a redo.
                                JourneyMapImportedBiomes.copyInto(before, it, restored.guessesGone)
                                JourneyMapImportedBiomes.remove(it, restored.guessesGone)
                                JourneyMapImportedBiomes.putBack(preview.batch, it, restored.guessesBack)
                            }
                        }
                        val wrong = settle(preview.target, preview.batch, before, entries, SETTLE_ROUNDS, here)
                        // Else it is looked after for longer, with its note ([lookAfter]).
                        if (over(noted)) PutBackWatch.forget(noted.root)
                        if (wrong > 0) {
                            Log.warn("{} regions of JourneyMap's map did not stay as they were put back", wrong)
                            Ui.notice(Ui.text("skysmapexposer.edit.did_not_stay_journeymap"))
                        }
                    } finally {
                        Backups.withdrawing = finishing
                    }
                }
            }
            if (stuck.isNotEmpty()) Ui.text("skysmapexposer.edit.are_open_in_journeymap", stuck.size) else null
        } catch (e: Throwable) {
            Log.error("Could not tell JourneyMap about the restored regions of '${preview.name}'", e)
            Ui.text("skysmapexposer.edit.they_are_back_in")
        }
    }

    private fun restoreCache(place: JourneyMapCacheFiles.Place, preview: Backups.Preview, before: Path, regions: List<Pair<Int, Int>>) {
        val folder = preview.target.folder
        val changed = JourneyMapCacheWrites.restored(place, preview.batch, before, folder, regions)
        // After it, as it takes lamps out with the chunks: those of what was put back, for the night map.
        place.server?.let { JourneyMapLights.restore(it, place.dimension, preview.batch, before, regions) { rx, rz -> JourneyMapCacheWrites.emptyOn(folder, rx, rz) } }
        if (changed == null) {
            Log.warn("Restore: JourneyMap's chunk cache was still being written, so it was left as it was")
            Ui.notice(Ui.text("skysmapexposer.edit.other_maps_still_busy", preview.name))
        }
        val (taken, put) = changed ?: (0 to 0)
        if (taken > 0 || put > 0) Log.info("Restore: took {} chunks back out of JourneyMap's chunk cache and put {} back in", taken, put)
    }

    internal const val SETTLE_ROUNDS = 8
}
