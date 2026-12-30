package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.serverdata.MapLand
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import java.util.BitSet
import kotlin.math.abs
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedSurface
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.Looked
import com.skystormer.skysmapexposer.terrain.LiveSync.RECHECK_VISITED_MS
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.changedAfterOver
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isInDimension
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.loadedForSync
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isShownNow
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius

/** Writing one of BlueMap's flat tiles into the far terrain mods and your map ([syncSurfaceTile]). */
internal object LiveSyncSurface {

    internal class PlannedWorldMapChunk(val pos: ChunkPos, val action: WorldMapSyncPolicy.ChunkAction, val syncedPacked: Int)

    internal fun syncSurfaceTile(
        job: LiveSyncJob,
        tx: Int,
        tz: Int,
        tileSize: Int,
        forceNetwork: Boolean,
        checkContentHash: Boolean,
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
            // Loaded, the game keeps it up to date; but in another dimension by now, nothing was looked at.
            if (loadedForSync(job.dimension, cx, cz)) {
                if (!isInDimension(job.dimension)) skipped = true
                continue
            }
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return Looked(!skipped)

        // With no room left for more 3D ground, land near you is filled from the flat map rather than left empty.
        fun wantsTile(mod: SyncedMod) = builder != null && emptySection != null && (
            job.source == Config.TerrainFillSource.SURFACE ||
                HybridCore.isFull(job.source, mod.index, job.dimension) ||
                forceNetwork ||
                checkContentHash ||
                (job.source == Config.TerrainFillSource.HYBRID &&
                    HybridCore.isTilePast(tx, tz, tileSize, centreBx, centreBz))
            )
        var failed = false
        fun planOf(mod: SyncedMod) = mod.guard.ask({ it.chunks.isEmpty() }) {
            LiveSyncFar.plan(
                job, mod, candidates, hires3d = false, forceNetwork, checkContentHash, nowMs, changedAfter,
                leaveOut = { pos, _ -> ServerData.covers(mod.name, job.dimension, pos.x(), pos.z()).also { if (it && changedAfter(pos) > 0L) skipped = true } },
                downgrade = { pos ->
                    when (job.source) {
                        Config.TerrainFillSource.SURFACE -> true
                        Config.TerrainFillSource.DETAILED_3D -> false
                        Config.TerrainFillSource.HYBRID ->
                            HybridCore.isPast(pos.x() * 16 + 8, pos.z() * 16 + 8, centreBx, centreBz)
                    }
                },
            )
        }
        val plans = LinkedHashMap<SyncedMod, List<SyncChunk>>()
        var againAt = 0L
        for (mod in job.far) {
            if (!wantsTile(mod)) continue
            val plan = planOf(mod)
            if (job.stopped) return Looked(false)
            // One mod's trouble is not your map's or another's, which still get the tile.
            if (plan == null) {
                skipped = true
                failed = true
                continue
            }
            againAt = maxOf(againAt, plan.againAt)
            if (plan.chunks.isNotEmpty()) plans[mod] = plan.chunks
        }
        if (job.stopped) return Looked(false)
        val planned = plans.values.flatten()

        val wmPlanned = if (job.worldMapEnabled) planMap(job, candidates, forceNetwork, checkContentHash, nowMs) else emptyList()

        if (planned.isEmpty() && wmPlanned.isEmpty()) return Looked(!skipped, failed, againAt)

        val allTileNewer = planned.all { it.action == SyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER } &&
            wmPlanned.isEmpty()
        if (!forceNetwork && !checkContentHash && allTileNewer) {
            val lastChecked = synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] }
            if (lastChecked != null && nowMs - lastChecked < RECHECK_VISITED_MS) return Looked(true)
        }
        val ims = if (!forceNetwork && !checkContentHash && allTileNewer) {
            SyncPolicy.ifModifiedSinceHeader(planned.minOfOrNull { it.seenMs } ?: 0L, job.blueMap.serverClockOffsetMs)
        } else null

        // For ground you explored, no tile kept from before you had been gone long enough.
        val downloadedFrom = planned.maxOfOrNull {
            if (it.action == SyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER && it.seenMs > 0L && SyncPolicy.isNewer(it.seenMs, 0L, changedAfter(it.pos), nowMs)) {
                it.seenMs + SyncPolicy.UNDATED_GRACE_MS
            } else 0L
        } ?: 0L
        fun fetchRecent(x: Int, z: Int, since: String?): FetchResult<DecodedSurface> {
            val reply = fetchTile(x, z, forceNetwork, since)
            return if (reply is FetchResult.Hit && reply.value.fetchedAt < downloadedFrom) fetchTile(x, z, true, null) else reply
        }
        val fetched = when (val reply = fetchRecent(tx, tz, ims)) {
            is FetchResult.Hit -> reply.value
            is FetchResult.NotModified -> {
                if (allTileNewer) synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = nowMs }
                return Looked(!skipped, failed, againAt)
            }
            is FetchResult.Empty -> return Looked(!skipped, failed, againAt)
            is FetchResult.Failed -> return Looked(false, failed = true, againAt = againAt)
        }
        // Keep LowresSource consistent with the freshly fetched tile, or it goes on giving the old one.
        source.invalidate(tx, tz)
        builder?.invalidateTile(tx, tz)

        val stage2Now = System.currentTimeMillis()
        var anyApplied = false
        var settled = !skipped
        var refused = false
        // A 500-block BlueMap tile can split a game chunk. The far terrain mods and the map writer must use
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

        if (builder != null && emptySection != null) for ((mod, chunks) in plans) {
            val written = mod.guard.ask {
                LiveSyncFar.write(job, mod, chunks, hires3d = false, emptySection, hashOf = { item ->
                    val over = surfaceTiles(item.pos)
                    val changed = if (over.any { it.modifiedAtMs == 0L }) changedAfter(item.pos) else 0L
                    item.hashFromFlat(over.map { it.tile }, over.minOfOrNull { it.modifiedAtMs } ?: 0L, stage2Now, forceNetwork, changed)
                }) { builder.build(it, source) }
            }
            if (job.stopped) return Looked(false)
            if (written == null) failed = true
            if (written?.any != false) anyApplied = true
            if (written?.settled != true) settled = false
            if (written?.settled == false) refused = true
            againAt = maxOf(againAt, written?.againAt ?: 0L)
        }

        if (wmPlanned.isNotEmpty()) {
            val overServer = newerThanServer(job, fetched, tx, tz, tileSize, wmPlanned)
            if (writeMap(job, wmPlanned, overServer, tileSize, source, guide, worldMapGuesses, ::snapshot) ?: return Looked(false)) anyApplied = true
        }

        if (!anyApplied && !forceNetwork && !checkContentHash && allTileNewer) {
            synchronized(job.checkedNotNewerSurface) { job.checkedNotNewerSurface[coord] = stage2Now }
        }
        return Looked(settled && !failed, failed, againAt, refused)
    }

    /** What may be done with [candidates] on your map, those left alone not included. */
    private fun planMap(job: LiveSyncJob, candidates: List<ChunkPos>, forceNetwork: Boolean, checkContentHash: Boolean, nowMs: Long): List<PlannedWorldMapChunk> {
        val wmIndex = job.session.worldMapSyncIndex
        val visits = job.session.visits
        val coverBeforeMs = job.session.server.coverBefore[job.dimension] ?: 0L
        val planned = ArrayList<PlannedWorldMapChunk>(candidates.size)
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
            if (action != WorldMapSyncPolicy.ChunkAction.SKIP) planned += PlannedWorldMapChunk(pos, action, synced)
        }
        return planned
    }

    /** Hands [planned] to your map mod, a region at a time; whether any was taken, or null if the job was stopped before the end. [snapshot] gives a flat tile as it is now. */
    private fun writeMap(
        job: LiveSyncJob,
        planned: List<PlannedWorldMapChunk>,
        overServer: Map<ChunkPos, Int>,
        tileSize: Int,
        source: LowresSource,
        guide: BiomeGuide?,
        worldMapGuesses: MutableMap<Long, BiomeGuide.Guess?>,
        snapshot: (Int, Int) -> DecodedSurface?,
    ): Boolean? {
        var any = false
        // BlueMap's 500-block tiles often split a 16-block game chunk. Hash and write
        // that chunk from the same complete collection of source tiles, whichever tile
        // triggered this update. A temporarily missing tile cannot replace old terrain.
        val byRegion = HashMap<Pair<Int, Int>, ArrayList<Triple<ChunkPos, WorldMapSyncPolicy.WriteMode, Int>>>()
        for (item in planned) {
            if (item.action == WorldMapSyncPolicy.ChunkAction.REPLACE_IF_NEWER && item.pos !in overServer) continue
            val tiles = BlueMapPicture.tilesOver(item.pos.minBlockX, item.pos.minBlockZ, item.pos.maxBlockX, item.pos.maxBlockZ, tileSize)
            val complete = tiles.mapNotNull { (x, z) -> snapshot(x, z) }
            if (complete.size != tiles.size) continue
            val hash24 = SyncIndex.chunkHash24(complete.map { it.tile }, item.pos.x(), item.pos.z())
            val mode = WorldMapSyncPolicy.resolveWrite(
                action = item.action,
                syncedPacked = item.syncedPacked,
                tileHash24 = hash24,
            ) ?: continue
            val regionKey = (item.pos.x() shr 5) to (item.pos.z() shr 5)
            byRegion.getOrPut(regionKey) { ArrayList() }.add(Triple(item.pos, mode, hash24))
        }
        for ((regionCoord, items) in byRegion) {
            if (job.stopped) return null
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
                val idx = InRegion.index(pos.x(), pos.z())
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
                    // Null while no world is loaded: guessed another time.
                    else BiomeGrids.inThisGame()?.let { known -> runCatching { guide.guess(source, rx, rz, known) }.getOrNull().also { worldMapGuesses[rKey] = it } }
                }
            }
            if (MapMods.adapter?.enqueueLiveSync(
                WorldMapLivePatch(job.session, job.dimension, rx, rz, picture, fillEmpty, replace, hashes, ground, servers),
            ) == true) any = true
        }
        return any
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
