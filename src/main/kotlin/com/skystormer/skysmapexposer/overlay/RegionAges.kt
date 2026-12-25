package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.packXZ
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * The last-modified date of each region file in a map folder: Xaero's, or JourneyMap's pictures
 * ([names]), each map layer's folder apart.
 *
 * This dates map data that the map recorded before this mod was installed, which [VisitLog] cannot
 * know about. A region file covers 512×512 blocks and is rewritten whenever any chunk in it
 * changes, so its date is the newest thing in it: good enough to say "this whole area is old", and
 * never wrongly says an area is older than it is.
 *
 * Each folder is listed off the client thread, at most once a minute, and only while its map is
 * being looked at. Until its first listing arrives nothing is known, and [isKnown] says so. A few
 * folders are kept at once ([MAX_FOLDERS]), so two maps showing different layers do not list
 * their folders again and again in turn.
 */
class RegionAges(private val io: Executor, private val names: Names = XAERO) {

    /** How a map names its region files: [glob] to list them by, and [pattern] giving x and z. */
    class Names(val glob: String, val pattern: Regex)

    private class Listing(val minutes: Long2IntOpenHashMap, val takenAt: Long)

    private val listings = ConcurrentHashMap<Path, Listing>()

    /** Folders being listed just now. */
    private val inProgress: MutableSet<Path> = ConcurrentHashMap.newKeySet()

    /** The folder last asked about, for [count]. */
    @Volatile
    private var lastFolder: Path? = null

    /** Whether [folder] has been listed yet; it is listed if not. */
    fun isKnown(folder: Path): Boolean {
        refreshIfDue(folder)
        return listings.containsKey(folder)
    }

    /**
     * The minute region ([regionX], [regionZ]) was last written, or 0 if there is no such file.
     * Only meaningful once [isKnown] is true for [folder].
     */
    fun minuteOf(folder: Path, regionX: Int, regionZ: Int): Int {
        refreshIfDue(folder)
        return listings[folder]?.minutes?.get(key(regionX, regionZ)) ?: 0
    }

    /**
     * [minuteOf] of every region of [folder] as listed now, or null until it has been listed ([isKnown]):
     * for asking about chunk after chunk, without looking the folder up each time.
     */
    fun minutesIn(folder: Path): ((regionX: Int, regionZ: Int) -> Int)? {
        refreshIfDue(folder)
        val minutes = listings[folder]?.minutes ?: return null
        return { x, z -> minutes.get(key(x, z)) }
    }

    /** Region files in the folder last asked about. */
    fun count(): Int = lastFolder?.let { listings[it] }?.minutes?.size ?: 0

    private fun refreshIfDue(folder: Path) {
        lastFolder = folder
        val current = listings[folder]
        if (current != null && System.currentTimeMillis() - current.takenAt <= 60_000L) return
        if (!inProgress.add(folder)) return
        io.execute {
            try {
                listings[folder] = Listing(list(folder), System.currentTimeMillis())
                // The folder listed longest ago goes: one still looked at is listed again every minute.
                while (listings.size > MAX_FOLDERS) {
                    val oldest = listings.entries.minByOrNull { it.value.takenAt } ?: break
                    listings.remove(oldest.key, oldest.value)
                }
            } finally {
                inProgress.remove(folder)
            }
        }
    }

    private fun list(folder: Path): Long2IntOpenHashMap {
        val minutes = Long2IntOpenHashMap()
        minutes.defaultReturnValue(0)
        if (!Files.isDirectory(folder)) {
            return minutes
        }
        try {
            Files.newDirectoryStream(folder, names.glob).use { files ->
                for (file in files) {
                    val coordinates = names.pattern.matchEntire(file.fileName.toString()) ?: continue
                    val regionX = coordinates.groupValues[1].toIntOrNull() ?: continue
                    val regionZ = coordinates.groupValues[2].toIntOrNull() ?: continue
                    minutes.put(key(regionX, regionZ), Clock.minutesOf(Files.getLastModifiedTime(file).toMillis()))
                }
            }
        } catch (e: Exception) {
            Log.error("Could not list the map's region files in $folder", e)
        }
        return minutes
    }

    private fun key(regionX: Int, regionZ: Int): Long = packXZ(regionX, regionZ)

    companion object {
        /** Xaero's region files: `x_z.zip`. */
        val XAERO = Names("*.zip", Regex("(-?\\d+)_(-?\\d+)\\.zip"))

        private const val MAX_FOLDERS = 4
    }
}
