package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.Log
import java.nio.file.Path
import java.util.concurrent.Executor

/**
 * Regions Xaero has a file for but cannot show: damaged, from another Xaero version, or given up
 * on while loading. Where Xaero has no region open the overlay dates a chunk by its region file, so
 * such a region would stay black rather than being covered by BlueMap. A region on screen close up
 * that Xaero has tried to open, but has neither loaded nor any cached picture of to draw, for
 * [GIVE_UP_MS] counts as a gap, like a region Xaero never mapped, until its file changes. A region
 * Xaero has not tried yet is left alone, so nothing flashes over regions that are only loading.
 *
 * Only draws: nothing here writes to Xaero's files. Each region is logged once, so a damaged file
 * can be found and put back from a backup. Kept on disk, as Xaero only answers while zoomed in.
 * Client thread only.
 */
class XaeroUnshowableRegions(file: Path?, io: Executor) {

    /** What Xaero has of a region on screen. */
    enum class Seen {
        /** No region object: not tried yet. */
        NOTHING,
        /** Loaded, or drawn from Xaero's cached picture of it. */
        SHOWN,
        /** Tried, but neither loaded nor any picture of it to draw: loading, failed, or let go. */
        NOT_SHOWN,
    }

    private class Watch(val fileMinute: Int, val since: Long, var lastSeen: Long)

    private val watching = HashMap<String, Watch>()

    /** Region to the minute of the file Xaero could not show. */
    private val regions = RegionMinutes(file, io)

    val count: Int get() = regions.size

    /**
     * What Xaero has of region ([x], [z]) of [folder], whose file was last written at
     * [fileMinute] (0: no file), seen on screen close up at [now].
     */
    fun observe(folder: Path, x: Int, z: Int, fileMinute: Int, seen: Seen, now: Long) {
        val key = RegionMinutes.key(folder, x, z)
        if (fileMinute == 0) {
            watching.remove(key)
            regions.remove(key)
            return
        }
        regions[key]?.let { if (it != fileMinute) regions.remove(key) } // the file changed: ask again
        when (seen) {
            Seen.NOTHING -> watching.remove(key)
            Seen.SHOWN -> {
                watching.remove(key)
                regions.remove(key)
            }
            Seen.NOT_SHOWN -> {
                if (regions[key] != null) return
                val watch = watching[key]
                if (watch == null || watch.fileMinute != fileMinute || now - watch.lastSeen > CONTINUOUS_MS) {
                    watching[key] = Watch(fileMinute, now, now)
                    return
                }
                watch.lastSeen = now
                if (now - watch.since < GIVE_UP_MS) return
                watching.remove(key)
                regions[key] = fileMinute
                Log.warn("Xaero can't show region {}_{} of {} (its file is there); BlueMap covers it. Putting it back from a backup may fix it", x, z, folder)
            }
        }
    }

    /** Whether BlueMap covers region ([x], [z]) of [folder], whose file was last written at [fileMinute]. */
    fun covers(folder: Path, x: Int, z: Int, fileMinute: Int): Boolean {
        if (regions.size == 0) return false
        return regions[RegionMinutes.key(folder, x, z)] == fileMinute
    }

    fun save() = regions.save()

    companion object {
        const val GIVE_UP_MS = 30_000L
        /** Away from the screen longer than this, and the wait starts again. */
        const val CONTINUOUS_MS = 5_000L
    }
}
