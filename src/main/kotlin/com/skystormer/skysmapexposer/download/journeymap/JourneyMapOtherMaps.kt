package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension
import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.journeymap.JourneyMapMapMenus
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Kind
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionProgress.Outcome
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.common.Context
import journeymap.client.cartography.render.BaseRenderer
import journeymap.client.cartography.render.BiomeRenderer
import journeymap.client.cartography.render.SurfaceRenderer
import journeymap.client.cartography.render.TopoRenderer
import journeymap.client.data.DataCache
import journeymap.client.io.FileHandler
import journeymap.client.model.chunk.ChunkMD
import journeymap.client.model.chunk.ChunkRenderContext
import journeymap.client.model.chunk.SnapshotChunkMD
import journeymap.client.task.multi.MapPlayerTask
import journeymap.client.texture.ComparableNativeImage
import journeymap.client.model.map.MapType
import journeymap.client.model.region.RegionCoord
import journeymap.client.model.region.RegionImageCache
import journeymap.common.chunk.JMChunkCache
import journeymap.common.chunk.JMChunkSnapshot
import journeymap.common.chunk.JMChunkStorage
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.levelgen.Heightmap
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import journeymap.client.model.region.RegionImageSet

/**
 * JourneyMap's night, topo and biome maps of the downloaded and shared areas. A download writes
 * BlueMap's ground into JourneyMap's day map, and every column of it into JourneyMap's chunk cache
 * ([JourneyMapCacheWrites]); JourneyMap draws its other maps only of chunks it sees itself, so they
 * stayed empty there. Here JourneyMap's own renderers draw them from those cached chunks, as it
 * draws them from the chunks it sees: the same colours, contour lines and shading.
 *
 * Only into a chunk's picture where it is empty, never over anything JourneyMap drew; and which
 * were drawn is kept (two bytes per chunk in a file per region, [JourneyMapDrawnRecord]: which maps, and the
 * [JourneyMapLights] stamp its night was drawn with), so that once a download is undone or cleared
 * ([JourneyMapCacheWrites.Kind.WITHDRAWN]) exactly those are wiped again, and once its land is written
 * again, or its lamps change, exactly those are drawn again. Only the map you are
 * looking at is drawn (night, topo or biome, on the full-screen map or the minimap): the regions on
 * screen first, nearest first, then the rest of JourneyMap's cache, a few at a time off the client thread ([WORKERS], each with renderers of
 * its own), of the dimension the map shows: yours, or one toggled to, drawn as that dimension ([JourneyMapOtherWorld]).
 *
 * Hooks into JourneyMap's inner classes: if they change, this stops with a line in the log, and
 * those maps stay as JourneyMap leaves them.
 */
internal object JourneyMapOtherMaps {

    private val trouble = JourneyMapTrouble("JourneyMap's night, topo and biome maps will not be drawn of downloaded and shared areas", "JourneyMap's other maps not drawn yet")

    /** Region ([regionX], [regionZ]) of [dimension] to draw into the maps [wanted] (bits of [NIGHT], [TOPO], [BIOME]). */
    private class Job(
        val dimension: String, val regionX: Int, val regionZ: Int, val wanted: Int, val drawnFolder: Path, val lightsFolder: Path, val level: ClientLevel,
    )

    /**
     * Which regions are done, for which maps. One not finished (its heights not known yet, or JourneyMap
     * slow to load its chunks) is tried again a little later, a few times.
     */
    private val progress = JourneyMapRegionProgress(MAX_TRIES, RETRY_MS)

    /** Held while a region's file of what was drawn is read and written back. */
    private val records = Any()

    /** Regions being drawn. */
    private val inFlight = ConcurrentHashMap.newKeySet<Long>()

    private val worker by lazy {
        Executors.newFixedThreadPool(WORKERS, daemonThreads("SkysMapExposer JourneyMap other maps"))
    }

    /** JourneyMap's renderers keep what they are drawing in themselves: one set for each worker. */
    private val renderers = ThreadLocal.withInitial { Renderers() }

    /** Saving and JourneyMap's texture updates, one worker at a time. */
    private val saving = Any()

    private class Renderers {
        val surface = timedOr({ TimedRenderer() }, { SurfaceRenderer() })
        val topo: BaseRenderer = timedOr({ TimedTopoRenderer() }, { TopoRenderer() })
        val biome: BaseRenderer = timedOr({ TimedBiomeRenderer() }, { BiomeRenderer() })
    }

    /** Client thread, each tick: the next regions on screen to draw into the map shown, while a worker is free. */
    fun tick(api: IClientAPI) {
        if (!trouble.working || inFlight.size >= WORKERS) return
        val level = Minecraft.getInstance().level ?: return
        val server = Session.folderHere() ?: return
        for (ui in UIS) {
            val state = api.getUIState(ui) ?: continue
            if (!state.active) continue
            val wanted = when (state.mapType) {
                Context.MapType.Night -> NIGHT
                Context.MapType.Topo -> TOPO
                Context.MapType.Biome -> BIOME
                else -> continue
            }
            // The dimension the map shows, yours or one toggled to ([JourneyMapOtherWorld]).
            val here = JourneyMapDimension.of(state) ?: continue
            if (here != MapExposerClient.dimensionOf(level) && JourneyMapOtherWorld.typeOf(here, level.registryAccess()) == null) continue
            val day = JourneyMapFiles.dayFolder(here) ?: continue
            val drawnFolder = drawnFolder(server, here, day)
            val screen = Squares(JourneyMapMapMenus.areaOf(ui, state) ?: continue, JourneyMapFiles.REGION)
            val now = System.currentTimeMillis()
            fun needed(x: Int, z: Int) = packXZ(x, z).let { it !in inFlight && progress.isNeeded(here, it, wanted, now) }
            // The regions on screen first, nearest first; once they are done, every other region of
            // JourneyMap's cache in this dimension, so the whole map fills without panning around it.
            val onScreen = cacheRegions(here).filter { (x, z) -> screen.contains(x, z) }
            val waiting = (onScreen.filter { (x, z) -> needed(x, z) }.ifEmpty { cacheRegions(here).filter { (x, z) -> needed(x, z) } })
                .sortedBy { (x, z) -> screen.distance(x, z) }
            for ((x, z) in waiting) {
                if (inFlight.size >= WORKERS) return
                // JourneyMap shades a region's edge by the chunks another worker holds beside it, and those are for one thread at a time.
                if (JourneyMapRegionProgress.isBeside(inFlight, x, z)) continue
                val region = packXZ(x, z)
                inFlight.add(region)
                val job = Job(here, x, z, wanted, drawnFolder, JourneyMapLights.folder(server, here, day), level)
                worker.execute {
                    var finished = true
                    progress.begin(here, region)
                    try {
                        finished = run(job)
                    } catch (e: Throwable) {
                        // Tried again a few times, as one whose chunks were not loaded in time.
                        finished = false
                        trouble.met(Ui.text("skysmapexposer.jm.drawing_region", job.regionX, job.regionZ), e)
                    } finally {
                        // Of a world left since, nothing is noted: the next one's regions are its own.
                        if (Minecraft.getInstance().level === level) {
                            progress.ended(here, region, wanted, if (finished) Outcome.DONE else Outcome.MISSED, System.currentTimeMillis())
                        }
                        inFlight.remove(region)
                    }
                }
            }
        }
    }

    /** The regions of [dimension] JourneyMap has a chunk cache file for, looked up again now and then. Client thread. */
    private fun cacheRegions(dimension: String): Set<Pair<Int, Int>> {
        val now = System.currentTimeMillis()
        val known = regionList
        // One written since that is not listed (a download into new land) is looked up at once.
        if (known != null && known.first == dimension && now - listedAt < LIST_MS && !relist) return known.second
        relist = false
        val folder = JourneyMapFiles.chunkCacheFolder(dimension) ?: return emptySet()
        val regions = SharedTerrain.regionFiles(folder, JourneyMapChunkCache.FILE_NAME)
        regionList = dimension to regions
        listedAt = now
        return regions
    }

    private var regionList: Pair<String, Set<Pair<Int, Int>>>? = null
    private var listedAt = 0L

    /** Set, by any thread, once a region was written that may be a new one. */
    @Volatile private var relist = false

    /** Region ([regionX], [regionZ]) of [dimension] changed in the cache (a download, a shared map, an undo): done again when next on screen. Any thread. */
    fun changed(dimension: String, regionX: Int, regionZ: Int) {
        progress.changed(dimension, packXZ(regionX, regionZ))
        relist = true
    }

    /**
     * [chunks] (`z * 32 + x`) of region ([regionX], [regionZ]) of the cache at [place] were written
     * again: those drawn from what was there before are drawn again ([changed]). Any thread but the client's.
     */
    fun rewritten(place: JourneyMapCacheFiles.Place, regionX: Int, regionZ: Int, chunks: BitSet) {
        val dimension = place.dimension
        if (place.server != null) synchronized(records) {
            // First, so a worker finishing just now keeps what is noted here.
            progress.changed(dimension, packXZ(regionX, regionZ))
            val file = drawnFile(drawnFolder(place.server, dimension, place.day), regionX, regionZ)
            if (Files.isRegularFile(file)) {
                val drawn = JourneyMapDrawnRecord.read(file)
                chunks.stream().forEach(drawn::outdate)
                SafeFiles.write(file, drawn.bytes())
            }
        }
        changed(dimension, regionX, regionZ)
    }

    internal fun drawnFolder(server: Path, dimension: String, day: Path): Path = JourneyMapNotes.folder(server.resolve("journeymap-drawn"), dimension, day)

    internal fun drawnFile(folder: Path, regionX: Int, regionZ: Int): Path = folder.resolve("$regionX,$regionZ.drawn")

    fun forget() {
        progress.forget()
        regionList = null
    }

    /**
     * Off the client thread: one region's chunks drawn into (or wiped from) the other maps. False if
     * it could not finish: its heights not known yet, or a chunk JourneyMap did not load in time.
     */
    private fun run(job: Job): Boolean {
        val minecraft = Minecraft.getInstance()
        val level = job.level
        // Where the chunks are read from and drawn to are both JourneyMap's for the world you are in.
        if (minecraft.level !== level) return false
        val place = JourneyMapCacheFiles.placeOf(job.dimension) ?: return false
        // A dimension you are not in is drawn as that dimension ([JourneyMapOtherWorld]), read from its own cache files.
        val otherType = if (MapExposerClient.dimensionOf(level) == job.dimension) null
        else JourneyMapOtherWorld.typeOf(job.dimension, level.registryAccess()) ?: return true
        val kinds = JourneyMapCacheWrites.kindsIn(place, job.regionX, job.regionZ) ?: return false
        val drawnFile = drawnFile(job.drawnFolder, job.regionX, job.regionZ)
        val drawn = synchronized(records) { JourneyMapDrawnRecord.read(drawnFile) }
        val before = drawn.copy()
        val key = levelKey(job.dimension)
        // No night map where there is no sky to have one, as JourneyMap draws none of the Nether.
        val types = buildList {
            if (if (otherType != null) otherType.hasSkyLight() && !otherType.hasCeiling() else key != Level.NETHER) add(NIGHT to MapType.night(key))
            add(TOPO to MapType.topo(key))
            add(BIOME to MapType.biome(key))
        }
        // Only the maps wanted just now; the others when they are shown.
        val all = types.fold(0) { bits, (bit, _) -> bits or bit } and job.wanted
        // Chunks in the Natural look have their lamps drawn over JourneyMap's night ([JourneyMapNaturalLook.Glow]).
        val lights = if (all and NIGHT != 0) JourneyMapLights.read(job.lightsFolder, job.regionX, job.regionZ) else null
        fun stamp(i: Int) = lights?.stamp(i) ?: 0
        val toDraw = ArrayList<Int>()
        val toWipe = ArrayList<Int>()
        // A chunk to draw that JourneyMap had not loaded in time: tried again later.
        var missed = false
        for (i in 0 until CHUNKS) when (kinds[i]) {
            Kind.ADDED -> if (drawn.toDraw(i, all, stamp(i)) != 0) toDraw.add(i)
            Kind.WITHDRAWN -> if (drawn.isAny(i)) toWipe.add(i)
            // Not known what is there now: what was drawn stays on record.
            Kind.UNREADABLE -> {}
            // Mapped by JourneyMap since: it drew all its maps of it, over whatever was there.
            Kind.REAL, Kind.ABSENT -> drawn.clear(i)
        }
        if (toDraw.isNotEmpty() || toWipe.isNotEmpty()) {
            val world = FileHandler.getJMWorldDir(minecraft) ?: return false
            val day = MapType.day(key)
            val snapshots = arrayOfNulls<JMChunkSnapshot>(CHUNKS)
            val wanted = toDraw + toWipe
            fun posOf(i: Int) = ChunkPos(InRegion.x(job.regionX, i), InRegion.z(job.regionZ, i))
            if (otherType == null) {
                // Read through JourneyMap's cache, which loads off its own threads: all asked for at once, then waited for.
                val loaded = CountDownLatch(wanted.size)
                for (i in wanted) {
                    JMChunkCache.INSTANCE.supplyAsync(posOf(i), level) {
                        snapshots[i] = it
                        loaded.countDown()
                    }
                }
                // One that fails is never answered (JourneyMap logs it): after a while, the rest go ahead.
                loaded.await(LOAD_WAIT_S, TimeUnit.SECONDS)
            } else {
                // Another dimension's files, which JourneyMap does not have open: read here, at that dimension's height.
                // Not while this mod writes into them: opened twice, one would not know where the other put things.
                JourneyMapCacheWrites.whileNotWriting {
                    JMChunkStorage(place.folder).use { storage ->
                        JourneyMapOtherWorld.with(otherType, emptyMap()) { for (i in wanted) snapshots[i] = storage.read(posOf(i), level) }
                    }
                } ?: return false
            }
            // Left meanwhile: what was read may be of another world.
            if (minecraft.level !== level) return false
            /**
             * Whether chunk [i] is still what it was taken for. Loading and drawing a region can take long,
             * and you may have walked into it: JourneyMap's own drawing of it then stays.
             */
            fun stillOurs(i: Int, kind: Kind): Boolean {
                val pos = posOf(i)
                return snapshots[i]?.let(JourneyMapCacheWrites::kindOf) == kind && !JourneyMapCacheWrites.isRealNow(place, pos.x, pos.z)
            }
            /** Chunk [i] changed since: yours now, so nothing on it is this mod's; else cleared or put back, and looked at again. */
            fun letGo(i: Int) {
                if (snapshots[i]?.let(JourneyMapCacheWrites::kindOf) == Kind.REAL || posOf(i).let { JourneyMapCacheWrites.isRealNow(place, it.x, it.z) }) drawn.clear(i)
                else missed = true
            }
            val mds = HashMap<Int, ChunkMD>()
            fun md(i: Int): ChunkMD? = mds[i] ?: snapshots[i]?.let { snapshot ->
                (if (otherType == null) SnapshotChunkMD(level, snapshot, true) else JourneyMapOtherWorld.OtherChunk(level, snapshot, key, otherType)).also { mds[i] = it }
            }
            // Its neighbours in reach of the renderers, as JourneyMap's own tasks hold theirs, for the slopes at
            // the edges: in its cache for your dimension, in their own list for another ([JourneyMapOtherWorld.neighbour]).
            missed = wanted.any { snapshots[it] == null }
            val held = toDraw.filter { stillOurs(it, Kind.ADDED) }.mapNotNull { md(it) }
            if (otherType == null) held.forEach(DataCache.INSTANCE::addChunkMD)
            var anyDrawn = 0
            val glow = if (lights != null && toDraw.any { stamp(it) != 0 }) JourneyMapLights.glow(job.lightsFolder, job.regionX, job.regionZ, lights) else null
            // Pictures set of chunks loaded around you, which JourneyMap may be drawing this very moment.
            val near = ArrayList<Replaced>()
            fun replace(i: Int, set: RegionImageSet, type: MapType, image: ComparableNativeImage, was: IntArray) {
                val md = md(i) ?: return
                set.setChunkImage(md, type, image)
                if (otherType == null && posOf(i).let { level.chunkSource.hasChunk(it.x, it.z) }) near += Replaced(i, set, type, was, pixels(image))
            }
            /** JourneyMap draws a chunk just before it notes it as its own, and one it noted only now has its picture put back. */
            fun yieldNear() {
                if (near.isEmpty()) return
                Thread.sleep(NOTED_WITHIN_MS)
                var redraw = false
                for (replaced in near) {
                    val pos = posOf(replaced.chunk)
                    if (minecraft.level !== level || !JourneyMapCacheWrites.isRealNow(place, pos.x, pos.z)) continue
                    drawn.clear(replaced.chunk)
                    val md = md(replaced.chunk) ?: continue
                    // Drawn on by this mod before, so what was there may be its own.
                    if (before.isAny(replaced.chunk)) redraw = true
                    replaced.set.getChunkImage(md, replaced.type)?.use {
                        // Else drawn by JourneyMap since.
                        if (!pixels(it).contentEquals(replaced.now)) return@use
                        for (p in replaced.was.indices) it.setPixel(p % it.width, p / it.width, replaced.was[p])
                        replaced.set.setChunkImage(md, replaced.type, it)
                    }
                }
                // JourneyMap's own, afresh, of what is around you.
                if (redraw) MapPlayerTask.forceNearbyRemap()
            }
            fun drawAll() {
                for (i in toDraw) {
                    if (minecraft.level !== level) {
                        missed = true
                        return
                    }
                    val md = md(i) ?: continue
                    if (!stillOurs(i, Kind.ADDED)) {
                        letGo(i)
                        continue
                    }
                    val coord = RegionCoord.fromChunkPos(world, day, md.coord.x(), md.coord.z())
                    val set = RegionImageCache.INSTANCE.getRegionImageSet(coord)
                    ChunkRenderContext.instance().begin(md)
                    try {
                        for ((bit, type) in types) {
                            if (drawn.toDraw(i, bit and all, stamp(i)) == 0) continue
                            val image = set.getChunkImage(md, type) ?: continue
                            image.use {
                                val was = pixels(it)
                                // Drawn before, from what the cache had or with the lamps there were then: this mod's own, so drawn afresh.
                                if (JourneyMapDrawnMaps.isDrawn(drawn.maps[i], bit)) wipe(it) else if (!empty(it)) return@use
                                val ok = when (bit) {
                                    NIGHT -> set.getChunkImage(md, day)?.use { scratch -> night(scratch, it, md, glow.takeIf { stamp(i) != 0 }, i) } ?: false
                                    TOPO -> renderers.get().topo.render(it, md, null)
                                    else -> renderers.get().biome.render(it, md, null)
                                }
                                if (ok) {
                                    snapshots[i]?.let { chunk -> blankEmpty(it, chunk) }
                                    // Changed since it was read above, the picture is JourneyMap's.
                                    val now = set.getChunkImage(md, type)?.use(::pixels)
                                    if (!was.contentEquals(now) || !stillOurs(i, Kind.ADDED)) {
                                        missed = true
                                        return@use
                                    }
                                    replace(i, set, type, it, was)
                                    drawn.drawn(i, bit, stamp(i))
                                    anyDrawn = anyDrawn or bit
                                } else missed = true // JourneyMap could not, and says why in its log.
                            }
                        }
                    } finally {
                        ChunkRenderContext.instance().end()
                    }
                }
                for (i in toWipe) {
                    if (minecraft.level !== level) {
                        missed = true
                        return
                    }
                    val md = md(i) ?: continue
                    if (!stillOurs(i, Kind.WITHDRAWN)) {
                        letGo(i)
                        continue
                    }
                    val coord = RegionCoord.fromChunkPos(world, day, md.coord.x(), md.coord.z())
                    val set = RegionImageCache.INSTANCE.getRegionImageSet(coord)
                    for ((bit, type) in types) {
                        if (!JourneyMapDrawnMaps.isDrawn(drawn.maps[i], bit)) continue
                        set.getChunkImage(md, type)?.use {
                            val was = pixels(it)
                            wipe(it)
                            replace(i, set, type, it, was)
                        }
                    }
                    drawn.clear(i)
                }
            }
            try {
                if (otherType == null) drawAll()
                else JourneyMapOtherWorld.with(otherType, held.associateBy { it.coord.pack() }) { drawAll() }
                yieldNear()
            } finally {
                if (otherType == null) held.forEach(DataCache.INSTANCE::removeChunkMD)
            }
            // Left meanwhile: JourneyMap saves its pictures as it closes the world, with or without the last of these.
            if (minecraft.level !== level) {
                for (i in 0 until CHUNKS) if (kinds[i] != Kind.REAL) drawn.unsure(i, before)
            } else if (anyDrawn != 0 || toWipe.isNotEmpty()) synchronized(saving) {
                // Shown at once.
                RegionImageCache.INSTANCE.updateTextures(false, true)
                // Saved straight away, and only then JourneyMap's zoomed-out copies made again: it makes
                // them from the files, so made from the old file they showed the region empty zoomed out
                // and the new one close up, flickering between the two until it saved on its own.
                RegionImageCache.INSTANCE.getRegionImageSet(RegionCoord.fromRegionPos(world, job.regionX, job.regionZ, key)).writeToDiskAsync(true)
                RegionImageCache.INSTANCE.awaitPendingWrites(WRITE_WAIT_MS)
                val dimensionFolder = JourneyMapFiles.dimensionFolder(job.dimension)
                for ((bit, type) in types) {
                    if (anyDrawn and bit == 0 && toWipe.isEmpty()) continue
                    val folder = dimensionFolder?.resolve(FOLDERS.getValue(bit)) ?: continue
                    JourneyMapFiles.written(type, folder, job.regionX, job.regionZ, exists = true)
                }
            }
        }
        synchronized(records) {
            // Written into the cache again while this drew: still to be drawn again.
            if (progress.changedSinceBegun(job.dimension, packXZ(job.regionX, job.regionZ))) {
                val now = JourneyMapDrawnRecord.read(drawnFile)
                for (i in 0 until CHUNKS) if (JourneyMapDrawnMaps.isOutdated(now.maps[i], ALL)) drawn.outdate(i)
            }
            if (drawn.isSame(before)) return@synchronized
            if (drawn.isEmpty()) Files.deleteIfExists(drawnFile)
            else SafeFiles.write(drawnFile, drawn.bytes())
        }
        return !missed
    }

    /** Chunk [i]'s night, as JourneyMap draws it, or with [glow] from its day picture ([scratch], drawn over by JourneyMap) and its lamps. */
    private fun night(scratch: ComparableNativeImage, into: ComparableNativeImage, md: ChunkMD, glow: JourneyMapNaturalLook.Glow?, i: Int): Boolean {
        val day = if (glow == null) null else IntArray(256) { scratch.getPixel(it and 15, it shr 4) }
        if (!renderers.get().surface.render(scratch, into, md)) return false
        if (glow == null || day == null) return true
        for (p in 0 until 256) {
            if (day[p] ushr 24 == 0) continue
            into.setPixel(p and 15, p shr 4, glow.night(day[p], (i and 31) * 16 + (p and 15), (i shr 5) * 16 + (p shr 4)))
        }
        return true
    }

    /** The picture [now] of [chunk] this mod set on one map, over what it [was]. */
    private class Replaced(val chunk: Int, val set: RegionImageSet, val type: MapType, val was: IntArray, val now: IntArray)

    private fun pixels(image: NativeImage): IntArray =
        IntArray(image.width * image.height) { image.getPixel(it % image.width, it / image.width) }

    private fun wipe(image: NativeImage) {
        for (z in 0 until image.height) for (x in 0 until image.width) image.setPixel(x, z, 0)
    }

    /**
     * Takes out of [image] the columns [chunk] holds nothing in, as at the edge of BlueMap's land:
     * JourneyMap draws them as plains at the bottom of the world.
     */
    private fun blankEmpty(image: NativeImage, chunk: JMChunkSnapshot) {
        for (z in 0 until minOf(16, image.height)) for (x in 0 until minOf(16, image.width)) {
            if (chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) <= chunk.minBuildHeight) image.setPixel(x, z, 0)
        }
    }

    private fun empty(image: NativeImage): Boolean {
        for (z in 0 until image.height) for (x in 0 until image.width) if (image.getPixel(x, z) ushr 24 != 0) return false
        return true
    }

    private val UIS = arrayOf(Context.UI.Fullscreen, Context.UI.Minimap)

    private const val CHUNKS = 32 * 32
    private val WORKERS = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
    /** Each map's folder in JourneyMap's dimension folder. */
    private val FOLDERS = mapOf(NIGHT to "night", TOPO to "topo", BIOME to "biome")
    private const val WRITE_WAIT_MS = 10_000L
    private const val LOAD_WAIT_S = 30L
    /** JourneyMap notes a chunk as its own this soon after it drew it. */
    private const val NOTED_WITHIN_MS = 250L
    /** A region not finished is tried again after this long, and counts as done after this many tries. */
    private const val RETRY_MS = 20_000L
    private const val MAX_TRIES = 4
    private const val NIGHT = JourneyMapDrawnMaps.NIGHT
    private const val TOPO = 2
    private const val BIOME = 4
    private const val ALL = NIGHT or TOPO or BIOME

    /** How often the list of JourneyMap's cache files is read again. */
    private const val LIST_MS = 10_000L
}
