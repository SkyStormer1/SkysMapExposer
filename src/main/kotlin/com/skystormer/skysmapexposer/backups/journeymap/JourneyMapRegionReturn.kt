package com.skystormer.skysmapexposer.backups.journeymap

import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.client.Minecraft
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Getting a region that was put back into JourneyMap's map to stay there: JourneyMap saves what it holds in memory
 * over the files ([settle]). Xaero's is `XaeroRegionReturn`. Restores start in [JourneyMapBackups.restore].
 */
internal object JourneyMapRegionReturn {

    /**
     * Sees that [entries] of [preview] stay put back. JourneyMap saves what it holds in memory over the files, some of
     * it a moment after it dropped it: what it holds is changed there, and a file it saved over put right again, always
     * from the copy and never from the map's own file. Looks up to [rounds] times, until nothing was wrong for
     * [QUIET_ROUNDS] in a row; how many were still wrong at the last look. Off the client thread.
     */
    fun settle(preview: Backups.Preview, before: Path, entries: List<String>, rounds: Int): Int {
        val target = preview.target
        var wrong = 0
        var quiet = 0
        for (round in 1..rounds) {
            wrong = 0
            var toSave = false
            // Not to be told while the game hangs or is closing: nothing is right then, and it is looked at again.
            val held = runCatching { onClient { JourneyMapFiles.heldRegions(target.folder.parent).keys } }.getOrNull()
            if (held == null) wrong = entries.size
            else for (entry in entries) {
                val region = entry.removeSuffix(Backups.ABSENT)
                val (rx, rz) = Backups.regionOf(region) ?: continue
                try {
                    val again = if (packXZ(rx, rz) in held) rightInMemory(preview, before, entry, rx, rz) else null
                    if (again == false) toSave = true
                    // Not held after all, or not its day picture: the file is all there is.
                    if (again ?: rightOnDisk(preview.batch, before, target.folder, entry)) continue
                    wrong++
                    Minecraft.getInstance().execute {
                        Log.guarded("Could not tell JourneyMap of a region put back once more") {
                            if (JourneyMapFiles.isShown(target.dimensionId, target.folder)) tell(target.dimensionId, target.folder, rx, rz)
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

    /** Whether what JourneyMap holds of the region of [entry] is as put back, made so if not; null if it holds no day picture of it. */
    private fun rightInMemory(preview: Backups.Preview, before: Path, entry: String, rx: Int, rz: Int): Boolean? {
        val folder = preview.target.folder
        val was = pictureOf(before, entry.removeSuffix(Backups.ABSENT)) ?: throw IOException("its copy of before can't be read")
        val copy = pictureOf(preview.batch, entry.removeSuffix(Backups.ABSENT)) ?: throw IOException("its copy can't be read")
        return onClient {
            val holder = JourneyMapFiles.heldDay(folder.parent, preview.target.dimensionId, rx, rz) ?: return@onClient null
            val now = JourneyMapFiles.pixelsOf(holder) ?: return@onClient null
            val right = JourneyMapFiles.mergeSince(now, was, copy)
            if (right.contentEquals(now)) return@onClient true
            if (!JourneyMapFiles.replaceHeld(holder, right)) throw IOException("JourneyMap would not take it")
            false
        }
    }

    /**
     * Whether the file of [entry] in [folder] is as its copy in [batch], put right if not: only what is still as it was
     * [before] the restore goes back, so what you explored since stays.
     */
    internal fun rightOnDisk(batch: Path, before: Path, folder: Path, entry: String): Boolean {
        if (Backups.isPutBack(batch, folder, entry)) return true
        val region = entry.removeSuffix(Backups.ABSENT)
        val file = folder.resolve(region)
        // Gone, or not a picture: nothing can be told of it, so it is left alone.
        if (Files.notExists(file)) return true
        val now = JourneyMapFiles.read(file) ?: return true
        val was = pictureOf(before, region) ?: throw IOException("its copy of before can't be read")
        val copy = pictureOf(batch, region) ?: throw IOException("its copy can't be read")
        if (now.contentEquals(was) && !was.contentEquals(copy)) {
            Backups.putBackFile(batch, folder, entry)
            return false
        }
        val right = JourneyMapFiles.mergeSince(now, was, copy)
        if (right.contentEquals(now)) return true
        JourneyMapFiles.write(file, right)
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

    /** Client thread: JourneyMap told that region ([rx], [rz]) of the world it shows is changed. */
    fun tell(dimension: String, folder: Path, rx: Int, rz: Int) {
        if (!JourneyMapFiles.held(folder.parent, rx, rz)) JourneyMapFiles.written(dimension, folder, rx, rz, exists = Files.exists(JourneyMapFiles.regionFile(folder, rx, rz)))
        JourneyMapTerrain.changed(dimension, rx, rz)
    }

    const val SETTLE_ROUNDS = 8
    private const val QUIET_ROUNDS = 3
    private const val LOOK_EVERY_MS = 700L
}
