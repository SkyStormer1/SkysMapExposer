package com.skystormer.skysmapexposer.backups.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLights
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapEdits
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.client.Minecraft
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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

    private fun noteFor(root: Path, preview: Backups.Preview, before: String, entries: List<String>, since: Long) =
        PutBackWatch(root, preview.target, preview.batch, entries, since, System.currentTimeMillis() + PutBackWatch.LAST_SAVE_MS, root.resolve(before))

    // ---- leaving during one ----

    /** What was put back last, until JourneyMap has it all. */
    @Volatile private var settling: PutBackWatch? = null

    /** The one you left during, looked after while the game runs. */
    private var watch: PutBackWatch? = null

    /** Between leaving a server and joining the next. */
    private var left = false

    /** You left the world being put back in: JourneyMap saves what it still held as it goes, so its files are looked after until that is over ([PutBackWatch]). */
    @Synchronized
    private fun lookAfter(watch: PutBackWatch) {
        settling = null
        this.watch = watch
        // Here, not on its thread: closing the game as you leave would not wait for that.
        Log.guarded("Could not note an undo you left during") { watch.write() }
        start(watch)
    }

    /** Only what is still as it was before the undo is put back, so what you explored since stays. */
    private fun start(watch: PutBackWatch): Thread {
        val before = checkNotNull(watch.before)
        return watch.start({ rightOnDisk(watch.batch, before, watch.target.folder, it, change = false) }) { rightOnDisk(watch.batch, before, watch.target.folder, it) }
    }

    /** Leaving the server. Client thread. */
    fun leave() {
        left = true
        settling?.let { lookAfter(it.asYouLeave()) }
    }

    /**
     * Joined a server: an undo of this one's that you left during, or the game closed on, is seen to its end before anything
     * else is written. Its files are put right first, which is waited for a moment, as JourneyMap opens them right after.
     */
    fun join() {
        left = false
        val root = Backups.backupRoot() ?: return
        // Moved here by a network, without leaving.
        settling?.takeIf { it.root != root }?.let { lookAfter(it.asYouLeave()) }
        // Still going back, or being seen to: that goes on.
        if (settling != null || Backups.restoring) return
        val going = watch?.takeIf { it.root == root && !it.over }
        val watch = going ?: PutBackWatch.read(root, ".png", home())?.takeIf { it.before != null } ?: return
        this.watch = watch
        watch.cameBack()
        if (going == null) start(watch)
        finishing = true
        Backups.withdrawing = true
        val until = System.currentTimeMillis() + JOIN_WAIT_MS
        while (!watch.looked && !watch.over && System.currentTimeMillis() < until) Thread.sleep(10)
        background("SkysMapExposer JourneyMap undo") {
            try {
                while (!watch.looked && !watch.over) Thread.sleep(50)
                watch.stop()
                while (!watch.over) Thread.sleep(50)
                // JourneyMap may have opened these before they were right.
                val wrong = settle(watch.target, watch.batch, checkNotNull(watch.before), watch.toReread(), SETTLE_ROUNDS) { this.watch === watch && !left }
                if (watch.gaveUp || wrong > 0) Ui.notice(Ui.text("skysmapexposer.edit.did_not_stay_journeymap"))
            } finally {
                finishing = false
                Backups.withdrawing = false
            }
        }
    }

    /** What you left during is being finished ([join]): nothing else is written meanwhile. */
    @Volatile private var finishing = false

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
            val place = if (isDay) JourneyMapCacheWrites.placeOf(dimension, folder.parent) else null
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

    /** Whether [noted] was seen to its end with you there. Not if you left meanwhile: then it is [lookAfter]'s. */
    @Synchronized
    private fun over(noted: PutBackWatch): Boolean = (settling === noted).also { if (it) settling = null }

    /** Client thread: JourneyMap told that region ([rx], [rz]) of the world it shows is changed. */
    private fun tell(target: Backups.Target, rx: Int, rz: Int) {
        val folder = target.folder
        if (JourneyMapFiles.heldLayer(folder.parent, target.dimensionId, target.layer, rx, rz) == null) {
            JourneyMapFiles.written(target.dimensionId, folder, rx, rz, exists = Files.exists(JourneyMapFiles.regionFile(folder, rx, rz)), target.layer)
        }
        JourneyMapTerrain.changed(target.dimensionId, rx, rz)
    }

    private fun restoreCache(place: JourneyMapCacheWrites.Place, preview: Backups.Preview, before: Path, regions: List<Pair<Int, Int>>) {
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

    /**
     * Sees that [entries] of [batch] stay put back in [target]. JourneyMap saves what it holds in memory over the files, some of
     * it a moment after it dropped it: what it holds is changed there, and a file it saved over put right again, always
     * from the copy and never from the map's own file. Looks up to [rounds] times, until nothing was wrong for
     * [QUIET_ROUNDS] in a row, or it is not to go on ([goesOn]); how many were still wrong at the last look. Off the client thread.
     */
    private fun settle(target: Backups.Target, batch: Path, before: Path, entries: List<String>, rounds: Int, goesOn: () -> Boolean): Int {
        if (entries.isEmpty()) return 0
        var wrong = 0
        var quiet = 0
        for (round in 1..rounds) {
            if (!goesOn()) return 0
            wrong = 0
            var toSave = false
            // Not to be told while the game hangs or is closing: nothing is right then, and it is looked at again.
            val held = runCatching { onClient { JourneyMapFiles.heldRegions(target.folder.parent).keys } }.getOrNull()
            if (held == null) wrong = entries.size
            else for (entry in entries) {
                val region = entry.removeSuffix(Backups.ABSENT)
                val (rx, rz) = Backups.regionOf(region) ?: continue
                try {
                    val again = if (packXZ(rx, rz) in held) rightInMemory(target, batch, before, entry, rx, rz) else null
                    if (again == false) toSave = true
                    // Not held after all, or not its day picture: the file is all there is.
                    if (again ?: rightOnDisk(batch, before, target.folder, entry)) continue
                    wrong++
                    Minecraft.getInstance().execute {
                        Log.guarded("Could not tell JourneyMap of a region put back once more") {
                            if (JourneyMapFiles.isShown(target.dimensionId, target.layer, target.folder)) tell(target, rx, rz)
                        }
                    }
                } catch (e: Exception) {
                    wrong++
                    Log.warn("Could not put region {} back into JourneyMap's map yet: {}", region, e.toString())
                }
            }
            // The old picture may be in its file by now.
            if (toSave) Minecraft.getInstance().execute { Log.guarded("Could not have JourneyMap save what was put back") { JourneyMapFiles.saveHeld() } }
            quiet = if (wrong == 0) quiet + 1 else 0
            if (quiet >= QUIET_ROUNDS) break
            if (round < rounds) Thread.sleep(LOOK_EVERY_MS)
        }
        return wrong
    }

    /** Whether what JourneyMap holds of the region of [entry] is as put back, made so if not; null if it holds no picture of it on that layer. */
    private fun rightInMemory(target: Backups.Target, batch: Path, before: Path, entry: String, rx: Int, rz: Int): Boolean? {
        val folder = target.folder
        val was = pictureOf(before, entry.removeSuffix(Backups.ABSENT)) ?: throw IOException("its copy of before can't be read")
        val copy = pictureOf(batch, entry.removeSuffix(Backups.ABSENT)) ?: throw IOException("its copy can't be read")
        return onClient {
            val holder = JourneyMapFiles.heldToChange(folder.parent, target.dimensionId, target.layer, rx, rz) ?: return@onClient null
            val now = JourneyMapFiles.pixelsOf(holder) ?: return@onClient null
            val right = JourneyMapFiles.mergeSince(now, was, copy)
            if (right.contentEquals(now)) return@onClient true
            if (!JourneyMapFiles.replaceHeld(holder, right)) throw IOException("JourneyMap would not take it")
            false
        }
    }

    /**
     * Whether the file of [entry] in [folder] is as its copy in [batch], put right if not (and if it may [change] it): only what is still
     * as it was [before] the restore goes back, so what you explored since stays.
     */
    internal fun rightOnDisk(batch: Path, before: Path, folder: Path, entry: String, change: Boolean = true): Boolean {
        if (Backups.isPutBack(batch, folder, entry)) return true
        val region = entry.removeSuffix(Backups.ABSENT)
        val file = folder.resolve(region)
        // Gone, or not a picture: nothing can be told of it, so it is left alone.
        if (Files.notExists(file)) return true
        val now = JourneyMapFiles.read(file) ?: return true
        val was = pictureOf(before, region) ?: throw IOException("its copy of before can't be read")
        val copy = pictureOf(batch, region) ?: throw IOException("its copy can't be read")
        if (now.contentEquals(was) && !was.contentEquals(copy)) {
            if (change) Backups.putBackFile(batch, folder, entry)
            return false
        }
        val right = JourneyMapFiles.mergeSince(now, was, copy)
        if (right.contentEquals(now)) return true
        if (change) JourneyMapFiles.write(file, right)
        return false
    }

    /** The picture of [region] in folder of copies [copies], blank for one that had no file; null if it can't be read. */
    private fun pictureOf(copies: Path, region: String): IntArray? =
        if (Backups.hasFirstCopy(copies, region)) JourneyMapFiles.read(copies.resolve(region)) else null

    /** What [get] gives on the client thread, waited for; what it throws is thrown here. */
    private fun <V> onClient(get: () -> V): V {
        val answer = CompletableFuture<Result<V>>()
        Minecraft.getInstance().execute { answer.complete(runCatching(get)) }
        return answer.get(10, TimeUnit.SECONDS).getOrThrow()
    }

    private const val SETTLE_ROUNDS = 8
    private const val QUIET_ROUNDS = 3
    private const val LOOK_EVERY_MS = 700L
    private const val JOIN_WAIT_MS = 1_000L
}
