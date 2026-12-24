package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.packXZ
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

/**
 * Whether what your map shows of a chunk is from before the season began: before its dimension's
 * [Config.Server.coverBefore] date ("Cover map before" in the settings). The same rule for both maps.
 *
 * A map left over from an old season still has that season's land and biomes, so downloads and
 * maps shared with you write over it even when only filling what you have not explored, sharing
 * your map leaves it out, and a clear ([ClearRules]) can take it off your map altogether.
 *
 * A chunk's date is when you last had it loaded ([VisitLog], kept since this mod was installed),
 * or else the date of the map's file for its region ([regionFile]), which is the newest thing
 * anywhere in its 512 × 512 blocks. So a chunk this mod has never seen counts as this season's if
 * anything near it was mapped this season.
 *
 * Region dates are taken the first time a region is asked about and kept, so one made for a job
 * still knows a region's date after the job has written into it. Any thread, as [VisitLog].
 */
class MapAge private constructor(
    private val visits: VisitLog,
    private val dimensionId: String,
    /** The map's file for a region, Xaero's or JourneyMap's. */
    private val regionFile: (Int, Int) -> Path,
    /** The season start, in [Clock] minutes. */
    val seasonStart: Int,
) {
    // Also asked from map readers and writers off the client thread.
    private val regionMinutes = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /** Whether chunk ([chunkX], [chunkZ]) was last mapped before [seasonStart], dated as the overlay dates it ([CoverDates.chunkDate]). */
    fun isOld(chunkX: Int, chunkZ: Int): Boolean {
        val seen = visits.lastSeen(dimensionId, chunkX, chunkZ)
        val date = CoverDates.chunkDate(seen, if (seen != 0) 0 else regionMinute(chunkX shr 5, chunkZ shr 5))
        return date != 0 && date < seasonStart
    }

    /**
     * Whether region ([regionX], [regionZ]) may hold chunks from before [seasonStart]: its file
     * is older, or a chunk in it was last seen before then.
     */
    fun mayHoldOld(regionX: Int, regionZ: Int): Boolean {
        val region = regionMinute(regionX, regionZ)
        if (region == 0) return false
        if (region < seasonStart) return true
        for (i in 0 until InRegion.CHUNKS) {
            val seen = visits.lastSeen(dimensionId, InRegion.x(regionX, i), InRegion.z(regionZ, i))
            if (seen != 0 && seen < seasonStart) return true
        }
        return false
    }

    /** The chunks of region ([regionX], [regionZ]) from before [seasonStart], by number ([InRegion]), of [among] if given; null for none. */
    fun oldIn(regionX: Int, regionZ: Int, among: BitSet? = null): BitSet? {
        if (among?.isEmpty == true || !mayHoldOld(regionX, regionZ)) return null
        val old = BitSet(InRegion.CHUNKS)
        for (i in 0 until InRegion.CHUNKS) if (among?.get(i) != false && isOld(InRegion.x(regionX, i), InRegion.z(regionZ, i))) old.set(i)
        return old.takeUnless { it.isEmpty }
    }

    /** The minute the map's file for the region was last written, or 0 if there is none. */
    private fun regionMinute(regionX: Int, regionZ: Int): Int =
        regionMinutes.getOrPut(packXZ(regionX, regionZ)) {
            try {
                val file = regionFile(regionX, regionZ)
                if (Files.exists(file)) Clock.minutesOf(Files.getLastModifiedTime(file).toMillis()) else 0
            } catch (e: Exception) {
                0
            }
        }

    companion object {
        /**
         * Season dates for [dimensionId], whose map keeps region (x, z) in [regionFile]; null when no
         * "Cover map before" date is set for it, or this server is not set up.
         */
        fun of(dimensionId: String, regionFile: (Int, Int) -> Path): MapAge? {
            val session = Session.current ?: return null
            val start = CoverDates.coverBefore(session, dimensionId).takeIf { it != 0 } ?: return null
            return MapAge(session.visits, dimensionId, regionFile, start)
        }
    }
}
