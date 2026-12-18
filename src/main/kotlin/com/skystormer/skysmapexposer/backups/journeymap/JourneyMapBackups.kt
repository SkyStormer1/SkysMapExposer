package com.skystormer.skysmapexposer.backups.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapEdits
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Ui
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime

/**
 * Copies of JourneyMap's map, made and put back the same way as Xaero's ([Backups]): a whole-map
 * copy, and restores, undo and redo. Files are copied off the game thread; what JourneyMap holds
 * in memory is read and told on it. Nothing here runs while an edit ([JourneyMapEdits]) does.
 */
object JourneyMapBackups {

    /** The map JourneyMap shows ([JourneyMapEdits.shown]), where a copy that does not say where it came from goes. */
    fun backupTarget(): Backups.Target? {
        val dimension = JourneyMapEdits.shown() ?: return null
        return Backups.Target(dimension, MapLayers.SURFACE, JourneyMapFiles.dayFolder(dimension) ?: return null)
    }

    /**
     * Copies a region of JourneyMap's map as it is now: the picture JourneyMap holds in memory, which
     * may be newer than its file, else the file.
     */

    /** Copies JourneyMap's whole day map of the dimension you are in (`/mapexposer backup`). What to say. */
    /**
     * Copies JourneyMap's map of the dimension you are in, as Xaero's is copied: the regions
     * JourneyMap holds are read from its memory here, on the game thread, and everything is written
     * off it. [done] is told the outcome; returns what to say now.
     */
    fun backUpWholeMap(done: (String) -> Unit): String {
        if (JourneyMapEdits.running || JourneyMapEdits.withdrawing || Backups.restoring || Backups.copying) return Ui.text("skysmapexposer.edit.wait_for_what_being")
        val target = backupTarget() ?: return Ui.text("skysmapexposer.edit.journeymap_has_no_map")
        val root = Backups.backupRoot() ?: return Ui.text("skysmapexposer.edit.no_copies_folder")
        val name = LocalDateTime.now().format(Backups.STAMP) + "-full-" + SafeFiles.name(Backups.label(Ui.dimensionName(target.dimensionId) ?: target.dimensionId, MapLayers.SURFACE))
        val regions = Backups.regionsIn(target.folder)
        val held = HashMap<String, IntArray>()
        for ((rx, rz) in regions) {
            if (!JourneyMapFiles.held(target.folder.parent, rx, rz)) continue
            val holder = JourneyMapFiles.heldDay(target.folder.parent, target.dimensionId, rx, rz) ?: continue
            // A copy of the pixels, as JourneyMap keeps drawing into its own while the files are written.
            JourneyMapFiles.pixelsOf(holder)?.let { held[JourneyMapFiles.regionFile(target.folder, rx, rz).fileName.toString()] = it.copyOf() }
        }
        val files = regions.map { (rx, rz) -> JourneyMapFiles.regionFile(target.folder, rx, rz).fileName.toString() }
        val origin = Backups.Origin(target.dimensionId, MapLayers.SURFACE, target.folder, Backups.server())
        Backups.copyInBackground(target.folder, root.resolve(name), files, origin, held, JourneyMapFiles::write) { copied, error ->
            done(error ?: Ui.text("skysmapexposer.edit.copied_regions_journeymaps_map", copied, Ui.dimensionName(target.dimensionId) ?: target.dimensionId, name))
        }
        return Ui.text("skysmapexposer.edit.copying_regions_journeymaps_map", files.size)
    }

    /**
     * Puts copy [preview] back into JourneyMap's map: a region JourneyMap holds in memory is put back
     * there, as a download changes it, the rest as files; and the chunks the edit put in JourneyMap's
     * chunk cache are taken back out. What was done and a note, or why not.
     */
    fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? {
        if (JourneyMapEdits.running || JourneyMapEdits.withdrawing || Backups.restoring || Backups.copying) return Ui.text("skysmapexposer.edit.wait_for_what_being")
        val root = Backups.backupRoot() ?: return Ui.text("skysmapexposer.edit.no_copies_folder")
        val dimension = preview.target.dimensionId
        val folder = preview.target.folder
        // What JourneyMap holds of the regions is read here, on the game thread; the files are copied
        // aside and put back off it, and JourneyMap is told once they are in.
        val holding = HashMap<String, IntArray>()
        for (entry in preview.regions) {
            val region = entry.removeSuffix(Backups.ABSENT)
            val (rx, rz) = Backups.regionOf(region) ?: continue
            if (!JourneyMapFiles.held(folder.parent, rx, rz)) continue
            val holder = JourneyMapFiles.heldDay(folder.parent, dimension, rx, rz) ?: continue
            JourneyMapFiles.pixelsOf(holder)?.let { holding[region] = it.copyOf() }
        }
        val current = { from: Path, into: Path, region: String ->
            val pixels = holding[region]
            if (pixels == null) {
                Backups.copyAside(from, into, region)
            } else {
                Files.createDirectories(into)
                JourneyMapFiles.write(into.resolve(region), pixels)
            }
        }
        Backups.putBackInBackground(root, preview, Backups.server(), current) { restored, error ->
            if (restored == null) {
                Log.error("Could not put the copy '${preview.name}' back", error ?: IllegalStateException("no reason given"))
                done(null, Ui.text("skysmapexposer.edit.could_not_put_back", error?.message ?: error?.javaClass?.simpleName))
            } else {
                done(restored, afterRestore(preview, restored))
            }
        }
        return null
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
            // The chunks the edit put in JourneyMap's chunk cache, taken back too, off the client thread.
            val ledger = JourneyMapCacheWrites.ledgerIn(preview.batch)
            if (Files.isRegularFile(ledger)) {
                // Its files must never have two writers: no edit starts until this is done ([begin]).
                JourneyMapEdits.withdrawing = true
                background("SkysMapExposer JourneyMap cache restore") {
                    try {
                        val taken = JourneyMapCacheWrites.withdraw(dimension, ledger)
                        if (taken > 0) Log.info("Restore: took {} chunks back out of JourneyMap's chunk cache", taken)
                    } finally {
                        JourneyMapEdits.withdrawing = false
                    }
                }
            }
            Log.info("Put back {} regions of {} into JourneyMap's {}; what was there is in {}", restored.regions.size, preview.name, preview.target.folder, restored.before)
            if (held > 0) Ui.text("skysmapexposer.edit.are_open_in_journeymap", held) else null
        } catch (e: Throwable) {
            Log.error("Could not tell JourneyMap about the restored regions of '${preview.name}'", e)
            Ui.text("skysmapexposer.edit.they_are_back_in")
        }
    }
}
