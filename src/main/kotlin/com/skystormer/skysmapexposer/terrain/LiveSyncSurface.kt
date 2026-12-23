package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.serverdata.MapLand
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.serverdata.ServerRange
import com.skystormer.skysmapexposer.tiles.FramePacer
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.TileStore
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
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
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedSurface
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.Looked
import com.skystormer.skysmapexposer.terrain.LiveSync.MAX_INGEST_QUEUE
import com.skystormer.skysmapexposer.terrain.LiveSyncHires.PlannedChunk
import com.skystormer.skysmapexposer.terrain.LiveSync.RECHECK_VISITED_MS
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.changedAfterOver
import com.skystormer.skysmapexposer.terrain.LiveSync.gameBusy
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isInDimension
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isLoadedNow
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isShownNow
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius

/** Writing one of BlueMap's flat tiles into Voxy and your map ([syncSurfaceTile]). */
internal object LiveSyncSurface {

    internal class PlannedWorldMapChunk(val pos: ChunkPos, val action: WorldMapSyncPolicy.ChunkAction, val syncedPacked: Int)

    internal fun syncSurfaceTile(
        job: LiveSyncJob,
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
        changedAfter: (ChunkPos) -> Long = { 0L },
    ): Looked {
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

        // Ground changed that is too far away now is not dealt with.
        var skipped = false
        val candidates = ArrayList<ChunkPos>(16)
        for (cz in minCz..maxCz) for (cx in minCx..maxCx) {
            if (syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) {
                if (changedAfter(ChunkPos(cx, cz)) > 0L) skipped = true
                continue
            }
            if (isLoadedNow(job.dimension, cx, cz)) continue
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return Looked(!skipped)

        // With no room left for more 3D ground, land near you is filled from the flat map rather than left empty.
        val over3dCap = job.source == Config.TerrainFillSource.HYBRID &&
            index.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
        val voxyTarget = job.target
        val voxyWantsTile = job.voxyEnabled && voxyTarget != null && builder != null && emptySection != null && (
            job.source == Config.TerrainFillSource.SURFACE ||
                over3dCap ||
                forceNetwork ||
                checkContentHash ||
                (job.source == Config.TerrainFillSource.HYBRID &&
                    (abs(originX + tileSize / 2 - centreBx) > TerrainFill.HYBRID_3D_RADIUS ||
                        abs(originZ + tileSize / 2 - centreBz) > TerrainFill.HYBRID_3D_RADIUS))
            )
        var againAt = 0L
        val planned = ArrayList<PlannedChunk>(if (voxyWantsTile) candidates.size else 0)
        if (voxyWantsTile) {
            for ((section, group) in candidates.groupBy { (it.x() shr 1) to (it.z() shr 1) }) {
                var mask = -1
                for (pos in group) {
                    val cx = pos.x()
                    val cz = pos.z()
                    if (ServerData.covers("Voxy", job.dimension, cx, cz)) {
                        if (changedAfter(pos) > 0L) skipped = true
                        continue
                    }
                    var synced = index.get(job.dimension, cx, cz)
                    val emptyInVoxy = when {
                        synced > 0 -> false
                        index.isExternal(job.dimension, cx, cz) -> false
                        else -> {
                            if (mask == -1) mask = voxyTarget.wantsSectionColumn(section.first, section.second)
                            val bit = ((cz and 1) shl 1) or (cx and 1)
                            val isAir = (mask and (1 shl bit)) != 0
                            if (!isAir) {
                                index.markExternal(job.dimension, cx, cz)
                                synced = index.get(job.dimension, cx, cz)
                            }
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
                    val seenMs = job.session.seenInVoxyMillis(job.dimension, cx, cz)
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
                    if (synced <= 0 && !emptyInVoxy) againAt = maxOf(againAt, VoxySyncPolicy.lookAgainAt(seenMs, changedAfter(pos), nowMs))
                    if (action != VoxySyncPolicy.ChunkAction.SKIP) planned += PlannedChunk(pos, action, synced, seenMs)
                }
            }
        }

        val wmPlanned = ArrayList<PlannedWorldMapChunk>(if (job.worldMapEnabled) candidates.size else 0)
        if (job.worldMapEnabled) {
            val preferBlueMap = Config.liveSyncPreferBlueMap
            for (pos in candidates) {
                val cx = pos.x()
                val cz = pos.z()
                if (isShownNow(cx, cz) || ServerData.covers(MapLand.NAME, job.dimension, cx, cz)) continue
                val synced = wmIndex.get(job.dimension, cx, cz)
                val isExternal = wmIndex.isExternal(job.dimension, cx, cz)
                val seenMs = visits.lastSeenMillis(job.dimension, cx, cz)
                val action = WorldMapSyncPolicy.planChunk(
                    isLoadedNow = false,
                    syncedPacked = synced,
                    isExternal = isExternal,
                    isBlueMaps = DownloadedGround.isBlueMaps(job.session, job.dimension, cx, cz),
                    visitSeenMs = seenMs,
                    coverBeforeMs = coverBeforeMs,
                    preferBlueMap = preferBlueMap,
                    isLiveSse = forceNetwork,
                    checkContentHash = checkContentHash,
                    nowMs = nowMs,
                    isServers = ServerGround.isServers(job.session.records, job.dimension, cx, cz),
                )
                if (action != WorldMapSyncPolicy.ChunkAction.SKIP) wmPlanned += PlannedWorldMapChunk(pos, action, synced)
            }
        }

        if (planned.isEmpty() && wmPlanned.isEmpty()) return Looked(!skipped, againAt = againAt)

        val allTileNewer = planned.all { it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER } &&
            wmPlanned.isEmpty()
        if (!forceNetwork && !checkContentHash && allTileNewer) {
            val lastChecked = synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] }
            if (lastChecked != null && nowMs - lastChecked < RECHECK_VISITED_MS) return Looked(true)
        }
        val ims = if (!forceNetwork && !checkContentHash && allTileNewer) {
            val minSeenMs = buildList {
                planned.forEach { add(it.seenMs) }
            }.minOrNull() ?: 0L
            VoxySyncPolicy.ifModifiedSinceHeader(minSeenMs, job.blueMap.serverClockOffsetMs)
        } else null

        // For ground you explored, no tile kept from before you had been gone long enough.
        val downloadedFrom = planned.maxOfOrNull {
            if (it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER && it.seenMs > 0L && VoxySyncPolicy.isNewer(it.seenMs, 0L, changedAfter(it.pos), nowMs)) {
                it.seenMs + VoxySyncPolicy.UNDATED_GRACE_MS
            } else 0L
        } ?: 0L
        fun fetchRecent(x: Int, z: Int, since: String?): FetchResult<DecodedSurface> {
            val reply = fetchTile(x, z, forceNetwork, since)
            return if (reply is FetchResult.Hit && reply.value.fetchedAt < downloadedFrom) fetchTile(x, z, true, null) else reply
        }
        var failed = false
        val fetched = when (val reply = fetchRecent(tx, tz, ims)) {
            is FetchResult.Hit -> reply.value
            is FetchResult.NotModified -> {
                if (allTileNewer) synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = nowMs }
                return Looked(!skipped, againAt = againAt)
            }
            is FetchResult.Empty -> return Looked(!skipped, againAt = againAt)
            is FetchResult.Failed -> return Looked(false, failed = true, againAt = againAt)
        }
        // Keep LowresSource consistent with the freshly fetched tile, or it goes on giving the old one.
        source.invalidate(tx, tz)
        builder?.invalidateTile(tx, tz)

        val stage2Now = System.currentTimeMillis()
        var anyApplied = false
        var settled = !skipped
        // A 500-block BlueMap tile can split a game chunk. Voxy and the map writer must use
        // the same fresh snapshots from every tile crossing that chunk.
        val snapshots = HashMap<Pair<Int, Int>, DecodedSurface?>()
        snapshots[tx to tz] = fetched
        fun snapshot(x: Int, z: Int): DecodedSurface? {
            val key = x to z
            if (!snapshots.containsKey(key)) {
                val reply = fetchRecent(x, z, null)
                if (reply is FetchResult.Failed) failed = true
                snapshots[key] = (reply as? FetchResult.Hit)?.value
                source.invalidate(x, z)
                builder?.invalidateTile(x, z)
            }
            return snapshots[key]
        }
        fun surfaceTiles(pos: ChunkPos): List<DecodedSurface> =
            BlueMapPicture.tilesOver(pos.minBlockX, pos.minBlockZ, pos.maxBlockX, pos.maxBlockZ, tileSize).mapNotNull { (x, z) ->
                snapshot(x, z)
            }

        if (planned.isNotEmpty() && builder != null && emptySection != null && voxyTarget != null) {
            for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
                if (job.stopped) return Looked(false)
                while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
                if (job.stopped) return Looked(false)

                val hashes = HashMap<ChunkPos, Int>(group.size)
                val oldMax = HashMap<ChunkPos, Int>(group.size)
                val actions = HashMap<ChunkPos, VoxySyncPolicy.ChunkAction>(group.size)
                val seenMap = HashMap<ChunkPos, Long>(group.size)
                val packedMap = HashMap<ChunkPos, Int>(group.size)
                val toBuild = ArrayList<ChunkPos>(group.size)
                for (item in group) {
                    val decoded = surfaceTiles(item.pos)
                    val tiles = decoded.map { it.tile }
                    if (item.action != VoxySyncPolicy.ChunkAction.FILL_EMPTY &&
                        !VoxySyncIndex.hasCompleteSurface(tiles, item.pos.x(), item.pos.z())) continue
                    val hash24 = VoxySyncIndex.chunkHash24(tiles, item.pos.x(), item.pos.z())
                    if (VoxySyncPolicy.shouldApplyTile(
                            action = item.action,
                            syncedPacked = item.syncedPacked,
                            targetHires3d = false,
                            visitSeenMs = item.seenMs,
                            tileModifiedMs = decoded.minOfOrNull { it.modifiedAtMs } ?: 0L,
                            tileHash24 = hash24,
                            isLiveSse = forceNetwork,
                            changedAfterMs = if (decoded.any { it.modifiedAtMs == 0L }) changedAfter(item.pos) else 0L,
                            nowMs = stage2Now,
                        )
                    ) {
                        hashes[item.pos] = hash24
                        if (item.syncedPacked > 0) oldMax[item.pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(item.syncedPacked)
                        actions[item.pos] = item.action
                        seenMap[item.pos] = item.seenMs
                        packedMap[item.pos] = item.syncedPacked
                        toBuild += item.pos
                    }
                }
                if (toBuild.isEmpty()) continue
                anyApplied = true
                val built = builder.build(toBuild, source)
                for (chunk in built) {
                    if (job.stopped) return Looked(false)
                    // You may have come there since this was planned, so it is looked at once more right before writing.
                    if (isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z())) {
                        if (!isInDimension(job.dimension)) settled = false
                        continue
                    }
                    val plannedSeen = seenMap[chunk.pos] ?: 0L
                    val action = actions[chunk.pos] ?: continue
                    // Noted only once Voxy took every section, or a chunk it refused would never be tried again.
                    if (voxyTarget.deliver(job.session, job.dimension, chunk, action, packedMap.getValue(chunk.pos), plannedSeen,
                            hashes.getValue(chunk.pos), false, oldMax[chunk.pos], emptySection,
                            canStillIngest = { !job.stopped && !isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z()) && !ServerData.covers("Voxy", job.dimension, chunk.pos.x(), chunk.pos.z()) },
                        )) {
                        job.syncedNow.incrementAndGet()
                    } else settled = false
                }
            }
        }

        if (wmPlanned.isNotEmpty()) {
            // BlueMap's 500-block tiles often split a 16-block game chunk. Hash and write
            // that chunk from the same complete collection of source tiles, whichever tile
            // triggered this update. A temporarily missing tile cannot replace old terrain.
            val byRegion = HashMap<Pair<Int, Int>, ArrayList<Triple<ChunkPos, WorldMapSyncPolicy.WriteMode, Int>>>()
            val overServer = newerThanServer(job, fetched, tx, tz, tileSize, wmPlanned)
            for (item in wmPlanned) {
                if (item.action == WorldMapSyncPolicy.ChunkAction.REPLACE_IF_NEWER && item.pos !in overServer) continue
                val tiles = BlueMapPicture.tilesOver(item.pos.minBlockX, item.pos.minBlockZ, item.pos.maxBlockX, item.pos.maxBlockZ, tileSize)
                val complete = tiles.mapNotNull { (x, z) -> snapshot(x, z) }
                if (complete.size != tiles.size) continue
                val hash24 = VoxySyncIndex.chunkHash24(complete.map { it.tile }, item.pos.x(), item.pos.z())
                val mode = WorldMapSyncPolicy.resolveWrite(
                    action = item.action,
                    syncedPacked = item.syncedPacked,
                    tileHash24 = hash24,
                ) ?: continue
                val regionKey = (item.pos.x() shr 5) to (item.pos.z() shr 5)
                byRegion.getOrPut(regionKey) { ArrayList() }.add(Triple(item.pos, mode, hash24))
            }
            for ((regionCoord, items) in byRegion) {
                if (job.stopped) return Looked(false)
                val (rx, rz) = regionCoord
                val picture = BlueMapPicture.RegionPicture(rx, rz)
                val fillEmpty = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
                val replace = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
                val hashes = IntArray(WorldMapLivePatch.CHUNKS_PER_REGION)
                val ground = HashMap<Pair<Int, Int>, BlueMapPicture.Tile>()
                val servers = HashMap<Int, Int>()
                for ((pos, mode, hash24) in items) {
                    val minX = pos.minBlockX - 1
                    val maxX = pos.maxBlockX
                    val minZ = pos.minBlockZ - 1
                    val maxZ = pos.maxBlockZ
                    for ((ntx, ntz) in BlueMapPicture.tilesOver(minX, minZ, maxX, maxZ, tileSize)) {
                        val tile = snapshot(ntx, ntz)?.tile ?: continue
                        picture.fill(tile, minX, minZ, maxX, maxZ)
                        if (minX < picture.originX || minZ < picture.originZ) picture.fillRim(tile)
                    }
                    val idx = (pos.z() and 31) * 32 + (pos.x() and 31)
                    if (picture.countInChunk(idx and 31, idx shr 5) != 256) continue
                    if (mode == WorldMapSyncPolicy.WriteMode.REPLACE) replace.set(idx) else fillEmpty.set(idx)
                    hashes[idx] = hash24
                    overServer[pos]?.let { servers[idx] = it }
                    if (MapMods.adapter?.liveSyncWantsGround == true) WorldMapLivePatch.keepGround(ground, pos.x(), pos.z(), tileSize) { x, z -> snapshot(x, z)?.tile }
                }
                if (replace.isEmpty && fillEmpty.isEmpty) continue
                if (guide != null) {
                    val rKey = packXZ(rx, rz)
                    picture.guess = synchronized(worldMapGuesses) {
                        if (worldMapGuesses.containsKey(rKey)) worldMapGuesses[rKey]
                        else runCatching { guide.guess(source, rx, rz) }.getOrNull().also { worldMapGuesses[rKey] = it }
                    }
                }
                if (MapMods.adapter?.enqueueLiveSync(
                    WorldMapLivePatch(job.session, job.dimension, rx, rz, picture, fillEmpty, replace, hashes, ground, servers),
                ) == true) anyApplied = true
            }
        }

        if (!anyApplied && !forceNetwork && !checkContentHash && allTileNewer) {
            synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = stage2Now }
        }
        return Looked(settled && !failed, failed, againAt)
    }

    /**
     * Of [planned], the chunks with the server's land that flat tile ([tx], [tz]), just downloaded, has something newer for,
     * each with the record of the server's copy. Known by what the tile looked like before, so the first look at one only
     * writes that down. Squares with such chunks count as dealt with once their land is BlueMap's.
     */
    private fun newerThanServer(job: LiveSyncJob, fetched: DecodedSurface, tx: Int, tz: Int, tileSize: Int, planned: List<PlannedWorldMapChunk>): Map<ChunkPos, Int> {
        val servers = planned.filter { it.action == WorldMapSyncPolicy.ChunkAction.REPLACE_IF_NEWER }
        if (servers.isEmpty()) return emptyMap()
        val record = job.session.records.mapFlat
        val hashes = FlatRecord.hashes(fetched.tile)
        if (!record.has(job.dimension, tx, tz, tileSize)) record.start(job.dimension, tx, tz, hashes, fetched.fetchedAt) { false }
        val changed = record.compare(job.dimension, tx, tz, hashes, fetched.fetchedAt)
        if (changed.isEmpty()) return emptyMap()
        val newer = HashMap<ChunkPos, Int>()
        for (item in servers) {
            val served = job.session.records.mapServed.lastSeen(job.dimension, item.pos.x(), item.pos.z())
            if (Rules.blueMapIsNewer(abs(served.toLong()), changedAfterOver(item.pos, tx, tz, tileSize, changed))) newer[item.pos] = served
        }
        for (cell in changed.keys) {
            val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
            val open = ((z.first shr 4)..(z.last shr 4)).any { cz ->
                ((x.first shr 4)..(x.last shr 4)).any { cx -> ChunkPos(cx, cz) in newer || ServerData.covers(MapLand.NAME, job.dimension, cx, cz) }
            }
            if (!open) record.set(job.dimension, tx, tz, hashes.size, cell, hashes[cell], fetched.fetchedAt)
        }
        return newer
    }
}
