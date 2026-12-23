package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.CHUNKS
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.keptIn
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.chunksOf
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapShared
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import java.nio.file.Path
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.Edit
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.Job
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.begin
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.queue
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.oldChunks
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.cacheWhereTaken
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.merge
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns.downloadColumns
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns.flatChunk
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapPainter.Companion.isPainted
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapPainter.Companion.landOnly

/**
 * Downloading BlueMap into JourneyMap's day map: BlueMap's shaded colours, or the blocks painted by JourneyMap
 * itself, for a region or everything, only where it has nothing or over it. Xaero's is `XaeroDownload`.
 * How the regions are changed is [JourneyMapRegionJob]'s.
 */
internal object JourneyMapDownload {

    // ---- download ----

    /**
     * Downloads BlueMap into [into]'s map, else the one JourneyMap's map shows; [area] (chunks,
     * inclusive) for those chunks only. What to tell you.
     */
    fun start(unexploredOnly: Boolean, area: ShareFormat.Area?, into: String?): String {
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
        job.findOff("SkysMapExposer JourneyMap download") { find(job, mapId, blocks, unexploredOnly, biomes, registries, age, cacheFolder, quality, look, lights) }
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
    private fun find(
        job: Job, mapId: String, blocks: BlockArea?, unexploredOnly: Boolean, biomes: Path?, registries: net.minecraft.core.RegistryAccess, age: MapAge?,
        cacheFolder: Path?, quality: Config.DownloadQuality, look: Config.DetailedLook, lights: Path,
    ) {
        val session = Session.current
        val blueMap = job.blueMap!!
        val found = job.findOnBlueMap(blueMap, mapId, blocks) ?: return
        val (kind, typical) = if (cacheFolder != null) "journeymap" to DownloadCheck.JOURNEYMAP_REGION else "journeymap-picture" to DownloadCheck.JOURNEYMAP_PICTURE
        job.checkBeforeWriting(found, blocks, listOfNotNull(job.folder, cacheFolder), kind, typical, quality)?.let { why -> return job.refuse(why) }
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
}
