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
 * Client-only Voxy live sync powered by BlueMap: streams compact surface-shell terrain spirally
 * around the player using BlueMap's 1:1 lowres tiles (~120 MB for 10,000 blocks diameter) and
 * incrementally updates changed chunks when BlueMap SSE tile events arrive.
 *
 * Designed to stay well under 5 GB of Voxy RocksDB storage for a 10,000-block world while never
 * overwriting player-explored chunks or slowing down the game thread.
 */
object VoxyLiveSync {

    private class Job(
        val session: Session,
        val dimension: String,
        val map: String,
        val target: VoxyTarget,
        val factory: PalettedContainerFactory,
        val registries: RegistryAccess,
        val standingBiome: Holder<Biome>,
        val vanillaColors: (BlockState) -> Int,
        val minY: Int,
        val height: Int,
    ) {
        val blueMap = BlueMap(session.server.url)
        val liveQueue = VoxySyncIndex.DebounceQueue()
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

    /** Client thread, every tick. Starts, pauses, or stops the background sync for the current dimension. */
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

        val current = job
        if (current != null && current.session === session && current.dimension == dimension && current.map == map && !current.stopped) {
            return
        }

        forget()
        val target = VoxyTarget.create(level).getOrNull() ?: return
        val factory = PalettedContainerFactory.create(level.registryAccess())
        val started = Job(
            session, dimension, map, target, factory, level.registryAccess(),
            level.getBiome(player.blockPosition()), VanillaBlockColors.build(minecraft),
            level.minY, level.height,
        )
        job = started
        started.thread = background("SkysMapExposer Voxy live sync") { work(started) }
    }

    /** Called when BlueMap reports a live SSE tile update. */
    fun onLiveTile(map: String, lod: Int, tileX: Int, tileZ: Int) {
        if (lod != 1) return
        val current = job ?: return
        if (!current.stopped && current.map == map) {
            current.liveQueue.mark(tileX, tileZ, System.currentTimeMillis())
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
        return when {
            current.caughtUp -> Ui.text("skysmapexposer.voxy.sync_watching", totalKnown, current.liveQueue.size())
            current.totalTiles > 0 -> Ui.text("skysmapexposer.voxy.sync_progress", current.doneTiles, current.totalTiles, totalKnown)
            else -> Ui.text("skysmapexposer.voxy.sync_starting")
        }
    }

    private fun work(job: Job) {
        try {
            val layout = job.blueMap.layout(job.map)
            val tileSize = layout.tileSize
            val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
            val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
            val builder = SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
            val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
            val minSectionY = Math.floorDiv(job.minY, 16)

            val rendered = if (layout.lodCount > 1) {
                CoarseScan.scan(layout, playerChunkX * 16 + 8, playerChunkZ * 16 + 8, { job.stopped }) { tx, tz ->
                    job.blueMap.tile(job.map, layout.lodCount, tx, tz)
                }?.finest?.toMutableSet()
            } else null
            if (job.stopped) return

            val tileCache = lruMap<Pair<Int, Int>, BlueMapPicture.Tile?>(MAX_DECODED_TILES)
            var lastFetchAt = 0L

            fun fetchTile(tx: Int, tz: Int, forceNetwork: Boolean): BlueMapPicture.Tile? {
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
                val wait = lastFetchAt + HTTP_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (job.stopped) return null
                val bytes = job.blueMap.tile(job.map, 1, tx, tz)
                lastFetchAt = System.currentTimeMillis()
                val decoded = bytes?.let { BlueMapPicture.decode(tx, tz, tileSize, it) }
                synchronized(tileCache) { tileCache[tx to tz] = decoded }
                return decoded
            }

            val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
                if (rendered != null && (tx to tz) !in rendered) return@LowresSource null
                fetchTile(tx, tz, forceNetwork = false)
            }

            var spiralCenterX = playerChunkX
            var spiralCenterZ = playerChunkZ
            var spiralRadius = syncRadius
            var spiralQueue = buildSpiral(rendered, tileSize, spiralCenterX, spiralCenterZ, spiralRadius)
            var spiralIndex = 0
            job.totalTiles = spiralQueue.size
            job.doneTiles = 0
            var lastSavedAt = System.currentTimeMillis()

            while (!job.stopped) {
                while (!job.stopped && (gameBusy || job.session.tiles.busy.get() > 0 || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) {
                    Thread.sleep(200)
                }
                if (job.stopped) break

                val now = System.currentTimeMillis()
                val live = job.liveQueue.pollReady(now, DEBOUNCE_MS, MAX_DEBOUNCE_MS)
                if (live != null) {
                    if (tileInRadius(live.first, live.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                        val tile = fetchTile(live.first, live.second, forceNetwork = true)
                        if (tile != null) {
                            rendered?.add(live)
                            syncTile(job, tile, tileSize, minSectionY, builder, lowresSource, emptySection)
                        }
                    }
                    continue
                }

                if (abs(playerChunkX - spiralCenterX) >= REORDER_CHUNKS || abs(playerChunkZ - spiralCenterZ) >= REORDER_CHUNKS || spiralRadius != syncRadius) {
                    spiralCenterX = playerChunkX
                    spiralCenterZ = playerChunkZ
                    spiralRadius = syncRadius
                    spiralQueue = buildSpiral(rendered, tileSize, spiralCenterX, spiralCenterZ, spiralRadius)
                    spiralIndex = 0
                    job.totalTiles = spiralQueue.size
                    job.doneTiles = 0
                    job.caughtUp = false
                }

                if (spiralIndex < spiralQueue.size) {
                    val (tx, tz) = spiralQueue[spiralIndex++]
                    val tile = fetchTile(tx, tz, forceNetwork = false)
                    if (tile != null) syncTile(job, tile, tileSize, minSectionY, builder, lowresSource, emptySection)
                    job.doneTiles = spiralIndex
                    if (spiralIndex >= spiralQueue.size) job.caughtUp = true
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

    private fun syncTile(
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
        val radiusChunks = syncRadius / 16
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
                if (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks) continue
                if (abs(cx - playerChunkX) <= activeRange && abs(cz - playerChunkZ) <= activeRange) continue
                if (visits.lastSeen(job.dimension, cx, cz) != 0) continue
                if (index.isExternal(job.dimension, cx, cz)) continue

                val hash24 = VoxySyncIndex.chunkHash24(tile, cx, cz)
                val pos = ChunkPos(cx, cz)
                val existing = index.get(job.dimension, cx, cz)
                if (existing > 0) {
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
                index.put(job.dimension, chunk.pos.x(), chunk.pos.z(), hashes.getValue(chunk.pos), chunk.maxOccupiedSection)
                job.syncedNow.incrementAndGet()
            }
        }
    }

    private fun buildSpiral(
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
            val minTx = Math.floorDiv(bx - radiusBlocks, tileSize)
            val maxTx = Math.floorDiv(bx + radiusBlocks, tileSize)
            val minTz = Math.floorDiv(bz - radiusBlocks, tileSize)
            val maxTz = Math.floorDiv(bz + radiusBlocks, tileSize)
            buildList { for (tx in minTx..maxTx) for (tz in minTz..maxTz) add(tx to tz) }
        }
        return MapPrep.order(candidates, midTx, midTz)
    }

    private fun tileInRadius(tx: Int, tz: Int, tileSize: Int, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean {
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val minX = tx * tileSize
        val maxX = minX + tileSize - 1
        val minZ = tz * tileSize
        val maxZ = minZ + tileSize - 1
        return maxX >= bx - radiusBlocks && minX <= bx + radiusBlocks && maxZ >= bz - radiusBlocks && minZ <= bz + radiusBlocks
    }

    private const val DEBOUNCE_MS = 15_000L
    private const val MAX_DEBOUNCE_MS = 30_000L
    private const val HTTP_GAP_MS = 500L
    private const val SAVE_EVERY_MS = 60_000L
    private const val REORDER_CHUNKS = 8
    private const val MAX_INGEST_QUEUE = 400
    private const val MAX_DECODED_TILES = 12
    private const val MAX_SHARED_PNGS = 16
}
