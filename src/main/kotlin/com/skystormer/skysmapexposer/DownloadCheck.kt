package com.skystormer.skysmapexposer

import java.nio.file.Files
import java.nio.file.Path

/**
 * Before a download from BlueMap writes anything into your map ([RegionJob.checkBeforeWriting]):
 * how much it may write, from what your own map's region files take, and whether the drive has
 * room, or should be asked about first. The same for Xaero's map and JourneyMap.
 */
object DownloadCheck {

    /**
     * What a download of [regions] regions may write: [bytes], with the backup of each region your
     * map already has (a copy of its files) and a full region for each it has not; [perRegion] the
     * size reckoned for a full one. [free] and [total] the drive's room, null if it cannot be told.
     */
    class Estimate(val regions: Int, val newRegions: Int, val bytes: Long, val perRegion: Long, val free: Long?, val total: Long?)

    /** What a check comes to: go ahead (saying how much), ask first, or not enough room. */
    enum class Verdict { GO, ASK, NO_ROOM }

    /** Each region's files' bytes in [folders] (your map's region files: Xaero's `x_z.zip`, JourneyMap's `x,z.png` and `c.x.z.jmc`), by region, packed. */
    fun sizesIn(folders: List<Path>): Map<Long, Long> {
        val sizes = HashMap<Long, Long>()
        for (folder in folders) {
            if (!Files.isDirectory(folder)) continue
            try {
                Files.newDirectoryStream(folder).use { files ->
                    for (file in files) {
                        val (x, z) = regionOf(file.fileName.toString()) ?: continue
                        val bytes = try {
                            Files.size(file)
                        } catch (e: Exception) {
                            continue
                        }
                        sizes.merge(packXZ(x, z), bytes, Long::plus)
                    }
                }
            } catch (e: Exception) {
                Log.warn("Could not look at the size of your map's files in {}: {}", folder, e.toString())
            }
        }
        return sizes
    }

    /** The region a file of either map is of, by its name; null for any other file. */
    fun regionOf(name: String): Pair<Int, Int>? =
        Backups.regionOf(name) ?: CACHE.matchEntire(name)?.let { m -> m.groupValues[1].toIntOrNull()?.let { x -> m.groupValues[2].toIntOrNull()?.let { z -> x to z } } }

    /**
     * What writing [regions] may take, with [sizes] the files your map has now by region
     * ([sizesIn]), on a drive with [free] and [total] bytes. Each region comes out a full one: one
     * your map has is backed up first (a copy of its files) and then rewritten, which comes to the
     * same. A full region is reckoned as the larger of [fullRegion] (what a downloaded region took,
     * measured) and the average of the larger half of your own regions (the rest are partly explored).
     * An upper bound: regions BlueMap has little of, and with only unexplored chunks those your map
     * has everywhere, take less.
     */
    fun estimate(regions: Collection<Pair<Int, Int>>, sizes: Map<Long, Long>, fullRegion: Long, free: Long?, total: Long?): Estimate {
        val ownFull = sizes.values.sorted().let { all -> if (all.size < MIN_MEASURED) 0L else all.subList(all.size / 2, all.size).average().toLong() }
        val perRegion = maxOf(fullRegion, ownFull)
        val newRegions = regions.count { (x, z) -> packXZ(x, z) !in sizes }
        return Estimate(regions.size, newRegions, regions.size * perRegion, perRegion, free, total)
    }

    /**
     * Whether to go ahead with [estimate]: not when it would leave less than [ROOM_SPARE] free; ask
     * first when the map's size is not known to be bounded ([noBorder], [limited]: a whole map with
     * no world border, or more than BlueMap's coarsest level was looked at), when it is big, or when
     * it would leave the drive close to full.
     */
    fun verdict(estimate: Estimate, noBorder: Boolean, limited: Boolean): Verdict {
        val free = estimate.free
        if (free != null && estimate.bytes + ROOM_SPARE > free) return Verdict.NO_ROOM
        return if (noBorder || limited || estimate.bytes >= ASK_BYTES || leavesLittle(estimate.bytes, free)) Verdict.ASK else Verdict.GO
    }

    /**
     * Whether writing [bytes] on a drive with [free] bytes free leaves it close to full: under
     * [LOW_FREE] left, or a quarter of what is free taken. A drive that is merely fuller than most
     * is not reason enough to ask about a small download.
     */
    fun leavesLittle(bytes: Long, free: Long?): Boolean = free != null && (free - bytes < LOW_FREE || bytes > free / 4)

    /** The free and total bytes of the drive [folder] is on (or would be: its nearest folder that exists); nulls if they cannot be told. */
    fun room(folder: Path?): Pair<Long?, Long?> {
        var at: Path? = folder?.toAbsolutePath()
        while (at != null && !Files.exists(at)) at = at.parent
        if (at == null) return null to null
        return try {
            val store = Files.getFileStore(at)
            store.usableSpace to store.totalSpace
        } catch (e: Exception) {
            null to null
        }
    }

    /** JourneyMap's chunk cache files, `c.x.z.jmc`. */
    private val CACHE = Regex("""c\.(-?\d{1,8})\.(-?\d{1,8})\.jmc""")

    /** Fewer of your own regions than this, and their sizes say little: the measured full region stands. */
    private const val MIN_MEASURED = 16

    /** Kept free on the drive: a download that would leave less does not start. */
    const val ROOM_SPARE = 256L shl 20

    /** A download that may write this much asks first. */
    const val ASK_BYTES = 1L shl 30

    /** A download that would leave less than this free asks first. */
    const val LOW_FREE = 2L shl 30

    /** A full region downloaded into Xaero's map, its `.zip` (measured: 190 to 260 KB). */
    const val XAERO_REGION = 256L shl 10

    /** A full region downloaded into JourneyMap: its day picture and its chunk cache (measured: about 3 MB). */
    const val JOURNEYMAP_REGION = 3L shl 20

    /** A full region's day picture alone, for JourneyMap with its chunk cache not written (measured: 170 to 460 KB). */
    const val JOURNEYMAP_PICTURE = 512L shl 10
}
