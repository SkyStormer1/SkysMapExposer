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
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedHires
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.Looked
import com.skystormer.skysmapexposer.terrain.LiveSync.MAX_INGEST_QUEUE
import com.skystormer.skysmapexposer.terrain.LiveSync.RECHECK_VISITED_MS
import com.skystormer.skysmapexposer.terrain.LiveSync.gameBusy
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isInDimension
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isLoadedNow
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius

/** Writing one of BlueMap's 3D tiles into Voxy ([syncHiresTile]). */
internal object LiveSyncHires {

    internal class PlannedChunk(val pos: ChunkPos, val action: VoxySyncPolicy.ChunkAction, val syncedPacked: Int, val seenMs: Long)

    /** [changedAfter] says for a chunk when the tile is known to have changed after, or 0 ([VoxySyncPolicy.isNewer]). */
    internal fun syncHiresTile(
        job: LiveSyncJob,
        layout: BlueMap.HiresLayout,
        textures: ChunkRebuilder.Textures,
        hx: Int,
        hz: Int,
        forceNetwork: Boolean,
        checkContentHash: Boolean,
        minSectionY: Int,
        rebuilder: ChunkRebuilder,
        emptySection: LevelChunkSection,
        fetchTile: (Int, Int, Boolean, String?) -> FetchResult<DecodedHires>,
        beforeFetch: () -> Unit = {},
        changedAfter: (ChunkPos) -> Long = { 0L },
    ): Looked {
        val minBx = layout.blockX(hx)
        val maxBx = minBx + layout.tileSize - 1
        val minBz = layout.blockZ(hz)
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

        var skipped = false
        val candidates = ArrayList<ChunkPos>(4)
        for (cz in minCz..maxCz) for (cx in minCx..maxCx) {
            if ((syncRadius > 0 && (abs(cx - cxCentre) > radiusChunks || abs(cz - czCentre) > radiusChunks)) || ServerData.covers("Voxy", job.dimension, cx, cz)) {
                if (VoxySyncIndex.isHires3d(index.get(job.dimension, cx, cz)) || changedAfter(ChunkPos(cx, cz)) > 0L) skipped = true
                continue
            }
            // Loaded, the game keeps Voxy's own up to date.
            if (isLoadedNow(job.dimension, cx, cz)) {
                if (!isInDimension(job.dimension)) skipped = true
                continue
            }
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return Looked(!skipped)

        val target = job.target ?: return Looked(false)
        var againAt = 0L
        val planned = ArrayList<PlannedChunk>(candidates.size)
        for ((section, group) in candidates.groupBy { (it.x() shr 1) to (it.z() shr 1) }) {
            var mask = -1
            for (pos in group) {
                var synced = index.get(job.dimension, pos.x(), pos.z())
                if (over3dCap && !VoxySyncIndex.isHires3d(synced)) continue
                val emptyInVoxy = when {
                    synced > 0 -> false
                    index.isExternal(job.dimension, pos.x(), pos.z()) -> false
                    else -> {
                        if (mask == -1) mask = target.wantsSectionColumn(section.first, section.second)
                        val bit = ((pos.z() and 1) shl 1) or (pos.x() and 1)
                        val isAir = (mask and (1 shl bit)) != 0
                        if (!isAir) {
                            index.markExternal(job.dimension, pos.x(), pos.z())
                            synced = index.get(job.dimension, pos.x(), pos.z())
                        }
                        isAir
                    }
                }
                val seenMs = job.session.seenInVoxyMillis(job.dimension, pos.x(), pos.z())
                val action = VoxySyncPolicy.planChunk(
                    isLoadedNow = false,
                    emptyInVoxy = emptyInVoxy,
                    syncedPacked = synced,
                    visitSeenMs = seenMs,
                    coverBeforeMs = coverBeforeMs,
                    targetHires3d = true,
                    allowQualityDowngrade = false,
                    isLiveSse = forceNetwork,
                    checkContentHash = checkContentHash,
                    nowMs = nowMs,
                )
                if (synced <= 0 && !emptyInVoxy) againAt = maxOf(againAt, VoxySyncPolicy.lookAgainAt(seenMs, changedAfter(pos), nowMs))
                if (action != VoxySyncPolicy.ChunkAction.SKIP) planned += PlannedChunk(pos, action, synced, seenMs)
            }
        }
        fun looked(settled: Boolean, failed: Boolean = false) = Looked(settled, failed, if (job.hiresUndated == false) 0L else againAt)
        if (planned.isEmpty()) return looked(!skipped)

        val allTileNewer = planned.all { it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }
        // Without a date the tile would be thrown away once downloaded ([VoxySyncPolicy.shouldApplyTile]).
        if (job.hiresUndated == true && allTileNewer &&
            planned.all { it.seenMs > 0L && !VoxySyncPolicy.isNewer(it.seenMs, 0L, changedAfter(it.pos), nowMs) }
        ) return looked(!skipped)
        if (!forceNetwork && !checkContentHash && allTileNewer) {
            val lastChecked = synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] }
            if (lastChecked != null && nowMs - lastChecked < RECHECK_VISITED_MS) return Looked(true)
        }
        val ims = if (!forceNetwork && !checkContentHash && allTileNewer) {
            VoxySyncPolicy.ifModifiedSinceHeader(planned.minOf { it.seenMs }, job.blueMap.serverClockOffsetMs)
        } else null

        beforeFetch()
        var settled = !skipped
        var failed = false
        // For ground you explored, no tile kept from before you had been gone long enough.
        val downloadedFrom = planned.maxOf {
            if (it.action == VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER && it.seenMs > 0L && VoxySyncPolicy.isNewer(it.seenMs, 0L, changedAfter(it.pos), nowMs)) {
                it.seenMs + VoxySyncPolicy.UNDATED_GRACE_MS
            } else 0L
        }
        fun fetchRecent(tx: Int, tz: Int, force: Boolean, since: String?): FetchResult<DecodedHires> {
            val reply = fetchTile(tx, tz, force, since)
            return if (reply is FetchResult.Hit && reply.value.fetchedAt < downloadedFrom) fetchTile(tx, tz, true, null) else reply
        }
        val primary = when (val reply = fetchRecent(hx, hz, forceNetwork, ims)) {
            is FetchResult.Hit -> reply.value
            is FetchResult.NotModified -> {
                if (allTileNewer) synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] = nowMs }
                return looked(settled)
            }
            is FetchResult.Empty -> return looked(settled && !job.stopped)
            is FetchResult.Failed -> return looked(settled = false, failed = true)
        }

        val loaded = HashMap<Pair<Int, Int>, DecodedHires>(4).apply { put(hx to hz, primary) }
        val minTx = layout.tileX(minCx * 16)
        val maxTx = layout.tileX(maxCx * 16 + 15)
        val minTz = layout.tileZ(minCz * 16)
        val maxTz = layout.tileZ(maxCz * 16 + 15)
        for (tx in minTx..maxTx) for (tz in minTz..maxTz) {
            if (tx == hx && tz == hz) continue
            when (val extra = fetchRecent(tx, tz, false, null)) {
                is FetchResult.Hit -> loaded[tx to tz] = extra.value
                is FetchResult.Failed -> {
                    settled = false
                    failed = true
                }
                is FetchResult.NotModified, is FetchResult.Empty -> {}
            }
        }
        val allTiles = loaded.values.map { it.tile }

        val stage2Now = System.currentTimeMillis()
        var anyApplied = false
        for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
            if (job.stopped) return looked(false)
            while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
            if (job.stopped) return looked(false)

            val hashes = HashMap<ChunkPos, Int>(group.size)
            val oldMax = HashMap<ChunkPos, Int>(group.size)
            val actions = HashMap<ChunkPos, VoxySyncPolicy.ChunkAction>(group.size)
            val seenMap = HashMap<ChunkPos, Long>(group.size)
            val packedMap = HashMap<ChunkPos, Int>(group.size)
            val toBuild = ArrayList<ChunkPos>(group.size)
            for (item in group) {
                val overlapping = ArrayList<Pair<Int, Int>>(4)
                for (tx in layout.tileX(item.pos.minBlockX)..layout.tileX(item.pos.maxBlockX)) {
                    for (tz in layout.tileZ(item.pos.minBlockZ)..layout.tileZ(item.pos.maxBlockZ)) overlapping += tx to tz
                }
                // With one of its 3D tiles missing, a chunk that is there would get a hole.
                val present = overlapping.mapNotNull { loaded[it] }
                if (present.isEmpty() || (item.action != VoxySyncPolicy.ChunkAction.FILL_EMPTY && present.size != overlapping.size)) continue
                // Always the same hash for the same tiles, whichever of them came first.
                val sortedHashes = overlapping.sortedWith(compareBy({ it.first }, { it.second })).mapNotNull { loaded[it]?.hash24 }.toIntArray()
                val combinedHash = VoxySyncIndex.combineHashes24(sortedHashes)
                val maxModMs = present.maxOf { it.modifiedAtMs }
                if (VoxySyncPolicy.shouldApplyTile(
                        action = item.action,
                        syncedPacked = item.syncedPacked,
                        targetHires3d = true,
                        visitSeenMs = item.seenMs,
                        tileModifiedMs = maxModMs,
                        tileHash24 = combinedHash,
                        isLiveSse = forceNetwork,
                        changedAfterMs = if (primary.modifiedAtMs == 0L) changedAfter(item.pos) else 0L,
                        nowMs = stage2Now,
                    )
                ) {
                    hashes[item.pos] = combinedHash
                    if (item.syncedPacked > 0) oldMax[item.pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(item.syncedPacked)
                    actions[item.pos] = item.action
                    seenMap[item.pos] = item.seenMs
                    packedMap[item.pos] = item.syncedPacked
                    toBuild += item.pos
                }
            }
            if (toBuild.isEmpty()) continue
            anyApplied = true
            val built = rebuilder.build(toBuild, allTiles, textures)
            for (chunk in built) {
                if (job.stopped) return looked(false)
                // You may have come there since this was planned, so it is looked at once more right before writing.
                if (isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z())) {
                    settled = false
                    continue
                }
                val plannedSeen = seenMap[chunk.pos] ?: 0L
                val action = actions[chunk.pos] ?: continue
                // Noted only once Voxy took every section, or a chunk it refused would never be tried again.
                if (target.deliver(job.session, job.dimension, chunk, action, packedMap.getValue(chunk.pos), plannedSeen,
                        hashes.getValue(chunk.pos), true, oldMax[chunk.pos], emptySection,
                        canStillIngest = { !job.stopped && !isLoadedNow(job.dimension, chunk.pos.x(), chunk.pos.z()) && !ServerData.covers("Voxy", job.dimension, chunk.pos.x(), chunk.pos.z()) },
                    )) {
                    job.syncedNow.incrementAndGet()
                } else settled = false
            }
        }
        if (!anyApplied && !forceNetwork && !checkContentHash && allTileNewer) {
            synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] = stage2Now }
        }
        return looked(settled, failed)
    }
}
