package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.Backups
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.mixin.xaero.MapPixelAccess
import com.skystormer.skysmapexposer.mixin.xaero.MapSaveLoadAccess
import net.minecraft.core.HolderLookup
import net.minecraft.core.Registry
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.material.Fluid
import xaero.map.WorldMapSession
import xaero.map.biome.BiomeGetter
import xaero.map.file.MapSaveLoad
import xaero.map.file.RegionDetection
import xaero.map.region.MapBlock
import xaero.map.region.MapRegion
import xaero.map.region.MapTile
import xaero.map.world.MapDimension
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Friends' chunks written into a dimension Xaero's map is not on, with the world map closed:
 * Xaero's own reader loads the region's file, the chunks go into Xaero's region in memory, and
 * Xaero's own saver writes the file, as when it saves a region of a dimension you have just left.
 * Sky's Map Sync's checks and reads of such a dimension ([startRead]) load the region the same way
 * and write nothing. All of it on Xaero's load-and-save thread ([onSaveThread]), one region at a time, where nothing
 * else of Xaero's reads or writes that region meanwhile.
 *
 * Your own chunks are kept above all:
 * - only chunks your map has nothing of are written ([XaeroWriter.writeTileChunk], unexplored only);
 * - the region's file is copied before its first write ever (kept, to undo by hand), and again
 *   before each write;
 * - after the save, Xaero's reader reads the file back, and every chunk you had must come back
 *   exactly as it was (Xaero's own comparison of its blocks); if any does not, or anything goes
 *   wrong once the save has begun, the copy from before this write is put back and the region is
 *   left as it was.
 *
 * The region is then left unloaded, its picture cache marked out of date, as Xaero leaves the
 * regions of a dimension you left: Xaero reads the new file when it next shows the region.
 */
object AwayWriter {

    private class Job(
        val dimensionId: String,
        val layer: Int,
        val region: MapRegion,
        val file: Path,
        val copies: Path,
        /** What to write; null to [check] instead. */
        val pixels: XaeroWriter.Pixels?,
        val answer: CompletableFuture<String?>,
        /** Only reading ([startRead]): given the region as your map has it, under its lock, on Xaero's thread. */
        val reader: ((MapRegion) -> Unit)? = null,
    )

    private val jobs = ConcurrentLinkedQueue<Job>()

    private val hooked by lazy { com.skystormer.skysmapexposer.MapExposerClient.injected("xaero.map.file.MapSaveLoad", "writeAway") }

    /**
     * Writes [pixels] (region [rx], [rz]) into [dimensionId]'s cave [layer] while Xaero's map is
     * on another dimension. Client thread. The answer: null once written (or nothing was new), or
     * why not — "here" when Xaero's map is on that dimension (write it the usual way), "busy" to try
     * again later, anything else to give up on it.
     */
    fun start(dimensionId: String, layer: Int, rx: Int, rz: Int, pixels: XaeroWriter.Pixels?): CompletableFuture<String?> =
        begin(dimensionId, layer, rx, rz, pixels, null)

    /**
     * Reads region ([rx], [rz]) of [dimensionId]'s [layer] while Xaero's map is on another
     * dimension: Xaero's own reader loads the file on Xaero's thread, [reader] is given the region,
     * and it is let go of again; nothing is written. Client thread. The answer: null once read,
     * "nothing" if your map has no file for it, "here" if Xaero's map is on it, anything else if not.
     */
    fun startRead(dimensionId: String, layer: Int, rx: Int, rz: Int, reader: (MapRegion) -> Unit): CompletableFuture<String?> =
        begin(dimensionId, layer, rx, rz, null, reader)

    /** The folder (its multiworld's) Xaero keeps [dimensionId]'s map in, or null if not known yet. Client thread. */
    fun folderOf(dimensionId: String): Path? {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return null
        val world = processor.mapWorld ?: return null
        val key = try { levelKey(dimensionId) } catch (e: Exception) { return null }
        val dimension = world.getDimension(key) ?: return null
        if (dimension.isUsingWorldSave) return null
        val main = dimension.mainFolderPath ?: return null
        val multiworld = dimension.currentMultiworld
            ?: world.currentDimension?.currentMultiworld?.takeIf { Files.isDirectory(main.resolve(it)) }
            ?: return null
        return main.resolve(multiworld)
    }

    /** Whether a restore, undo or redo, or a whole-map copy, holds the map just now. Any thread. */
    private fun heldElsewhere(): Boolean = Backups.restoring || Backups.copying || MapBackup.taking

    private fun begin(dimensionId: String, layer: Int, rx: Int, rz: Int, pixels: XaeroWriter.Pixels?, reader: ((MapRegion) -> Unit)?): CompletableFuture<String?> {
        val answer = CompletableFuture<String?>()
        fun no(why: String) = answer.also { it.complete(why) }
        if (!hooked) return no("not possible with this Xaero's World Map")
        if (jobs.size >= MOST_WAITING) return no("busy")
        // A restore or whole-map copy holds the map, whichever dimension it is of: never written under it.
        if (pixels != null && heldElsewhere()) return no("busy")
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return no("no map")
        val world = processor.mapWorld ?: return no("no map")
        if (!processor.mapSaveLoad.isRegionDetectionComplete) return no("busy")
        val key = try { levelKey(dimensionId) } catch (e: Exception) { return no("bad dimension") }
        val dimension = world.getDimension(key) ?: return no("dimension not on your map yet")
        if (dimension === world.currentDimension) return no("here")
        if (dimension.isUsingWorldSave) return no("map made from the world save")
        // The map folder it would be in when you go there: its own, or the one this dimension's is named for.
        val main = dimension.mainFolderPath ?: return no("no map folder")
        val multiworld = dimension.currentMultiworld
            ?: world.currentDimension?.currentMultiworld?.takeIf { Files.isDirectory(main.resolve(it)) }
            ?: return no("map folder not known yet")
        val folder = XaeroWriter.layerFolder(main.resolve(multiworld), layer)
        val region = leaf(processor, dimension, key, multiworld, layer, rx, rz) ?: return no("busy")
        // The file Xaero's own saver will write must be the one meant, or nothing is written.
        val file = processor.mapSaveLoad.getNormalFile(region)?.toPath()?.toAbsolutePath()?.normalize()
        val meant = folder.resolve(MapBackup.regionFile(rx, rz)).toAbsolutePath().normalize()
        if (file != meant) {
            Log.warn("Friends' chunks for {} region {}_{} not written: Xaero would save it to {}, not {}", dimensionId, rx, rz, file, meant)
            return no("map folder unclear")
        }
        // Each multiworld's own: a proxy network's worlds share a dimension's name, never their copies.
        val copies = Backups.backupRoot()?.resolve(COPIES)?.resolve(SafeFiles.name(Backups.label(dimensionId, layer)))
            ?.resolve(SafeFiles.name(multiworld))
            ?: return no("no folder for copies")
        jobs.add(Job(dimensionId, layer, region, file, copies, pixels, answer, reader))
        return answer
    }

    /**
     * Xaero's region ([rx], [rz]) of [dimension]'s [layer], made as Xaero makes the regions of the
     * dimension it is on ([xaero.map.MapProcessor.getLeafMapRegion]) when it has none yet. Client
     * thread, as Xaero's own is.
     */
    private fun leaf(processor: xaero.map.MapProcessor, dimension: MapDimension, key: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, multiworld: String, layer: Int, rx: Int, rz: Int): MapRegion? {
        val regions = dimension.layeredMapRegions
        regions.getLeaf(layer, rx, rz)?.let { return it }
        val region = MapRegion(
            processor.currentWorldId, processor.getDimensionName(key), multiworld, dimension, rx, rz, layer,
            processor.globalVersion, true, processor.worldBiomeRegistry,
        )
        val mapLayer = regions.getLayer(layer)
        region.updateCaveMode(processor)
        val detection = mapLayer.getRegionDetection(rx, rz)
        if (detection != null) {
            detection.transferInfoTo(region)
            mapLayer.removeRegionDetection(rx, rz)
        } else if (mapLayer.getCompleteRegionDetection(rx, rz) == null) {
            mapLayer.tryAddingToCompleteRegionDetection(
                RegionDetection(region.worldId, region.dimId, region.mwId, rx, rz, region.regionFile, processor.globalVersion, true),
            )
        }
        if (!region.hasHadTerrain()) {
            mapLayer.regionHighlightExistenceTracker.stopTracking(rx, rz)
            region.setVersion(processor.globalVersion)
            region.setCacheHashCode(xaero.map.WorldMap.settings.regionCacheHashCode)
            region.setReloadVersion(processor.reloadViewedVersionConfig)
        }
        regions.putLeaf(rx, rz, region)
        regions.addListRegion(region)
        detection?.transferInfoPostAddTo(region, processor)
        return region
    }

    /**
     * Xaero's load-and-save thread, each time round: one waiting region, if any. Never throws into
     * Xaero's thread; Xaero calls round with nothing set while a world is starting, and then waits.
     */
    @JvmStatic
    fun onSaveThread(saveLoad: MapSaveLoad?, blockLookup: HolderLookup<Block>?, blocks: Registry<Block>?, fluids: Registry<Fluid>?, biomes: BiomeGetter?) {
        try {
            if (saveLoad == null || blockLookup == null || blocks == null || fluids == null || biomes == null) return
            onSaveThreadReady(saveLoad, blockLookup, blocks, fluids, biomes)
        } catch (e: Throwable) {
            Log.error("Writing friends' chunks into another dimension", e)
        }
    }

    private fun onSaveThreadReady(saveLoad: MapSaveLoad, blockLookup: HolderLookup<Block>, blocks: Registry<Block>, fluids: Registry<Fluid>, biomes: BiomeGetter) {
        val job = jobs.peek() ?: return
        val answer = try {
            when {
                job.reader != null -> read(saveLoad, job, blockLookup, blocks, fluids, biomes)
                // Begun after this was queued: Xaero would save over what it puts back, or the copy be of no one moment.
                job.pixels != null && heldElsewhere() -> "busy"
                job.pixels == null -> compare(saveLoad, job, blockLookup, blocks, fluids, biomes)
                else -> write(saveLoad, job, blockLookup, blocks, fluids, biomes)
            }
        } catch (e: Throwable) {
            Log.error("Friends' chunks for ${job.dimensionId} region ${job.region.regionX}_${job.region.regionZ} not written", e)
            "failed: ${e.javaClass.simpleName}"
        }
        // This job, not whatever is at the front now: leaving may have emptied the queue meanwhile
        // and a new job been queued after a quick rejoin, which must not go unanswered.
        jobs.remove(job)
        job.answer.complete(answer)
    }

    /** [startRead]'s job: the region loaded by Xaero's reader, read, and let go of; its file and cache untouched. */
    private fun read(saveLoad: MapSaveLoad, job: Job, blockLookup: HolderLookup<Block>, blocks: Registry<Block>, fluids: Registry<Fluid>, biomes: BiomeGetter): String? {
        val processor = (saveLoad as MapSaveLoadAccess).`skysmapexposer$processor`()
        val region = job.region
        val world = processor.mapWorld ?: return "no map"
        if (world.currentDimension === region.dim) return "here"
        if (world.getDimension(region.dim.dimId) !== region.dim) return "busy"
        if (!Files.exists(job.file)) return "nothing"
        synchronized(region) {
            val state = region.loadState.toInt()
            // Still loaded (a dimension you have just left): read as it is.
            if (state == LOADED && !region.isBeingWritten) {
                job.reader!!(region)
                return null
            }
            if ((state != UNLOADED && state != CLEARED) || region.isBeingWritten || region.isResaving) return "busy"
            region.setBeingWritten(true)
        }
        try {
            region.setHasHadTerrain()
            load(saveLoad, region, blockLookup, blocks, fluids, biomes, processor.isDebugConfig)
            if (region.loadState.toInt() != LOADED) return "could not be read"
            synchronized(region) { job.reader!!(region) }
            return null
        } finally {
            synchronized(region) {
                region.setBeingWritten(false)
                region.clearRegion(processor)
            }
        }
    }

    private fun write(saveLoad: MapSaveLoad, job: Job, blockLookup: HolderLookup<Block>, blocks: Registry<Block>, fluids: Registry<Fluid>, biomes: BiomeGetter): String? {
        val access = saveLoad as MapSaveLoadAccess
        val processor = access.`skysmapexposer$processor`()
        val region = job.region
        val world = processor.mapWorld ?: return "no map"
        // You went there meanwhile: Xaero's map has it now, and it is written the usual way.
        if (world.currentDimension === region.dim) return "here"
        if (world.getDimension(region.dim.dimId) !== region.dim) return "busy"
        synchronized(region) {
            val state = region.loadState.toInt()
            if ((state != UNLOADED && state != CLEARED) || region.isBeingWritten || region.isResaving) return "busy"
            region.setBeingWritten(true)
        }
        val debug = processor.isDebugConfig
        val name = MapBackup.regionFile(region.regionX, region.regionZ)
        val before = job.copies.resolve("$name.before")
        // Left by a write that could not be put back (or a game that stopped mid-write): the only
        // copy of the region as it was. Nothing more is written there, so it is never copied over.
        if (Files.exists(before)) {
            synchronized(region) { region.setBeingWritten(false) }
            if (stuck.add(before)) Log.warn("Friends' chunks are not written into {} region {}_{}: an earlier write could not be put back, and the copy from before it is at {}", job.dimensionId, region.regionX, region.regionZ, before)
            return "copy from an earlier failed write at $before"
        }
        var saving = false
        region.pushWriterPause()
        try {
            // Copies: the first ever, kept; and this write's, put back if anything goes wrong.
            Files.createDirectories(job.copies)
            val had = Files.exists(job.file)
            val first = job.copies.resolve(name)
            val absent = job.copies.resolve("$name$ABSENT")
            if (!Files.exists(first) && !Files.exists(absent)) {
                if (had) SafeFiles.copy(job.file, first) else Files.write(absent, ByteArray(0))
            }
            if (had) SafeFiles.copy(job.file, before) else Files.deleteIfExists(before)

            // Xaero's reader: the region as your map has it.
            if (had) region.setHasHadTerrain()
            load(saveLoad, region, blockLookup, blocks, fluids, biomes, debug)
            if (region.loadState.toInt() != LOADED) return clear(saveLoad, processor, region, "could not be read")
            val yours = HashMap<Int, Kept>()
            for (tx in 0 until 8) for (tz in 0 until 8) {
                val chunk = region.getChunk(tx, tz) ?: continue
                if (chunk.loadState != LOADED) return clear(saveLoad, processor, region, "partly read")
                for (x in 0 until 4) for (z in 0 until 4) {
                    val tile = chunk.getTile(x, z)?.takeIf { it.isLoaded } ?: continue
                    yours[(tz * 4 + z) * 32 + tx * 4 + x] = Kept.of(tile)
                }
            }

            // Into the region in memory: unexplored chunks only.
            val tally = XaeroWriter.Tally()
            synchronized(region) {
                for (index in 0 until 64) {
                    val tx = index / 8
                    val tz = index % 8
                    XaeroWriter.writeTileChunk(
                        processor, region, region.getChunk(tx, tz), tx, tz, job.pixels!!, tally,
                        unexploredOnly = true, age = null, dimension = region.dimId, highlights = false,
                    )
                }
            }
            if (tally.newChunks == 0) return clear(saveLoad, processor, region, null)

            // Xaero's saver.
            saving = true
            region.setHasHadTerrain()
            if (!access.`skysmapexposer$saveRegion`(region, debug, 20)) return undo(saveLoad, processor, region, job, had, before, "not saved")
            clear(saveLoad, processor, region, null)

            // Xaero's reader again: every chunk of yours exactly as it was, and the new ones there.
            synchronized(region) { region.setBeingWritten(true) }
            region.setHasHadTerrain()
            load(saveLoad, region, blockLookup, blocks, fluids, biomes, debug)
            if (region.loadState.toInt() != LOADED) return undo(saveLoad, processor, region, job, had, before, "not readable after saving")
            var found = 0
            for (tx in 0 until 8) for (tz in 0 until 8) {
                val chunk = region.getChunk(tx, tz)
                for (x in 0 until 4) for (z in 0 until 4) {
                    val index = (tz * 4 + z) * 32 + tx * 4 + x
                    val tile = chunk?.takeIf { it.loadState == LOADED }?.getTile(x, z)?.takeIf { it.isLoaded }
                    val kept = yours[index]
                    if (kept != null) {
                        if (tile == null || !kept.same(tile)) {
                            return undo(saveLoad, processor, region, job, had, before, "your chunk ${region.regionX * 32 + tx * 4 + x}, ${region.regionZ * 32 + tz * 4 + z} changed")
                        }
                    } else if (tile != null) {
                        found++
                    }
                }
            }
            clear(saveLoad, processor, region, null)
            if (found < tally.newChunks) {
                Log.warn("Friends' chunks for {} region {}_{}: {} written, {} read back", job.dimensionId, region.regionX, region.regionZ, tally.newChunks, found)
            }
            Files.deleteIfExists(before)
            Log.info("Friends' chunks written into {} (cave layer {}) region {}_{} with the map elsewhere: {} new chunks, your {} kept as they were", job.dimensionId, job.layer, region.regionX, region.regionZ, found, yours.size)
            return null
        } catch (e: Throwable) {
            if (saving) return undo(saveLoad, processor, region, job, Files.exists(before), before, "failed: ${e.javaClass.simpleName}").also {
                Log.error("Writing friends' chunks into ${job.dimensionId} region ${region.regionX}_${region.regionZ} failed; put back as it was", e)
            }
            throw e
        } finally {
            synchronized(region) {
                if (region.loadState.toInt() == LOADED) clearQuietly(saveLoad, processor, region)
                region.setBeingWritten(false)
            }
            region.popWriterPause()
        }
    }

    /**
     * For tests: region ([rx], [rz])'s copy from before its first write and its file now, both read
     * with Xaero's reader: "own N, same S, new M" (every chunk of the copy should be the same), or why not.
     */
    fun check(dimensionId: String, layer: Int, rx: Int, rz: Int): CompletableFuture<String?> = start(dimensionId, layer, rx, rz, null)

    private fun compare(saveLoad: MapSaveLoad, job: Job, blockLookup: HolderLookup<Block>, blocks: Registry<Block>, fluids: Registry<Fluid>, biomes: BiomeGetter): String? {
        val processor = (saveLoad as MapSaveLoadAccess).`skysmapexposer$processor`()
        val region = job.region
        val world = processor.mapWorld ?: return "no map"
        if (world.currentDimension === region.dim) return "here"
        val copy = job.copies.resolve(MapBackup.regionFile(region.regionX, region.regionZ))
        if (!Files.exists(copy)) return if (Files.exists(job.copies.resolve(copy.fileName.toString() + ABSENT))) "no copy: the region had no file" else "no copy"
        synchronized(region) {
            val state = region.loadState.toInt()
            if ((state != UNLOADED && state != CLEARED) || region.isBeingWritten || region.isResaving) return "busy"
            region.setBeingWritten(true)
        }
        val debug = processor.isDebugConfig
        val normal = region.regionFile
        region.pushWriterPause()
        try {
            fun read(file: Path): Map<Int, Kept>? {
                region.setRegionFile(file.toFile())
                region.setHasHadTerrain()
                load(saveLoad, region, blockLookup, blocks, fluids, biomes, debug)
                if (region.loadState.toInt() != LOADED) return null
                val tiles = HashMap<Int, Kept>()
                for (tx in 0 until 8) for (tz in 0 until 8) {
                    val chunk = region.getChunk(tx, tz)?.takeIf { it.loadState == LOADED } ?: continue
                    for (x in 0 until 4) for (z in 0 until 4) {
                        val tile = chunk.getTile(x, z)?.takeIf { it.isLoaded } ?: continue
                        tiles[(tz * 4 + z) * 32 + tx * 4 + x] = Kept.of(tile)
                    }
                }
                synchronized(region) { region.clearRegion(processor) }
                synchronized(region) { region.setBeingWritten(true) }
                return tiles
            }
            val before = read(copy) ?: return "copy not readable"
            val now = read(job.file) ?: return "file not readable"
            val same = before.count { (i, kept) -> now[i]?.let { kept.same(it) } == true }
            return "own ${before.size}, same $same, new ${now.size - now.keys.count { it in before }}"
        } finally {
            region.setRegionFile(normal)
            synchronized(region) {
                if (region.loadState.toInt() == LOADED) region.clearRegion(processor)
                region.setBeingWritten(false)
            }
            region.popWriterPause()
        }
    }

    /**
     * Xaero's reader, and what Xaero's own loop does after it ([MapSaveLoad.run]): tile chunks with
     * nothing to save dropped, and the region marked loaded. A region that could not be read is
     * left not loaded, which the callers check.
     */
    private fun load(saveLoad: MapSaveLoad, region: MapRegion, blockLookup: HolderLookup<Block>, blocks: Registry<Block>, fluids: Registry<Fluid>, biomes: BiomeGetter, debug: Boolean) {
        // Read afresh: nothing of an earlier load (cleared, but kept) to mistake for the file's.
        synchronized(region) { for (tx in 0 until 8) for (tz in 0 until 8) if (region.getChunk(tx, tz) != null) region.setChunk(tx, tz, null) }
        if (!saveLoad.loadRegion(region, blockLookup, blocks, fluids, biomes, debug, 10)) return
        synchronized(region) {
            for (tx in 0 until 8) for (tz in 0 until 8) {
                val chunk = region.getChunk(tx, tz) ?: continue
                if (chunk.includeInSave()) continue
                if (!chunk.hasHighlightsIfUndiscovered()) {
                    region.setChunk(tx, tz, null)
                    chunk.leafTexture.deleteTexturesAndBuffers()
                } else {
                    chunk.setLoadState(LOADED.toByte())
                }
            }
            if (region.loadState.toInt() <= 1) region.setLoadState(LOADED.toByte())
        }
    }

    /** Leaves [region] unloaded with its picture cache out of date, as Xaero leaves a dimension's regions after saving them. */
    private fun clear(saveLoad: MapSaveLoad, processor: xaero.map.MapProcessor, region: MapRegion, why: String?): String? {
        synchronized(region) { clearQuietly(saveLoad, processor, region) }
        return why
    }

    private fun clearQuietly(saveLoad: MapSaveLoad, processor: xaero.map.MapProcessor, region: MapRegion) {
        if (region.cacheFile == null) {
            runCatching { saveLoad.getCacheFile(region, region.caveLayer, true, true) }.getOrNull()?.takeIf { it.exists() }?.let { region.setCacheFile(it) }
        }
        if (region.cacheFile != null) region.convertCacheToOutdated(saveLoad, "written into by Sky's Map Exposer")
        region.setResaving(false)
        region.setBeingWritten(false)
        region.clearRegion(processor)
    }

    /** Puts the file back as it was before this write (none, if there was none). */
    private fun undo(saveLoad: MapSaveLoad, processor: xaero.map.MapProcessor, region: MapRegion, job: Job, had: Boolean, before: Path, why: String): String {
        clear(saveLoad, processor, region, null)
        try {
            if (had) SafeFiles.copy(before, job.file) else Files.deleteIfExists(job.file)
            Files.deleteIfExists(before)
            Log.warn("Friends' chunks for {} region {}_{} not written ({}); the region's file is back as it was", job.dimensionId, region.regionX, region.regionZ, why)
        } catch (e: Throwable) {
            Log.error("Could not put back ${job.file} after a failed write; a copy from before it is at $before", e)
            return "failed, copy at $before"
        }
        return why
    }

    /** One of your chunks as Xaero read it, to compare with what it reads back. */
    private class Kept(val blocks: Array<MapBlock>, val version: Int, val caveStart: Int, val caveDepth: Int) {
        fun same(other: Kept): Boolean = version == other.version && caveStart == other.caveStart && caveDepth == other.caveDepth &&
            (0 until 256).all { blocks[it].equalsSlopesExcluded(other.blocks[it]) }

        fun same(tile: MapTile): Boolean {
            if (tile.worldInterpretationVersion != version || tile.writtenCaveStart != caveStart || tile.writtenCaveDepth != caveDepth) return false
            for (i in 0 until 256) {
                val now = tile.getBlock(i and 15, i shr 4) ?: return false
                if (!blocks[i].equalsSlopesExcluded(now)) return false
            }
            return true
        }

        companion object {
            fun of(tile: MapTile) = Kept(
                Array(256) { i -> copyOf(tile.getBlock(i and 15, i shr 4)) },
                tile.worldInterpretationVersion, tile.writtenCaveStart, tile.writtenCaveDepth,
            )

            private fun copyOf(block: MapBlock?): MapBlock {
                val copy = MapBlock()
                if (block == null) return copy
                val pixel = block as MapPixelAccess
                copy.state = block.state
                copy.setLight(pixel.`skysmapexposer$light`())
                copy.setGlowing(pixel.`skysmapexposer$glowing`())
                copy.height = block.height
                copy.topHeight = block.topHeight
                copy.biome = block.biome
                copy.verticalSlope = block.verticalSlope
                copy.diagonalSlope = block.diagonalSlope
                block.overlays?.forEach { copy.addOverlay(it) }
                return copy
            }
        }
    }

    /** Leaving the server: what waits is not written. */
    fun leave() {
        while (true) (jobs.poll() ?: break).answer.complete("left")
    }

    private const val UNLOADED = 0
    private const val LOADED = 2
    private const val CLEARED = 4
    private const val MOST_WAITING = 4
    /** Regions already said to be left alone for a copy left by a failed write ([write]). */
    private val stuck: MutableSet<Path> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private const val COPIES = "friends-chunks-copies"
    private const val ABSENT = ".absent"
}
