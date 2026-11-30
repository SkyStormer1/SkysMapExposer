package com.skystormer.skysmapexposer.journeymap

import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.Backups
import com.skystormer.skysmapexposer.BiomeGuide
import com.skystormer.skysmapexposer.BlockArea
import com.skystormer.skysmapexposer.BlockGuesser
import com.skystormer.skysmapexposer.BlueMap
import com.skystormer.skysmapexposer.BlueMapPicture
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.ClearRules
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAge
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.ShareFormat
import com.skystormer.skysmapexposer.SharedTerrain
import com.skystormer.skysmapexposer.MapBorder
import com.skystormer.skysmapexposer.MapLayers
import com.skystormer.skysmapexposer.RegionJob
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.SeaFloor
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import com.skystormer.skysmapexposer.daemonThreads
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Changing JourneyMap's own map ([JourneyMapFiles]), as Download and Clear change Xaero's, in the
 * dimension you are in (the map JourneyMap keeps for this world):
 *  - download ([download]): BlueMap's shaded colours (what BlueMap's terrain shows on JourneyMap)
 *    into JourneyMap's day map, for a region or everything, only where it has nothing or over it;
 *  - clear ([clearPreview], [clear]): chunks from before the season began, or wholly past the world
 *    border, taken off it;
 *  - a shared map file ([addShared]), coloured as JourneyMap colours its own ([JourneyMapShared]).
 *
 * All run the same way ([RegionJob], as Xaero's do). Regions are found off the client thread and
 * changed on it, one a tick. Each is copied aside into this edit's own batch of copies ([Backups])
 * before it changes, which `/mapexposer restore` puts back ([restore]), as on Xaero's map. A region JourneyMap holds in memory, and that this
 * JourneyMap won't let be changed there, is not written (it would write its own over it): it waits
 * until JourneyMap lets go, and the edit isn't over until it has, as Xaero's waits for its regions
 * to load and save, so a second edit can never start under it.
 *
 * Only the day map: the night, topo and cave maps are JourneyMap's own to make as you explore.
 */
internal object JourneyMapEdits {

    /**
     * One region to change: [apply] changes its pixels in place, true if it changed any; then [cache]
     * is shown the region's pixels as they now are, to put in JourneyMap's chunk cache what took
     * ([JourneyMapCacheWrites]). Client thread.
     */
    /**
     * One region's change. [prepare] runs on the game thread first, for what may only be read there
     * (a clear's chunk dates); [apply] and [cache] may then run on the writer thread.
     */
    private class Edit(
        val regionX: Int,
        val regionZ: Int,
        val cache: ((IntArray) -> Unit)? = null,
        val prepare: (() -> Unit)? = null,
        val apply: (IntArray, Path) -> Boolean,
    )

    /** What the writer thread did with an [Edit]: the pixels written, or null if nothing changed or it failed. */
    private class Written(val edit: Edit, val pixels: IntArray?, val unreadable: Boolean = false)

    /** [what] is "Download", "Clear" or "Adding Sam's map", which the title is made from. [label] names its batch of copies. */
    private class Job(val what: String, val session: Session?, dimension: String, val folder: Path, val backups: Path, val label: String) : RegionJob<Edit>(
        if (what.startsWith("Adding")) "$what to JourneyMap's map" else "$what of JourneyMap's map", dimension, QUEUE,
    ) {
        /**
         * Its own connection to BlueMap, as Xaero's download has: the session's is closed and replaced
         * whenever the settings are saved (or `reload`, `season set`), which would stop it part way.
         */
        val blueMap: BlueMap? by lazy { session?.let { BlueMap(it.server.url) } }
        /** Downloaded and shared columns into JourneyMap's chunk cache, for saving terrain files; none for a clear. */
        var cache: JourneyMapCacheWrites.Batch? = null
        var changed = 0
        /** Edits for regions JourneyMap held when their turn came, by region, and since when. */
        val waiting = LinkedHashMap<Pair<Int, Int>, Pair<Edit, Long>>()
        var retriedAt = 0L
        /** Regions still waiting when it was cancelled, left as they were. */
        var leftOpen = 0
        /** Why finding its regions stopped part way, said in its end message. */
        @Volatile var error: String? = null

        /**
         * Region files are read, changed and written here, one at a time, so a 512 × 512 picture's
         * decoding and encoding never holds up a frame. Only the writer touches the batch of copies
         * while the job runs.
         */
        val writer: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer JourneyMap writes"))
        /** What the writer has finished, for the game thread to tell JourneyMap about. */
        val written = ConcurrentLinkedQueue<Written>()
        /** Edits handed to the writer and not yet back in [written]. */
        val writing = AtomicInteger()
    }

    private var job: Job? = null

    val running: Boolean get() = job != null

    // ---- download ----

    /** Downloads BlueMap into the dimension you are in; [area] (chunks, inclusive) for those chunks only. What to tell you. */
    fun download(unexploredOnly: Boolean, area: ShareFormat.Area? = null): String {
        val session = Session.current ?: return "This server has no BlueMap set up"
        val dimension = here() ?: return "Not in a world"
        val mapId = session.server.markersFor(dimension)
            ?: return "No BlueMap map is set for the ${Ui.dimensionName(dimension)}; add one in the settings"
        // The day map is the surface; in the Nether only a map of the roof belongs in it.
        if (SeaFloor.hasCeiling(dimension) && session.view(mapId) != MapLayers.View.ROOF) {
            return "BlueMap's map here shows the inside, which JourneyMap keeps in its cave maps; only the surface can be downloaded"
        }
        val job = begin("Download", session, dimension, keepInCache = true) ?: return busyOrMissing()
        val biomes = JourneyMapImportedBiomes.folder(dimension)
        val registries = Minecraft.getInstance().level!!.registryAccess()
        val blocks = area?.let(BlockArea::ofChunks)
        // Season dates, made here on the client thread, where they are read.
        val age = if (unexploredOnly) JourneyMapFiles.dayFolder(dimension)?.let { day -> MapAge.of(dimension) { x, z -> JourneyMapFiles.regionFile(day, x, z) } } else null
        find(job, "SkysMapExposer JourneyMap download") { findDownload(job, mapId, blocks, unexploredOnly, biomes, registries, age) }
        Log.info("Download from BlueMap map '{}' into JourneyMap's {} started: {}{}", mapId, dimension,
            blocks?.let { "blocks ${it.minX}, ${it.minZ} to ${it.maxX}, ${it.maxZ}" } ?: "everything BlueMap has", if (unexploredOnly) " (unexplored only)" else "")
        return "Downloading from BlueMap into JourneyMap's map…"
    }

    /**
     * Finds what BlueMap has in [blocks], or everywhere, and hands each region's colours over. Only
     * unexplored: a region your map has everywhere is skipped, and only BlueMap's tiles over its
     * gaps are fetched for the rest, as for Xaero's map; chunks from before the season ([age]) count
     * as gaps. Finding thread.
     */
    private fun findDownload(
        job: Job, mapId: String, blocks: BlockArea?, unexploredOnly: Boolean, biomes: Path?, registries: net.minecraft.core.RegistryAccess, age: MapAge?,
    ) {
        val found = job.findOnBlueMap(job.blueMap!!, mapId, blocks) ?: return
        // The biomes, guessed by the same guide as for Xaero's map, and kept for JourneyMap ([JourneyMapImportedBiomes]).
        val guide = if (Config.guessBiomes && biomes != null) BiomeGuide.forDimension(job.dimensionId) else null
        // The block for each colour, as JourneyMap would draw it, by the same guesser as for Xaero's map.
        val guesser = BlockGuesser(registries, job.dimensionId, JourneyMapShared::baseColour)
        val olds = HashMap<Pair<Int, Int>, java.util.BitSet?>()
        val gapsOf = if (!unexploredOnly) null else { rx: Int, rz: Int ->
            gaps(job.folder, rx, rz, blocks, oldChunks(job, age, rx, rz).also { olds[rx to rz] = it })
        }
        job.forEachBlueMapRegion(found, blocks, guide, gapsOf) { region ->
            val rx = region.regionX
            val rz = region.regionZ
            val picture = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION) { i -> region.shaded(i % JourneyMapFiles.REGION, i / JourneyMapFiles.REGION) }
            val guess = region.guess
            if (guess != null && biomes != null) {
                runCatching { JourneyMapImportedBiomes.addGuess(biomes, rx, rz, guess) { px, pz -> picture[pz * JourneyMapFiles.REGION + px] ushr 24 != 0 } }
                    .onFailure { Log.warn("Could not keep the biomes of region {}, {}: {}", rx, rz, it.toString()) }
            }
            val columns = if (job.cache == null) null else try {
                downloadColumns(region, guesser, guess)
            } catch (e: Exception) {
                Log.warn("Could not work out the blocks of region {}, {} for JourneyMap's chunk cache: {}", rx, rz, e.toString())
                null
            }
            val old = olds.remove(rx to rz)
            queue(job, Edit(rx, rz, columns?.let { cacheWhereTaken(job, it, picture) }) { pixels, _ -> merge(pixels, picture, unexploredOnly, old) })
        }
    }

    /**
     * The chunks of region ([rx], [rz]) a fill of only unexplored chunks writes into (index `z * 32 + x`):
     * those with a pixel your map lacks inside [blocks] (all of it when null), and [old] ones.
     */
    private fun gaps(folder: Path, rx: Int, rz: Int, blocks: BlockArea?, old: java.util.BitSet?): java.util.BitSet {
        val gaps = java.util.BitSet(1024)
        old?.let(gaps::or)
        val pixels = JourneyMapFiles.read(JourneyMapFiles.regionFile(folder, rx, rz))
        val originX = rx * JourneyMapFiles.REGION
        val originZ = rz * JourneyMapFiles.REGION
        for (pz in 0 until JourneyMapFiles.REGION) for (px in 0 until JourneyMapFiles.REGION) {
            if (blocks != null && !blocks.contains(originX + px, originZ + pz)) continue
            if (pixels == null || pixels[pz * JourneyMapFiles.REGION + px] ushr 24 == 0) gaps.set((pz shr 4) * 32 + (px shr 4))
        }
        if (blocks != null) {
            // Old chunks outside the area are not written either.
            var i = gaps.nextSetBit(0)
            while (i >= 0) {
                val cx = rx * 32 + (i and 31)
                val cz = rz * 32 + (i shr 5)
                if (cx * 16 + 15 < blocks.minX || cx * 16 > blocks.maxX || cz * 16 + 15 < blocks.minZ || cz * 16 > blocks.maxZ) gaps.clear(i)
                i = gaps.nextSetBit(i + 1)
            }
        }
        return gaps
    }

    /**
     * The chunks of region ([rx], [rz]) from before the season ([age]), asked on the client thread,
     * where the visit log is; null without a season start, or if asking was cut short.
     */
    private fun oldChunks(job: Job, age: MapAge?, rx: Int, rz: Int): java.util.BitSet? {
        age ?: return null
        val asked = Minecraft.getInstance().submit(java.util.function.Supplier {
            if (!age.mayHoldOld(rx, rz)) java.util.BitSet()
            else java.util.BitSet(1024).also { old -> for (i in 0 until 1024) if (age.isOld(rx * 32 + (i and 31), rz * 32 + (i shr 5))) old.set(i) }
        })
        while (!job.cancelled) {
            try {
                return asked.get(200, java.util.concurrent.TimeUnit.MILLISECONDS).takeUnless { it.isEmpty }
            } catch (e: java.util.concurrent.TimeoutException) {
                // still waiting for the client thread
            }
        }
        return null
    }

    /**
     * BlueMap's [picture] of a region as columns for JourneyMap's chunk cache: each block BlueMap has
     * as the block [guesser] takes its colour for, at its height, over water as deep as it looks,
     * with the guessed biome, as a download writes Xaero's map.
     */
    private fun downloadColumns(picture: BlueMapPicture.RegionPicture, guesser: BlockGuesser, guess: BiomeGuide.Guess?): SharedTerrain.Region {
        val region = SharedTerrain.Region(picture.regionX, picture.regionZ)
        val pixel = BlockGuesser.Pixel()
        val water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState()
        for (pz in 0 until BlueMapPicture.REGION) for (px in 0 until BlueMapPicture.REGION) {
            val i = pz * BlueMapPicture.REGION + px
            val colour = picture.colour[i]
            if (colour == 0) continue
            val height = picture.height[i].toInt()
            guesser.decide(colour, height, guess?.at(px, pz)?.let(guesser::biomeKey), pixel)
            val index = (pz shr 4) * 32 + (px shr 4)
            val chunk = region.chunks[index] ?: SharedTerrain.SharedChunk().also { region.chunks[index] = it }
            val c = (px and 15) * 16 + (pz and 15)
            val light = picture.light[i]
            chunk.state[c] = pixel.state
            chunk.biome[c] = pixel.biome
            chunk.light[c] = light
            chunk.top[c] = height.toShort()
            if (pixel.water) {
                chunk.height[c] = (height - pixel.depth).toShort()
                chunk.overlays[c] = listOf(SharedTerrain.SharedOverlay(water, light, false, pixel.depth))
            } else {
                chunk.height[c] = height.toShort()
                chunk.glowing[c] = pixel.state.lightEmission > 0
            }
        }
        return region
    }

    /**
     * For an [Edit]: once its region's pixels are as they will stay, [columns] into JourneyMap's chunk
     * cache wherever the picture took this edit's colour ([picture]), so the cache shows what the map
     * shows; not where your own map stayed, or where nothing was put.
     */
    private fun cacheWhereTaken(job: Job, columns: SharedTerrain.Region, picture: IntArray): ((IntArray) -> Unit)? {
        val batch = job.cache ?: return null
        return { pixels ->
            val taken = java.util.BitSet(pixels.size)
            for (i in pixels.indices) if (picture[i] ushr 24 != 0 && pixels[i] == picture[i]) taken.set(i)
            if (!taken.isEmpty) batch.add(columns) { index, column ->
                val px = (index and 31) * 16 + (column shr 4)
                val pz = (index shr 5) * 16 + (column and 15)
                taken.get(pz * JourneyMapFiles.REGION + px)
            }
        }
    }

    // ---- a shared map file ----

    /**
     * Adds shared map file [file] to JourneyMap's day map of its dimension; with [unexploredOnly],
     * only where JourneyMap has nothing. What to tell you.
     */
    fun addShared(file: SharedTerrain.Opened, unexploredOnly: Boolean): String {
        val name = Ui.dimensionName(file.dimensionId) ?: file.dimensionId
        // JourneyMap's day map is the surface; Xaero's cave layers have no place in it.
        if (file.layer != MapLayers.SURFACE) {
            return "This map is of ${SharedTerrain.layerName(file.layer)} of the $name; JourneyMap's day map is the surface, so only Xaero's map can take it"
        }
        val job = begin("Adding ${file.from}'s map", Session.current, file.dimensionId, keepInCache = true) ?: return busyOrMissing()
        val biomes = JourneyMapImportedBiomes.folder(file.dimensionId)
        val age = if (unexploredOnly) JourneyMapFiles.dayFolder(file.dimensionId)?.let { day -> MapAge.of(file.dimensionId) { x, z -> JourneyMapFiles.regionFile(day, x, z) } } else null
        find(job, "SkysMapExposer JourneyMap shared map") { findShared(job, file, unexploredOnly, biomes, age) }
        Log.info("Adding {} ({} regions of the {}) to JourneyMap's map{}", file.path.fileName, file.entries.size, file.dimensionId, if (unexploredOnly) " (unexplored only)" else "")
        return "Adding ${file.from}'s map to JourneyMap's map of the $name…"
    }

    private fun findShared(job: Job, file: SharedTerrain.Opened, unexploredOnly: Boolean, biomes: Path?, age: MapAge?) {
        val entries = file.entries.associateBy { it.regionX to it.regionZ }
        job.total = entries.size
        job.finding = false
        for ((rx, rz) in job.nearestFirst(entries.keys)) {
            if (job.cancelled) break
            val (region, picture) = try {
                val region = SharedTerrain.region(file, entries.getValue(rx to rz))
                // Its biomes too, which JourneyMap's pictures have no room for ([JourneyMapImportedBiomes]).
                biomes?.let { folder ->
                    try {
                        JourneyMapImportedBiomes.add(folder, rx, rz, region)
                    } catch (e: Exception) {
                        Log.warn("Could not keep the biomes of region {}, {} of {}: {}", rx, rz, file.path.fileName, e.toString())
                    }
                }
                region to JourneyMapShared.picture(region)
            } catch (e: Exception) {
                Log.error("Could not read region ${rx}_$rz of ${file.path}; left it out", e)
                job.done.incrementAndGet()
                job.skipped.add(rx, rz, "couldn't read it from the file")
                continue
            }
            val old = oldChunks(job, age, rx, rz)
            if (!queue(job, Edit(rx, rz, cacheWhereTaken(job, region, picture)) { pixels, _ -> merge(pixels, picture, unexploredOnly, old) })) break
        }
    }

    /**
     * Puts [picture]'s pixels into [pixels], over your map or only where it has nothing, and over
     * chunks from before the season ([old], index `z * 32 + x`); true if any changed.
     */
    private fun merge(pixels: IntArray, picture: IntArray, unexploredOnly: Boolean, old: java.util.BitSet? = null): Boolean {
        var changed = false
        for (i in pixels.indices) {
            val colour = picture[i]
            if (colour ushr 24 == 0 || pixels[i] == colour) continue
            if (unexploredOnly && pixels[i] ushr 24 != 0 &&
                old?.get((i / JourneyMapFiles.REGION shr 4) * 32 + (i % JourneyMapFiles.REGION shr 4)) != true) continue
            pixels[i] = colour
            changed = true
        }
        return changed
    }

    // ---- clear ----

    /** What clearing [kind] would take off JourneyMap's map, with a button to go ahead; or why it can't. */
    fun clearPreview(kind: ClearRules.Kind, box: MapBorder.Box?): Component {
        val (plan, why) = clearPlan(kind, box)
        plan ?: return Component.literal(why!!)
        val (dimension, rule, regions) = plan
        if (regions.isEmpty()) return Component.literal(rule.nothing)
        val command = ClearRules.confirmCommand(kind, box, dimension, MapLayers.SURFACE)
        return Component.literal("Clear ${rule.what} from JourneyMap's map? ${rule.shape?.let { "Border used: $it. " } ?: ""}" +
            "Up to ${regions.size} regions are looked at; each is copied aside first, so /mapexposer undo can put it back.  ")
            .append(ChatButton.of("[Clear]", command, "Takes it off JourneyMap's map now."))
    }

    /** Starts clearing [kind]; [previewed] is the dimension the preview's button was for, refused if you are elsewhere now. */
    fun clear(kind: ClearRules.Kind, box: MapBorder.Box?, previewed: Pair<String, Int>?): String {
        val (plan, why) = clearPlan(kind, box)
        plan ?: return why!!
        val (dimension, rule, regions) = plan
        if (previewed != null) {
            ClearRules.mismatch(previewed.first, previewed.second, dimension, MapLayers.SURFACE) { Ui.dimensionName(it) ?: it }?.let { return it }
        }
        if (regions.isEmpty()) return rule.nothing
        val session = Session.current ?: return "This server has no BlueMap set up"
        val job = begin("Clear", session, dimension) ?: return busyOrMissing()
        find(job, "SkysMapExposer JourneyMap clear") { findClear(job, rule, regions) }
        return "Clearing ${rule.what} from JourneyMap's map…"
    }

    /** The dimension you are in, what [kind] takes off its map, and the regions that may hold any; or why not. */
    private fun clearPlan(kind: ClearRules.Kind, box: MapBorder.Box?): Pair<Triple<String, ClearRules.Rule, List<Pair<Int, Int>>>?, String?> {
        val dimension = here() ?: return null to "Not in a world"
        val folder = JourneyMapFiles.dayFolder(dimension) ?: return null to "JourneyMap has no map folder for this world yet"
        val name = Ui.dimensionName(dimension) ?: dimension
        val (rule, why) = ClearRules.of(kind, box, dimension, name) { MapAge.of(dimension) { x, z -> JourneyMapFiles.regionFile(folder, x, z) } }
        rule ?: return null to why
        val regions = Files.list(folder).use { files ->
            files.toList().mapNotNull { REGION_FILE.matchEntire(it.fileName.toString())?.destructured?.let { (x, z) -> x.toInt() to z.toInt() } }
        }.filter { (x, z) -> rule.mayHold(x, z) }
        return Triple(dimension, rule, regions) to null
    }

    private fun findClear(job: Job, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>) {
        job.total = regions.size
        job.finding = false
        for ((rx, rz) in job.nearestFirst(regions)) {
            if (job.cancelled) break
            // Which chunks go is worked out on the game thread (chunk dates are kept there); the
            // pixels are cleared on the writer thread.
            val clears = java.util.BitSet(CHUNKS * CHUNKS)
            val prepare = {
                for (chunkZ in 0 until CHUNKS) for (chunkX in 0 until CHUNKS) {
                    if (rule.clears(rx * CHUNKS + chunkX, rz * CHUNKS + chunkZ)) clears.set(chunkZ * CHUNKS + chunkX)
                }
            }
            val handed = queue(job, Edit(rx, rz, prepare = prepare) { pixels, _ ->
                var changed = false
                for (chunkZ in 0 until CHUNKS) for (chunkX in 0 until CHUNKS) {
                    if (!clears.get(chunkZ * CHUNKS + chunkX)) continue
                    for (z in chunkZ * 16 until chunkZ * 16 + 16) for (x in chunkX * 16 until chunkX * 16 + 16) {
                        val i = z * JourneyMapFiles.REGION + x
                        if (pixels[i] != 0) { pixels[i] = 0; changed = true }
                    }
                }
                changed
            })
            if (!handed) break
        }
    }

    // ---- running an edit ----

    /** Whether a restore is still taking chunks back out of JourneyMap's chunk cache, off the client thread. */
    @Volatile private var withdrawing = false

    private fun begin(name: String, session: Session?, dimension: String, keepInCache: Boolean = false): Job? {
        if (job != null || withdrawing || Backups.restoring) return null
        val folder = JourneyMapFiles.dayFolder(dimension) ?: return null
        Minecraft.getInstance().player ?: return null
        // Each edit's copies go into a batch of their own, so it can be put back in one go.
        Backups.forget()
        val label = Backups.label(Ui.dimensionName(dimension) ?: dimension, MapLayers.SURFACE)
        val backups = Backups.batchFolder(label, Backups.Origin(dimension, MapLayers.SURFACE, folder, Backups.server())) ?: return null
        val started = Job(name, session, dimension, folder, backups, label)
        if (keepInCache && JourneyMapCacheWrites.working) started.cache = JourneyMapCacheWrites.Batch(dimension, JourneyMapCacheWrites.ledgerIn(backups))
        job = started
        return started
    }

    private fun busyOrMissing(): String = when {
        job != null -> "Something is already being written into JourneyMap's map"
        withdrawing -> "A restore is still taking its chunks back out of JourneyMap's chunk cache; try again in a moment"
        Backups.restoring -> "A restore is still putting regions back; try again in a moment"
        else -> "JourneyMap has no map folder for this world yet"
    }

    private fun find(job: Job, thread: String, find: () -> Unit) =
        job.findOff(thread, failed = { why -> job.error = why }, after = { closeBlueMap(job) }, find = find)

    /** Closes [job]'s own connection to BlueMap, if it opened one. */
    private fun closeBlueMap(job: Job) {
        if (job.session != null && job.what == "Download") runCatching { job.blueMap?.close() }
    }

    /** Hands [edit] to the client thread; false once cancelled. */
    private fun queue(job: Job, edit: Edit): Boolean {
        // The cache's writing keeps up, or the finding waits for it: a region's columns take memory.
        while (!job.cancelled && (job.cache?.pending ?: 0) > MAX_CACHE_BEHIND) Thread.sleep(50)
        return job.hand(edit)
    }

    fun cancel(): Boolean {
        val running = job ?: return false
        running.cancelled = true
        return true
    }

    fun status(): String? {
        val running = job ?: return null
        val waitingNote = if (running.waiting.isNotEmpty()) ", ${running.waiting.size} waiting for JourneyMap to let go of them" else ""
        return if (running.finding) "${running.what}: finding the regions…"
        else "${running.title}: ${running.done.get()} of ${running.total} regions, ${running.changed} changed$waitingNote"
    }

    /** Leaving a world: the edit stops and what was waiting is dropped. */
    fun forget() {
        val running = job ?: return
        running.cancelled = true
        job = null
        // Writes already handed over finish; what they changed shows when you come back.
        running.writer.shutdown()
        RegionJob.last = null
        // What was handed to the chunk cache is written, then its files let go of, and its thread ends.
        running.cache?.close { chunks -> if (chunks > 0) Log.info("{}: {} chunks kept in JourneyMap's chunk cache before leaving", running.title, chunks) }
        closeBlueMap(running)
        if (running.waiting.isNotEmpty()) Log.info("{} region(s) of JourneyMap's map were still open in JourneyMap and were not changed", running.waiting.size)
    }

    /**
     * Client thread, every tick: tells JourneyMap about regions the writer finished, hands it the next
     * one (keeping at most [MAX_WRITING] in hand, as each holds a region's pixels), and retries
     * waiting ones every so often.
     */
    fun tick() {
        val running = job ?: return
        while (true) afterWrite(running, running.written.poll() ?: break)
        if (running.writing.get() < MAX_WRITING) running.ready.poll()?.let { change(running, it) }
        val now = System.currentTimeMillis()
        if (running.cancelled) {
            running.leftOpen += running.waiting.size
            running.waiting.clear()
        } else if (running.waiting.isNotEmpty() && now - running.retriedAt > RETRY_MS) {
            running.retriedAt = now
            for ((at, waited) in running.waiting.entries.toList()) {
                val (edit, since) = waited
                if (!JourneyMapFiles.held(running.folder.parent, edit.regionX, edit.regionZ)) {
                    running.waiting.remove(at)
                    write(running, edit)
                } else if (now - since > WAIT_MS) {
                    running.waiting.remove(at)
                    running.skipped.add(edit.regionX, edit.regionZ, KEPT_OPEN)
                }
            }
        }
        status()?.let(running::sayProgress)
        if (running.found && running.ready.isEmpty() && running.waiting.isEmpty() && running.writing.get() == 0 && running.written.isEmpty()) finish(running)
    }

    private fun change(job: Job, edit: Edit) {
        job.done.incrementAndGet()
        edit.prepare?.invoke()
        if (JourneyMapFiles.held(job.folder.parent, edit.regionX, edit.regionZ)) {
            // Open in JourneyMap: changed in its memory, shown at once and saved by it, as Xaero's
            // regions are refreshed while its map is open. Waits only if this JourneyMap will not take it.
            if (writeHeld(job, edit)) return
            // Each waiting edit holds a region's pixels; past a few, the rest are named as skipped.
            if (job.waiting.size < MAX_WAITING) job.waiting[edit.regionX to edit.regionZ] = edit to System.currentTimeMillis()
            else job.skipped.add(edit.regionX, edit.regionZ, KEPT_OPEN)
            return
        }
        write(job, edit)
    }

    /**
     * On the writer thread: changes the region's file, after a backup, if [Edit.apply] changes
     * anything; [afterWrite] then tells JourneyMap on the game thread.
     */
    private fun write(job: Job, edit: Edit) {
        job.writing.incrementAndGet()
        job.writer.execute {
            val file = JourneyMapFiles.regionFile(job.folder, edit.regionX, edit.regionZ)
            val result = try {
                val pixels = JourneyMapFiles.read(file)
                if (pixels == null) {
                    Written(edit, null, unreadable = true)
                } else {
                    val changed = edit.apply(pixels, file)
                    edit.cache?.invoke(pixels)
                    if (changed) {
                        JourneyMapFiles.backUp(file, job.backups.resolve(file.fileName))
                        JourneyMapFiles.write(file, pixels)
                    }
                    Written(edit, pixels.takeIf { changed })
                }
            } catch (e: Exception) {
                Log.warn("Could not change JourneyMap's region {}, {}: {}", edit.regionX, edit.regionZ, e.toString())
                Written(edit, null)
            }
            // Added before the count drops, so the job never looks finished with a result unread.
            job.written.add(result)
            job.writing.decrementAndGet()
        }
    }

    /** Client thread: a region the writer finished, told to JourneyMap. */
    private fun afterWrite(job: Job, done: Written) {
        val edit = done.edit
        if (done.unreadable) return run { job.skipped.add(edit.regionX, edit.regionZ, UNREADABLE) }
        val pixels = done.pixels ?: return
        // JourneyMap may have opened the region while it was being written, from the file as it was.
        JourneyMapFiles.heldDay(job.folder.parent, job.dimensionId, edit.regionX, edit.regionZ)?.let { JourneyMapFiles.replaceHeld(it, pixels) }
        JourneyMapFiles.written(job.dimensionId, job.folder, edit.regionX, edit.regionZ, exists = true)
        job.changed++
        JourneyMapTerrain.changed(job.dimensionId, edit.regionX, edit.regionZ)
    }

    /** Changes a region JourneyMap holds, in its memory, after a backup of it as held; false if that cannot be done here. */
    private fun writeHeld(job: Job, edit: Edit): Boolean {
        // Held, but not its day picture: nothing of JourneyMap's would be written over the file.
        val holder = JourneyMapFiles.heldDay(job.folder.parent, job.dimensionId, edit.regionX, edit.regionZ)
            ?: return true.also { write(job, edit) }
        val pixels = JourneyMapFiles.pixelsOf(holder) ?: return false
        val before = pixels.copyOf()
        val file = JourneyMapFiles.regionFile(job.folder, edit.regionX, edit.regionZ)
        return try {
            val changed = edit.apply(pixels, file)
            edit.cache?.invoke(pixels)
            if (!changed) return true
            JourneyMapFiles.backUpHeld(before, job.backups.resolve(file.fileName))
            if (!JourneyMapFiles.replaceHeld(holder, pixels)) return false
            job.changed++
            JourneyMapTerrain.changed(job.dimensionId, edit.regionX, edit.regionZ)
            true
        } catch (e: Exception) {
            Log.warn("Could not change JourneyMap's region {}, {}: {}", edit.regionX, edit.regionZ, e.toString())
            true
        }
    }

    private fun finish(job: Job) {
        job.endedAt = System.currentTimeMillis()
        this.job = null
        job.writer.shutdown()
        // A copy with no regions in it would only be in the way of the next restore: gone once the cache is done with it.
        val dropIfEmpty = { if (!Backups.hasCopies(job.backups)) runCatching { job.backups.toFile().deleteRecursively() } }
        val cache = job.cache
        if (cache == null) dropIfEmpty()
        else cache.close { chunks ->
            if (chunks > 0) Log.info("{}: {} chunks kept in JourneyMap's chunk cache, for saving terrain files", job.title, chunks)
            dropIfEmpty()
        }
        val leftNote = if (job.leftOpen > 0) "; ${job.leftOpen} open in JourneyMap left as they were" else ""
        val head = job.error?.let { "$it ${job.changed} region(s) changed before it stopped$leftNote." }
            ?: "${job.title} ${if (job.cancelled) "stopped" else "done"}: ${job.changed} region(s) changed$leftNote."
        Log.info("{} {} in {}: {} regions changed, {} skipped{}", job.title, if (job.cancelled || job.error != null) "stopped" else "finished", job.took(), job.changed, job.skipped.size,
            job.fetchNote())
        val batch = if (job.changed > 0) Backups.batchName(job.label) else null
        batch?.let { Backups.changed(".png", job.title.replaceFirstChar(Char::lowercase), it) }
        val restore = batch?.let { Backups.undoButton() }
        Minecraft.getInstance().player?.sendSystemMessage(job.endLine(head, restore))
    }

    /** The map you are in, where a copy that does not say where it came from goes. */
    fun backupTarget(): Backups.Target? {
        val dimension = here() ?: return null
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
        val target = backupTarget() ?: return "JourneyMap has no map folder for this world yet"
        val root = Backups.backupRoot() ?: return "This server has no folder for copies"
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
            done(error ?: "Copied $copied regions of JourneyMap's ${Ui.dimensionName(target.dimensionId) ?: target.dimensionId} map as $name")
        }
        return "Copying ${files.size} regions of JourneyMap's map…"
    }

    /**
     * Puts copy [preview] back into JourneyMap's map: a region JourneyMap holds in memory is put back
     * there, as a download changes it, the rest as files; and the chunks the edit put in JourneyMap's
     * chunk cache are taken back out. What was done and a note, or why not.
     */
    fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? {
        if (job != null || withdrawing || Backups.restoring) return "Wait for what is being written to finish, or cancel it first"
        val root = Backups.backupRoot() ?: return "This server has no folder for copies"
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
                done(null, "Could not put the copy back: ${error?.message ?: error?.javaClass?.simpleName}. The log says more.")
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
                withdrawing = true
                background("SkysMapExposer JourneyMap cache restore") {
                    try {
                        val taken = JourneyMapCacheWrites.withdraw(dimension, ledger)
                        if (taken > 0) Log.info("Restore: took {} chunks back out of JourneyMap's chunk cache", taken)
                    } finally {
                        withdrawing = false
                    }
                }
            }
            Log.info("Put back {} regions of {} into JourneyMap's {}; what was there is in {}", restored.regions.size, preview.name, preview.target.folder, restored.before)
            if (held > 0) "$held are open in JourneyMap, which would not take them back; move away from them and restore again" else null
        } catch (e: Throwable) {
            Log.error("Could not tell JourneyMap about the restored regions of '${preview.name}'", e)
            "They are back in the files; JourneyMap shows them after rejoining"
        }
    }

    /** This mod's folder for the server you are on, whether or not it has a BlueMap, where backups go. */
    fun serverFolder(): Path? = Session.current?.folder
        ?: MapExposerClient.addressOf(Minecraft.getInstance())?.let(Session::folderFor)

    private fun here(): String? = Minecraft.getInstance().level?.dimension()?.identifier()?.toString()

    private val REGION_FILE = Regex("""(-?\d{1,7}),(-?\d{1,7})\.png""")
    private const val CHUNKS = JourneyMapFiles.REGION / 16
    private const val UNREADABLE = "JourneyMap's file of it couldn't be read; the log says why"
    private const val QUEUE = 4
    private const val MAX_WAITING = 32
    private const val RETRY_MS = 2_000L
    /** Regions handed to the writer and not yet back, at most: each holds a region's pixels. */
    private const val MAX_WRITING = 2
    /** How long a region may stay open in JourneyMap before it is skipped, as Xaero's wait for a region to load. */
    private const val WAIT_MS = 60_000L
    private const val KEPT_OPEN = "JourneyMap kept it open; move away from it and download it again"
    private const val MAX_CACHE_BEHIND = 3
}
