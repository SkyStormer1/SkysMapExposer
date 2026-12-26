package com.skystormer.skysmapexposer.backups.journeymap

import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.client.Minecraft
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapBackups.SETTLE_ROUNDS

/**
 * Getting a region that was put back into JourneyMap's map to stay there: JourneyMap saves what it holds in memory
 * over the files ([settle]), also as you leave ([PutBackWatch]). Xaero's is `XaeroRegionReturn`. Restores start in
 * [JourneyMapBackups.restore].
 */
internal object JourneyMapRegionReturn {

    internal fun noteFor(root: Path, preview: Backups.Preview, before: String, entries: List<String>, since: Long) =
        PutBackWatch(root, preview.target, preview.batch, entries, since, System.currentTimeMillis() + PutBackWatch.LAST_SAVE_MS, root.resolve(before), restDone = preview.target.layer != MapLayers.SURFACE)

    /** [noted]'s chunk cache, lamps and biomes are right too ([JourneyMapBackups.matchRest]), also for the one it became as you left. */
    @Synchronized
    internal fun restIsDone(noted: PutBackWatch) {
        noted.restDone = true
        if (settling === noted) Log.guarded("Could not note an undo") { noted.write() }
        val since = watch?.takeIf { it.root == noted.root && it.batch == noted.batch && !it.restDone } ?: return
        since.restDone = true
        if (since.over) PutBackWatch.forget(since.root) else Log.guarded("Could not note an undo you left during") { since.write() }
    }

    /** What was put back last, until JourneyMap has it all. */
    @Volatile internal var settling: PutBackWatch? = null

    /** The one you left during, looked after while the game runs. */
    private var watch: PutBackWatch? = null

    /** Between leaving a server and joining the next. */
    internal var left = false

    /** You left the world being put back in: JourneyMap saves what it still held as it goes, so its files are looked after until that is over ([PutBackWatch]). */
    @Synchronized
    internal fun lookAfter(watch: PutBackWatch) {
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
        val watch = going ?: PutBackWatch.read(root, ".png", JourneyMapBackups.home())?.takeIf { it.before != null } ?: return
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
                // Its land is back, but you left before what goes with it was.
                if (!watch.restDone && !left && JourneyMapBackups.matchRest(watch) && watch.over) PutBackWatch.forget(watch.root)
                if (watch.gaveUp || wrong > 0) Ui.notice(Ui.text("skysmapexposer.edit.did_not_stay_journeymap"))
            } finally {
                finishing = false
                Backups.withdrawing = false
            }
        }
    }

    /** What you left during is being finished ([join]): nothing else is written meanwhile. */
    @Volatile internal var finishing = false

    /** Whether [noted] was seen to its end with you there. Not if you left meanwhile: then it is [lookAfter]'s. */
    @Synchronized
    internal fun over(noted: PutBackWatch): Boolean = (settling === noted).also { if (it) settling = null }

    /** Client thread: JourneyMap told that region ([rx], [rz]) of the world it shows is changed. */
    internal fun tell(target: Backups.Target, rx: Int, rz: Int) {
        val folder = target.folder
        if (JourneyMapFiles.heldLayer(folder.parent, target.dimensionId, target.layer, rx, rz) == null) {
            JourneyMapFiles.written(target.dimensionId, folder, rx, rz, exists = Files.exists(JourneyMapFiles.regionFile(folder, rx, rz)), target.layer)
        }
        JourneyMapTerrain.changed(target.dimensionId, rx, rz)
    }

    /**
     * Sees that [entries] of [batch] stay put back in [target]. JourneyMap saves what it holds in memory over the files, some of
     * it a moment after it dropped it: what it holds is changed there, and a file it saved over put right again, always
     * from the copy and never from the map's own file. Looks up to [rounds] times, until nothing was wrong for
     * [QUIET_ROUNDS] in a row, or it is not to go on ([goesOn]); how many were still wrong at the last look. Off the client thread.
     */
    internal fun settle(target: Backups.Target, batch: Path, before: Path, entries: List<String>, rounds: Int, goesOn: () -> Boolean): Int {
        if (entries.isEmpty()) return 0
        var wrong = 0
        var quiet = 0
        // Those JourneyMap has held as put back, once at least.
        val taken = HashSet<String>()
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
                    val again = if (packXZ(rx, rz) in held) rightInMemory(target, batch, before, entry, rx, rz, leaveLoaded = round > OWN_ROUNDS && entry in taken) else null
                    if (again != null) taken += entry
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

    /**
     * Whether what JourneyMap holds of the region of [entry] is as put back, made so if not; null if it holds no picture of it
     * on that layer. With [leaveLoaded] the chunks around you are as they should be: JourneyMap took them once, and goes on drawing those itself.
     */
    private fun rightInMemory(target: Backups.Target, batch: Path, before: Path, entry: String, rx: Int, rz: Int, leaveLoaded: Boolean): Boolean? {
        val folder = target.folder
        val was = pictureOf(before, entry.removeSuffix(Backups.ABSENT)) ?: throw IOException("its copy of before can't be read")
        val copy = pictureOf(batch, entry.removeSuffix(Backups.ABSENT)) ?: throw IOException("its copy can't be read")
        return onClient {
            val holder = JourneyMapFiles.heldToChange(folder.parent, target.dimensionId, target.layer, rx, rz) ?: return@onClient null
            val now = JourneyMapFiles.pixelsOf(holder) ?: return@onClient null
            val right = JourneyMapFiles.mergeSince(now, was, copy)
            if (right.contentEquals(now)) return@onClient true
            if (leaveLoaded && isLoaded(target, rx, rz, JourneyMapFiles.differIn(now, right))) return@onClient true
            if (!JourneyMapFiles.replaceHeld(holder, right)) throw IOException("JourneyMap would not take it")
            false
        }
    }

    /** Whether the game has all of [chunks] of region ([rx], [rz]) from the server now, and JourneyMap draws them into the map of [target]. Client thread. */
    private fun isLoaded(target: Backups.Target, rx: Int, rz: Int, chunks: java.util.BitSet): Boolean {
        val level = Minecraft.getInstance().level ?: return false
        if (MapExposerClient.dimensionOf(level) != target.dimensionId || !JourneyMapFiles.isShown(target.dimensionId, target.layer, target.folder)) return false
        return chunks.stream().allMatch { MapExposerClient.hasServersChunk(level, InRegion.x(rx, it), InRegion.z(rz, it)) }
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
    internal fun <V> onClient(get: () -> V): V {
        val answer = CompletableFuture<Result<V>>()
        Minecraft.getInstance().execute { answer.complete(runCatching(get)) }
        return answer.get(10, TimeUnit.SECONDS).getOrThrow()
    }

    /** For so many looks at first the chunks around you are put right too: JourneyMap may draw over them only once. */
    private const val OWN_ROUNDS = 3

    private const val QUIET_ROUNDS = 3
    private const val LOOK_EVERY_MS = 700L
    private const val JOIN_WAIT_MS = 1_000L
}
