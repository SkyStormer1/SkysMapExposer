package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.sharing.SharedTerrain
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

    /**
     * Each region's files' bytes in [folders] (your map's region files: Xaero's `x_z.zip`, JourneyMap's
     * `x,z.png` and `c.x.z.jmc`), by region, packed. Into [copied], if given, the same for only the
     * files a download copies aside before writing (not JourneyMap's chunk cache), in the same pass.
     */
    fun sizesIn(folders: List<Path>, copied: MutableMap<Long, Long>? = null): Map<Long, Long> {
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
                        if (copied != null && Backups.regionOf(file.fileName.toString()) != null) copied.merge(packXZ(x, z), bytes, Long::plus)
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
        Backups.regionOf(name) ?: JOURNEYMAP_FILE.matchEntire(name)?.let { m -> m.groupValues[1].toIntOrNull()?.let { x -> m.groupValues[2].toIntOrNull()?.let { z -> x to z } } }

    /**
     * What writing [regions] may take, [perRegion] bytes each ([typical]): what a downloaded region
     * takes, edges and all, so the total comes out about right for a whole download. Each region
     * your map has ([sizes], by region, [sizesIn]) is also copied aside first: its [copied] bytes
     * are added, since a well explored region can be far bigger than a downloaded one.
     */
    fun estimate(regions: Collection<Pair<Int, Int>>, sizes: Map<Long, Long>, perRegion: Long, free: Long?, total: Long?, copied: Map<Long, Long> = emptyMap()): Estimate {
        val newRegions = regions.count { (x, z) -> packXZ(x, z) !in sizes }
        val copies = regions.sumOf { (x, z) -> copied[packXZ(x, z)] ?: 0L }
        return Estimate(regions.size, newRegions, regions.size * perRegion + copies, perRegion, free, total)
    }

    /**
     * What a downloaded region of [kind] takes: as measured on this computer after earlier
     * downloads ([learn]), else [fallback]. Only what a download writes counts, never land you
     * explored, which holds more (JourneyMap's chunk cache keeps whole chunks of it).
     */
    fun typical(kind: String, fallback: Long): Long =
        // A first download over sparse land (sea, edges) is not trusted below half, nor anything near overflowing above.
        learned()[kind]?.first?.coerceIn(fallback / 2, fallback * 64) ?: fallback

    /**
     * After a download of [kind] wrote [count] regions taking [bytes] in all: kept, averaged with
     * what was measured before, so the next estimate is this computer's own. Any thread.
     */
    @Synchronized
    fun learn(kind: String, count: Int, bytes: Long) {
        if (count < MIN_LEARNED || bytes <= 0) return
        val known = learned()
        val (mean, n) = known[kind] ?: (0L to 0)
        val weight = minOf(n, MAX_WEIGHT).toLong()
        val all = weight + count
        val next = (mean * weight + bytes) / all
        val properties = java.util.Properties()
        for ((k, v) in known + (kind to (next to all.toInt()))) properties[k] = "${v.first} ${v.second}"
        try {
            Files.createDirectories(LEARNED.parent)
            // Written aside and moved into place, so it is never read half written, nor lost to a crash part way.
            val aside = LEARNED.resolveSibling("download-sizes.properties.new")
            Files.newOutputStream(aside).use { properties.store(it, "Bytes a downloaded region took, and how many regions that was measured from") }
            Files.move(aside, LEARNED, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            Log.info("Downloads into {}: {} regions measured at {} each, now reckoned at {}", kind, count, SharedTerrain.size(bytes / count), SharedTerrain.size(next))
        } catch (e: Exception) {
            Log.warn("Could not keep the size of downloaded regions in {}: {}", LEARNED, e.toString())
        }
    }

    /** What [learn] kept: by kind, the mean bytes a region and how many regions it came from. */
    @Synchronized
    private fun learned(): Map<String, Pair<Long, Int>> {
        if (!Files.isRegularFile(LEARNED)) return emptyMap()
        return try {
            val properties = java.util.Properties()
            Files.newInputStream(LEARNED).use(properties::load)
            properties.stringPropertyNames().mapNotNull { k ->
                val parts = properties.getProperty(k).trim().split(" ")
                val mean = parts.getOrNull(0)?.toLongOrNull()
                val n = parts.getOrNull(1)?.toIntOrNull()
                if (mean == null || n == null || mean <= 0 || n <= 0) null else k to (mean to n)
            }.toMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private val LEARNED: Path get() = net.fabricmc.loader.api.FabricLoader.getInstance().configDir.resolve("skysmapexposer").resolve("download-sizes.properties")

    /** Fewer regions written than this say little about a typical one. */
    private const val MIN_LEARNED = 8

    /** Past this many regions measured, a new download still moves the mean: maps and servers change. */
    private const val MAX_WEIGHT = 2000

    /**
     * Whether to go ahead with [estimate]: not when it would leave less than [ROOM_SPARE] free; ask
     * first when the map's size is not known to be bounded ([noBorder], [limited]: a whole map with
     * no world border, or more than BlueMap's coarsest level was looked at), when it is big, or when
     * it would leave the drive close to full.
     */
    fun verdict(estimate: Estimate, noBorder: Boolean, limited: Boolean): Verdict {
        val free = estimate.free
        if (noRoom(estimate.bytes, free)) return Verdict.NO_ROOM
        return if (noBorder || limited || estimate.bytes >= ASK_BYTES || leavesLittle(estimate.bytes, free)) Verdict.ASK else Verdict.GO
    }

    /**
     * A JourneyMap chunk cache region file's name, `c.<x>.<z>.jmc`: its region x and z (at most 8
     * digits, so they always fit an Int). Kept here, not with JourneyMap's code, which loads the
     * game's blocks: this is read without JourneyMap too.
     */
    val JOURNEYMAP_FILE = Regex("""c\.(-?\d{1,8})\.(-?\d{1,8})\.jmc""")

    /** Whether writing [bytes] would leave less than [ROOM_SPARE] of [free] (null: not known, so there is room). */
    fun noRoom(bytes: Long, free: Long?): Boolean = free != null && bytes + ROOM_SPARE > free

    /**
     * Whether writing [bytes] on a drive with [free] bytes free leaves it close to full: under
     * [LOW_FREE] left, or a quarter of what is free taken. A drive that is merely fuller than most
     * is not reason enough to ask about a small download.
     */
    fun leavesLittle(bytes: Long, free: Long?): Boolean = free != null && (free - bytes < LOW_FREE || bytes > free / 4)

    /**
     * For the test driver only (`pretendfree` in AutoTest, which plain builds leave out): the free
     * bytes every check here is told the drive has, so running short of room is tested without
     * filling a real drive. Null: the drive's own.
     */
    @Volatile
    internal var pretendFree: Long? = null

    /**
     * The free and total bytes of the drive [folder] is on (or would be: its nearest folder that
     * exists); nulls if they cannot be told. Every check of room asks here: downloads, far fills and
     * terrain files alike.
     */
    fun room(folder: Path?): Pair<Long?, Long?> {
        var at: Path? = folder?.toAbsolutePath()
        while (at != null && !Files.exists(at)) at = at.parent
        if (at == null) return pretendFree to null
        return try {
            val store = Files.getFileStore(at)
            (pretendFree ?: store.usableSpace) to store.totalSpace
        } catch (e: Exception) {
            pretendFree to null
        }
    }

    /** JourneyMap's chunk cache files, `c.x.z.jmc`. */

    /** Kept free on the drive: a download that would leave less does not start. */
    const val ROOM_SPARE = 256L shl 20

    /** A download that may write this much asks first. */
    const val ASK_BYTES = 1L shl 30

    /** A download that would leave less than this free asks first. */
    const val LOW_FREE = 2L shl 30

    /** A region downloaded into Xaero's map, its `.zip`: 192 KB on average over 478 downloaded regions on SiteB (edges and all; 90% under 292 KB). */
    const val XAERO_REGION = 200L shl 10

    /**
     * A region downloaded into JourneyMap, its day picture and chunk cache: not yet measured from
     * downloads alone (the cache holds only the top of each column, far less than an explored chunk),
     * so a cautious guess until this computer's first downloads are measured ([learn]).
     */
    const val JOURNEYMAP_REGION = 1L shl 20

    /** A region's day picture alone, for JourneyMap with its chunk cache not written: 160 to 170 KB typical on SiteB. */
    const val JOURNEYMAP_PICTURE = 192L shl 10
}
