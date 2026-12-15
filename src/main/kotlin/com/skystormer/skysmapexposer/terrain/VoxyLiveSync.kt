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
import com.skystormer.skysmapexposer.MapPrep
import com.skystormer.skysmapexposer.SeaFloor
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.TileStore
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.lruMap
import net.minecraft.client.Minecraft
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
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

    private class Job(
        val session: Session,
        val dimension: String,
        val map: String,
        val source: Config.TerrainFillSource,
        val target: VoxyTarget,
        val factory: PalettedContainerFactory,
        val registries: RegistryAccess,
        val standingBiome: Holder<Biome>,
        val vanillaColors: (BlockState) -> Int,
        val textureBlocks: TextureBlocks?,
        val minY: Int,
        val height: Int,
    ) {
        val blueMap = BlueMap(session.server.url)
        val liveQueue = VoxySyncIndex.DebounceQueue()
        val liveHiresQueue = VoxySyncIndex.DebounceQueue()
        val syncedNow = AtomicInteger()
        @Volatile var stopped = false
        @Volatile var thread: Thread? = null
        @Volatile var totalTiles = 0
        @Volatile var doneTiles = 0
        @Volatile var caughtUp = false
        @Volatile var error: String? = null
    }

    @Volatile private var job: Job? = null
    @Volatile private var playerChunkX = 0
    @Volatile private var playerChunkZ = 0
    @Volatile private var renderDistance = 12
    @Volatile private var syncRadius = Config.voxySyncRadius
    @Volatile private var gameBusy = false

    private val sharedPngs = lruMap<TileStore.Key, ByteArray>(MAX_SHARED_PNGS)

    /** Client thread, every tick. Starts, restarts on config change, or stops the background sync. */
    fun tick(session: Session?) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level
        val player = minecraft.player
        if (!Config.voxyLiveSync || !FillTarget.isInstalled("voxy") || session == null || level == null || player == null || TerrainFill.running) {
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
            current.map == map && current.source == source && !current.stopped
        ) {
            return
        }

        forget()
        val target = VoxyTarget.create(level).getOrNull() ?: return
        val factory = PalettedContainerFactory.create(level.registryAccess())
        val textureBlocks = if (source != Config.TerrainFillSource.SURFACE) TextureBlocks.build(minecraft) else null
        val started = Job(
            session, dimension, map, source, target, factory, level.registryAccess(),
            level.getBiome(player.blockPosition()), VanillaBlockColors.build(minecraft),
            textureBlocks, level.minY, level.height,
        )
        job = started
        started.thread = background("SkysMapExposer Voxy live sync") { work(started) }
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
        if (!current.stopped && current.map == map && current.source != Config.TerrainFillSource.SURFACE) {
            current.liveHiresQueue.mark(tileX, tileZ, System.currentTimeMillis())
        }
    }

    /** Called by [TileStore] when a fresh LOD-1 PNG arrives so we avoid fetching the same tile twice. */
    fun onRawLowresTile(key: TileStore.Key, @Suppress("UNUSED_PARAMETER") tileSize: Int, bytes: ByteArray) {
        if (key.lod != 1 || !Config.voxyLiveSync) return
        synchronized(sharedPngs) { sharedPngs[key] = bytes }
    }

    /** Called when a real chunk is loaded on the client so its sync entry is dropped cleanly. */
    fun onRealChunkLoaded(session: Session, dimension: String, chunkX: Int, chunkZ: Int) {
        if (Config.voxyLiveSync) session.voxySyncIndex.remove(dimension, chunkX, chunkZ)
    }

    /** Stops the sync cleanly and waits briefly for any in-flight Voxy ingest so world exit never hangs. */
    fun forget() {
        val current = job ?: return
        job = null
        current.stopped = true
        current.target.close()
        runCatching { current.blueMap.close() }
        current.thread?.let { worker ->
            worker.interrupt()
            if (Thread.currentThread() !== worker) runCatching { worker.join(500) }
        }
        current.session.voxySyncIndex.save()
        synchronized(sharedPngs) { sharedPngs.clear() }
    }

    /** One-line status for `/mapexposer`, `/mapexposer voxy` and the settings screen. */
    fun status(): String? {
        val current = job ?: return null
        current.error?.let { return Ui.text("skysmapexposer.voxy.sync_error", it) }
        val totalKnown = current.session.voxySyncIndex.count(current.dimension)
        val queued = current.liveHiresQueue.size() + current.liveQueue.size()
        return when {
            current.caughtUp -> Ui.text("skysmapexposer.voxy.sync_watching", totalKnown, queued)
            current.totalTiles > 0 -> Ui.text("skysmapexposer.voxy.sync_progress", current.doneTiles, current.totalTiles, totalKnown)
            else -> Ui.text("skysmapexposer.voxy.sync_starting")
        }
    }

    private fun work(job: Job) {
        try {
            val layout = job.blueMap.layout(job.map)
            val tileSize = layout.tileSize
            val hiresLayout = if (job.source != Config.TerrainFillSource.SURFACE && job.textureBlocks != null) {
                runCatching { job.blueMap.hiresLayout(job.map) }.getOrNull()
            } else null

            val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
            val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
            val surfaceBuilder = SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)

            val hiresTextures = hiresLayout?.let { job.blueMap.textures(job.map) }
            val rebuilder = if (hiresLayout != null && job.textureBlocks != null) {
                val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
                ChunkRebuilder(job.textureBlocks, biomes, job.factory, job.minY, job.height, filterDeepCaves = true)
            } else null

            val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
            val minSectionY = Math.floorDiv(job.minY, 16)

            val rendered = if (layout.lodCount > 1) {
                CoarseScan.scan(layout, playerChunkX * 16 + 8, playerChunkZ * 16 + 8, { job.stopped }) { tx, tz ->
                    job.blueMap.tile(job.map, layout.lodCount, tx, tz)
                }?.finest?.toMutableSet()
            } else null
            if (job.stopped) return

            val tileCache = lruMap<Pair<Int, Int>, BlueMapPicture.Tile?>(MAX_DECODED_TILES)
            val hiresCache = lruMap<Pair<Int, Int>, Pair<ChunkRebuilder.Tile, Int>?>(MAX_DECODED_HIRES)
            var lastSurfaceFetchAt = 0L
            var lastHiresFetchAt = 0L

            fun fetchSurfaceTile(tx: Int, tz: Int, forceNetwork: Boolean): BlueMapPicture.Tile? {
                if (!forceNetwork) {
                    synchronized(tileCache) {
                        if (tileCache.containsKey(tx to tz)) return tileCache[tx to tz]
                    }
                    val shared = synchronized(sharedPngs) { sharedPngs.remove(TileStore.Key(job.map, 1, tx, tz)) }
                    if (shared != null) {
                        val decoded = runCatching { BlueMapPicture.decode(tx, tz, tileSize, shared) }.getOrNull()
                        if (decoded != null) {
                            synchronized(tileCache) { tileCache[tx to tz] = decoded }
                            return decoded
                        }
                    }
                }
                val wait = lastSurfaceFetchAt + SURFACE_HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return null
                val bytes = job.blueMap.tile(job.map, 1, tx, tz)
                lastSurfaceFetchAt = System.currentTimeMillis()
                val decoded = bytes?.let { BlueMapPicture.decode(tx, tz, tileSize, it) }
                synchronized(tileCache) { tileCache[tx to tz] = decoded }
                return decoded
            }

            fun fetchHiresTile(hx: Int, hz: Int, forceNetwork: Boolean): Pair<ChunkRebuilder.Tile, Int>? {
                val hl = hiresLayout ?: return null
                if (!forceNetwork) {
                    synchronized(hiresCache) {
                        if (hiresCache.containsKey(hx to hz)) return hiresCache[hx to hz]
                    }
                }
                val wait = lastHiresFetchAt + HIRES_HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return null
                val bytes = job.blueMap.hiresTile(job.map, hx, hz)
                lastHiresFetchAt = System.currentTimeMillis()
                val entry = bytes?.let { raw ->
                    val faces = HiresTile.read(BlueMap.gunzipIfNeeded(raw, MAX_HIRES_BYTES))
                    ChunkRebuilder.Tile(faces, hx * hl.tileSize + hl.offsetX, hz * hl.tileSize + hl.offsetZ) to VoxySyncIndex.bytesHash24(raw)
                }
                synchronized(hiresCache) { hiresCache[hx to hz] = entry }
                return entry
            }

            val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
                if (rendered != null && (tx to tz) !in rendered) return@LowresSource null
                fetchSurfaceTile(tx, tz, forceNetwork = false)
            }

            fun rebuildQueues(centreCx: Int, centreCz: Int, radiusBlocks: Int): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
                val surface = buildSurfaceSpiral(rendered, tileSize, centreCx, centreCz, radiusBlocks)
                val hl = hiresLayout
                if (hl == null || rebuilder == null || hiresTextures == null || job.source == Config.TerrainFillSource.SURFACE) {
                    return emptyList<Pair<Int, Int>>() to surface
                }
                val hiresRadius = if (job.source == Config.TerrainFillSource.HYBRID) {
                    if (radiusBlocks == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(radiusBlocks, TerrainFill.HYBRID_3D_RADIUS)
                } else radiusBlocks
                val hires = buildHiresSpiral(rendered, tileSize, hl, centreCx, centreCz, hiresRadius)
                val outerSurface = if (job.source == Config.TerrainFillSource.HYBRID && (radiusBlocks == 0 || radiusBlocks > TerrainFill.HYBRID_3D_RADIUS)) {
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
            var lastSavedAt = System.currentTimeMillis()

            while (!job.stopped) {
                while (!job.stopped && (gameBusy || job.session.tiles.busy.get() > 0 || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) {
                    Thread.sleep(200)
                }
                if (job.stopped) break

                val now = System.currentTimeMillis()
                val liveHires = if (hiresLayout != null && rebuilder != null && hiresTextures != null) {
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
                            minSectionY, rebuilder!!, emptySection, ::fetchHiresTile,
                        )
                    }
                    continue
                }

                val live = job.liveQueue.pollReady(now, DEBOUNCE_MS, MAX_DEBOUNCE_MS)
                if (live != null) {
                    if (tileInRadius(live.first, live.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                        val tile = fetchSurfaceTile(live.first, live.second, forceNetwork = true)
                        if (tile != null) {
                            rendered?.add(live)
                            syncSurfaceTile(job, tile, tileSize, minSectionY, surfaceBuilder, lowresSource, emptySection)
                        }
                    }
                    continue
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
                    job.caughtUp = false
                }

                if (hiresIndex < hiresQueue.size && hiresLayout != null && rebuilder != null && hiresTextures != null) {
                    val (hx, hz) = hiresQueue[hiresIndex++]
                    syncHiresTile(
                        job, hiresLayout, hiresTextures, hx, hz, forceNetwork = false,
                        minSectionY, rebuilder, emptySection, ::fetchHiresTile,
                    )
                    job.doneTiles = hiresIndex + surfaceIndex
                    if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
                } else if (surfaceIndex < surfaceQueue.size) {
                    val (tx, tz) = surfaceQueue[surfaceIndex++]
                    val tile = fetchSurfaceTile(tx, tz, forceNetwork = false)
                    if (tile != null) syncSurfaceTile(job, tile, tileSize, minSectionY, surfaceBuilder, lowresSource, emptySection)
                    job.doneTiles = hiresIndex + surfaceIndex
                    if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
                } else {
                    job.caughtUp = true
                    Thread.sleep(500)
                }

                if (now - lastSavedAt >= SAVE_EVERY_MS) {
                    lastSavedAt = now
                    job.session.voxySyncIndex.save()
                }
            }
        } catch (e: InterruptedException) {
            // Stopped cleanly.
        } catch (e: Exception) {
            if (!job.stopped) {
                job.error = e.message ?: e.javaClass.simpleName
                Log.warn("Voxy live sync stopped: {}", e.toString())
            }
        } finally {
            job.session.voxySyncIndex.save()
        }
    }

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
        fetchTile: (Int, Int, Boolean) -> Pair<ChunkRebuilder.Tile, Int>?,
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
        val radiusChunks = if (syncRadius == 0) Int.MAX_VALUE else syncRadius / 16
        val cxCentre = playerChunkX
        val czCentre = playerChunkZ
        val activeRange = renderDistance
        val over3dCap = job.source == Config.TerrainFillSource.HYBRID &&
            index.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP

        val toCheck = ArrayList<ChunkPos>(4)
        for (cz in minCz..maxCz) for (cx in minCx..maxCx) {
            if (syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) continue
            if (abs(cx - playerChunkX) <= activeRange && abs(cz - playerChunkZ) <= activeRange) continue
            if (visits.lastSeen(job.dimension, cx, cz) != 0) continue
            if (index.isExternal(job.dimension, cx, cz)) continue
            toCheck += ChunkPos(cx, cz)
        }
        if (toCheck.isEmpty()) return

        // Fast skip if all covered chunks are already 3D-synced and not a forced SSE re-check.
        if (!forceNetwork && toCheck.all { pos ->
            val existing = index.get(job.dimension, pos.x(), pos.z())
            VoxySyncIndex.isHires3d(existing) || (existing == 0 && over3dCap)
        }) {
            return
        }

        val entry = fetchTile(hx, hz, forceNetwork) ?: return
        val primaryTile = entry.first
        val hash24 = entry.second
        val extraTiles = ArrayList<ChunkRebuilder.Tile>(4).apply { add(primaryTile) }
        val minTx = layout.tileOf(minCx * 16, layout.offsetX)
        val maxTx = layout.tileOf(maxCx * 16 + 15, layout.offsetX)
        val minTz = layout.tileOf(minCz * 16, layout.offsetZ)
        val maxTz = layout.tileOf(maxCz * 16 + 15, layout.offsetZ)
        for (tx in minTx..maxTx) for (tz in minTz..maxTz) {
            if (tx == hx && tz == hz) continue
            fetchTile(tx, tz, false)?.first?.let { extraTiles += it }
        }

        val bySection = toCheck.groupBy { (it.x() shr 1) to (it.z() shr 1) }
        for ((section, group) in bySection) {
            if (job.stopped) return
            while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
            if (job.stopped) return

            val needProbe = ArrayList<ChunkPos>(group.size)
            val oldMax = HashMap<ChunkPos, Int>(group.size)
            val toBuild = ArrayList<ChunkPos>(group.size)

            for (pos in group) {
                val existing = index.get(job.dimension, pos.x(), pos.z())
                when {
                    existing == 0 -> if (!over3dCap) needProbe += pos
                    !VoxySyncIndex.isHires3d(existing) -> if (!over3dCap) {
                        oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(existing)
                        toBuild += pos
                    }
                    VoxySyncIndex.hashOf(existing) != hash24 -> {
                        oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(existing)
                        toBuild += pos
                    }
                }
            }

            if (needProbe.isNotEmpty()) {
                val mask = job.target.wantsSectionColumn(section.first, section.second)
                for (pos in needProbe) {
                    val bit = ((pos.z() and 1) shl 1) or (pos.x() and 1)
                    if ((mask and (1 shl bit)) == 0) index.markExternal(job.dimension, pos.x(), pos.z())
                    else toBuild += pos
                }
            }

            if (toBuild.isEmpty()) continue
            val built = rebuilder.build(toBuild, extraTiles, textures)
            for (chunk in built) {
                if (job.stopped) return
                job.target.accept(chunk, oldMax[chunk.pos], emptySection)
                index.put(job.dimension, chunk.pos.x(), chunk.pos.z(), hash24, chunk.maxOccupiedSection, hires3d = true)
                job.syncedNow.incrementAndGet()
            }
        }
    }

    private fun syncSurfaceTile(
        job: Job,
        tile: BlueMapPicture.Tile,
        tileSize: Int,
        minSectionY: Int,
        builder: SurfaceChunkBuilder,
        source: LowresSource,
        emptySection: LevelChunkSection,
    ) {
        val minCx = Math.floorDiv(tile.originX, 16)
        val maxCx = Math.floorDiv(tile.originX + tileSize - 1, 16)
        val minCz = Math.floorDiv(tile.originZ, 16)
        val maxCz = Math.floorDiv(tile.originZ + tileSize - 1, 16)
        val sx0 = minCx shr 1
        val sx1 = maxCx shr 1
        val sz0 = minCz shr 1
        val sz1 = maxCz shr 1

        val index = job.session.voxySyncIndex
        val visits = job.session.visits
        val radiusChunks = if (syncRadius == 0) Int.MAX_VALUE else syncRadius / 16
        val cxCentre = playerChunkX
        val czCentre = playerChunkZ
        val activeRange = renderDistance

        for (sz in sz0..sz1) for (sx in sx0..sx1) {
            if (job.stopped) return
            while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
            if (job.stopped) return

            val needProbe = ArrayList<ChunkPos>(4)
            val hashes = HashMap<ChunkPos, Int>(4)
            val oldMax = HashMap<ChunkPos, Int>(4)
            val toBuild = ArrayList<ChunkPos>(4)

            for (dz in 0..1) for (dx in 0..1) {
                val cx = sx * 2 + dx
                val cz = sz * 2 + dz
                if (syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) continue
                if (abs(cx - playerChunkX) <= activeRange && abs(cz - playerChunkZ) <= activeRange) continue
                if (visits.lastSeen(job.dimension, cx, cz) != 0) continue
                if (index.isExternal(job.dimension, cx, cz)) continue

                val hash24 = VoxySyncIndex.chunkHash24(tile, cx, cz)
                val pos = ChunkPos(cx, cz)
                val existing = index.get(job.dimension, cx, cz)
                if (existing > 0) {
                    // Never downgrade an existing 3D chunk back to 2D surface.
                    if (VoxySyncIndex.isHires3d(existing)) continue
                    if (VoxySyncIndex.hashOf(existing) != hash24) {
                        hashes[pos] = hash24
                        oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(existing)
                        toBuild += pos
                    }
                } else {
                    hashes[pos] = hash24
                    needProbe += pos
                }
            }

            if (needProbe.isNotEmpty()) {
                val mask = job.target.wantsSectionColumn(sx, sz)
                for (pos in needProbe) {
                    val bit = ((pos.z() and 1) shl 1) or (pos.x() and 1)
                    if ((mask and (1 shl bit)) == 0) index.markExternal(job.dimension, pos.x(), pos.z())
                    else toBuild += pos
                }
            }

            if (toBuild.isEmpty()) continue
            val built = builder.build(toBuild, source)
            for (chunk in built) {
                if (job.stopped) return
                job.target.accept(chunk, oldMax[chunk.pos], emptySection)
                index.put(job.dimension, chunk.pos.x(), chunk.pos.z(), hashes.getValue(chunk.pos), chunk.maxOccupiedSection, hires3d = false)
                job.syncedNow.incrementAndGet()
            }
        }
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
}
