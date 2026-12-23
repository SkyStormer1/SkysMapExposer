package com.skystormer.skysmapexposer.backups.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLights
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapEdits
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.Ui
import java.nio.file.Files
import java.nio.file.Path

/**
 * Copies of JourneyMap's map, made and put back the same way as Xaero's ([Backups]): a whole-map
 * copy, and restores, undo and redo. Files are copied off the game thread; what JourneyMap holds
 * in memory is read and told on it. Nothing here runs while an edit ([JourneyMapEdits]) does.
 */
object JourneyMapBackups {

    /** The map JourneyMap shows ([JourneyMapAdapter.shownDimension]), where a copy that does not say where it came from goes. */
    fun backupTarget(): Backups.Target? {
        val dimension = JourneyMapAdapter.shownDimension() ?: return null
        return Backups.Target(dimension, MapLayers.SURFACE, JourneyMapFiles.dayFolder(dimension) ?: return null)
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
        val holding = heldPixels(folder.parent, dimension, named)
        val current = { from: Path, into: Path, region: String ->
            val pixels = holding[region]
            if (pixels == null) {
                Backups.copyAside(from, into, region)
            } else {
                Files.createDirectories(into)
                JourneyMapFiles.write(into.resolve(region), pixels)
            }
        }
        return Backups.putBackInBackground(preview, current = current, after = { afterRestore(preview, it) }, done = done)
    }

    /**
     * Client thread: the pixels JourneyMap holds in memory of [regions] of [dimension], whose folders
     * are in [dimensionFolder], by the file name each region is paired with. Regions it does not hold
     * are left out.
     */
    private fun heldPixels(dimensionFolder: Path, dimension: String, regions: List<Pair<String, Pair<Int, Int>>>): Map<String, IntArray> {
        val held = HashMap<String, IntArray>()
        for ((name, region) in regions) {
            val (rx, rz) = region
            if (!JourneyMapFiles.held(dimensionFolder, rx, rz)) continue
            val holder = JourneyMapFiles.heldDay(dimensionFolder, dimension, rx, rz) ?: continue
            // A copy of the pixels, as JourneyMap keeps drawing into its own while the files are written.
            JourneyMapFiles.pixelsOf(holder)?.let { held[name] = it.copyOf() }
        }
        return held
    }

    /** Client thread: JourneyMap told about the regions a restore put back; the note for the player, if any. */
    private fun afterRestore(preview: Backups.Preview, restored: Backups.Restored): String? {
        val dimension = preview.target.dimensionId
        val folder = preview.target.folder
        var held = 0
        return try {
            for ((rx, rz) in restored.regions) {
                val file = JourneyMapFiles.regionFile(folder, rx, rz)
                val holder = if (JourneyMapFiles.held(folder.parent, rx, rz)) JourneyMapFiles.heldDay(folder.parent, dimension, rx, rz) else null
                if (holder != null) {
                    // Held with its day picture: what JourneyMap holds would be saved over the file.
                    val pixels = if (Files.exists(file)) JourneyMapFiles.read(file) else IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION)
                    if (pixels == null || !JourneyMapFiles.replaceHeld(holder, pixels)) held++
                } else {
                    JourneyMapFiles.written(dimension, folder, rx, rz, exists = Files.exists(file))
                }
                JourneyMapTerrain.changed(dimension, rx, rz)
            }
            // Its chunk cache made to match too, off the client thread: the chunks the edit put in taken back,
            // and those it took out put back, in the regions that were put back.
            val place = JourneyMapCacheWrites.placeOf(dimension)
            if (place != null && restored.regions.isNotEmpty()) {
                // Its files must never have two writers: no edit starts until this is done ([begin]).
                Backups.withdrawing = true
                background("SkysMapExposer JourneyMap cache restore") {
                    try {
                        val before = preview.batch.resolveSibling(restored.before)
                        val changed = JourneyMapCacheWrites.restored(place, preview.batch, before, folder, restored.regions)
                        // After it, as it takes lamps out with the chunks: those of what was put back, for the night map.
                        place.server?.let { JourneyMapLights.restore(it, dimension, preview.batch, before, restored.regions) { rx, rz -> JourneyMapCacheWrites.emptyOn(folder, rx, rz) } }
                        if (changed == null) {
                            Log.warn("Restore: JourneyMap's chunk cache was still being written, so it was left as it was")
                            Ui.notice(Ui.text("skysmapexposer.edit.other_maps_still_busy", preview.name))
                        }
                        val (taken, put) = changed ?: (0 to 0)
                        if (taken > 0 || put > 0) Log.info("Restore: took {} chunks back out of JourneyMap's chunk cache and put {} back in", taken, put)
                    } finally {
                        Backups.withdrawing = false
                    }
                }
            }
            if (held > 0) Ui.text("skysmapexposer.edit.are_open_in_journeymap", held) else null
        } catch (e: Throwable) {
            Log.error("Could not tell JourneyMap about the restored regions of '${preview.name}'", e)
            Ui.text("skysmapexposer.edit.they_are_back_in")
        }
    }
}
