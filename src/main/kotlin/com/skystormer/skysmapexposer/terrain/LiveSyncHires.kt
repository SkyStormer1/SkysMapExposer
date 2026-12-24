package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.terrain.FillPieces.tilesUnder
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.serverdata.ServerData
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import kotlin.math.abs
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedHires
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.Looked
import com.skystormer.skysmapexposer.terrain.LiveSync.MAX_INGEST_QUEUE
import com.skystormer.skysmapexposer.terrain.LiveSync.RECHECK_VISITED_MS
import com.skystormer.skysmapexposer.terrain.LiveSync.gameBusy
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isInDimension
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.loadedForSync
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius

/** Writing one of BlueMap's 3D tiles into Voxy ([syncHiresTile]). */
internal object LiveSyncHires {

    /** [changedAfter] says for a chunk when the tile is known to have changed after, or 0 ([VoxySyncPolicy.isNewer]). */
    internal fun syncHiresTile(
        job: LiveSyncJob,
        layout: BlueMap.HiresLayout,
        textures: ChunkRebuilder.Textures,
        hx: Int,
        hz: Int,
        forceNetwork: Boolean,
        checkContentHash: Boolean,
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
            if (loadedForSync(job.dimension, cx, cz)) {
                if (!isInDimension(job.dimension)) skipped = true
                continue
            }
            candidates += ChunkPos(cx, cz)
        }
        if (candidates.isEmpty()) return Looked(!skipped)

        val target = job.target ?: return Looked(false)
        var againAt = 0L
        val planned = ArrayList<VoxyChunk>(candidates.size)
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
                if (action != VoxySyncPolicy.ChunkAction.SKIP) planned += VoxyChunk(pos, action, synced, seenMs)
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
        val written = LiveSyncVoxy.write(job, target, planned, hires3d = true, emptySection, hashOf = { item ->
            val overlapping = tilesUnder(item.pos, layout)
            // With one of its 3D tiles missing, a chunk that is there would get a hole.
            val present = overlapping.mapNotNull { loaded[it] }
            if (present.isEmpty() || (item.action != VoxySyncPolicy.ChunkAction.FILL_EMPTY && present.size != overlapping.size)) return@write null
            val combinedHash = VoxySyncIndex.combineHashes24(present.map { it.hash24 }.toIntArray())
            combinedHash.takeIf {
                VoxySyncPolicy.shouldApplyTile(
                    action = item.action,
                    syncedPacked = item.synced,
                    targetHires3d = true,
                    visitSeenMs = item.seenMs,
                    tileModifiedMs = present.maxOf { it.modifiedAtMs },
                    tileHash24 = combinedHash,
                    isLiveSse = forceNetwork,
                    changedAfterMs = if (primary.modifiedAtMs == 0L) changedAfter(item.pos) else 0L,
                    nowMs = stage2Now,
                )
            }
        }) { rebuilder.build(it, allTiles, textures) } ?: return looked(false)
        if (!written.settled) settled = false
        if (!written.any && !forceNetwork && !checkContentHash && allTileNewer) {
            synchronized(job.checkedNotNewerHires) { job.checkedNotNewerHires[coord] = stage2Now }
        }
        return looked(settled, failed)
    }
}
