package com.skystormer.skysmapexposer.journeymap

import com.skystormer.skysmapexposer.isSameFolder
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.overlay.RegionAges
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.download.MapLayers
import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.mixin.journeymap.ImageHolderAccessor
import com.skystormer.skysmapexposer.mixin.journeymap.RegionTextureAccessor
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapPictures
import com.skystormer.skysmapexposer.sharing.ShareFormat
import journeymap.api.v2.common.Context
import journeymap.client.data.DataCache
import journeymap.client.io.FileHandler
import journeymap.client.model.map.MapType
import journeymap.client.model.region.ImageHolder
import journeymap.client.model.region.LodChainRegistry
import journeymap.client.model.region.LodRegionCache
import journeymap.client.model.region.RegionCoord
import journeymap.client.model.region.RegionImageCache
import journeymap.client.model.region.RegionImageSet
import net.minecraft.client.Minecraft
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * JourneyMap's map on disk: one 512-block square picture per region and map type, in
 * `<world>/<dimension>/day/x,z.png`, see-through where it has nothing. Folders come from JourneyMap
 * itself ([FileHandler]); file names only ever from region numbers.
 *
 * JourneyMap keeps the regions near you and on screen in memory and writes them back over the
 * file, so a region it holds ([held]) is never written: what was meant for it waits until it lets go, and until it
 * has saved it ([isInFile]).
 */
internal object JourneyMapFiles {

    const val REGION = 512

    /** JourneyMap's folder for [dimension]'s day map in the world you are in, or null before it has one. */
    fun dayFolder(dimension: String): Path? = dimensionFolder(dimension)?.let { mapFolder(it, null) }

    /** As [dayFolder], for any [layer] ([MapLayers]): JourneyMap has a folder for each, as Xaero's World Map does. */
    fun layerFolder(dimension: String, layer: Int): Path? = dimensionFolder(dimension)?.let { mapFolder(it, layer.takeIf { layer != MapLayers.SURFACE }) }

    /** JourneyMap's name for its map of [layer] of [dimension]. */
    private fun mapType(dimension: String, layer: Int): MapType =
        levelKey(dimension).let { if (layer == MapLayers.SURFACE) MapType.day(it) else MapType.underground(layer, it) }

    /**
     * JourneyMap's folder, inside its [dimensionFolder], for the day map, or with [slice] for that
     * cave slice's map, which JourneyMap names by the slice's number.
     */
    fun mapFolder(dimensionFolder: Path, slice: Int?): Path = dimensionFolder.resolve(slice?.toString() ?: "day")

    /** Whether [folder] is that of [layer] of [dimension] in the world you are in now, and not in another of the same network. Client thread. */
    fun isShown(dimension: String, layer: Int, folder: Path): Boolean = isSameFolder(layerFolder(dimension, layer), folder)

    /** How JourneyMap names its region pictures ([regionFile]), to date them by ([RegionAges]). */
    val REGION_NAMES = RegionAges.Names("*.png", Regex("(-?\\d+),(-?\\d+)\\.png"))

    /** JourneyMap's chunk cache of [dimension] in the world you are in: one file per region, `c.x.z.jmc`. */
    fun chunkCacheFolder(dimension: String): Path? = dimensionFolder(dimension)?.let(::chunkCacheIn)

    /** The chunk cache of the dimension whose folder is [dimensionFolder], in whichever world that is. */
    fun chunkCacheIn(dimensionFolder: Path): Path = dimensionFolder.resolve("chunk_cache")

    /**
     * JourneyMap's folder for [dimension] in the world you are in: its map types' folders are inside.
     * Null before it has one, or if this JourneyMap has moved the methods it is asked of
     * ([JourneyMapAdapter.missingInternals] names which).
     */
    fun dimensionFolder(dimension: String): Path? = if (!ShareFormat.staysPut(dimension)) null else try {
        FileHandler.getJMWorldDir(Minecraft.getInstance())?.let { FileHandler.getDimPath(it, levelKey(dimension)) }
    } catch (e: LinkageError) {
        null
    }

    /** JourneyMap's folder for the world you are in, with all its dimensions; null before it has one. */
    fun worldFolder(): Path? = try {
        FileHandler.getJMWorldDir(Minecraft.getInstance())?.toPath()
    } catch (e: LinkageError) {
        null
    }

    fun regionFile(folder: Path, regionX: Int, regionZ: Int): Path = folder.resolve("$regionX,$regionZ.png")

    /** Season dates for [dimension]'s day map, whose regions are in [folder] ([MapAge]). */
    fun age(dimension: String, folder: Path): MapAge? = MapAge.of(dimension) { x, z -> regionFile(folder, x, z) }

    /** Whether JourneyMap holds region ([regionX], [regionZ]) of the dimension folder [dimensionFolder] in memory. Client thread. */
    fun held(dimensionFolder: Path, regionX: Int, regionZ: Int): Boolean = heldSet(dimensionFolder, regionX, regionZ) != null

    private val letGo = JourneyMapLetGo<Pair<Path, Long>>()
    private var lookedAt = 0L

    /** Every tick, so [isInFile] knows which regions JourneyMap let go of. Client thread. */
    fun look() {
        val now = System.currentTimeMillis()
        if (now - lookedAt in 0 until LOOK_EVERY_MS) return
        lookedAt = now
        lookNow()
    }

    private fun lookNow() = try {
        letGo.look(RegionImageCache.INSTANCE.regionImageSets.mapNotNullTo(HashSet()) { set -> set.regionCoord?.let { it.dimDir to packXZ(it.regionX, it.regionZ) } })
    } catch (_: LinkageError) {
        // Said by [heldRegions].
    }

    /**
     * Whether the file of region ([regionX], [regionZ]) has all that JourneyMap drew there, so it can be changed. Not while
     * JourneyMap holds the region, nor right after. It lets go of a region 30 seconds after it last used it, and from
     * then on it no longer lists it. But it only saves it once something has it tidy its cache ([saveLetGo]).
     * Until then new land is not in the file, or there is no file at all, and what is written there instead would be
     * all that is left. Client thread.
     */
    fun isInFile(dimensionFolder: Path, regionX: Int, regionZ: Int): Boolean {
        lookNow()
        saveLetGoSoon()
        return !held(dimensionFolder, regionX, regionZ) && letGo.isSaved(dimensionFolder to packXZ(regionX, regionZ))
    }

    /**
     * Has JourneyMap save the regions it let go of, which it otherwise does some time later. It writes them on the thread that
     * asks, so only where they are needed at once, as for a list of all there is; else [saveLetGoSoon]. Client thread.
     */
    fun saveLetGo() {
        if (tidyCache()) letGo.tidied(System.currentTimeMillis())
    }

    /** The same off the client thread, which some dozens of pictures would hold up for a second. Client thread. */
    private fun saveLetGoSoon() {
        if (tidying) return
        val waiting = letGo.waiting()
        if (waiting.isEmpty()) return
        tidying = true
        saver.execute {
            val tidied = tidyCache()
            Minecraft.getInstance().execute {
                tidying = false
                if (tidied) letGo.tidied(System.currentTimeMillis(), waiting)
            }
        }
    }

    private fun tidyCache(): Boolean = try {
        DataCache.INSTANCE.regionImageSets.cleanUp()
        true
    } catch (e: Throwable) {
        if (!warnedLetGo) Log.warn("This JourneyMap can't be told to save the regions it let go of: {}", e.toString())
        warnedLetGo = true
        false
    }

    private var tidying = false
    private val saver by lazy { Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer JourneyMap saves")) }
    @Volatile private var warnedLetGo = false
    private const val LOOK_EVERY_MS = 250L

    /** The regions JourneyMap holds in memory just now, and draws, of the dimension whose folder is [dimensionFolder], by region key. Client thread. */
    fun heldRegions(dimensionFolder: Path): Map<Long, RegionImageSet> {
        return try {
            val found = HashMap<Long, RegionImageSet>()
            for (set in RegionImageCache.INSTANCE.regionImageSets) {
                val coord = set.regionCoord ?: continue
                if (coord.dimDir == dimensionFolder) found[packXZ(coord.regionX, coord.regionZ)] = set
            }
            found
        } catch (e: LinkageError) {
            if (!warnedMemory) Log.warn("This JourneyMap keeps its map differently; BlueMap's terrain shows wherever BlueMap has something: {}", e.toString())
            warnedMemory = true
            emptyMap()
        }
    }

    /**
     * Every region of [dimension]'s map of [layer], whose folder is [folder]: those with a file, and new land JourneyMap holds
     * but has not saved yet, which has no file for its first minute. Client thread.
     */
    fun regions(dimension: String, folder: Path, layer: Int = MapLayers.SURFACE): List<Pair<Int, Int>> {
        // Else one it let go of but did not save yet would be in neither.
        saveLetGo()
        val held = heldRegions(folder.parent)
        return Backups.regionsAnd(folder, held.values.map { it.regionCoord.regionX to it.regionCoord.regionZ }) { (x, z) ->
            heldLayer(folder.parent, dimension, layer, x, z)?.let(::pixelsOf)?.any { it ushr 24 != 0 } == true
        }
    }

    private var warnedMemory = false

    private fun heldSet(dimensionFolder: Path, regionX: Int, regionZ: Int) =
        RegionImageCache.INSTANCE.regionImageSets.firstOrNull { set ->
            val coord = set.regionCoord
            coord.regionX == regionX && coord.regionZ == regionZ && coord.dimDir == dimensionFolder
        }

    /**
     * JourneyMap's picture of region ([regionX], [regionZ]) of [dimension] and [layer], as it holds it in
     * memory; null if it does not hold it. Client thread.
     */
    fun heldLayer(dimensionFolder: Path, dimension: String, layer: Int, regionX: Int, regionZ: Int): ImageHolder? =
        heldSet(dimensionFolder, regionX, regionZ)?.getExistingHolder(mapType(dimension, layer))

    /**
     * As [heldLayer], for a picture about to be changed ([replaceHeld]). It counts as used just now: JourneyMap lets go of a
     * region 30 seconds after it last used it, and then drops a picture changed in the last 10 without saving it.
     */
    fun heldToChange(dimensionFolder: Path, dimension: String, layer: Int, regionX: Int, regionZ: Int): ImageHolder? {
        val coord = heldSet(dimensionFolder, regionX, regionZ)?.regionCoord ?: return null
        return DataCache.INSTANCE.regionImageSets.getIfPresent(RegionImageSet.Key.from(coord))?.getExistingHolder(mapType(dimension, layer))
    }

    /** [holder]'s picture, `REGION` square, ARGB; null if it has none to read. Client thread. */
    fun pixelsOf(holder: ImageHolder): IntArray? {
        val image = holder.image ?: return null
        if (image.width != REGION || image.height != REGION) return null
        // All at once where it can be: a pixel at a time is some milliseconds of a frame.
        if (image.format() == NativeImage.Format.RGBA) return image.pixels
        val pixels = IntArray(REGION * REGION)
        for (z in 0 until REGION) for (x in 0 until REGION) pixels[z * REGION + x] = image.getPixel(x, z)
        return pixels
    }

    /** [pixels] (ARGB) in the order the game's pictures hold them in memory, ABGR: to make off the game thread. */
    fun toNative(pixels: IntArray): IntArray = IntArray(pixels.size) { i ->
        val p = pixels[i]
        (p and 0xFF00FF00.toInt()) or ((p shr 16) and 0xFF) or ((p and 0xFF) shl 16)
    }

    /** Whether [replaceHeld] can hand [holder] a picture: false if this JourneyMap is not one the hook fits. */
    fun canReplace(holder: ImageHolder): Boolean = (holder as Any) is ImageHolderAccessor

    /**
     * Hands [holder] [pixels] as its new picture, shown at once and saved by JourneyMap
     * ([ImageHolderAccessor]); false if this JourneyMap does not take it. [native], if given, is the
     * same picture already as [toNative] makes it, copied in whole. Client thread.
     */
    fun replaceHeld(holder: ImageHolder, pixels: IntArray, native: IntArray? = null): Boolean {
        if (!canReplace(holder)) return false
        val accessor = (holder as Any) as ImageHolderAccessor
        val image = NativeImage(REGION, REGION, false)
        return try {
            // Straight into the picture's memory, as setPixel puts each.
            org.lwjgl.system.MemoryUtil.memIntBuffer(image.pointer, REGION * REGION).put(0, native ?: toNative(pixels))
            accessor.`skysmapexposer$setImage`(image)
            // All of it on screen, not only the chunks JourneyMap has just drawn itself.
            ((holder.texture as Any?) as? RegionTextureAccessor)?.`skysmapexposer$setLastBound`(0L)
            true
        } catch (e: LinkageError) {
            image.close()
            false
        } catch (e: RuntimeException) {
            image.close()
            Log.warn("JourneyMap would not take a new picture of a region: {}", e.toString())
            false
        }
    }

    /**
     * Hands [holder] what changed from [before] to [after], but where JourneyMap has drawn since [before] was read:
     * that is newer, and in no copy. [native] is [after] as [toNative] makes it, if at hand. False if this JourneyMap
     * does not take it. Client thread.
     */
    fun handOver(holder: ImageHolder, before: IntArray, after: IntArray, native: IntArray? = null): Boolean {
        // Nothing in it yet to lose.
        val now = pixelsOf(holder) ?: return replaceHeld(holder, after, native)
        // Nearly always nothing was drawn meanwhile, and the new picture is copied in whole.
        if (native != null && now.contentEquals(before)) return replaceHeld(holder, after, native)
        return replaceHeld(holder, mergeSince(now, before, after))
    }

    /**
     * Has JourneyMap save what changed of the regions it holds right away, on its own thread, not within its usual minute:
     * a game that dies before that has the old pictures in its files. Client thread.
     */
    fun saveHeld() {
        try {
            RegionImageCache.INSTANCE.flushToDiskAsync(true)
        } catch (e: LinkageError) {
            Log.warn("This JourneyMap can't be asked to save its map; it does so within a minute: {}", e.toString())
        }
    }

    /** [now] with each pixel that changed from [before] to [after] put in where [now] is still as [before]. */
    internal fun mergeSince(now: IntArray, before: IntArray, after: IntArray): IntArray =
        IntArray(now.size) { i -> if (after[i] != before[i] && now[i] == before[i]) after[i] else now[i] }

    /** The chunks in which [one] and [other] are not the same, numbered `z * 32 + x`. */
    internal fun differIn(one: IntArray, other: IntArray): java.util.BitSet = java.util.BitSet(1024).apply {
        for (i in one.indices) if (one[i] != other[i]) set((i / REGION shr 4) * 32 + (i % REGION shr 4))
    }

    /** The chunks picture [pixels] has any land in, numbered `z * 32 + x`. */
    fun landIn(pixels: IntArray): java.util.BitSet = java.util.BitSet(1024).apply {
        for (i in pixels.indices) if (pixels[i] ushr 24 != 0) set((i / REGION shr 4) * 32 + (i % REGION shr 4))
    }

    /** Writes [pixels] into [backup] as a held region's picture before it is changed, unless it already has one. */
    fun backUpHeld(pixels: IntArray, backup: Path) {
        if (com.skystormer.skysmapexposer.backups.Backups.hasFirstCopy(backup.parent, backup.fileName.toString())) return
        Files.createDirectories(backup.parent)
        write(backup, pixels)
    }

    /**
     * A region's picture, `REGION` square, ARGB; empty (all see-through) if there is no file yet;
     * null if the file is not a region picture this can read, which is then never touched. Its size
     * is read from its header before any pixel is decoded ([BlueMap.readImage]), so a broken file
     * claiming a huge picture is refused too; whatever a broken file makes the decoder throw costs
     * that one region, never the job it is part of.
     */
    fun read(file: Path): IntArray? {
        if (!Files.exists(file)) return IntArray(REGION * REGION)
        val image = try {
            BlueMap.readImage(Files.readAllBytes(file), REGION)
        } catch (e: Exception) {
            Log.warn("Could not read JourneyMap's region picture {}, so it is left alone: {}", file.fileName, e.toString())
            null
        } ?: return null
        if (image.width != REGION || image.height != REGION) return null
        return image.getRGB(0, 0, REGION, REGION, null, 0, REGION)
    }

    fun write(file: Path, pixels: IntArray) {
        val image = BufferedImage(REGION, REGION, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, REGION, REGION, pixels, 0, REGION)
        val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        SafeFiles.write(file, bytes)
    }

    /**
     * Tells JourneyMap that region ([regionX], [regionZ]) of [layer] of [dimension] in [folder] was written
     * ([exists]) or taken away outside it, as it tells itself when it saves one: the region goes on (or
     * off) the list of files it draws, which it reads once and so would never show a region new since
     * (a download into a cleared map stayed black at every zoom), and its zoomed-out copies are made
     * again, or it would keep drawing the old ones zoomed out.
     */
    fun written(dimension: String, folder: Path, regionX: Int, regionZ: Int, exists: Boolean, layer: Int = MapLayers.SURFACE) =
        written(mapType(dimension, layer), folder, regionX, regionZ, exists)

    /** [written] for any of JourneyMap's map types ([type]), whose region files are in [folder]. */
    fun written(type: MapType, folder: Path, regionX: Int, regionZ: Int, exists: Boolean) {
        try {
            if (exists) LodChainRegistry.INSTANCE.registerRegion(type, regionX, regionZ)
            else LodChainRegistry.INSTANCE.removeRegion(type, regionX, regionZ)
            LodChainRegistry.INSTANCE.invalidate(type, regionX, regionZ, folder.toFile())
            val world = FileHandler.getJMWorldDir(Minecraft.getInstance()) ?: return
            val coord = RegionCoord.fromRegionPos(world, regionX, regionZ, type.dimension)
            for (lod in 1..MAX_LOD) LodRegionCache.INSTANCE.invalidate(coord, type, lod)
            // JourneyMap finds a dropped copy only when it draws its map again, which dropping one does not
            // make it do: the last region of a clear stayed as it was until the map moved. The copy is let
            // go of at the end of a frame, so a moment later.
            CompletableFuture.delayedExecutor(REDRAW_MS, TimeUnit.MILLISECONDS, Minecraft.getInstance()).execute {
                Context.UI.entries.forEach(JourneyMapPictures::changed)
            }
        } catch (e: Throwable) {
            if (!warnedWritten) Log.warn("Could not tell JourneyMap about a region written into its map; it shows once you rejoin: {}", e.toString())
            warnedWritten = true
        }
    }

    @Volatile private var warnedWritten = false

    /** JourneyMap's levels of zoomed-out copies, as its own regions invalidate them. */
    private const val MAX_LOD = 7
    private const val REDRAW_MS = 200L
}
