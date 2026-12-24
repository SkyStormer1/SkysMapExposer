package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.download.DownloadStart
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.xaero.XaeroBackups
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.Session
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs
import net.minecraft.client.Minecraft
import net.minecraft.world.level.block.Blocks
import xaero.map.MapProcessor
import xaero.map.WorldMapSession
import xaero.map.region.MapBlock
import xaero.map.region.MapRegion
import xaero.map.world.MapDimension
import xaero.map.region.MapTileChunk
import xaero.map.region.Overlay
import java.nio.file.Files
import java.nio.file.Path

/**
 * Writing a [BlueMapPicture.RegionPicture] into Xaero's own map, in memory, the way Xaero's writer
 * does when you walk through a chunk — and then letting Xaero save it, in its own format, itself.
 * Nothing here touches Xaero's files; Xaero reads them and writes them, and this only fills in the
 * pixels in between.
 *
 * Each of Xaero's pixels is a block, a height, a light level and a biome, and Xaero works out the
 * colour from those when it draws, shading hills from the heights. So BlueMap's heights go in as
 * they are, and each colour becomes the block from [XaeroPalette] whose colour Xaero would draw
 * closest to it.
 *
 * The rules:
 * - Where BlueMap has nothing, nothing is written: a pixel of yours stays yours, and a chunk
 *   nobody has seen stays blank.
 * - A chunk you have never mapped is only written if BlueMap has all 256 of its blocks, so there is
 *   never a half-drawn chunk with black holes in it.
 * - The biome: yours, where your map recorded one; otherwise [BiomeGuide]'s guess from BlueMap's
 *   colours; otherwise, where there is no guess, a placeholder for the dimension.
 * - A pixel of yours that already looks like BlueMap's is left exactly as it is, so the real
 *   blocks you mapped (paths, flowers, water over a sea bed) survive wherever nothing has changed.
 *
 * Every call runs on the client thread, which is where Xaero's own writer runs.
 */
object XaeroWriter {

    /** Xaero's cave layer for the surface, the only one BlueMap has anything for. */
    const val SURFACE = MapLayers.SURFACE

    /**
     * Where Xaero keeps the regions of cave [layer], under a dimension's map folder [base]. The
     * Nether's map is normally one of these, not the surface, which there is only the roof.
     */
    fun layerFolder(base: Path, layer: Int): Path = if (layer == SURFACE) base else base.resolve("caves").resolve(layer.toString())

    /**
     * The layer of [dimensionId] that BlueMap map [mapId]'s picture belongs in while Xaero shows
     * [shownLayer], or null if none ([MapLayers.blueMapLayer]). In a dimension with a ceiling (the
     * Nether) that depends on whether the map shows the roof or the inside ([Session.view]).
     */
    fun blueMapLayer(dimensionId: String, mapId: String?, shownLayer: Int): Int? =
        MapLayers.blueMapLayer(shownLayer, { SeaFloor.hasCeiling(dimensionId) }) { viewOf(mapId) }

    /** Whether BlueMap map [mapId] shows the roof or the inside, if known yet; asked of BlueMap if not. */
    fun viewOf(mapId: String?): MapLayers.View? = mapId?.let { Session.current?.view(it) }

    /** The map the world map is showing: its dimension, and the folder of the layer on screen. */
    class Shown(
        val processor: MapProcessor,
        val dimensionId: String,
        /** The dimension's map folder, which has the surface's regions and the cave layers' folders. */
        val base: Path,
        /** Xaero's cave layer on screen: in the Nether a cave layer, as the surface there is the roof. */
        val layer: Int,
    ) {
        /** The regions of [layer]. */
        val folder: Path get() = layerFolder(base, layer)
    }

    /** The map the world map is showing, or why there is none to work on yet, or it is not [wanted]'s. */
    fun shown(wanted: String? = null): Pair<Shown?, String?> {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor
            ?: return null to Ui.text("skysmapexposer.xaero.xaeros_world_map_not")
        val dimension = processor.mapWorld?.currentDimension ?: return null to Ui.text("skysmapexposer.xaero.xaero_has_no_dimension")
        val dimensionId = dimension.dimId?.identifier()?.toString() ?: return null to Ui.text("skysmapexposer.xaero.xaeros_dimension_has_no")
        if (wanted != null && wanted != dimensionId) {
            val name = Ui.dimensionName(wanted) ?: wanted
            return null to Ui.text("skysmapexposer.download.that_map_switch_world", name, name)
        }
        val multiworld = dimension.currentMultiworld ?: return null to Ui.text("skysmapexposer.xaero.xaero_has_not_chosen")
        val base = dimension.mainFolderPath?.resolve(multiworld) ?: return null to Ui.text("skysmapexposer.xaero.xaero_has_not_chosen")
        return Shown(processor, dimensionId, base, processor.currentCaveLayer) to null
    }

    /** The layer the world map draws now, if it is [dimension]'s. */
    fun drawn(dimension: String): MapLayers.Drawn? {
        val shown = shown(dimension).first ?: return null
        val world = shown.processor.mapWorld
        val start = world.currentDimension?.layeredMapRegions?.getLayer(shown.layer)?.caveStart ?: return null
        return MapLayers.Drawn(shown.layer, shown.folder, start, shown.processor.caveModeDepthConfig, world.isIgnoreHeightmaps)
    }

    /** What a region write came to, for the log and the progress line. */
    class Tally {
        var written = 0
        var kept = 0
        var newChunks = 0
        var replacedChunks = 0
        var partialSkipped = 0
        var cleared = 0

        fun add(other: Tally) {
            written += other.written
            kept += other.kept
            newChunks += other.newChunks
            replacedChunks += other.replacedChunks
            partialSkipped += other.partialSkipped
            cleared += other.cleared
        }
    }

    /**
     * Region ([x], [z]) of cave [layer] (normally the surface), if Xaero has it loaded and nothing else is busy with it.
     * Otherwise asks Xaero to load it — the same request its writer makes for a region you walk
     * into — and returns null; call again on a later tick.
     *
     * Xaero only reads a region's file if the region is marked as having had terrain, and throws a
     * marked region away if its file turns out to be missing, so the mark is set exactly when
     * [folder], that layer's, has the file.
     */
    fun loaded(processor: MapProcessor, folder: Path, x: Int, z: Int, layer: Int = SURFACE): MapRegion? {
        val region = processor.getLeafMapRegion(layer, x, z, true) ?: return null
        synchronized(region) {
            if (!region.isResting) return null
            if (region.loadState.toInt() == LOADED) {
                // Prevent Xaero from discarding the source tiles after we've obtained the region.
                if (!region.isBeingWritten) markedByUs.add(region)
                region.setBeingWritten(true)
                if (hasFullSource(region)) return region
            }
            if (region.canRequestReload_unsynced()) {
                if (Files.exists(folder.resolve(XaeroBackups.regionFile(x, z)))) region.setHasHadTerrain()
                // Marked as being written, a region loads its full data rather than just the
                // picture Xaero cached of it.
                if (!region.isBeingWritten) markedByUs.add(region)
                region.setBeingWritten(true)
                processor.mapSaveLoad.requestLoad(region, "Sky's Map Exposer download")
                processor.mapSaveLoad.setNextToLoadByViewing(region)
            }
        }
        return null
    }

    /** A cache-only chunk must be read from its source before a region can be saved again. */
    private fun hasFullSource(region: MapRegion): Boolean {
        for (x in 0 until 8) for (z in 0 until 8) {
            val chunk = region.getChunk(x, z) ?: continue
            if (chunk.hasHadTerrain() && chunk.loadState != LOADED) return false
        }
        return true
    }

    /** Regions [loaded] marked as being written only to read them, for [release]. */
    private val markedByUs: MutableSet<MapRegion> = Collections.newSetFromMap(WeakHashMap())

    /**
     * Done with a region [loaded] only to read it: takes back its "being written" mark, so Xaero
     * neither saves it again (the whole file, for nothing) nor keeps its full data in memory. Not
     * near you, where Xaero's own writer may have been adding what you see since.
     */
    fun release(region: MapRegion) {
        synchronized(region) {
            if (!markedByUs.remove(region) || nearYou(region)) return
            region.setBeingWritten(false)
        }
    }

    /** Whether you are in [region] or one beside it, so Xaero's own writer may be adding to it. */
    private fun nearYou(region: MapRegion): Boolean {
        val player = Minecraft.getInstance().player ?: return false
        return abs(region.regionX - (player.blockX shr 9)) <= 1 && abs(region.regionZ - (player.blockZ shr 9)) <= 1
    }

    /**
     * Whether Xaero may hold something of [region] that its file does not have yet. Xaero saves by its
     * "being written" mark, about once a minute; a chunk's "changed" only says its picture is to be drawn
     * again, and is gone long before the save. Not where the mark is only this mod's, for reading ([loaded]).
     */
    fun mayBeUnsaved(region: MapRegion): Boolean = synchronized(region) {
        if (region.loadState.toInt() != LOADED) return false
        if (region.isBeingWritten && (region !in markedByUs || nearYou(region))) return true
        for (x in 0 until 8) for (z in 0 until 8) if (region.getChunk(x, z)?.wasChanged() == true) return true
        false
    }

    /** Keeps Xaero from saving [region] of its own accord for the next minute: its file is being put back. */
    fun holdSave(region: MapRegion) = synchronized(region) { region.lastSaveTime = System.currentTimeMillis() }

    /**
     * Has Xaero let go of what it holds of [region], as it does itself with one of another world, and read its file again
     * when it next needs it (at once where you are); with [hasFile] false there is none any more. False while Xaero is
     * at the region (loading, redrawing or saving it): ask again on a later tick. Client thread.
     */
    fun letGo(processor: MapProcessor, region: MapRegion, hasFile: Boolean): Boolean {
        synchronized(region.writerThreadPauseSync) {
            if (region.isWritingPaused) return false
            synchronized(region) {
                val state = region.loadState.toInt()
                if (state == LOADED) {
                    // On its list to be saved: it goes through with that, or stops the game if the mark is gone by then.
                    if (!region.isResting || region.isRefreshing || region in processor.mapSaveLoad.toSave) return false
                    markedByUs.remove(region)
                    region.setResaving(false)
                    region.setBeingWritten(false)
                    region.clearRegion(processor)
                    // Its next load puts it on this list again.
                    processor.removeToProcess(region)
                } else if (state != UNLOADED && state != CLEARED) {
                    return false
                }
                if (hasFile) region.setHasHadTerrain() else region.unsetHasHadTerrain()
                // Its cached picture is of before as well.
                region.cacheHashCode = region.cacheHashCode + 1
                return true
            }
        }
    }

    /** The regions of [layer] Xaero holds in memory, whether it has saved them yet or not. Client thread. */
    fun inMemory(processor: MapProcessor, layer: Int): Set<Pair<Int, Int>> {
        val held = processor.mapWorld?.currentDimension?.layeredMapRegions?.unsyncedSet ?: return emptySet()
        // Xaero adds to and takes from it under its own lock.
        return synchronized(held) { held.filter { it is MapRegion && it.caveLayer == layer }.mapTo(HashSet()) { it.regionX to it.regionZ } }
    }

    /**
     * Every region of the map [shown]: those with a file, and new land Xaero holds but has not saved yet, which has
     * no file for its first minute. Client thread.
     */
    fun regions(shown: Shown): List<Pair<Int, Int>> {
        val dimension = shown.processor.mapWorld?.currentDimension
        return Backups.regionsAnd(shown.folder, inMemory(shown.processor, shown.layer)) { (x, z) ->
            dimension?.layeredMapRegions?.getLeaf(shown.layer, x, z)?.let(::mayBeUnsaved) == true
        }
    }

    /**
     * The folder of cave [layer] of the map Xaero has of [dimension] just now, or null if it has not chosen one.
     * A network can have several worlds with the same dimensions, each a map of its own.
     */
    fun folderNow(dimension: MapDimension, layer: Int): Path? =
        dimension.currentMultiworld?.let { dimension.mainFolderPath?.resolve(it) }?.let { layerFolder(it, layer) }

    /** Whether [folder] is that of [layer] of the map Xaero has of [dimension] just now ([folderNow]). */
    fun isFolderNow(dimension: MapDimension, layer: Int, folder: Path): Boolean = sameFolder(folderNow(dimension, layer), folder)

    /**
     * Whether Xaero still has open the map [folder] is of: that of cave [layer] of [dimensionId], in the same world. On a
     * network it can turn to another world's within the same dimension, and what it holds then is that one's.
     */
    fun isShowing(processor: MapProcessor, dimensionId: String, layer: Int, folder: Path): Boolean {
        val dimension = processor.mapWorld?.currentDimension ?: return false
        return dimension.dimId?.identifier()?.toString() == dimensionId && isFolderNow(dimension, layer, folder)
    }

    internal fun sameFolder(a: Path?, b: Path): Boolean = a != null && a.toAbsolutePath().normalize() == b.toAbsolutePath().normalize()

    /**
     * Writes Xaero's 64-block tile chunks [from] until [until] (numbered `x * 8 + z` within the
     * region) of [pixels] into [region]. Returns the number of the first tile chunk not yet done:
     * [until] when all went in, less when Xaero was busy and the rest should wait for a later tick,
     * or -1 when the region is no longer loaded and has to be loaded again.
     */
    fun write(
        processor: MapProcessor,
        region: MapRegion,
        pixels: Pixels,
        from: Int,
        until: Int,
        tally: Tally,
        unexploredOnly: Boolean = false,
        age: MapAge? = null,
    ): Int {
        synchronized(region.writerThreadPauseSync) {
            if (region.isWritingPaused) return from
            synchronized(region) {
                if (region.loadState.toInt() != LOADED || !region.isResting || !hasFullSource(region)) return -1
                region.setBeingWritten(true)
                for (index in from until until) {
                    val tileChunkX = index / 8
                    val tileChunkZ = index % 8
                    val existing = region.getChunk(tileChunkX, tileChunkZ)
                    // Xaero is reading this one's picture back for its cache; not now.
                    if (existing != null && existing.leafTexture.shouldDownloadFromPBO()) return index
                    if (existing != null && existing.loadState != LOADED) continue
                    writeTileChunk(processor, region, existing, tileChunkX, tileChunkZ, pixels, tally, unexploredOnly, age)
                }
                if (!region.isNormalMapData) {
                    // What Xaero's writer does when it writes one layer of a singleplayer map.
                    region.dim.layeredMapRegions.applyToEachLoadedLayer { layer, _ ->
                        if (layer != region.caveLayer) {
                            processor.getLeafMapRegion(layer, region.regionX, region.regionZ, true)?.let {
                                it.setOutdatedWithOtherLayers(true)
                                it.setHasHadTerrain()
                            }
                        }
                    }
                }
                return until
            }
        }
    }

    /**
     * After the last [write]: has Xaero redraw the region from its new pixels and save it straight
     * away rather than in a minute's time. This is Xaero's own "resave" path, the one its full map
     * reload uses; [Save] tells when the save has happened.
     */
    fun finish(processor: MapProcessor, region: MapRegion) {
        synchronized(region) {
            // Written now, so it has to be saved: a terrain file reading it next must not take back
            // its "being written" mark ([release]) before Xaero has.
            markedByUs.remove(region)
            region.setHasHadTerrain()
            region.setAllCachePrepared(false)
            region.setResaving(true)
        }
        region.requestRefresh(processor)
    }

    /** Save incrementally edited tiles through Xaero's normal map writer without triggering a full-region refresh. */
    fun finishLive(region: MapRegion) {
        synchronized(region) {
            markedByUs.remove(region)
            region.setHasHadTerrain()
            region.setResaving(true)
            region.lastSaveTime = -60_000L
        }
    }

    /** Whether Xaero's render loop has uploaded and prepared the cache for all modified tile chunks. */
    fun liveCacheReady(region: MapRegion): Boolean = synchronized(region) { region.isAllCachePrepared }

    /** How a [Save] stands. */
    enum class SaveState { WAITING, SAVED, FAILED }

    /**
     * A save of [region], whose file is in [folder], about to be asked of Xaero ([finish], [finishLive]): made just
     * before asking. Xaero takes its "to be saved" mark off when it could not save too (a full drive, a file in use), so
     * its file is looked at besides ([Backups.wasSaved]). Client thread.
     */
    class Save(val region: MapRegion, folder: Path) {
        private val file = folder.resolve(XaeroBackups.regionFile(region.regionX, region.regionZ))
        private val before = Backups.dateOf(file)
        private val hadLand = holdsLand(region)
        val asked = System.currentTimeMillis()
        private var ended: SaveState? = null

        fun state(): SaveState = ended ?: when {
            region.isResaving -> SaveState.WAITING
            Backups.wasSaved(file, asked, before, hadLand) -> SaveState.SAVED.also { unsaved.remove(region) }
            else -> SaveState.FAILED.also {
                Log.warn("Xaero could not save region {}_{}; it tries again within a minute or so", region.regionX, region.regionZ)
                markUnsaved(region)
            }
        }.also { if (it != SaveState.WAITING) ended = it }
    }

    /** The chunks Xaero holds of [region], numbered `z * 32 + x`. */
    fun landIn(region: MapRegion): java.util.BitSet = synchronized(region) { gaps(region, null, null).apply { flip(0, 1024) } }

    /** Whether Xaero holds any chunk of [region]. */
    fun holdsLand(region: MapRegion): Boolean = synchronized(region) { gaps(region, null, null).cardinality() < 1024 }

    /** Regions Xaero failed to save, and has not been seen to save since. */
    private val unsaved: MutableSet<MapRegion> = Collections.newSetFromMap(WeakHashMap())

    /** Whether Xaero failed to save [region] when it was last asked to ([Save]). */
    fun saveFailed(region: MapRegion): Boolean = region in unsaved

    /** What Xaero could not save it takes for saved: marked as before, so it tries again of its own accord and [mayBeUnsaved] knows. */
    private fun markUnsaved(region: MapRegion) = synchronized(region) {
        unsaved.add(region)
        if (region.loadState.toInt() != LOADED) return@synchronized
        markedByUs.remove(region)
        region.setBeingWritten(true)
    }

    /**
     * Notes which chunks of [region] are still empty, now that it is open in full: written into only in
     * part, it has a file from here on, and zoomed out the overlay would take all of it for mapped and
     * leave the rest black. Client thread.
     */
    fun rememberGaps(session: Session, dimension: String, layer: Int, region: MapRegion) {
        val empty = synchronized(region) { gaps(region, null, null) }
        session.gaps.learnRegion(session.gapRecord(dimension, layer), region.regionX, region.regionZ, empty)
    }

    /**
     * The chunks of [region] (index `z * 32 + x`) a download filling only unexplored chunks would
     * write into: within [area] (all of the region when null), and not mapped, or mapped before the
     * season ([age]). Empty when the region is mapped everywhere it would write. The caller holds
     * the region's lock; client thread, as [MapAge] is.
     */
    fun gaps(region: MapRegion, area: com.skystormer.skysmapexposer.download.BlockArea?, age: MapAge?): java.util.BitSet =
        DownloadStart.gapsIn(region.regionX, region.regionZ, area, isOld = { _, cx, cz -> age?.isOld(cx, cz) == true }) { i ->
            val tileChunk = region.getChunk((i and 31) shr 2, (i shr 5) shr 2)
            val tile = tileChunk?.takeIf { it.loadState == LOADED }?.getTile(i and 3, (i shr 5) and 3)
            tile == null || !tile.isLoaded
        }

    /** Writes tile chunk ([tileChunkX], [tileChunkZ]) of [pixels] into [region], of the dimension Xaero shows. */
    internal fun writeTileChunk(
        processor: MapProcessor,
        region: MapRegion,
        existing: MapTileChunk?,
        tileChunkX: Int,
        tileChunkZ: Int,
        pixels: Pixels,
        tally: Tally,
        unexploredOnly: Boolean,
        age: MapAge?,
    ) {
        var tileChunk = existing
        var created = false
        for (tileX in 0 until 4) {
            for (tileZ in 0 until 4) {
                val chunkInRegionX = tileChunkX * 4 + tileX
                val chunkInRegionZ = tileChunkZ * 4 + tileZ
                val chunkX = region.regionX * 32 + chunkInRegionX
                val chunkZ = region.regionZ * 32 + chunkInRegionZ
                val oldTile = tileChunk?.getTile(tileX, tileZ)
                val loaded = oldTile != null && oldTile.isLoaded
                if (loaded && pixels.clears(chunkX, chunkZ)) {
                    tileChunk.setTile(tileX, tileZ, null, processor.blockStateShortShapeCache, processor)
                    tileChunk.setChanged(true)
                    tileChunk.setToUpdateBuffers(true)
                    tileChunk.leafTexture.setCachePrepared(false)
                    region.setAllCachePrepared(false)
                    tally.cleared++
                    continue
                }
                val have = pixels.countInChunk(chunkInRegionX, chunkInRegionZ)
                if (have == 0) continue
                // A chunk mapped before the season began counts as never mapped: it is written
                // afresh, and nothing of it (its biomes least of all) is kept or built on.
                val mapped = loaded && age?.isOld(chunkX, chunkZ) != true
                if (mapped && !pixels.mayReplace(chunkInRegionX, chunkInRegionZ, unexploredOnly)) {
                    pixels.onKeptExistingChunk(chunkInRegionX, chunkInRegionZ)
                    continue
                }
                if (!mapped && have < 256) {
                    tally.partialSkipped++
                    continue
                }
                // Construct a complete replacement before allocating a pooled tile or altering any
                // of the original tile. Palette or block conversion failures then leave the old map
                // intact and never leak a pooled MapTile.
                val replacements = arrayOfNulls<MapBlock>(256)
                var newBiomes = false
                for (x in 0 until 16) {
                    for (z in 0 until 16) {
                        val px = chunkInRegionX * 16 + x
                        val pz = chunkInRegionZ * 16 + z
                        val old = if (mapped) oldTile.getBlock(x, z) else null
                        val block = pixels.block(processor, px, pz, old, tally) ?: continue
                        block.setSlopeUnknown(true)
                        replacements[x * 16 + z] = block
                        if (old?.biome == null) newBiomes = true
                    }
                }
                if (mapped && replacements.all { it == null }) {
                    pixels.onSyncedChunk(chunkInRegionX, chunkInRegionZ)
                    continue
                }
                if (!mapped && replacements.any { it == null }) {
                    tally.partialSkipped++
                    continue
                }
                val tile = (if (mapped) oldTile else oldTile?.takeUnless { loaded }) ?: processor.tilePool.get(processor.currentDimension, chunkX, chunkZ)
                if (tileChunk == null) {
                    tileChunk = MapTileChunk(region, region.regionX * 8 + tileChunkX, region.regionZ * 8 + tileChunkZ)
                    region.setChunk(tileChunkX, tileChunkZ, tileChunk)
                    tileChunk.setLoadState(LOADED.toByte())
                    region.setAllCachePrepared(false)
                    created = true
                }
                for (i in replacements.indices) {
                    val block = replacements[i] ?: continue
                    tile.setBlock(i / 16, i % 16, block)
                    tally.written++
                }
                if (loaded) tally.replacedChunks++ else tally.newChunks++
                tile.worldInterpretationVersion = 1
                // Xaero also darkens the ground of a cave layer by how far below this it is.
                if (!mapped || pixels.caveStart != SURFACE) tile.setWrittenCave(pixels.caveStart, pixels.caveDepth)
                tileChunk.setTile(tileX, tileZ, tile, processor.blockStateShortShapeCache, processor)
                tile.setWrittenOnce(true)
                tile.isLoaded = true
                tileChunk.setChanged(true)
                pixels.chunkWritten(chunkX, chunkZ, newBiomes)
                tileChunk.setToUpdateBuffers(true)
                tileChunk.leafTexture.setCachePrepared(false)
                region.setAllCachePrepared(false)
                pixels.onSyncedChunk(chunkInRegionX, chunkInRegionZ)
            }
        }
        val chunk = tileChunk ?: return
        if (chunk.includeInSave()) chunk.setHasHadTerrain()
        if (created) processor.mapRegionHighlightsPreparer.prepare(region, tileChunkX, tileChunkZ, false)
    }

    /**
     * What goes into one region: for each of its blocks, the pixel to write over what your map has
     * there (`old`, null where you have nothing), or null to leave it as it is.
     */
    interface Pixels {
        val regionX: Int
        val regionZ: Int

        /** Where the ground was looked for on a cave layer ([MapLayers.Drawn]). */
        val caveStart: Int get() = SURFACE
        val caveDepth: Int get() = 0

        /** How many of the 256 blocks of chunk ([chunkInRegionX], [chunkInRegionZ]) this has. */
        fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int

        fun block(processor: MapProcessor, px: Int, pz: Int, old: MapBlock?, tally: Tally): MapBlock?

        /** Whether what your map has of chunk ([chunkX], [chunkZ]) is to be taken off it ([XaeroClear]). */
        fun clears(chunkX: Int, chunkZ: Int): Boolean = false

        /** Chunk ([chunkX], [chunkZ]) was written; [newBiomes] if any block of it got a biome your map did not have. */
        fun chunkWritten(chunkX: Int, chunkZ: Int, newBiomes: Boolean) {}

        /** Whether an already-mapped chunk ([chunkInRegionX], [chunkInRegionZ]) may be replaced by this write. */
        fun mayReplace(chunkInRegionX: Int, chunkInRegionZ: Int, unexploredOnly: Boolean): Boolean = !unexploredOnly

        /** Called when an already-mapped chunk ([chunkInRegionX], [chunkInRegionZ]) was kept as player-explored terrain. */
        fun onKeptExistingChunk(chunkInRegionX: Int, chunkInRegionZ: Int) {}

        /** Called when chunk ([chunkInRegionX], [chunkInRegionZ]) was written or confirmed matching BlueMap. */
        fun onSyncedChunk(chunkInRegionX: Int, chunkInRegionZ: Int) {}
    }

    /**
     * [pixels] for a region that was not copied, as it had no land you were in ([com.skystormer.skysmapexposer.backups.NotCopied]).
     * If you came there in the meantime, those chunks stay as you see them.
     */
    class NotOverYours(private val pixels: Pixels, private val visited: (Int, Int) -> Boolean) : Pixels by pixels {
        override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int =
            if (visited(regionX * 32 + chunkInRegionX, regionZ * 32 + chunkInRegionZ)) 0 else pixels.countInChunk(chunkInRegionX, chunkInRegionZ)

        override fun clears(chunkX: Int, chunkZ: Int): Boolean = !visited(chunkX, chunkZ) && pixels.clears(chunkX, chunkZ)
    }

    /** A region of BlueMap's picture, as blocks whose colours Xaero would draw closest to it. */
    internal class BlueMapPixels(
        private val picture: BlueMapPicture.RegionPicture,
        private val palette: XaeroPalette,
        private val detail: DetailedBlueMap.Region? = null,
    ) : Pixels {
        private val pixel = BlockGuesser.Pixel()

        /** The chunks written with biomes of the download's, not your map's own ([DownloadedGuesses]). */
        val guessedChunks = ArrayList<Pair<Int, Int>>()

        override fun chunkWritten(chunkX: Int, chunkZ: Int, newBiomes: Boolean) {
            if (newBiomes) guessedChunks += chunkX to chunkZ
        }

        /** The chunks that are now BlueMap's all over ([com.skystormer.skysmapexposer.download.DownloadedGround]), those already as BlueMap has them included. */
        val wholeChunks = ArrayList<Pair<Int, Int>>()

        override fun onSyncedChunk(chunkInRegionX: Int, chunkInRegionZ: Int) {
            if (countInChunk(chunkInRegionX, chunkInRegionZ) == 256) wholeChunks += regionX * 32 + chunkInRegionX to regionZ * 32 + chunkInRegionZ
        }

        override val regionX get() = picture.regionX
        override val regionZ get() = picture.regionZ

        override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int) = picture.countInChunk(chunkInRegionX, chunkInRegionZ)

        override fun block(processor: MapProcessor, px: Int, pz: Int, old: MapBlock?, tally: Tally): MapBlock? {
            val i = pz * BlueMapPicture.REGION + px
            val colour = picture.colour[i]
            if (colour == 0) return null // only reachable when mapped: yours stays
            // Your map's biome where it has one, else the guessed one.
            val model = palette.decide(picture, detail, px, pz, old?.biome, pixel)
            val height = pixel.height
            val matchingColour = model?.columns?.groundColour?.get(i)?.takeIf { it != 0 } ?: colour
            val matchingHeight = old != null && old.topHeight == height &&
                (model == null || model.columns.depth[i] < 0 || old.height == height - pixel.depth)
            if (old != null && matchingHeight && palette.stillMatches(old, pixel.water, matchingColour, pixel.biome)) {
                tally.kept++
                return null
            }
            val light = pixel.light
            val block = MapBlock()
            if (pixel.water) {
                // The way Xaero keeps water: the bed that many blocks below, and one
                // water layer over it whose opacity is the depth. The bed's height
                // follows the depth, so Xaero shades the sea floor's shape.
                block.write(pixel.state, pixel.ground, height, pixel.biome, light, false, false)
                val surface = Overlay(Blocks.WATER.defaultBlockState(), light, false)
                surface.increaseOpacity(pixel.waterOpacity)
                // Xaero shares one object per kind of layer; ask it for its own.
                block.addOverlay(processor.overlayManager.getOriginal(surface))
            } else {
                block.write(pixel.state, height, height, pixel.biome, light, pixel.glowing, false)
            }
            return block
        }
    }

    private const val LOADED = 2
    /** Xaero's other resting states: never loaded yet, and let go of again. */
    private const val UNLOADED = 0
    private const val CLEARED = 4
}
