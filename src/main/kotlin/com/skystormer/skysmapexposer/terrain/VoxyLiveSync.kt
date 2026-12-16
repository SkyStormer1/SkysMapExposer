package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.BiomeGuide
import com.skystormer.skysmapexposer.BlockGuesser
import com.skystormer.skysmapexposer.BlueMap
import com.skystormer.skysmapexposer.BlueMapPicture
import com.skystormer.skysmapexposer.CoarseScan
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.FramePacer
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.LowresSource
import com.skystormer.skysmapexposer.MapLayers
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.MapPrep
import com.skystormer.skysmapexposer.SeaFloor
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.TileStore
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.WorldMapLivePatch
import com.skystormer.skysmapexposer.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.client.Minecraft
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.BitSet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Client-only Voxy live sync powered by BlueMap (VSS-inspired):
 *  - In [Config.TerrainFillSource.HYBRID] (default), streams full 3D `.prbm` geometry spirally
 *    around the player (up to [TerrainFill.HYBRID_3D_RADIUS] / [TerrainFill.HYBRID_3D_CHUNK_CAP]),
 *    seamlessly upgrading any earlier surface-shell chunks as you travel, and keeps an improved
 *    lowres surface horizon beyond that (~4–6 GB RocksDB for huge worlds).
 *  - In [Config.TerrainFillSource.DETAILED_3D], streams full 3D `.prbm` across the full radius.
 *  - In [Config.TerrainFillSource.SURFACE], streams compact 1:1 lowres surface terrain only.
 *  - Incrementally updates changed chunks from BlueMap's live SSE notifications (both LOD-1
 *    and 3D hires tiles), never overwrites real/player-explored chunks, and pauses cleanly on
 *    disconnect without hitting Voxy's shutdown hang.
 */
object VoxyLiveSync {

    private class RawSurface(val bytes: ByteArray, val modifiedAtMs: Long)
    private class DecodedSurface(val tile: BlueMapPicture.Tile, val modifiedAtMs: Long)
    private class DecodedHires(val tile: ChunkRebuilder.Tile, val hash24: Int, val modifiedAtMs: Long)

    private sealed interface FetchResult<out T> {
        class Hit<T>(val value: T) : FetchResult<T>
        object NotModified : FetchResult<Nothing>
        object Empty : FetchResult<Nothing>
    }

    private class Job(
        val session: Session,
        val dimension: String,
        val map: String,
        val source: Config.TerrainFillSource,
        val target: VoxyTarget?,
        val factory: PalettedContainerFactory?,
        val registries: RegistryAccess,
        val standingBiome: Holder<Biome>?,
        val vanillaColors: ((BlockState) -> Int)?,
        val textureBlocks: TextureBlocks?,
        val minY: Int,
        val height: Int,
        val worldMapEnabled: Boolean,
    ) {
        val voxyEnabled: Boolean get() = target != null
        val blueMap = BlueMap(session.server.url)
        val liveQueue = VoxySyncIndex.DebounceQueue()
        val liveHiresQueue = VoxySyncIndex.DebounceQueue()
        val sharedUpdateQueue = ArrayDeque<Pair<Int, Int>>()
        val checkedNotNewerHires = lruMap<Pair<Int, Int>, Long>(MAX_CHECKED_TILES)
        val checkedNotNewerSurface = lruMap<Pair<Int, Int>, Long>(MAX_CHECKED_TILES)
        val syncedNow = AtomicInteger()
        @Volatile var stopped = false
        @Volatile var thread: Thread? = null
        @Volatile var totalTiles = 0
        @Volatile var doneTiles = 0
        @Volatile var caughtUp = false
        @Volatile var totalSurfaceTiles = 0
        @Volatile var doneSurfaceTiles = 0
        @Volatile var worldMapCaughtUp = false
        @Volatile var error: String? = null
    }

    @Volatile private var job: Job? = null
    @Volatile private var playerChunkX = 0
    @Volatile private var playerChunkZ = 0
    @Volatile private var renderDistance = 12
    @Volatile private var syncRadius = Config.voxySyncRadius
    @Volatile private var gameBusy = false

    private val sharedPngs = lruMap<TileStore.Key, RawSurface>(MAX_SHARED_PNGS)

    /** Client thread, every tick. Starts, restarts on config change, or stops the background sync. */
    fun tick(session: Session?) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level
        val player = minecraft.player
        val wantVoxy = Config.voxyLiveSync && FillTarget.isInstalled("voxy") && !TerrainFill.running
        val wantWorldMap = Config.worldMapLiveSync && MapMods.adapter?.canLiveSync == true
        if ((!wantVoxy && !wantWorldMap) || session == null || level == null || player == null) {
            if (job != null) forget()
            return
        }

        gameBusy = FramePacer.game.paused
        playerChunkX = player.chunkPosition().x()
        playerChunkZ = player.chunkPosition().z()
        renderDistance = minecraft.options.effectiveRenderDistance
        syncRadius = Config.voxySyncRadius

        val dimension = level.dimension().identifier().toString()
        val map = session.server.mapFor(dimension)
        if (map == null || (SeaFloor.hasCeiling(dimension) && session.view(map) != MapLayers.View.ROOF)) {
            if (job != null) forget()
            return
        }

        val source = Config.terrainFillSource
        val current = job
        if (current != null && current.session === session && current.dimension == dimension &&
            current.map == map && current.voxyEnabled == wantVoxy &&
            (!wantVoxy || current.source == source) &&
            current.worldMapEnabled == wantWorldMap && !current.stopped
        ) {
            return
        }

        forget()
        val target = if (wantVoxy) VoxyTarget.create(level).getOrNull() else null
        val effectiveVoxy = target != null
        if (!effectiveVoxy && !wantWorldMap) return
        val factory = if (effectiveVoxy) PalettedContainerFactory.create(level.registryAccess()) else null
        val textureBlocks = if (effectiveVoxy && source != Config.TerrainFillSource.SURFACE) TextureBlocks.build(minecraft) else null
        val started = Job(
            session, dimension, map, source, target, factory, level.registryAccess(),
            if (effectiveVoxy) level.getBiome(player.blockPosition()) else null,
            if (effectiveVoxy) VanillaBlockColors.build(minecraft) else null,
            textureBlocks, level.minY, level.height, wantWorldMap,
        )
        job = started
        started.thread = background("SkysMapExposer live sync") { work(started) }
    }

    /** Called when BlueMap reports a live SSE lowres tile update. */
    fun onLiveTile(map: String, lod: Int, tileX: Int, tileZ: Int) {
        if (lod != 1) return
        val current = job ?: return
        if (!current.stopped && current.map == map) {
            current.liveQueue.mark(tileX, tileZ, System.currentTimeMillis())
        }
    }

    /** Called when BlueMap reports a live SSE 3D hires tile update. */
    fun onLiveHiresTile(map: String, tileX: Int, tileZ: Int) {
        val current = job ?: return
        if (!current.stopped && current.voxyEnabled && current.map == map && current.source != Config.TerrainFillSource.SURFACE) {
            current.liveHiresQueue.mark(tileX, tileZ, System.currentTimeMillis())
        }
    }

    /** Called by [TileStore] when a fresh LOD-1 PNG arrives so we avoid fetching the same tile twice. */
    fun onRawLowresTile(key: TileStore.Key, @Suppress("UNUSED_PARAMETER") tileSize: Int, bytes: ByteArray, modifiedAtMs: Long) {
        if (key.lod != 1 || (!Config.voxyLiveSync && !Config.worldMapLiveSync)) return
        synchronized(sharedPngs) { sharedPngs[key] = RawSurface(bytes, modifiedAtMs) }
        val current = job ?: return
        if (!current.stopped && current.map == key.map) {
            val coord = key.x to key.z
            synchronized(current.sharedUpdateQueue) {
                if (current.sharedUpdateQueue.size < MAX_SHARED_UPDATES && coord !in current.sharedUpdateQueue) {
                    current.sharedUpdateQueue.addLast(coord)
                }
            }
        }
    }

    /** Called when a real chunk is loaded or unloaded on the client so its BlueMap sync ownership is cleared. */
    fun onRealChunkLoaded(session: Session, dimension: String, chunkX: Int, chunkZ: Int) {
        session.voxySyncIndex.remove(dimension, chunkX, chunkZ)
        session.worldMapSyncIndex.remove(dimension, chunkX, chunkZ)
    }

    private fun isLoadedNow(dimension: String, cx: Int, cz: Int): Boolean {
        if (abs(cx - playerChunkX) <= renderDistance && abs(cz - playerChunkZ) <= renderDistance) return true
        return runCatching {
            Minecraft.getInstance().level?.takeIf { it.dimension().identifier().toString() == dimension }?.chunkSource?.hasChunk(cx, cz) == true
        }.getOrDefault(false)
    }

    /** Stops the sync cleanly and waits briefly for any in-flight Voxy ingest so world exit never hangs. */
    fun forget() {
        val current = job ?: return
        job = null
        current.stopped = true
        current.target?.close()
        MapMods.adapter?.forgetLiveSync()
        runCatching { current.blueMap.close() }
        current.thread?.let { worker ->
            worker.interrupt()
            if (Thread.currentThread() !== worker) runCatching { worker.join(500) }
        }
        current.session.voxySyncIndex.save()
        current.session.worldMapSyncIndex.save()
        synchronized(sharedPngs) { sharedPngs.clear() }
    }

    /** One-line status for `/mapexposer`, `/mapexposer voxy` and the settings screen. */
    fun status(): String? {
        val current = job ?: return null
        if (!current.voxyEnabled) return null
        current.error?.let { return Ui.text("skysmapexposer.voxy.sync_error", it) }
        val totalKnown = current.session.voxySyncIndex.count(current.dimension)
        val queued = current.liveHiresQueue.size() + current.liveQueue.size()
        return when {
            current.caughtUp -> Ui.text("skysmapexposer.voxy.sync_watching", totalKnown, queued)
            current.totalTiles > 0 -> Ui.text("skysmapexposer.voxy.sync_progress", current.doneTiles, current.totalTiles, totalKnown)
            else -> Ui.text("skysmapexposer.voxy.sync_starting")
        }
    }

    /** One-line status for `/mapexposer`, `/mapexposer worldmap` and the settings screen. */
    fun worldMapStatus(): String? {
        val current = job ?: return null
        if (!current.worldMapEnabled) return null
        current.error?.let { return Ui.text("skysmapexposer.worldmap.sync_error", it) }
        val totalKnown = current.session.worldMapSyncIndex.count(current.dimension)
        val queued = current.liveQueue.size()
        return when {
            current.worldMapCaughtUp -> Ui.text("skysmapexposer.worldmap.sync_watching", totalKnown, queued)
            current.totalSurfaceTiles > 0 -> Ui.text("skysmapexposer.worldmap.sync_progress", current.doneSurfaceTiles, current.totalSurfaceTiles, totalKnown)
            else -> Ui.text("skysmapexposer.worldmap.sync_starting")
        }
    }

    private fun work(job: Job) {
        try {
            val layout = job.blueMap.layout(job.map)
            val tileSize = layout.tileSize
            val hiresLayout = if (job.voxyEnabled && job.source != Config.TerrainFillSource.SURFACE && job.textureBlocks != null) {
                runCatching { job.blueMap.hiresLayout(job.map) }.getOrNull()
            } else null

            val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
            val worldMapGuesses = lruMap<Long, BiomeGuide.Guess?>(8)
            val surfaceBuilder = if (job.voxyEnabled && job.factory != null && job.vanillaColors != null && job.standingBiome != null) {
                val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
                SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
            } else null

            val hiresTextures = hiresLayout?.let { job.blueMap.textures(job.map) }
            val rebuilder = if (job.voxyEnabled && hiresLayout != null && job.textureBlocks != null && job.factory != null && job.standingBiome != null) {
                val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
                ChunkRebuilder(job.textureBlocks, biomes, job.factory, job.minY, job.height, filterDeepCaves = true)
            } else null

            val emptySection = if (job.voxyEnabled && job.factory != null) {
                LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
            } else null
            val minSectionY = Math.floorDiv(job.minY, 16)

            val rendered = if (layout.lodCount > 1) {
                CoarseScan.scan(layout, playerChunkX * 16 + 8, playerChunkZ * 16 + 8, { job.stopped }) { tx, tz ->
                    job.blueMap.tile(job.map, layout.lodCount, tx, tz)
                }?.finest?.toMutableSet()
            } else null
            if (job.stopped) return

            val tileCache = lruMap<Pair<Int, Int>, DecodedSurface?>(MAX_DECODED_TILES)
            val hiresCache = lruMap<Pair<Int, Int>, DecodedHires?>(MAX_DECODED_HIRES)
            var lastSurfaceFetchAt = 0L
            var lastHiresFetchAt = 0L

            fun fetchSurfaceTile(tx: Int, tz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedSurface> {
                if (!forceNetwork) {
                    synchronized(tileCache) {
                        if (tileCache.containsKey(tx to tz)) {
                            val cached = tileCache[tx to tz]
                            return if (cached != null) FetchResult.Hit(cached) else FetchResult.Empty
                        }
                    }
                    val shared = synchronized(sharedPngs) { sharedPngs.remove(TileStore.Key(job.map, 1, tx, tz)) }
                    if (shared != null) {
                        val decoded = runCatching { BlueMapPicture.decode(tx, tz, tileSize, shared.bytes) }.getOrNull()
                        if (decoded != null) {
                            val entry = DecodedSurface(decoded, shared.modifiedAtMs)
                            synchronized(tileCache) { tileCache[tx to tz] = entry }
                            return FetchResult.Hit(entry)
                        }
                    }
                }
                val wait = lastSurfaceFetchAt + SURFACE_HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return FetchResult.Empty
                val reply = job.blueMap.fetchTile(job.map, 1, tx, tz, lastModified = ifModifiedSince)
                lastSurfaceFetchAt = System.currentTimeMillis()
                return when (reply) {
                    is BlueMap.TileReply.Image -> {
                        val entry = DecodedSurface(BlueMapPicture.decode(tx, tz, tileSize, reply.bytes), reply.modifiedAtMs)
                        synchronized(tileCache) { tileCache[tx to tz] = entry }
                        FetchResult.Hit(entry)
                    }
                    is BlueMap.TileReply.NotModified -> FetchResult.NotModified
                    is BlueMap.TileReply.Empty, is BlueMap.TileReply.NotFound -> {
                        synchronized(tileCache) { tileCache[tx to tz] = null }
                        FetchResult.Empty
                    }
                }
            }

            fun fetchHiresTile(hx: Int, hz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedHires> {
                val hl = hiresLayout ?: return FetchResult.Empty
                if (!forceNetwork) {
                    synchronized(hiresCache) {
                        if (hiresCache.containsKey(hx to hz)) {
                            val cached = hiresCache[hx to hz]
                            return if (cached != null) FetchResult.Hit(cached) else FetchResult.Empty
                        }
                    }
                }
                val wait = lastHiresFetchAt + HIRES_HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return FetchResult.Empty
                val reply = job.blueMap.fetchHires(job.map, hx, hz, lastModified = ifModifiedSince)
                lastHiresFetchAt = System.currentTimeMillis()
                return when (reply) {
                    is BlueMap.TileReply.Image -> {
                        val faces = HiresTile.read(BlueMap.gunzipIfNeeded(reply.bytes, MAX_HIRES_BYTES))
                        val entry = DecodedHires(
                            ChunkRebuilder.Tile(faces, hx * hl.tileSize + hl.offsetX, hz * hl.tileSize + hl.offsetZ),
                            VoxySyncIndex.bytesHash24(reply.bytes),
                            reply.modifiedAtMs,
                        )
                        synchronized(hiresCache) { hiresCache[hx to hz] = entry }
                        FetchResult.Hit(entry)
                    }
                    is BlueMap.TileReply.NotModified -> FetchResult.NotModified
                    is BlueMap.TileReply.Empty, is BlueMap.TileReply.NotFound -> {
                        synchronized(hiresCache) { hiresCache[hx to hz] = null }
                        FetchResult.Empty
                    }
                }
            }

            val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
                if (rendered != null && (tx to tz) !in rendered) return@LowresSource null
                (fetchSurfaceTile(tx, tz, forceNetwork = false, ifModifiedSince = null) as? FetchResult.Hit)?.value?.tile
            }

            fun rebuildQueues(centreCx: Int, centreCz: Int, radiusBlocks: Int): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
                val surface = buildSurfaceSpiral(rendered, tileSize, centreCx, centreCz, radiusBlocks)
                val hl = hiresLayout
                if (!job.voxyEnabled || hl == null || rebuilder == null || hiresTextures == null || job.source == Config.TerrainFillSource.SURFACE) {
                    return emptyList<Pair<Int, Int>>() to surface
                }
                val hiresRadius = if (job.source == Config.TerrainFillSource.HYBRID) {
                    if (radiusBlocks == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(radiusBlocks, TerrainFill.HYBRID_3D_RADIUS)
                } else radiusBlocks
                val hires = buildHiresSpiral(rendered, tileSize, hl, centreCx, centreCz, hiresRadius)
                val outerSurface = if (job.worldMapEnabled) {
                    surface
                } else if (job.source == Config.TerrainFillSource.HYBRID && (radiusBlocks == 0 || radiusBlocks > TerrainFill.HYBRID_3D_RADIUS)) {
                    surface.filter { (tx, tz) ->
                        val bx = centreCx * 16 + 8
                        val bz = centreCz * 16 + 8
                        val midX = tx * tileSize + tileSize / 2
                        val midZ = tz * tileSize + tileSize / 2
                        abs(midX - bx) > TerrainFill.HYBRID_3D_RADIUS || abs(midZ - bz) > TerrainFill.HYBRID_3D_RADIUS
                    }
                } else emptyList()
                return hires to outerSurface
            }

            var spiralCenterX = playerChunkX
            var spiralCenterZ = playerChunkZ
            var spiralRadius = syncRadius
            var (hiresQueue, surfaceQueue) = rebuildQueues(spiralCenterX, spiralCenterZ, spiralRadius)
            var hiresIndex = 0
            var surfaceIndex = 0
            job.totalTiles = hiresQueue.size + surfaceQueue.size
            job.doneTiles = 0
            job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
            job.totalSurfaceTiles = surfaceQueue.size
            job.doneSurfaceTiles = 0
            job.worldMapCaughtUp = surfaceQueue.isEmpty()
            var spiralStep = 0
            var lastSavedAt = System.currentTimeMillis()

            while (!job.stopped) {
                while (!job.stopped && (
                    gameBusy ||
                    job.session.tiles.busy.get() > 0 ||
                    (job.voxyEnabled && VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE) ||
                    (!job.voxyEnabled && job.worldMapEnabled && MapMods.adapter?.liveSyncQueueFull() == true)
                )) {
                    Thread.sleep(200)
                }
                if (job.stopped) break

                val now = System.currentTimeMillis()
                val liveHires = if (job.voxyEnabled && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null) {
                    job.liveHiresQueue.pollReady(now, HIRES_DEBOUNCE_MS, HIRES_MAX_DEBOUNCE_MS)
                } else null
                if (liveHires != null) {
                    val hl = hiresLayout!!
                    val effectiveLimit = if (job.source == Config.TerrainFillSource.HYBRID) {
                        if (syncRadius == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(syncRadius, TerrainFill.HYBRID_3D_RADIUS)
                    } else syncRadius
                    if (hiresTileInRadius(liveHires.first, liveHires.second, hl, playerChunkX, playerChunkZ, effectiveLimit)) {
                        syncHiresTile(
                            job, hl, hiresTextures!!, liveHires.first, liveHires.second, forceNetwork = true,
                            minSectionY, rebuilder!!, emptySection!!, ::fetchHiresTile,
                        )
                    }
                    continue
                }

                val worldMapQueueFull = job.worldMapEnabled && MapMods.adapter?.liveSyncQueueFull() == true
                if (!worldMapQueueFull) {
                    val live = job.liveQueue.pollReady(now, DEBOUNCE_MS, MAX_DEBOUNCE_MS)
                    if (live != null) {
                        if (tileInRadius(live.first, live.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                            if (syncSurfaceTile(
                                    job, live.first, live.second, tileSize, forceNetwork = true, checkContentHash = false,
                                    minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                                )
                            ) {
                                rendered?.add(live)
                            }
                        }
                        continue
                    }

                    val sharedCoord = synchronized(job.sharedUpdateQueue) { job.sharedUpdateQueue.removeFirstOrNull() }
                    if (sharedCoord != null) {
                        val (tx, tz) = sharedCoord
                        val key = TileStore.Key(job.map, 1, tx, tz)
                        val hasShared = synchronized(sharedPngs) { sharedPngs.containsKey(key) }
                        if (hasShared && tileInRadius(tx, tz, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                            synchronized(tileCache) { tileCache.remove(sharedCoord) }
                            if (syncSurfaceTile(
                                    job, tx, tz, tileSize, forceNetwork = false, checkContentHash = true,
                                    minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                                )
                            ) {
                                rendered?.add(sharedCoord)
                            }
                        }
                        continue
                    }
                }

                if (abs(playerChunkX - spiralCenterX) >= REORDER_CHUNKS || abs(playerChunkZ - spiralCenterZ) >= REORDER_CHUNKS || spiralRadius != syncRadius) {
                    spiralCenterX = playerChunkX
                    spiralCenterZ = playerChunkZ
                    spiralRadius = syncRadius
                    val updated = rebuildQueues(spiralCenterX, spiralCenterZ, spiralRadius)
                    hiresQueue = updated.first
                    surfaceQueue = updated.second
                    hiresIndex = 0
                    surfaceIndex = 0
                    job.totalTiles = hiresQueue.size + surfaceQueue.size
                    job.doneTiles = 0
                    job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
                    job.totalSurfaceTiles = surfaceQueue.size
                    job.doneSurfaceTiles = 0
                    job.worldMapCaughtUp = surfaceQueue.isEmpty()
                }

                val canHires = job.voxyEnabled && hiresIndex < hiresQueue.size && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null
                val canSurface = surfaceIndex < surfaceQueue.size && !worldMapQueueFull
                val pickSurface = canSurface && (!canHires || (++spiralStep % 3 == 0))
                if (pickSurface) {
                    val (tx, tz) = surfaceQueue[surfaceIndex++]
                    syncSurfaceTile(
                        job, tx, tz, tileSize, forceNetwork = false, checkContentHash = false,
                        minSectionY, surfaceBuilder, lowresSource, emptySection, guide, worldMapGuesses, ::fetchSurfaceTile,
                    )
                    job.doneTiles = hiresIndex + surfaceIndex
                    job.doneSurfaceTiles = surfaceIndex
                    if (surfaceIndex >= surfaceQueue.size) job.worldMapCaughtUp = true
                    if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
                } else if (canHires) {
                    val (hx, hz) = hiresQueue[hiresIndex++]
                    syncHiresTile(
                        job, hiresLayout, hiresTextures, hx, hz, forceNetwork = false,
                        minSectionY, rebuilder, emptySection, ::fetchHiresTile,
                    )
                    job.doneTiles = hiresIndex + surfaceIndex
                    if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
                } else {
                    if (!canHires && surfaceIndex >= surfaceQueue.size) {
                        job.caughtUp = true
                        job.worldMapCaughtUp = true
                    }
                    Thread.sleep(if (worldMapQueueFull) 150 else 500)
                }

                if (now - lastSavedAt >= SAVE_EVERY_MS) {
                    lastSavedAt = now
                    job.session.voxySyncIndex.save()
                    job.session.worldMapSyncIndex.save()
                }
            }
        } catch (e: InterruptedException) {
            // Stopped cleanly.
        } catch (e: Exception) {
            if (!job.stopped) {
                job.error = e.message ?: e.javaClass.simpleName
                Log.warn("Live sync stopped: {}", e.toString())
            }
        } finally {
            job.session.voxySyncIndex.save()
            job.session.worldMapSyncIndex.save()
        }
    }

    private class PlannedChunk(
        val pos: ChunkPos,
        val action: VoxySyncPolicy.ChunkAction,
        val syncedPacked: Int,
        val seenMs: Long,
    )

    private class PlannedWorldMapChunk(
        val pos: ChunkPos,
        val action: WorldMapSyncPolicy.ChunkAction,
        val syncedPacked: Int,
        val seenMs: Long,
    )

    private fun syncHiresTile(
        job: Job,
        layout: BlueMap.HiresLayout,
        textures: List<String>,
        hx: Int,
        hz: Int,
        forceNetwork: Boolean,
        minSectionY: Int,
        rebuilder: ChunkRebuilder,
        emptySection: LevelChunkSection,
        fetchTile: (Int, Int, Boolean, String?) -> FetchResult<DecodedHires>,
    ) {
        val minBx = hx * layout.tileSize + layout.offsetX
        val maxBx = minBx + layout.tileSize - 1
        val minBz = hz * layout.tileSize + layout.offsetZ
        val maxBz = minBz + layout.tileSize - 1
        val minCx = Math.floorDiv(minBx, 16)
        val maxCx = Math.floorDiv(maxBx, 16)
        val minCz = Math.floorDiv(minBz, 16)
        val maxCz = Math.floorDiv(maxBz, 16)

        val index = job.session.voxySyncIndex
        val visits = job.session.visits
        val coverBeforeMs = job.session.server.coverBefore[job.dimension] ?: 0L
        val radiusChunks = if (syncRadius == 0) Int.MAX_VALUE else syncRadius / 16
        val cxCentre = playerChunkX
        val czCentre = playerChunkZ
        val over3dCap = job.source == Config.TerrainFillSource.HYBRID &&
            index.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
        val nowMs = System.currentTimeMillis()
        val coord = hx to hz
        if (forceNetwork) synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires.remove(coord) }

        val candidates = ArrayList<ChunkPos>(4)
        for (cz in minCz..maxCz) for (cx in minCx..maxCx) {
            if (syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) continue
            if (isLoadedNow(job.dimension, cx, cz)) continue
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return

        val target = job.target ?: return
        val planned = ArrayList<PlannedChunk>(candidates.size)
        for ((section, group) in candidates.groupBy { (it.x() shr 1) to (it.z() shr 1) }) {
            var mask = -1
            for (pos in group) {
                val synced = index.get(job.dimension, pos.x(), pos.z())
                if (over3dCap && !VoxySyncIndex.isHires3d(synced)) continue
                val emptyInVoxy = when {
                    synced > 0 -> false
                    index.isExternal(job.dimension, pos.x(), pos.z()) -> false
                    else -> {
                        if (mask == -1) mask = target.wantsSectionColumn(section.first, section.second)
                        val bit = ((pos.z() and 1) shl 1) or (pos.x() and 1)
                        val isAir = (mask and (1 shl bit)) != 0
                        if (!isAir) index.markExternal(job.dimension, pos.x(), pos.z())
                        isAir
                    }
                }
                val seenMs = visits.lastSeenMillis(job.dimension, pos.x(), pos.z())
                val action = VoxySyncPolicy.planChunk(
                    isLoadedNow = false,
                    emptyInVoxy = emptyInVoxy,
                    syncedPacked = synced,
                    visitSeenMs = seenMs,
                    coverBeforeMs = coverBeforeMs,
                    targetHires3d = true,
                    allowQualityDowngrade = false,
                    isLiveSse = forceNetwork,
                    checkContentHash = false,
                    nowMs = nowMs,
                )
                if (action != VoxySyncPolicy.ChunkAction.SKIP) {
                    planned += PlannedChunk(pos, action, synced, seenMs)
                }
            }
        }
        if (planned.isEmpty()) return

        val allTileNewer = planned.all { it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }
        if (!forceNetwork && allTileNewer) {
            val lastChecked = synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] }
            if (lastChecked != null && nowMs - lastChecked < RECHECK_VISITED_MS) return
        }
        val ims = if (!forceNetwork && allTileNewer) {
            val minSeenMs = planned.minOf { it.seenMs }
            VoxySyncPolicy.ifModifiedSinceHeader(minSeenMs, job.blueMap.serverClockOffsetMs)
        } else null

        val primary = when (val reply = fetchTile(hx, hz, forceNetwork, ims)) {
            is FetchResult.Hit -> reply.value
            is FetchResult.NotModified -> {
                if (allTileNewer) synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] = nowMs }
                return
            }
            is FetchResult.Empty -> return
        }

        val extraTiles = ArrayList<ChunkRebuilder.Tile>(4).apply { add(primary.tile) }
        var maxModMs = primary.modifiedAtMs
        val minTx = layout.tileOf(minCx * 16, layout.offsetX)
        val maxTx = layout.tileOf(maxCx * 16 + 15, layout.offsetX)
        val minTz = layout.tileOf(minCz * 16, layout.offsetZ)
        val maxTz = layout.tileOf(maxCz * 16 + 15, layout.offsetZ)
        for (tx in minTx..maxTx) for (tz in minTz..maxTz) {
            if (tx == hx && tz == hz) continue
            val extra = (fetchTile(tx, tz, false, null) as? FetchResult.Hit)?.value ?: continue
            extraTiles += extra.tile
            if (extra.modifiedAtMs > maxModMs) maxModMs = extra.modifiedAtMs
        }

        val stage2Now = System.currentTimeMillis()
        var anyApplied = false
        for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
            if (job.stopped) return
            while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
            if (job.stopped) return

            val oldMax = HashMap<ChunkPos, Int>(group.size)
            val actions = HashMap<ChunkPos, VoxySyncPolicy.ChunkAction>(group.size)
            val toBuild = ArrayList<ChunkPos>(group.size)
            for (item in group) {
                if (VoxySyncPolicy.shouldApplyTile(
                        action = item.action,
                        syncedPacked = item.syncedPacked,
                        targetHires3d = true,
                        visitSeenMs = item.seenMs,
                        tileModifiedMs = maxModMs,
                        tileHash24 = primary.hash24,
                        isLiveSse = forceNetwork,
                        nowMs = stage2Now,
                    )
                ) {
                    if (item.syncedPacked > 0) oldMax[item.pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(item.syncedPacked)
                    actions[item.pos] = item.action
                    toBuild += item.pos
                }
            }
            if (toBuild.isEmpty()) continue
            anyApplied = true
            val built = rebuilder.build(toBuild, extraTiles, textures)
            for (chunk in built) {
                if (job.stopped) return
                val replaceExisting = actions[chunk.pos] != VoxySyncPolicy.ChunkAction.FILL_EMPTY
                job.target.accept(chunk, oldMax[chunk.pos], emptySection, replaceExisting = replaceExisting)
                index.put(job.dimension, chunk.pos.x(), chunk.pos.z(), primary.hash24, chunk.maxOccupiedSection, hires3d = true)
                job.syncedNow.incrementAndGet()
            }
        }
        if (!anyApplied && !forceNetwork && allTileNewer) {
            synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] = stage2Now }
        }
    }

    private fun syncSurfaceTile(
        job: Job,
        tx: Int,
        tz: Int,
        tileSize: Int,
        forceNetwork: Boolean,
        checkContentHash: Boolean,
        minSectionY: Int,
        builder: SurfaceChunkBuilder?,
        source: LowresSource,
        emptySection: LevelChunkSection?,
        guide: BiomeGuide?,
        worldMapGuesses: MutableMap<Long, BiomeGuide.Guess?>,
        fetchTile: (Int, Int, Boolean, String?) -> FetchResult<DecodedSurface>,
    ): Boolean {
        val originX = tx * tileSize
        val originZ = tz * tileSize
        val minCx = Math.floorDiv(originX, 16)
        val maxCx = Math.floorDiv(originX + tileSize - 1, 16)
        val minCz = Math.floorDiv(originZ, 16)
        val maxCz = Math.floorDiv(originZ + tileSize - 1, 16)

        val index = job.session.voxySyncIndex
        val wmIndex = job.session.worldMapSyncIndex
        val visits = job.session.visits
        val coverBeforeMs = job.session.server.coverBefore[job.dimension] ?: 0L
        val radiusChunks = if (syncRadius == 0) Int.MAX_VALUE else syncRadius / 16
        val cxCentre = playerChunkX
        val czCentre = playerChunkZ
        val centreBx = cxCentre * 16 + 8
        val centreBz = czCentre * 16 + 8
        val nowMs = System.currentTimeMillis()
        val coord = tx to tz
        if (forceNetwork) synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface.remove(coord) }

        val candidates = ArrayList<ChunkPos>(16)
        for (cz in minCz..maxCz) for (cx in minCx..maxCx) {
            if (syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) continue
            if (isLoadedNow(job.dimension, cx, cz)) continue
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return false

        val voxyTarget = job.target
        val voxyWantsTile = job.voxyEnabled && voxyTarget != null && builder != null && emptySection != null && (
            job.source == Config.TerrainFillSource.SURFACE ||
            forceNetwork ||
            checkContentHash ||
            (job.source == Config.TerrainFillSource.HYBRID &&
                (abs(originX + tileSize / 2 - centreBx) > TerrainFill.HYBRID_3D_RADIUS ||
                    abs(originZ + tileSize / 2 - centreBz) > TerrainFill.HYBRID_3D_RADIUS))
        )
        val planned = ArrayList<PlannedChunk>(if (voxyWantsTile) candidates.size else 0)
        if (voxyWantsTile) {
            for ((section, group) in candidates.groupBy { (it.x() shr 1) to (it.z() shr 1) }) {
                var mask = -1
                for (pos in group) {
                    val cx = pos.x()
                    val cz = pos.z()
                    val synced = index.get(job.dimension, cx, cz)
                    val emptyInVoxy = when {
                        synced > 0 -> false
                        index.isExternal(job.dimension, cx, cz) -> false
                        else -> {
                            if (mask == -1) mask = voxyTarget.wantsSectionColumn(section.first, section.second)
                            val bit = ((cz and 1) shl 1) or (cx and 1)
                            val isAir = (mask and (1 shl bit)) != 0
                            if (!isAir) index.markExternal(job.dimension, cx, cz)
                            isAir
                        }
                    }
                    val allowDowngrade = when (job.source) {
                        Config.TerrainFillSource.SURFACE -> true
                        Config.TerrainFillSource.DETAILED_3D -> false
                        Config.TerrainFillSource.HYBRID ->
                            abs(cx * 16 + 8 - centreBx) > TerrainFill.HYBRID_3D_RADIUS ||
                                abs(cz * 16 + 8 - centreBz) > TerrainFill.HYBRID_3D_RADIUS
                    }
                    val seenMs = visits.lastSeenMillis(job.dimension, cx, cz)
                    val action = VoxySyncPolicy.planChunk(
                        isLoadedNow = false,
                        emptyInVoxy = emptyInVoxy,
                        syncedPacked = synced,
                        visitSeenMs = seenMs,
                        coverBeforeMs = coverBeforeMs,
                        targetHires3d = false,
                        allowQualityDowngrade = allowDowngrade,
                        isLiveSse = forceNetwork,
                        checkContentHash = checkContentHash,
                        nowMs = nowMs,
                    )
                    if (action != VoxySyncPolicy.ChunkAction.SKIP) {
                        planned += PlannedChunk(pos, action, synced, seenMs)
                    }
                }
            }
        }

        val wmPlanned = ArrayList<PlannedWorldMapChunk>(if (job.worldMapEnabled) candidates.size else 0)
        if (job.worldMapEnabled) {
            val preferBlueMap = Config.preferBlueMapTerrain
            for (pos in candidates) {
                val cx = pos.x()
                val cz = pos.z()
                val synced = wmIndex.get(job.dimension, cx, cz)
                val isExternal = wmIndex.isExternal(job.dimension, cx, cz)
                val seenMs = visits.lastSeenMillis(job.dimension, cx, cz)
                val action = WorldMapSyncPolicy.planChunk(
                    isLoadedNow = false,
                    syncedPacked = synced,
                    isExternal = isExternal,
                    visitSeenMs = seenMs,
                    coverBeforeMs = coverBeforeMs,
                    preferBlueMap = preferBlueMap,
                    isLiveSse = forceNetwork,
                    checkContentHash = checkContentHash,
                    nowMs = nowMs,
                )
                if (action != WorldMapSyncPolicy.ChunkAction.SKIP) {
                    wmPlanned += PlannedWorldMapChunk(pos, action, synced, seenMs)
                }
            }
        }

        if (planned.isEmpty() && wmPlanned.isEmpty()) return false

        val allTileNewer = planned.all { it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER } &&
            wmPlanned.all { it.action == WorldMapSyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }
        if (!forceNetwork && !checkContentHash && allTileNewer) {
            val lastChecked = synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] }
            if (lastChecked != null && nowMs - lastChecked < RECHECK_VISITED_MS) return false
        }
        val ims = if (!forceNetwork && !checkContentHash && allTileNewer) {
            val minSeenMs = buildList {
                planned.forEach { add(it.seenMs) }
                wmPlanned.forEach { add(it.seenMs) }
            }.minOrNull() ?: 0L
            VoxySyncPolicy.ifModifiedSinceHeader(minSeenMs, job.blueMap.serverClockOffsetMs)
        } else null

        val fetched = when (val reply = fetchTile(tx, tz, forceNetwork, ims)) {
            is FetchResult.Hit -> reply.value
            is FetchResult.NotModified -> {
                if (allTileNewer) synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = nowMs }
                return false
            }
            is FetchResult.Empty -> return false
        }

        val stage2Now = System.currentTimeMillis()
        var anyApplied = false
        val chunkHashes = HashMap<ChunkPos, Int>()
        fun hashOf(pos: ChunkPos): Int =
            chunkHashes.getOrPut(pos) { VoxySyncIndex.chunkHash24(fetched.tile, pos.x(), pos.z()) }

        if (planned.isNotEmpty() && builder != null && emptySection != null && voxyTarget != null) {
            for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
                if (job.stopped) return true
                while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
                if (job.stopped) return true

                val hashes = HashMap<ChunkPos, Int>(group.size)
                val oldMax = HashMap<ChunkPos, Int>(group.size)
                val actions = HashMap<ChunkPos, VoxySyncPolicy.ChunkAction>(group.size)
                val toBuild = ArrayList<ChunkPos>(group.size)
                for (item in group) {
                    val hash24 = hashOf(item.pos)
                    if (VoxySyncPolicy.shouldApplyTile(
                            action = item.action,
                            syncedPacked = item.syncedPacked,
                            targetHires3d = false,
                            visitSeenMs = item.seenMs,
                            tileModifiedMs = fetched.modifiedAtMs,
                            tileHash24 = hash24,
                            isLiveSse = forceNetwork,
                            nowMs = stage2Now,
                        )
                    ) {
                        hashes[item.pos] = hash24
                        if (item.syncedPacked > 0) oldMax[item.pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(item.syncedPacked)
                        actions[item.pos] = item.action
                        toBuild += item.pos
                    }
                }
                if (toBuild.isEmpty()) continue
                anyApplied = true
                val built = builder.build(toBuild, source)
                for (chunk in built) {
                    if (job.stopped) return true
                    val replaceExisting = actions[chunk.pos] != VoxySyncPolicy.ChunkAction.FILL_EMPTY
                    voxyTarget.accept(chunk, oldMax[chunk.pos], emptySection, replaceExisting = replaceExisting)
                    index.put(job.dimension, chunk.pos.x(), chunk.pos.z(), hashes.getValue(chunk.pos), chunk.maxOccupiedSection, hires3d = false)
                    job.syncedNow.incrementAndGet()
                }
            }
        }

        if (wmPlanned.isNotEmpty()) {
            val byRegion = HashMap<Pair<Int, Int>, ArrayList<Triple<ChunkPos, WorldMapSyncPolicy.WriteMode, Int>>>()
            for (item in wmPlanned) {
                val hash24 = hashOf(item.pos)
                val mode = WorldMapSyncPolicy.resolveWrite(
                    action = item.action,
                    syncedPacked = item.syncedPacked,
                    visitSeenMs = item.seenMs,
                    tileModifiedMs = fetched.modifiedAtMs,
                    tileHash24 = hash24,
                    isLiveSse = forceNetwork,
                    nowMs = stage2Now,
                ) ?: continue
                anyApplied = true
                val regionKey = (item.pos.x() shr 5) to (item.pos.z() shr 5)
                byRegion.getOrPut(regionKey) { ArrayList() }.add(Triple(item.pos, mode, hash24))
            }
            for ((regionCoord, items) in byRegion) {
                if (job.stopped) return true
                val (rx, rz) = regionCoord
                val picture = BlueMapPicture.RegionPicture(rx, rz)
                val fillEmpty = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
                val replace = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
                val hashes = IntArray(WorldMapLivePatch.CHUNKS_PER_REGION)
                for ((pos, mode, hash24) in items) {
                    val minX = maxOf(picture.originX, pos.minBlockX - 1)
                    val maxX = minOf(picture.originX + BlueMapPicture.REGION - 1, pos.maxBlockX)
                    val minZ = maxOf(picture.originZ, pos.minBlockZ - 1)
                    val maxZ = minOf(picture.originZ + BlueMapPicture.REGION - 1, pos.maxBlockZ)
                    for ((ntx, ntz) in BlueMapPicture.tilesOver(minX, minZ, maxX, maxZ, tileSize)) {
                        val tile = if (ntx == tx && ntz == tz) fetched.tile else source.tile(ntx, ntz)?.tile
                        if (tile != null) picture.fill(tile, minX, minZ, maxX, maxZ)
                    }
                    val idx = (pos.z() and 31) * 32 + (pos.x() and 31)
                    if (mode == WorldMapSyncPolicy.WriteMode.REPLACE) replace.set(idx) else fillEmpty.set(idx)
                    hashes[idx] = hash24
                }
                if (picture.count == 0) continue
                if (guide != null) {
                    val rKey = packXZ(rx, rz)
                    picture.guess = synchronized(worldMapGuesses) {
                        if (worldMapGuesses.containsKey(rKey)) worldMapGuesses[rKey]
                        else runCatching { guide.guess(source, rx, rz) }.getOrNull().also { worldMapGuesses[rKey] = it }
                    }
                }
                MapMods.adapter?.enqueueLiveSync(
                    WorldMapLivePatch(job.session, job.dimension, rx, rz, picture, fillEmpty, replace, hashes),
                )
            }
        }

        if (!anyApplied && !forceNetwork && !checkContentHash && allTileNewer) {
            synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = stage2Now }
        }
        return true
    }

    private fun buildSurfaceSpiral(
        rendered: Set<Pair<Int, Int>>?,
        tileSize: Int,
        centreChunkX: Int,
        centreChunkZ: Int,
        radiusBlocks: Int,
    ): List<Pair<Int, Int>> {
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val midTx = Math.floorDiv(bx, tileSize)
        val midTz = Math.floorDiv(bz, tileSize)
        val candidates = if (rendered != null) {
            rendered.filter { (tx, tz) -> tileInRadius(tx, tz, tileSize, centreChunkX, centreChunkZ, radiusBlocks) }
        } else {
            val span = if (radiusBlocks == 0) TerrainFill.HYBRID_3D_RADIUS else radiusBlocks
            val minTx = Math.floorDiv(bx - span, tileSize)
            val maxTx = Math.floorDiv(bx + span, tileSize)
            val minTz = Math.floorDiv(bz - span, tileSize)
            val maxTz = Math.floorDiv(bz + span, tileSize)
            buildList { for (tx in minTx..maxTx) for (tz in minTz..maxTz) add(tx to tz) }
        }
        return MapPrep.order(candidates, midTx, midTz)
    }

    private fun buildHiresSpiral(
        rendered: Set<Pair<Int, Int>>?,
        lowresTileSize: Int,
        hires: BlueMap.HiresLayout,
        centreChunkX: Int,
        centreChunkZ: Int,
        radiusBlocks: Int,
    ): List<Pair<Int, Int>> {
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val midHx = hires.tileOf(bx, hires.offsetX)
        val midHz = hires.tileOf(bz, hires.offsetZ)
        val tiles = if (rendered != null) {
            val set = HashSet<Pair<Int, Int>>()
            val minBx = if (radiusBlocks == 0) Int.MIN_VALUE else bx - radiusBlocks
            val maxBx = if (radiusBlocks == 0) Int.MAX_VALUE else bx + radiusBlocks
            val minBz = if (radiusBlocks == 0) Int.MIN_VALUE else bz - radiusBlocks
            val maxBz = if (radiusBlocks == 0) Int.MAX_VALUE else bz + radiusBlocks
            for ((lx, lz) in rendered) {
                val x0 = maxOf(lx * lowresTileSize, minBx)
                val x1 = minOf((lx + 1) * lowresTileSize - 1, maxBx)
                val z0 = maxOf(lz * lowresTileSize, minBz)
                val z1 = minOf((lz + 1) * lowresTileSize - 1, maxBz)
                if (x0 > x1 || z0 > z1) continue
                for (hx in hires.tileOf(x0, hires.offsetX)..hires.tileOf(x1, hires.offsetX)) {
                    for (hz in hires.tileOf(z0, hires.offsetZ)..hires.tileOf(z1, hires.offsetZ)) {
                        set += hx to hz
                    }
                }
            }
            set
        } else {
            val span = if (radiusBlocks == 0) TerrainFill.HYBRID_3D_RADIUS else radiusBlocks
            val minHx = hires.tileOf(bx - span, hires.offsetX)
            val maxHx = hires.tileOf(bx + span, hires.offsetX)
            val minHz = hires.tileOf(bz - span, hires.offsetZ)
            val maxHz = hires.tileOf(bz + span, hires.offsetZ)
            buildList { for (hx in minHx..maxHx) for (hz in minHz..maxHz) add(hx to hz) }
        }
        return MapPrep.order(tiles, midHx, midHz)
    }

    private fun tileInRadius(tx: Int, tz: Int, tileSize: Int, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean {
        if (radiusBlocks == 0) return true
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val minX = tx * tileSize
        val maxX = minX + tileSize - 1
        val minZ = tz * tileSize
        val maxZ = minZ + tileSize - 1
        return maxX >= bx - radiusBlocks && minX <= bx + radiusBlocks && maxZ >= bz - radiusBlocks && minZ <= bz + radiusBlocks
    }

    private fun hiresTileInRadius(
        hx: Int,
        hz: Int,
        hires: BlueMap.HiresLayout,
        centreChunkX: Int,
        centreChunkZ: Int,
        radiusBlocks: Int,
    ): Boolean {
        if (radiusBlocks == 0) return true
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val minX = hx * hires.tileSize + hires.offsetX
        val maxX = minX + hires.tileSize - 1
        val minZ = hz * hires.tileSize + hires.offsetZ
        val maxZ = minZ + hires.tileSize - 1
        return maxX >= bx - radiusBlocks && minX <= bx + radiusBlocks && maxZ >= bz - radiusBlocks && minZ <= bz + radiusBlocks
    }

    private const val DEBOUNCE_MS = 15_000L
    private const val MAX_DEBOUNCE_MS = 30_000L
    private const val HIRES_DEBOUNCE_MS = 10_000L
    private const val HIRES_MAX_DEBOUNCE_MS = 25_000L
    private const val SURFACE_HTTP_GAP_MS = 350L
    private const val HIRES_HTTP_GAP_MS = 120L
    private const val SAVE_EVERY_MS = 60_000L
    private const val REORDER_CHUNKS = 8
    private const val MAX_INGEST_QUEUE = 400
    private const val MAX_HIRES_BYTES = 32 * 1024 * 1024
    private const val MAX_DECODED_TILES = 12
    private const val MAX_DECODED_HIRES = 16
    private const val MAX_SHARED_PNGS = 16
    private const val MAX_SHARED_UPDATES = 64
    private const val MAX_CHECKED_TILES = 16_384
    private const val RECHECK_VISITED_MS = 15 * 60_000L
}
