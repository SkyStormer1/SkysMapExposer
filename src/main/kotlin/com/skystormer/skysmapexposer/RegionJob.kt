package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * What every job that changes a map region by region has in common, a download, clear or shared
 * terrain file into Xaero's map (`xaero.BlueMapDownload`) or JourneyMap's (`journeymap.JourneyMapEdits`):
 *  - regions are found on a thread of their own ([findOff]), from BlueMap ([findOnBlueMap]) or a
 *    file, and put in order nearest to you first ([nearestFirst]);
 *  - they are handed over a few at a time ([hand]) to be written on the client thread, in whatever
 *    way that map writes ([T] is one region's work, as that map needs it);
 *  - it can be cancelled, counts the regions done, keeps those it had to leave out ([skipped]) and
 *    names them at the end ([endLine]).
 */
open class RegionJob<T>(
    /** "Download from BlueMap", "Clear of JourneyMap's map", for the messages and the log. */
    val title: String,
    val dimensionId: String,
    /** How many regions may wait for the client thread at once: a region's pixels take memory. */
    capacity: Int,
) {
    /** Where you were when it started, which the regions are ordered around. */
    val centreX: Int
    val centreZ: Int

    init {
        val player = Minecraft.getInstance().player
        centreX = player?.blockX ?: 0
        centreZ = player?.blockZ ?: 0
        last = this
    }

    val name: String = Ui.dimensionName(dimensionId) ?: dimensionId
    val startedAt = System.currentTimeMillis()
    @Volatile var cancelled = false
    @Volatile var total = 0
    /** True until the regions to look at have been found and counted. */
    @Volatile var finding = true
    /** Set once the finding thread has handed over every region it will, or stopped. */
    @Volatile var found = false
    /** Set by the finding thread too, when it fails or is cancelled before writing. */
    @Volatile var endedAt = 0L
    val done = AtomicInteger()
    val ready = LinkedBlockingQueue<T>(capacity)
    val skipped = SkippedRegions()
    /** What BlueMap was asked ([findOnBlueMap]), and regions your map already had everywhere, for the log. */
    @Volatile var onBlueMap: Found? = null
    @Volatile internal var detailedSource: DetailedBlueMap? = null
    @Volatile var alreadyMapped = 0
    @Volatile var downloadQualityNote = ""
        private set

    /** For the end of a download's log line: regions skipped before fetching, tiles fetched. */
    fun fetchNote(): String = onBlueMap?.let { Ui.text("skysmapexposer.chat.regions_already_mapped_everywhere", alreadyMapped, it.fetched.get()) } ?: ""

    /** [regions] in order of distance from where you were when it started, nearest first. */
    fun nearestFirst(regions: Collection<Pair<Int, Int>>): List<Pair<Int, Int>> = regions.sortedBy { (rx, rz) ->
        val dx = rx * BlueMapPicture.REGION + 256L - centreX
        val dz = rz * BlueMapPicture.REGION + 256L - centreZ
        dx * dx + dz * dz
    }

    /** Hands one region's work to the client thread, waiting while it is behind; false once cancelled. Finding thread. */
    fun hand(work: T): Boolean {
        while (!ready.offer(work, 200, TimeUnit.MILLISECONDS)) if (cancelled) return false
        return true
    }

    /**
     * Runs [find] on a thread of its own. If it throws, [failed] is told what to say; either way
     * [found] is set at the end, then [after] runs.
     */
    fun findOff(thread: String, failed: (String) -> Unit, after: () -> Unit = {}, find: () -> Unit) = background(thread) {
        try {
            find()
        } catch (e: Throwable) {
            // Cancelled, or left the server, part way through a fetch: stopped as asked, not failed.
            if (cancelled) Log.info("{} stopped part way: {}", title, e.toString())
            else {
                Log.error("$title failed", e)
                failed(Ui.text("skysmapexposer.chat.stopped_log_says_more", title, e.message ?: e.javaClass.simpleName))
            }
        } finally {
            finding = false
            found = true
            after()
        }
    }

    /** What [findOnBlueMap] found: BlueMap's finest tiles worth reading, and the regions over them, nearest first. */
    class Found(private val blueMap: BlueMap, private val mapId: String, val tileSize: Int, val finest: Set<Pair<Int, Int>>, val regions: List<Pair<Int, Int>>) {
        /** How many tiles [tile] has fetched from BlueMap, for the log. */
        val fetched = AtomicInteger()
        val downloadedBytes = AtomicLong()

        /**
         * Tiles as BlueMap sent them, compressed, a few hundred KB each: a tile neighbouring regions
         * need again is decoded again from here rather than fetched again. Decoded tiles are several
         * MB each, so only a handful of those are kept, by whoever decodes them.
         */
        private val sent = lruMap<Pair<Int, Int>, ByteArray>(KEEP_SENT)

        /** Finest tile ([tx], [tz]) fetched (once) and decoded, or null where BlueMap has nothing worth reading. */
        fun tile(tx: Int, tz: Int): BlueMapPicture.Tile? {
            if (tx to tz !in finest) return null
            val key = tx to tz
            val bytes = synchronized(sent) { sent[key] } ?: run {
                // An empty one stands for a tile BlueMap had nothing in, so that is not asked again either.
                val fetchedNow = blueMap.tile(mapId, 1, tx, tz) ?: NOTHING
                fetched.incrementAndGet()
                if (fetchedNow.isNotEmpty()) downloadedBytes.addAndGet(fetchedNow.size.toLong())
                synchronized(sent) { sent[key] = fetchedNow }
                fetchedNow
            }
            return if (bytes.isEmpty()) null else BlueMapPicture.decode(tx, tz, tileSize, bytes)
        }
    }

    /**
     * Asks BlueMap what it has of map [mapId]: every finest tile under [area], or, with no area, the
     * tiles its coarsest level shows anything in. Null if cancelled part way. Finding thread.
     */
    fun findOnBlueMap(blueMap: BlueMap, mapId: String, area: BlockArea?): Found? {
        val layout = blueMap.layout(mapId)
        val size = layout.tileSize
        val finest: Set<Pair<Int, Int>>
        val regions: Collection<Pair<Int, Int>>
        if (area != null) {
            finest = BlueMapPicture.tilesOver(area.minX, area.minZ, area.maxX, area.maxZ, size).toSet()
            regions = BlueMapPicture.regionsOver(area.minX, area.minZ, area.maxX, area.maxZ)
        } else {
            // The coarsest level is a few tiles for a whole world, and says where the finest ones
            // have anything, out to wherever the world ends.
            val scan = CoarseScan.scan(layout, centreX, centreZ, { cancelled }) { tx, tz -> blueMap.tile(mapId, layout.lodCount, tx, tz) } ?: return null
            Log.info("{}: BlueMap map '{}': {}", title, mapId, scan)
            finest = scan.finest
            val found = HashSet<Pair<Int, Int>>()
            for ((tx, tz) in finest) found.addAll(BlueMapPicture.regionsOver(tx * size, tz * size, tx * size + size - 1, tz * size + size - 1))
            regions = found
        }
        return Found(blueMap, mapId, size, finest, nearestFirst(regions))
    }

    /**
     * Each region BlueMap has of [found], nearest first, as a picture ([BlueMapPicture.region]) of the
     * blocks inside [area] (all of it when null), with its biomes guessed by [guide] when given, handed
     * to [each] until it returns false or the job is cancelled. With only unexplored chunks to fill,
     * [gapsOf] tells a region's gaps ([BlueMapPicture.anyGapUnder]): one with none is skipped before
     * anything is fetched, and only BlueMap's tiles over the rest's are. The same for both maps. Finding thread.
     */
    internal fun forEachBlueMapRegion(
        found: Found, area: BlockArea?, guide: BiomeGuide?, gapsOf: ((Int, Int) -> java.util.BitSet?)?,
        detailed: DetailedBlueMap?, each: (BlueMapPicture.RegionPicture, DetailedBlueMap.Region?) -> Boolean,
    ) {
        onBlueMap = found
        detailedSource = detailed
        total = found.regions.size
        finding = false
        val size = found.tileSize
        // Decoded tiles, kept while neighbouring regions still need them; and their colours for the biomes.
        val source = LowresSource(size, hasSea = dimensionId == Config.OVERWORLD, found::tile)
        for ((rx, rz) in found.regions) {
            if (cancelled) break
            val gaps = gapsOf?.invoke(rx, rz)
            if (cancelled) break
            if (gaps != null && gaps.isEmpty) {
                alreadyMapped++
                done.incrementAndGet()
                continue
            }
            val picture = BlueMapPicture.region(rx, rz, size, area?.minX, area?.minZ, area?.maxX, area?.maxZ) { tx, tz ->
                if (gaps != null && !BlueMapPicture.anyGapUnder(gaps, rx, rz, tx, tz, size)) null else source.tile(tx, tz)?.tile
            }
            if (picture.count == 0) {
                done.incrementAndGet()
                continue
            }
            picture.guess = guide?.let {
                runCatching { it.guess(source, rx, rz) }.onFailure { e -> Log.warn("Could not guess the biomes of region {}, {}: {}", rx, rz, e.toString()) }.getOrNull()
            }
            val detail = detailed?.region(picture, gaps)
            if (cancelled || !each(picture, detail)) break
        }
        if (!cancelled) downloadQualityNote = detailed?.note().orEmpty()
    }

    private var progressTicks = 0

    /** Client thread, each tick the job works: away from the map (no screen open), the action bar says [line] every 2 s. */
    fun sayProgress(line: String) {
        if (++progressTicks % 40 == 0 && Minecraft.getInstance().gui.screen() == null) Ui.say(line)
    }

    /** [endedAt] less [startedAt], as "4.2s", "3m 10s" or "1h 5m". */
    fun took(): String {
        val millis = endedAt - startedAt
        val seconds = millis / 1000
        return when {
            seconds >= 3600 -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
            seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
            else -> "${"%.1f".format(millis / 1000.0)}s"
        }
    }

    /** The end message for chat: [head], the regions skipped and a button to list them all, then [button]. */
    fun endLine(head: String, button: Component?): Component {
        val line = Component.literal(head).append("  ")
        val count = skipped.size
        if (count > 0) {
            line.append("\n" + skipped.summary() + "  ")
            if (count > SkippedRegions.SHOWN) {
                line.append(ChatButton.of(Ui.text("skysmapexposer.chat.list_all", count), "/mapexposer skipped", skipped.all().take(40).joinToString("\n")))
                line.append("  ")
            }
        }
        button?.let(line::append)
        return line
    }

    companion object {
        /** BlueMap tiles kept as sent, per job: some tens of MB at most. */
        private const val KEEP_SENT = 96
        private const val DEFAULT_SURFACE_BYTES = 64_000L
        private val NOTHING = ByteArray(0)

        /** The last job started in either map, for `/mapexposer skipped`; null after leaving a server. */
        @Volatile
        var last: RegionJob<*>? = null

        fun bossBarSnapshot(): ProgressBossBar.Snapshot? {
            val current = last ?: return null
            val active = !current.cancelled && current.endedAt == 0L
            val fraction = when {
                !active && !current.cancelled -> 1f
                current.finding || current.total <= 0 -> 0f
                else -> current.done.get().toFloat() / current.total
            }
            val pct = (fraction.coerceIn(0f, 1f) * 100).toInt()
            val found = current.onBlueMap
            val title = when {
                current.cancelled -> Ui.text("skysmapexposer.bossbar.region_stopped", current.title, current.name)
                !active -> Ui.text("skysmapexposer.bossbar.region_done", current.title, current.name)
                current.finding -> Ui.text("skysmapexposer.bossbar.region_finding", current.title, current.name)
                found != null -> {
                    val totalTiles = found.finest.size
                    val fetchedTiles = found.fetched.get()
                    val doneTiles = ((current.done.get().toLong() * totalTiles) / maxOf(1, current.total)).toInt()
                        .coerceAtLeast(fetchedTiles)
                        .coerceAtMost(totalTiles)
                    val downloaded = found.downloadedBytes.get() + (current.detailedSource?.fetchedBytes?.get() ?: 0L)
                    val estTotal = ProgressBossBar.estimateSingleTypeTotalBytes(
                        doneTiles, totalTiles, fetchedTiles, downloaded, DEFAULT_SURFACE_BYTES,
                    )
                    val transfer = ProgressBossBar.formatTransfer(downloaded, estTotal)
                    Ui.text("skysmapexposer.bossbar.region_download_progress", current.title, current.name, doneTiles, totalTiles, transfer, pct)
                }
                else -> Ui.text("skysmapexposer.bossbar.region_progress", current.title, current.name, current.done.get(), current.total, pct)
            }
            return ProgressBossBar.Snapshot(
                title = title,
                fraction = fraction,
                active = active,
                done = !active && !current.cancelled,
                failed = current.cancelled,
                endedAt = current.endedAt,
            )
        }
    }
}

/** A block rectangle, inclusive at both ends. */
class BlockArea(val minX: Int, val minZ: Int, val maxX: Int, val maxZ: Int) {
    fun contains(x: Int, z: Int) = x in minX..maxX && z in minZ..maxZ

    companion object {
        /** The blocks of chunks [area]. */
        fun ofChunks(area: ShareFormat.Area) = BlockArea(area.left * 16, area.top * 16, area.right * 16 + 15, area.bottom * 16 + 15)
    }
}
