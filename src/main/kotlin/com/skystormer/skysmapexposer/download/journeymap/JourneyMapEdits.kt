package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.overlay.journeymap.RegionPicture
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapShared
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.NotCopied
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.ChunkCount
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.LandPatch
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.download.UnreadableRegion
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import com.skystormer.skysmapexposer.terrain.NaturalLook
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Changing JourneyMap's own map ([JourneyMapFiles]), as Download and Clear change Xaero's, in the
 * dimension its map shows ([JourneyMapAdapter.shownDimension]) or the one asked for:
 *  - download ([download]): BlueMap's shaded colours (what BlueMap's terrain shows on JourneyMap)
 *    into JourneyMap's day map, for a region or everything, only where it has nothing or over it;
 *  - clear ([clearTarget], [startClear], asked as on Xaero's by [ClearRules]): chunks from before the season began, or wholly past the world
 *    border, taken off it;
 *  - a shared map file ([addShared]), coloured as JourneyMap colours its own ([JourneyMapShared]).
 *
 * All run the same way ([RegionJob], as Xaero's do), and end with the same line. Regions are found
 * off the client thread, changed on the job's own writer thread, up to [MAX_WRITING] at once, and
 * told to JourneyMap on the client thread. Each is copied aside into this edit's own batch of copies
 * ([Backups]) before it changes, which `/mapexposer restore` puts back ([restore]), as on Xaero's
 * map. A region JourneyMap holds in memory, and that this JourneyMap won't let be changed there, is
 * not written (it would write its own over it): it waits until JourneyMap lets go, and the edit
 * isn't over until it has, as Xaero's waits for its regions to load and save, so a second edit can
 * never start under it.
 *
 * Only the day map: its night, topo and biome maps of what was added are drawn, and wiped again,
 * from its chunk cache ([JourneyMapOtherMaps]); its cave maps are its own to make as you explore.
 */
internal object JourneyMapEdits {

    /**
     * One region to change: [apply] changes its pixels in place, and counts the chunks it changed; then [cache]
     * is shown the region's pixels as they now are, to put in JourneyMap's chunk cache what took
     * ([JourneyMapCacheWrites]). [prepare] runs on the game thread first, for what may only be read
     * there (a clear's chunk dates); [apply] and [cache] may then run on the writer thread.
     */
    private class Edit(
        val regionX: Int,
        val regionZ: Int,
        val cache: ((IntArray) -> Unit)? = null,
        val prepare: (() -> Unit)? = null,
        /** The chunk cache has it already, so it goes on after a cancel too. */
        val begun: Boolean = false,
        /** Told once the region is as [apply] made it: on the game thread, or, if you left meanwhile, the writer's ([forget]). */
        val wrote: (() -> Unit)? = null,
        val apply: (IntArray, Path) -> ChunkCount,
    )

    /**
     * What the writer thread did with an [Edit]: the pixels written, or null if nothing changed or it
     * [failed] (why it is skipped). For a region JourneyMap held, [before] is its picture as it was
     * taken and [native] the new one as the game holds pictures ([JourneyMapFiles.toNative]), and
     * nothing is written: the game thread hands JourneyMap what changed.
     */
    private class Written(
        val edit: Edit, val pixels: IntArray?, val changed: ChunkCount = ChunkCount(), val failed: String? = null,
        val before: IntArray? = null, val native: IntArray? = null,
        /** The region's file as it was read, before the change, for a region not held then. */
        val was: IntArray? = null,
    )

    private class Job(kind: RegionJob.Kind, session: Session?, dimension: String, val folder: Path) :
        RegionJob<Edit>(kind, dimension, QUEUE, MapLayers.SURFACE, ".png", session) {
        /** Its batch of copies, named by its [label] as its [Undo] is. */
        lateinit var backups: Path
        /** Stopped by an error in [tick]: only what the writer still has is waited for ([drain]). */
        var crashed = false
        /** Downloaded and shared columns into JourneyMap's chunk cache, or, for a clear, back out of it. */
        var cache: JourneyMapCacheWrites.Batch? = null
        /** Everything is written but what [cache] still has: the job is not over, nor can it be undone, until that is ([finish]). */
        var closing = false
        /** Set once [cache] is done, off the game thread. */
        @Volatile var cacheOver = false
        /** What [cache] had left when last looked at, and since when ([closed]). */
        var cacheLeft = 0
        var cacheSince = 0L
        /** Edits for regions JourneyMap held when their turn came, by region, and since when. */
        val waiting = LinkedHashMap<Pair<Int, Int>, Pair<Edit, Long>>()
        var retriedAt = 0L
        /** The edit whose turn it is, while JourneyMap still saves what it had of its region. */
        var next: Edit? = null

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

    // ---- download ----

    /**
     * Downloads BlueMap into [into]'s map, else the one JourneyMap's map shows; [area] (chunks,
     * inclusive) for those chunks only. What to tell you.
     */
    fun download(unexploredOnly: Boolean, area: ShareFormat.Area?, into: String?): String {
        val session = Session.current ?: return Ui.text("skysmapexposer.common.no_bluemap")
        val dimension = into ?: JourneyMapAdapter.shownDimension() ?: return Ui.text("skysmapexposer.common.not_in_world")
        val mapId = session.server.markersFor(dimension)
            ?: return Ui.text("skysmapexposer.download.no_bluemap_map_set", Ui.dimensionName(dimension))
        // The day map is the surface; in the Nether only a map of the roof belongs in it. Decided as on
        // Xaero's map, still checking included; only the inside is said JourneyMap's way.
        // Which BlueMap's map shows is only asked with a ceiling, as on Xaero's map.
        val view by lazy { session.view(mapId) }
        val (layer, why) = MapLayers.downloadLayer(MapLayers.SURFACE, SeaFloor.hasCeiling(dimension)) { view }
        if (layer == null) return if (view == null) why!! else Ui.text("skysmapexposer.edit.bluemaps_map_here_shows")
        val (job, cannot) = begin(RegionJob.Kind.download(), session, dimension, keepInCache = true)
        job ?: return cannot!!
        val biomes = JourneyMapImportedBiomes.folder(dimension)
        val registries = Minecraft.getInstance().level!!.registryAccess()
        val blocks = area?.let(BlockArea::ofChunks)
        // Season dates, made here on the client thread, where they are read.
        val age = if (unexploredOnly) JourneyMapFiles.dayFolder(dimension)?.let { JourneyMapFiles.age(dimension, it) } else null
        // The chunk cache, when the download writes into it too, for the room check: asked here, on
        // the client thread, as the day folder is.
        val cacheFolder = if (job.cache != null) JourneyMapFiles.chunkCacheFolder(dimension) else null
        val quality = Config.downloadQuality
        val look = Config.detailedLook
        val lights = JourneyMapLights.folder(session.folder, dimension)
        job.findOff("SkysMapExposer JourneyMap download") { findDownload(job, mapId, blocks, unexploredOnly, biomes, registries, age, cacheFolder, quality, look, lights) }
        Log.info("Download from BlueMap map '{}' into JourneyMap's {} started: {}{}", mapId, dimension,
            blocks?.let { "blocks ${it.minX}, ${it.minZ} to ${it.maxX}, ${it.maxZ}" } ?: "everything BlueMap has", if (unexploredOnly) " (unexplored only)" else "")
        return Ui.text("skysmapexposer.download.downloading_with_note", "")
    }

    /**
     * Finds what BlueMap has in [blocks], or everywhere, and hands each region's colours over. Only
     * unexplored: a region your map has everywhere is skipped, and only BlueMap's tiles over its
     * gaps are fetched for the rest, as for Xaero's map; chunks from before the season ([age]) count
     * as gaps. [cacheFolder] is JourneyMap's chunk cache when it is written to too. Finding thread.
     */
    private fun findDownload(
        job: Job, mapId: String, blocks: BlockArea?, unexploredOnly: Boolean, biomes: Path?, registries: net.minecraft.core.RegistryAccess, age: MapAge?,
        cacheFolder: Path?, quality: Config.DownloadQuality, look: Config.DetailedLook, lights: Path,
    ) {
        val session = Session.current
        val blueMap = job.blueMap!!
        val found = job.findOnBlueMap(blueMap, mapId, blocks) ?: return
        val (kind, typical) = if (cacheFolder != null) "journeymap" to DownloadCheck.JOURNEYMAP_REGION else "journeymap-picture" to DownloadCheck.JOURNEYMAP_PICTURE
        job.checkBeforeWriting(found, blocks, listOfNotNull(job.folder, cacheFolder), kind, typical, quality, unexploredOnly)?.let { why -> return job.refuse(why) }
        val detailed = job.detailed(blueMap, mapId, quality)?.also { it.natural = look == Config.DetailedLook.NATURAL }
        // In the Explored look JourneyMap paints the day map from the blocks itself.
        val painter = if (look == Config.DetailedLook.EXPLORED) JourneyMapPainter.of(job.dimensionId) else null
        // The biomes, guessed by the same guide as for Xaero's map, and kept for JourneyMap ([JourneyMapImportedBiomes]).
        val guide = if (Config.guessBiomes && biomes != null) BiomeGuide.forDimension(job.dimensionId) else null
        // The block for each colour, as JourneyMap would draw it, by the same guesser as for Xaero's map.
        val guesser = BlockGuesser(registries, job.dimensionId, JourneyMapShared::baseColour)
        // Each region's chunks from before the season, until it is handed over; none kept for a region
        // with no gaps, which is skipped before it gets there. Regions are found one at a time, so the
        // next region's look drops what a region skipped since (BlueMap had nothing over its gaps) left.
        val olds = HashMap<Pair<Int, Int>, java.util.BitSet>()
        val gapsOf = if (!unexploredOnly) null else { rx: Int, rz: Int ->
            olds.clear()
            val old = oldChunks(job, age, rx, rz)
            gaps(job.folder, rx, rz, blocks, old).also { if (old != null && !it.isEmpty) olds[rx to rz] = old }
        }
        job.forEachBlueMapRegion(found, blocks, guide, gapsOf, detailed, keepAround = painter != null) { region, detail ->
            val rx = region.regionX
            val rz = region.regionZ
            val columns = if (job.cache == null && painter == null) null else try {
                downloadColumns(region, detail, guesser)
            } catch (e: Exception) {
                Log.warn("Could not work out the blocks of region {}, {} for JourneyMap: {}", rx, rz, e.toString())
                null
            }
            val painted = if (columns == null) null else painter?.paint(columns) { cx, cz -> region.around?.let { flatChunk(it, cx, cz, guesser, columns) } }?.also { landOnly(it, columns) }
            val picture = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION) { i ->
                // Nothing painted: water, or a block JourneyMap has no colour for (black).
                painted?.get(i)?.takeIf { isPainted(it) && region.colour[i] != 0 }
                    ?: detail?.picture(i, region) ?: region.shaded(i % JourneyMapFiles.REGION, i / JourneyMapFiles.REGION)
            }
            val guess = region.guess
            if (guess != null && biomes != null) {
                runCatching { JourneyMapImportedBiomes.addGuess(biomes, rx, rz, guess) { px, pz -> picture[pz * JourneyMapFiles.REGION + px] ushr 24 != 0 } }
                    .onFailure { Log.warn("Could not keep the biomes of region {}, {}: {}", rx, rz, it.toString()) }
            }
            val old = olds.remove(rx to rz)
            val taken = if (detail != null) java.util.BitSet(picture.size) else null
            // The chunks with nothing but BlueMap's land once this is written ([DownloadedGround]). Also those at the edge of the
            // download, of which it has only a part, where your map had nothing.
            val whole = ArrayList<Pair<Int, Int>>()
            fun wholeAt(chunk: Int) {
                if (region.countInChunk(chunk % CHUNKS, chunk / CHUNKS) == 256) whole += rx * CHUNKS + chunk % CHUNKS to rz * CHUNKS + chunk / CHUNKS
            }
            // The chunks your map had nothing of (or only from before the season), whose biome is now the download's guess.
            val guessed = ArrayList<Pair<Int, Int>>()
            // The chunks written, whose lamps the night map draws in the Natural look ([JourneyMapLights]).
            val lit = HashMap<Int, Boolean>()
            val light = if (detail?.natural == null) null
            else ByteArray(picture.size) { i -> if (detail.hasColumn(i)) detail.columns.light[i] else region.light[i] }
            val noteWhole: () -> Unit = {
                session?.let {
                    DownloadedGuesses.note(it, job.dimensionId, guessed)
                    DownloadedGround.note(it, job.dimensionId, whole, job.folder)
                }
                JourneyMapLights.note(lights, rx, rz, lit, light, keptIn(job, rx, rz)) { x, z -> JourneyMapOtherMaps.changed(job.dimensionId, x, z) }
            }
            queue(job, Edit(rx, rz, columns?.let { cacheWhereTaken(job, it, picture, taken) }, wrote = noteWhole) { pixels, _ ->
                whole.clear()
                guessed.clear()
                lit.clear()
                if (!unexploredOnly) {
                    for (chunk in 0 until CHUNKS * CHUNKS) wholeAt(chunk)
                    chunksOf(picture).forEach { lit[it] = false }
                }
                merge(pixels, picture, unexploredOnly, old, taken) { chunk, fresh ->
                    lit[chunk] = true
                    if (fresh && old?.get(chunk) != true && region.countInChunk(chunk % CHUNKS, chunk / CHUNKS) != 256) whole += rx * CHUNKS + chunk % CHUNKS to rz * CHUNKS + chunk / CHUNKS
                    if (fresh) guessed += rx * CHUNKS + chunk % CHUNKS to rz * CHUNKS + chunk / CHUNKS
                    if (fresh && unexploredOnly) wholeAt(chunk)
                }
            })
        }
    }

    /** The chunks of [patch] as JourneyMap paints them, for live sync; null where it cannot. Off the client thread. */
    fun paintLive(patch: WorldMapLivePatch, registries: net.minecraft.core.RegistryAccess): IntArray? {
        val painter = JourneyMapPainter.of(patch.dimension) ?: return null
        val guesser = BlockGuesser(registries, patch.dimension, JourneyMapShared::baseColour)
        val columns = downloadColumns(patch.picture, null, guesser)
        // The picture has a strip of the chunks beside them too. JourneyMap takes the rest of such a chunk
        // for a hole, and draws a line along it: they come from the ground around, with only the holes
        // BlueMap has, or not at all ([WorldMapLivePatch.ground]).
        for (i in columns.chunks.indices) if (!patch.replace.get(i) && !patch.fillEmpty.get(i)) columns.chunks[i] = null
        val around = NaturalLook.Around(patch.regionX, patch.regionZ).also { patch.ground.values.forEach(it::fill) }
        return painter.paint(columns) { cx, cz ->
            if (besideAny(columns, cx, cz)) flatChunk(around, cx, cz, guesser, columns, patch.picture.guess) else null
        }?.also { landOnly(it, columns) }
    }

    /** The land in [patch] as JourneyMap paints it, for its live writer; null where it cannot. Off the client thread. */
    fun paintLand(patch: LandPatch): IntArray? = JourneyMapPainter.of(patch.dimension)?.paint(patch.land) { cx, cz ->
        // JourneyMap takes a chunk it does not have for a hole, and draws a line along it.
        if (!besideAny(patch.land, cx, cz)) null else patch.beside(cx, cz) ?: carriedOn(patch.land, cx, cz)
    }

    /** A chunk beside those of [region], as if their edges just carried on: flat to the shading, so no line is drawn there. */
    internal fun carriedOn(region: SharedTerrain.Region, chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk {
        val out = SharedTerrain.SharedChunk()
        val x0 = (chunkX - region.regionX * CHUNKS) * 16
        val z0 = (chunkZ - region.regionZ * CHUNKS) * 16
        for (x in 0 until 16) for (z in 0 until 16) {
            var nearest = Int.MAX_VALUE
            for (nx in maxOf(0, (x0 shr 4) - 1)..minOf(CHUNKS - 1, (x0 shr 4) + 1)) for (nz in maxOf(0, (z0 shr 4) - 1)..minOf(CHUNKS - 1, (z0 shr 4) + 1)) {
                val from = region.chunks[nz * CHUNKS + nx] ?: continue
                val px = (x0 + x).coerceIn(nx * 16, nx * 16 + 15)
                val pz = (z0 + z).coerceIn(nz * 16, nz * 16 + 15)
                val away = kotlin.math.abs(x0 + x - px) + kotlin.math.abs(z0 + z - pz)
                if (away >= nearest) continue
                nearest = away
                copyColumn(from, (px and 15) * 16 + (pz and 15), out, x * 16 + z)
            }
        }
        return out
    }

    private fun copyColumn(from: SharedTerrain.SharedChunk, i: Int, to: SharedTerrain.SharedChunk, o: Int) {
        to.state[o] = from.state[i]
        to.height[o] = from.height[i]
        to.top[o] = from.top[i]
        to.biome[o] = from.biome[i]
        to.light[o] = from.light[i]
        to.glowing[o] = from.glowing[i]
        to.overlays[o] = from.overlays[i]
        to.bed[o] = from.bed[i]
        to.bedBelow[o] = from.bedBelow[i]
    }

    /** Whether chunk ([chunkX], [chunkZ]) of the world touches one that [region] has. */
    internal fun besideAny(region: SharedTerrain.Region, chunkX: Int, chunkZ: Int): Boolean {
        val x = chunkX - region.regionX * CHUNKS
        val z = chunkZ - region.regionZ * CHUNKS
        for (nz in maxOf(0, z - 1)..minOf(CHUNKS - 1, z + 1)) for (nx in maxOf(0, x - 1)..minOf(CHUNKS - 1, x + 1)) {
            if (region.chunks[nz * CHUNKS + nx] != null) return true
        }
        return false
    }

    /** Takes the water out of a [painted] region: JourneyMap draws it one flat blue, where BlueMap's flat tiles and 3D ones show depth. */
    internal fun landOnly(painted: IntArray, columns: SharedTerrain.Region) {
        for (i in painted.indices) if (isWater(columns, i)) painted[i] = 0
    }

    /** Whether pixel [i] of the region of [columns] is water, seen from above. */
    private fun isWater(columns: SharedTerrain.Region, i: Int): Boolean {
        val px = i % JourneyMapFiles.REGION
        val pz = i / JourneyMapFiles.REGION
        return columns.chunks[(pz shr 4) * CHUNKS + (px shr 4)]?.overlays?.get((px and 15) * 16 + (pz and 15)) != null
    }

    /** Whether JourneyMap painted [colour]: not see-through, nor black, a block it has no colour for. */
    fun isPainted(colour: Int): Boolean = colour ushr 24 == 255 && colour and 0xFFFFFF != 0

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
        return job.await(asked)?.takeUnless { it.isEmpty }
    }

    /**
     * BlueMap's [picture] of a region as columns for JourneyMap's chunk cache: each block BlueMap has
     * as the block [guesser] takes its colour for, at its height, over water as deep as it looks,
     * with the guessed biome, as a download writes Xaero's map; only of [chunks] (`z * 32 + x`) if given.
     */
    fun downloadColumns(
        picture: BlueMapPicture.RegionPicture, detail: DetailedBlueMap.Region?, guesser: BlockGuesser, chunks: java.util.BitSet? = null,
    ): SharedTerrain.Region {
        val region = SharedTerrain.Region(picture.regionX, picture.regionZ)
        val pixel = BlockGuesser.Pixel()
        val votes = arrayOfNulls<BiomeVotes>(CHUNKS * CHUNKS)
        for (pz in 0 until BlueMapPicture.REGION) for (px in 0 until BlueMapPicture.REGION) {
            if (picture.colour[pz * BlueMapPicture.REGION + px] == 0) continue
            val index = (pz shr 4) * 32 + (px shr 4)
            if (chunks != null && !chunks.get(index)) continue
            // The guessed biome: JourneyMap's day pictures keep none of their own.
            guesser.decide(picture, detail, px, pz, null, pixel)
            // JourneyMap looks through a carpet, a lantern or glass to what is under it: the block BlueMap's flat colour looks like.
            support(pixel, picture.colour[pz * BlueMapPicture.REGION + px], guesser)
            val chunk = region.chunks[index] ?: SharedTerrain.SharedChunk().also { region.chunks[index] = it }
            val c = (px and 15) * 16 + (pz and 15)
            put(chunk, c, pixel)
            if (detail != null) (votes[index] ?: BiomeVotes().also { votes[index] = it }).add(c, pixel)
        }
        for (index in votes.indices) votes[index]?.settle(region.chunks[index]!!)
        return region
    }

    /**
     * A chunk's biome guesses against the tints of its 3D model: a block with no tint of its own
     * (planks, stone) keeps the guess, so where the tinted ones around it proved that guess wrong it
     * takes theirs. JourneyMap mixes neighbouring biomes' colours, and would show the wrong one.
     */
    internal class BiomeVotes {
        /** A guess, or none, over land or water: an ocean must not settle the land beside it. */
        private data class Guess(val biome: net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>?, val water: Boolean)

        private val guesses = arrayOfNulls<Guess>(256)
        private val found = HashMap<Guess, HashMap<net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>, Int>>()

        fun add(column: Int, pixel: BlockGuesser.Pixel) {
            val guess = Guess(pixel.guess, pixel.water)
            if (pixel.tinted) found.getOrPut(guess) { HashMap() }.merge(pixel.biome, 1, Int::plus) else guesses[column] = guess
        }

        fun settle(chunk: SharedTerrain.SharedChunk) {
            for (c in guesses.indices) {
                val guess = guesses[c] ?: continue
                found[guess]?.maxByOrNull { it.value }?.let { chunk.biome[c] = it.key }
            }
        }
    }

    /** Gives a block that can be seen through ([pixel]) one under it, of BlueMap's [colour] there. */
    private fun support(pixel: BlockGuesser.Pixel, colour: Int, guesser: BlockGuesser) {
        if (pixel.bed == null && !pixel.state.isSolidRender) pixel.bed =
            // Under water that colour is the water's.
            if (pixel.water) net.minecraft.world.level.block.Blocks.GRAVEL.defaultBlockState()
            else guesser.pick(colour, pixel.biome)
    }

    /**
     * Chunk ([chunkX], [chunkZ]) by BlueMap's flat ground [around] a region alone, for the slopes at the
     * edge of [region]; its biomes are [guess]'s inside the region, else the nearest ones there, which
     * JourneyMap blends across the edge. Null where there is none.
     */
    internal fun flatChunk(
        around: NaturalLook.Around, chunkX: Int, chunkZ: Int, guesser: BlockGuesser, region: SharedTerrain.Region,
        guess: com.skystormer.skysmapexposer.biomes.BiomeGuide.Guess? = null,
    ): SharedTerrain.SharedChunk? {
        val inside = Math.floorDiv(chunkX, CHUNKS) == region.regionX && Math.floorDiv(chunkZ, CHUNKS) == region.regionZ
        val chunk = SharedTerrain.SharedChunk()
        val pixel = BlockGuesser.Pixel()
        var any = false
        for (x in 0 until 16) for (z in 0 until 16) {
            val colour = around.colourAt(chunkX * 16 + x, chunkZ * 16 + z)
            if (colour == 0) continue
            any = true
            val height = around.heightAt(chunkX * 16 + x, chunkZ * 16 + z)
            val biome = if (inside) guess?.at(x + (chunkX and 31) * 16, z + (chunkZ and 31) * 16)?.let(guesser::biomeKey) else null
            guesser.decide(colour, height, biome, pixel)
            pixel.height = height
            pixel.light = 0
            pixel.bed = null
            pixel.bedBelow = 1
            support(pixel, colour, guesser)
            put(chunk, x * 16 + z, pixel)
            if (biome == null) nearestBiome(region, chunkX * 16 + x, chunkZ * 16 + z)?.let { chunk.biome[x * 16 + z] = it }
        }
        return chunk.takeIf { any }
    }

    /** The biome of [region]'s column nearest to block ([x], [z]) of the world, or null where it has none there. */
    internal fun nearestBiome(region: SharedTerrain.Region, x: Int, z: Int): net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>? {
        val px = (x - region.regionX * JourneyMapFiles.REGION).coerceIn(0, JourneyMapFiles.REGION - 1)
        val pz = (z - region.regionZ * JourneyMapFiles.REGION).coerceIn(0, JourneyMapFiles.REGION - 1)
        region.chunks[(pz shr 4) * CHUNKS + (px shr 4)]?.let { return it.biome[(px and 15) * 16 + (pz and 15)] }
        // Outside a partial area: the edge of a chunk next to it.
        for ((dx, dz) in listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1, -1 to -1, 1 to -1, -1 to 1, 1 to 1)) {
            val cx = (px shr 4) + dx
            val cz = (pz shr 4) + dz
            if (cx !in 0 until CHUNKS || cz !in 0 until CHUNKS) continue
            val chunk = region.chunks[cz * CHUNKS + cx] ?: continue
            return chunk.biome[px.coerceIn(cx * 16, cx * 16 + 15).and(15) * 16 + pz.coerceIn(cz * 16, cz * 16 + 15).and(15)]
        }
        return null
    }

    /** Column [c] of [chunk] as [pixel] has it. */
    private fun put(chunk: SharedTerrain.SharedChunk, c: Int, pixel: BlockGuesser.Pixel) {
        chunk.state[c] = pixel.state
        chunk.bed[c] = pixel.bed
        chunk.bedBelow[c] = pixel.bedBelow.toShort()
        chunk.biome[c] = pixel.biome
        chunk.light[c] = pixel.light
        chunk.top[c] = pixel.height.toShort()
        chunk.height[c] = pixel.ground.toShort()
        if (pixel.water) {
            chunk.overlays[c] = listOf(SharedTerrain.SharedOverlay(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(), pixel.light, false, pixel.waterOpacity))
        } else {
            chunk.glowing[c] = pixel.glowing
        }
    }

    /**
     * For an [Edit]: once its region's pixels are as they will stay, [columns] into JourneyMap's chunk
     * cache wherever the picture took this edit's colour ([picture]), so the cache shows what the map
     * shows; not where your own map stayed, or where nothing was put.
     */
    private fun cacheWhereTaken(job: Job, columns: SharedTerrain.Region, picture: IntArray, changed: java.util.BitSet? = null): ((IntArray) -> Unit)? {
        val batch = job.cache ?: return null
        return { pixels ->
            val taken = changed ?: java.util.BitSet(pixels.size).also { used ->
                for (i in pixels.indices) if (picture[i] ushr 24 != 0 && pixels[i] == picture[i]) used.set(i)
            }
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
            return Ui.text("skysmapexposer.edit.this_map_journeymaps_day", SharedTerrain.layerName(file.layer), name)
        }
        val (job, cannot) = begin(RegionJob.Kind.adding(file.from), null, file.dimensionId, keepInCache = true)
        job ?: return cannot!!
        val biomes = JourneyMapImportedBiomes.folder(file.dimensionId)
        val age = if (unexploredOnly) JourneyMapFiles.dayFolder(file.dimensionId)?.let { JourneyMapFiles.age(file.dimensionId, it) } else null
        // Where the night map looks for lamps, with a BlueMap here or not.
        val server = serverFolder()
        job.findOff("SkysMapExposer JourneyMap shared map") { findShared(job, file, unexploredOnly, biomes, age, server) }
        Log.info("Adding {} ({} regions of the {}) to JourneyMap's map{}", file.path.fileName, file.entries.size, file.dimensionId, if (unexploredOnly) " (unexplored only)" else "")
        return Ui.text("skysmapexposer.download.adding_players_map", file.from)
    }

    private fun findShared(job: Job, file: SharedTerrain.Opened, unexploredOnly: Boolean, biomes: Path?, age: MapAge?, server: Path?) {
        val session = Session.current
        val entries = file.entries.associateBy { it.regionX to it.regionZ }
        job.checkCopies(entries.keys, job.folder, job.friendsLine(entries.keys, job.folder, unexploredOnly))?.let { why -> return job.refuse(why) }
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
            } catch (e: UnreadableRegion) {
                job.done.incrementAndGet()
                job.skipped.add(rx, rz, SkippedRegions.UNREADABLE)
                continue
            }
            val old = oldChunks(job, age, rx, rz)
            // A friend's map is not in the Natural look: the lamps of a download there go ([JourneyMapLights]).
            val unlit = HashMap<Int, Boolean>()
            // The chunks written, and those your map had nothing of (or only from before the
            // season), whose biomes are now the file's, unconfirmed until you load them.
            val written = ArrayList<Pair<Int, Int>>()
            val unconfirmed = ArrayList<Pair<Int, Int>>()
            // Noted once the region is written, so one that could not be copied first is not taken for the friend's.
            val noteWritten: () -> Unit = {
                session?.let { DownloadedGuesses.note(it, file.dimensionId, unconfirmed) }
                job.records?.let { DownloadedGround.noteFriends(it, file.dimensionId, rx, rz, written, region.explored, job.folder) }
                server?.let {
                    JourneyMapLights.note(JourneyMapLights.folder(it, file.dimensionId), rx, rz, unlit, null, keptIn(job, rx, rz)) { x, z -> JourneyMapOtherMaps.changed(file.dimensionId, x, z) }
                }
            }
            if (!queue(job, Edit(rx, rz, cacheWhereTaken(job, region, picture), wrote = noteWritten) { pixels, _ ->
                    unlit.clear()
                    if (!unexploredOnly) chunksOf(picture).forEach { unlit[it] = false }
                    written.clear()
                    unconfirmed.clear()
                    merge(pixels, picture, unexploredOnly, old) { chunk, fresh ->
                        unlit[chunk] = true
                        val at = rx * CHUNKS + chunk % CHUNKS to rz * CHUNKS + chunk / CHUNKS
                        written += at
                        if (fresh) unconfirmed += at
                    }
                })
            ) {
                break
            }
        }
    }

    /**
     * Puts [picture]'s pixels into [pixels], over your map or only where it has nothing, and over
     * chunks from before the season ([old], index `z * 32 + x`). Counts the chunks changed, as Xaero's
     * are: new where your map had nothing of the chunk, else updated. [wrote] is told each chunk
     * changed, and whether your map had nothing of it before (or only from before the season).
     */
    internal fun merge(
        pixels: IntArray, picture: IntArray, unexploredOnly: Boolean, old: java.util.BitSet? = null, taken: java.util.BitSet? = null,
        wrote: ((Int, Boolean) -> Unit)? = null,
    ): ChunkCount {
        taken?.clear()
        val changed = java.util.BitSet(CHUNKS * CHUNKS)
        val had = java.util.BitSet(CHUNKS * CHUNKS)
        for (i in pixels.indices) {
            val chunk = chunkOf(i)
            if (pixels[i] ushr 24 != 0) had.set(chunk)
            val colour = picture[i]
            if (colour ushr 24 == 0) continue
            // Your own explored pixel, which a fill of only unexplored chunks leaves as it is, unless
            // its chunk is from before the season.
            val yours = unexploredOnly && pixels[i] ushr 24 != 0
            val wasTaken = yours && old?.get(chunk) == true
            if (pixels[i] == colour) {
                if (!yours || wasTaken) taken?.set(i)
                continue
            }
            if (yours && !wasTaken) continue
            pixels[i] = colour
            taken?.set(i)
            changed.set(chunk)
        }
        // Each chunk changed, and whether your map had nothing of it before (or only from before the season).
        if (wrote != null) {
            var chunk = changed.nextSetBit(0)
            while (chunk >= 0) {
                wrote(chunk, !had.get(chunk) || old?.get(chunk) == true)
                chunk = changed.nextSetBit(chunk + 1)
            }
        }
        val updated = changed.clone() as java.util.BitSet
        updated.and(had)
        return ChunkCount(new = changed.cardinality() - updated.cardinality(), updated = updated.cardinality())
    }

    /** The chunks [picture] has anything in. */
    private fun chunksOf(picture: IntArray): Set<Int> = HashSet<Int>().also { for (i in picture.indices) if (picture[i] ushr 24 != 0) it += chunkOf(i) }

    /** The chunk (index `z * 32 + x`) of pixel [i] of a region's picture. */
    private fun chunkOf(i: Int) = (i / JourneyMapFiles.REGION shr 4) * CHUNKS + (i % JourneyMapFiles.REGION shr 4)

    // ---- clear ----

    /** [asked]'s map, else the one JourneyMap shows, the surface; or why it can't be cleared. */
    fun clearTarget(asked: String?): Pair<ClearRules.Target?, String?> {
        val dimension = asked ?: JourneyMapAdapter.shownDimension() ?: return null to Ui.text("skysmapexposer.common.not_in_world")
        val folder = JourneyMapFiles.dayFolder(dimension) ?: return null to Ui.text("skysmapexposer.edit.journeymap_has_no_map")
        return ClearRules.Target(dimension, MapLayers.SURFACE, { JourneyMapFiles.regions(dimension, folder) }) { JourneyMapFiles.age(dimension, folder) } to null
    }

    /** Starts clearing [rule]'s chunks off [regions]; null once started, else why not. */
    fun startClear(target: ClearRules.Target, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>): String? {
        if (target.folder != null && JourneyMapFiles.dayFolder(target.dimensionId)?.toAbsolutePath()?.normalize() != target.folder.toAbsolutePath().normalize()) {
            return Ui.text("skysmapexposer.backup.other_world")
        }
        val (job, cannot) = begin(RegionJob.Kind.clearing(rule), null, target.dimensionId, keepInCache = true)
        job ?: return cannot
        job.findOff("SkysMapExposer JourneyMap clear") { findClear(job, rule, regions) }
        return null
    }

    private fun findClear(job: Job, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>) {
        job.checkCopies(regions, job.folder)?.let { why -> return job.refuse(why) }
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
            // What downloads and shared files filled in of them on JourneyMap's other maps goes too ([JourneyMapOtherMaps]).
            val takeOut: ((IntArray) -> Unit)? = job.cache?.let { cache -> { _ -> cache.clear(rx, rz, clears) } }
            val handed = queue(job, Edit(rx, rz, takeOut, prepare = prepare, wrote = { job.regionDone(rx, rz) }) { pixels, _ ->
                var cleared = 0
                for (chunkZ in 0 until CHUNKS) for (chunkX in 0 until CHUNKS) {
                    if (!clears.get(chunkZ * CHUNKS + chunkX)) continue
                    var any = false
                    for (z in chunkZ * 16 until chunkZ * 16 + 16) for (x in chunkX * 16 until chunkX * 16 + 16) {
                        val i = z * JourneyMapFiles.REGION + x
                        if (pixels[i] != 0) { pixels[i] = 0; any = true }
                    }
                    if (any) cleared++
                }
                ChunkCount(cleared = cleared)
            })
            if (!handed) break
        }
    }

    // ---- running an edit ----

    /**
     * A job of [kind]; [session] for a download. Or, with no job, why it can't start, to tell you:
     * the map busy ([RegionJob.busy]), no map folder, not in a world, or no folder for its copies.
     */
    private fun begin(kind: RegionJob.Kind, session: Session?, dimension: String, keepInCache: Boolean = false): Pair<Job?, String?> {
        if (job != null || RegionJob.busy() != null) {
            return null to (RegionJob.busy() ?: Ui.text("skysmapexposer.download.something_already_being_written"))
        }
        val folder = JourneyMapFiles.dayFolder(dimension) ?: return null to Ui.text("skysmapexposer.edit.journeymap_has_no_map")
        Minecraft.getInstance().player ?: return null to Ui.text("skysmapexposer.common.not_in_world")
        // Each edit's copies go into a batch of their own, so it can be put back in one go.
        Backups.forget()
        val started = Job(kind, session, dimension, folder)
        started.backups = try {
            Backups.batchFolder(started.label, Backups.Origin(dimension, MapLayers.SURFACE, folder, Backups.server()))
        } catch (e: java.io.IOException) {
            // Nothing is changed without its copy, so nothing is changed at all: said in a few words,
            // the full error logged.
            Log.warn("{}: could not make the folder for its copies: {}", started.title, e.toString())
            return null to Ui.text("skysmapexposer.edit.couldnt_make_copies_folder", SkippedRegions.whyNotCopied(e))
        } ?: return null to Ui.text("skysmapexposer.common.no_copies_folder")
        if (keepInCache && JourneyMapCacheWrites.working) {
            started.cache = JourneyMapCacheWrites.placeOf(dimension)?.let { JourneyMapCacheWrites.Batch(it, started.backups) }
        }
        job = started.also { RegionJob.last = it }
        return started to null
    }

    /** Hands [edit] to the client thread; false once cancelled. */
    private fun queue(job: Job, edit: Edit): Boolean {
        // The cache's writing keeps up, or the finding waits for it: a region's columns take memory.
        while (!job.cancelled && (job.cache?.pending ?: 0) > MAX_CACHE_BEHIND) Thread.sleep(50)
        return job.hand(edit)
    }

    /** Leaving a world: the edit stops and what was waiting is dropped. */
    fun forget() {
        val running = job ?: return
        running.cancel()
        job = null
        val noted = running.whenLeft()
        // Writes already handed over finish; what they changed shows when you come back. They hand
        // the chunk cache their columns: only after them is it closed, what it has written, and its thread ended.
        if (!running.closing) {
            running.writer.execute {
                // What the game thread did not get to: the lamps and records of what is in the files now. A
                // region JourneyMap held is not: it was never handed what changed.
                while (true) {
                    val done = running.written.poll() ?: break
                    if (done.before == null && done.failed == null) Log.guarded("Could not note a region written while leaving") { done.edit.wrote?.invoke() }
                }
                Log.guarded("Could not save what was written while leaving") { running.records?.saveLate() }
                running.cache?.close { chunks -> if (chunks > 0) Log.info("{}: {} chunks kept in JourneyMap's chunk cache before leaving", running.title, chunks) }
                Log.guarded("Could not note the download you left for undo", noted)
            }
            running.writer.shutdown()
        } else Log.guarded("Could not note the download you left for undo", noted)
        RegionJob.last = null
        if (running.waiting.isNotEmpty()) Log.info("{} region(s) of JourneyMap's map were still open in JourneyMap and were not changed", running.waiting.size)
    }

    /**
     * Client thread, every tick: tells JourneyMap about regions the writer finished, hands it the next
     * one (keeping at most [MAX_WRITING] in hand, as each holds a region's pixels), and retries
     * waiting ones every so often. An error stops the job, not the game, as on Xaero's map.
     */
    fun tick() {
        val running = job ?: return
        if (running.closing) {
            if (closed(running)) end(running)
            return
        }
        if (running.crashed) return drain(running)
        TickGuard.run(running.title, { why ->
            running.crashed = true
            running.stopOnError(why)
        }) { tick(running) }
    }

    /**
     * Stopped by an error: nothing more is handed over, nor told to JourneyMap (its internals may be
     * what failed), but the job only ends once the writer is done, so nothing else writes alongside
     * it. What the writer still finishes is in the files, backed up, and counted.
     */
    private fun drain(running: Job) {
        running.ready.clear()
        running.waiting.clear()
        running.next = null
        // Looked at first: a result is added before the count drops, so none is left behind.
        val idle = running.writing.get() == 0
        while (true) {
            val done = running.written.poll() ?: break
            done.failed?.let { running.skipped.add(done.edit.regionX, done.edit.regionZ, it) }
            // A region JourneyMap held is only changed by handing it to JourneyMap, which is not done now.
            if (done.before == null) {
                running.counted(done.changed)
                if (done.failed == null) done.edit.wrote?.invoke()
            }
        }
        if (idle) finish(running)
    }

    private fun tick(running: Job) {
        while (true) afterWrite(running, running.written.poll() ?: break)
        val now = System.currentTimeMillis()
        if (running.cancelled) {
            // It stops after what the writer has, as Xaero's map stops after the region it is on:
            // regions handed over but not begun, and those waiting for JourneyMap, are let go.
            running.ready.clear()
            running.waiting.values.removeIf { (edit) -> !edit.begun }
            running.next = null
        } else {
            if (running.writing.get() < MAX_WRITING) (running.next ?: running.ready.poll())?.let { edit ->
                // New land it only just let go of is not in the file yet, nor in the copy that would be made of it.
                running.next = edit.takeIf { !JourneyMapFiles.isInFile(running.folder.parent, it.regionX, it.regionZ) && !JourneyMapFiles.held(running.folder.parent, it.regionX, it.regionZ) }
                if (running.next == null) change(running, edit)
            }
        }
        if (running.waiting.isNotEmpty() && now - running.retriedAt > RETRY_MS) {
            running.retriedAt = now
            for ((at, waited) in running.waiting.entries.toList()) {
                val (edit, since) = waited
                if (JourneyMapFiles.isInFile(running.folder.parent, edit.regionX, edit.regionZ)) {
                    running.waiting.remove(at)
                    write(running, edit)
                } else if (JourneyMapFiles.held(running.folder.parent, edit.regionX, edit.regionZ) && writeHeld(running, edit)) {
                    // Opened again since.
                    running.waiting.remove(at)
                } else if (now - since > WAIT_MS) {
                    running.waiting.remove(at)
                    running.skipped.add(edit.regionX, edit.regionZ, KEPT_OPEN)
                }
            }
        }
        val handedAll = running.found && running.ready.isEmpty() && running.next == null && running.writing.get() == 0 && running.written.isEmpty()
        if (handedAll && running.waiting.isEmpty()) return finish(running)
        // Only regions JourneyMap holds are left: the edit isn't over until it lets go.
        running.waitingFor = if (handedAll) Ui.plural("skysmapexposer.edit.waiting_for_journeymap_let", running.waiting.size, running.title) else null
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
                    Written(edit, null, failed = UNREADABLE)
                } else {
                    val was = pixels.copyOf()
                    val visited = visitedIn(job, edit)
                    val changed = edit.apply(pixels, file)
                    val notCopied = if (changed.any) backedUp(job) { seeTo(job, file, was, visited) { Backups.copyAside(file.parent, job.backups, file.fileName.toString()) } } else null
                    if (notCopied != null) {
                        Written(edit, null, failed = notCopied)
                    } else {
                        // The cache only beside a region copied first: its list of chunks goes in the
                        // same batch, and a batch with no region copy is deleted at the end, list and all.
                        if (changed.any) {
                            JourneyMapFiles.write(file, pixels)
                            keepInCache(edit, pixels)
                        }
                        Written(edit, pixels.takeIf { changed.any }, changed, was = was)
                    }
                }
            } catch (e: Exception) {
                notChanged(edit, e)
            }
            // Added before the count drops, so the job never looks finished with a result unread.
            job.written.add(result)
            job.writing.decrementAndGet()
        }
    }

    /** On the writer thread, before [edit] is applied, which changes the records: whose land its region has. */
    private fun visitedIn(job: Job, edit: Edit) = VisitedLand.of(job.records, job.dimensionId, edit.regionX, edit.regionZ, job.folder, job.sure)

    /**
     * On the writer thread: region [file], whose picture was [was], copied by [copy]; or only noted, if it has no land you
     * were in ([visited]) and you want no other backed up ([RegionJob.copies]), or you said to go on without room for its copy ([NotCopied]). Once for each job.
     */
    private fun seeTo(job: Job, file: Path, was: IntArray, visited: VisitedLand, copy: () -> Unit) {
        val region = file.fileName.toString()
        if (Backups.isSeenTo(job.backups, region)) return
        val size = if (Files.exists(file)) Files.size(file) else 0L
        // One with no file is noted as such by [copy].
        val nothing = Files.notExists(file) && was.none { it ushr 24 != 0 }
        val why = NotCopied.why(job.copies, nothing || visited.worthCopying(JourneyMapFiles.landIn(was)), job.clears)
        when {
            why != null -> NotCopied.write(job.backups, region, why)
            nothing -> copy()
            Backups.withoutRoom(size) -> NotCopied.write(job.backups, region, NotCopied.Why.NO_ROOM)
            else -> copy()
        }
        visited.then?.write(job.backups, region)
    }

    /** On the writer thread: [copy] made; null once it is, else why the region is skipped, as on Xaero's map. */
    private fun backedUp(job: Job, copy: () -> Unit): String? = try {
        copy()
        job.copied(job.backups.fileName.toString())
        null
    } catch (e: Exception) {
        Log.warn("Could not back up a region of JourneyMap's map: {}", e.toString())
        SkippedRegions.notBackedUp(SkippedRegions.whyNotCopied(e))
    }

    /** On the writer thread: [edit] failed with [e], so its region is left as it was and named at the end. */
    private fun notChanged(edit: Edit, e: Exception): Written {
        Log.warn("Could not change JourneyMap's region {}, {}: {}", edit.regionX, edit.regionZ, e.toString())
        return Written(edit, null, failed = SkippedRegions.notChanged(e))
    }

    /** Client thread: a region the writer finished, told to JourneyMap; one it could not change is named at the end. */
    private fun afterWrite(job: Job, done: Written) {
        val edit = done.edit
        done.failed?.let { return job.skipped.add(edit.regionX, edit.regionZ, it) }
        // Nothing to change: the region is already as this would make it.
        val pixels = done.pixels ?: return edit.wrote?.invoke() ?: Unit
        done.before?.let { before -> return afterHeld(job, edit, before, pixels, done.native, done.changed) }
        // JourneyMap may have opened the region while it was being written, from the file as it was:
        // handed what changed, or it would save the old one over the file; not over what it has drawn
        // there since ([JourneyMapFiles.handOver]). If it will not take it,
        // the region is named as written but kept open, as it may yet be saved over; its copy stays
        // for an undo. The rest is told of the file either way, so it matches what is on the drive.
        val holder = JourneyMapFiles.heldToChange(job.folder.parent, job.dimensionId, MapLayers.SURFACE, edit.regionX, edit.regionZ)
        if (holder != null && !JourneyMapFiles.handOver(holder, done.was ?: pixels, pixels)) job.skipped.add(edit.regionX, edit.regionZ, WRITTEN_KEPT_OPEN)
        else {
            job.counted(done.changed)
            edit.wrote?.invoke()
        }
        JourneyMapFiles.written(job.dimensionId, job.folder, edit.regionX, edit.regionZ, exists = true)
        JourneyMapTerrain.changed(job.dimensionId, edit.regionX, edit.regionZ)
    }

    /**
     * Changes a region JourneyMap holds, in its memory, after a backup of it as held; false if that
     * cannot be done here. Its picture is read here; the change and the backup are made on the
     * writer thread, and [afterHeld] hands JourneyMap the result.
     */
    private fun writeHeld(job: Job, edit: Edit): Boolean {
        // Held, but not its day picture: nothing of JourneyMap's would be written over the file.
        val holder = JourneyMapFiles.heldToChange(job.folder.parent, job.dimensionId, MapLayers.SURFACE, edit.regionX, edit.regionZ)
            ?: return true.also { write(job, edit) }
        if (!JourneyMapFiles.canReplace(holder)) return false
        val before = JourneyMapFiles.pixelsOf(holder) ?: return false
        job.writing.incrementAndGet()
        job.writer.execute {
            val file = JourneyMapFiles.regionFile(job.folder, edit.regionX, edit.regionZ)
            val result = try {
                val pixels = before.copyOf()
                val visited = visitedIn(job, edit)
                val changed = edit.apply(pixels, file)
                val notCopied = if (changed.any) backedUp(job) { seeTo(job, file, before, visited) { JourneyMapFiles.backUpHeld(before, job.backups.resolve(file.fileName)) } } else null
                if (notCopied != null) {
                    Written(edit, null, failed = notCopied)
                } else {
                    // As in [write]: the cache only once the region is copied, never for one skipped.
                    if (changed.any) keepInCache(edit, pixels)
                    Written(edit, pixels.takeIf { changed.any }, changed, before = before, native = if (changed.any) JourneyMapFiles.toNative(pixels) else null)
                }
            } catch (e: Exception) {
                notChanged(edit, e)
            }
            job.written.add(result)
            job.writing.decrementAndGet()
        }
        return true
    }

    /**
     * Client thread: a held region's change ([pixels], made from [before]; [native] the same as the game
     * holds pictures) handed to JourneyMap, only where JourneyMap has drawn nothing since. If it let
     * go of the region meanwhile, its file is changed instead, once that has what it drew ([JourneyMapFiles.isInFile]).
     */
    private fun afterHeld(job: Job, edit: Edit, before: IntArray, pixels: IntArray, native: IntArray?, changed: ChunkCount) {
        val holder = JourneyMapFiles.heldToChange(job.folder.parent, job.dimensionId, MapLayers.SURFACE, edit.regionX, edit.regionZ)
        // Its columns are in the chunk cache already.
        if (holder == null || JourneyMapFiles.pixelsOf(holder) == null) {
            // Not before JourneyMap has saved what it drew there last.
            job.waiting[edit.regionX to edit.regionZ] = Edit(edit.regionX, edit.regionZ, begun = true, wrote = edit.wrote, apply = edit.apply) to System.currentTimeMillis()
            return
        }
        val replaced = JourneyMapFiles.handOver(holder, before, pixels, native)
        // JourneyMap would not take it: listed as kept open, never dropped without a word. Its
        // backup stays, and a later download fills it in once JourneyMap lets the region go.
        if (!replaced) return job.skipped.add(edit.regionX, edit.regionZ, KEPT_OPEN)
        job.counted(changed)
        edit.wrote?.invoke()
        JourneyMapTerrain.changed(job.dimensionId, edit.regionX, edit.regionZ)
    }

    /** Where the lamps [job] changes in region ([rx], [rz]) are kept for an undo ([JourneyMapLights.note]): beside its copy of the region, or nowhere if it has none. */
    private fun keptIn(job: Job, rx: Int, rz: Int): Path? =
        job.backups.takeIf { Backups.hasFirstCopy(it, JourneyMapFiles.regionFile(job.folder, rx, rz).fileName.toString()) }

    private fun keepInCache(edit: Edit, pixels: IntArray) {
        try {
            edit.cache?.invoke(pixels)
        } catch (e: Exception) {
            Log.warn("Could not keep JourneyMap's region {}, {} in its chunk cache: {}", edit.regionX, edit.regionZ, e.toString())
        }
    }

    /**
     * Nothing is left to write into the map: the job ends ([end]) once the chunk cache has what it was
     * handed too, whether or not that went well. Undone before then, what was still on its way there
     * would go in after the undo.
     */
    private fun finish(job: Job) {
        job.writer.shutdown()
        // A copy with no regions in it would only be in the way of the next restore: gone once the cache is done with it.
        val dropIfEmpty = { if (!Backups.hasCopies(job.backups)) runCatching { job.backups.toFile().deleteRecursively() } }
        val cache = job.cache
        if (cache == null) {
            dropIfEmpty()
            return end(job)
        }
        job.closing = true
        job.cacheSince = System.currentTimeMillis()
        job.waitingFor = Ui.text("skysmapexposer.edit.filling_other_maps", job.title)
        cache.close { chunks ->
            try {
                if (chunks > 0) Log.info("{}: {} chunks kept in JourneyMap's chunk cache, for saving terrain files", job.title, chunks)
                dropIfEmpty()
            } finally {
                job.cacheOver = true
            }
        }
    }

    /** Whether the chunk cache is done with [job]; or it has got no further in [CACHE_STUCK_MS], for the map never to stay busy for good. */
    private fun closed(job: Job): Boolean {
        if (job.cacheOver) return true
        val left = job.cache?.pending ?: 0
        val now = System.currentTimeMillis()
        if (left != job.cacheLeft) {
            job.cacheLeft = left
            job.cacheSince = now
        }
        if (now - job.cacheSince < CACHE_STUCK_MS) return false
        Log.warn("{}: JourneyMap's chunk cache is taking too long; not waited for any more", job.title)
        // An undo from here on must have the last word.
        job.cache?.abandon()
        Ui.notice(Ui.text("skysmapexposer.edit.other_maps_not_filled", job.title))
        return true
    }

    /** The job's end line ([RegionJob.end]), unless it ended before writing. */
    private fun end(job: Job) {
        this.job = null
        job.waitingFor = null
        // What it took off regions JourneyMap holds is only in memory so far.
        if (job.isUndo) JourneyMapFiles.saveHeld()
        job.end()
    }

    /** This mod's folder for the server you are on, whether or not it has a BlueMap, where backups go. */
    fun serverFolder(): Path? = Session.folderHere()

    private const val CHUNKS = JourneyMapFiles.REGION / 16
    private val UNREADABLE get() = Ui.text("skysmapexposer.edit.unreadable")
    private const val QUEUE = 4
    private const val MAX_WAITING = 32
    private const val RETRY_MS = 2_000L
    /** Regions handed to the writer and not yet back, at most: each holds a region's pixels. */
    private const val MAX_WRITING = 2
    /** How long a region may stay open in JourneyMap before it is skipped, as Xaero's wait for a region to load. */
    private const val WAIT_MS = 60_000L
    private val KEPT_OPEN get() = Ui.text("skysmapexposer.edit.kept_open")
    private val WRITTEN_KEPT_OPEN get() = Ui.text("skysmapexposer.edit.written_kept_open")
    private const val MAX_CACHE_BEHIND = 3
    /** One region into the chunk cache takes seconds at the most, or as long as JourneyMap is waited for there. */
    private const val CACHE_STUCK_MS = 120_000L
}
