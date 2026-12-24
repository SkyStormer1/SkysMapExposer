package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.tiles.MapPrep
import net.minecraft.client.Minecraft
import net.minecraft.world.level.ChunkPos
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob

/** What is around you for live sync: which tiles are within its radius, nearest first, and what is known of the ground under them. */
internal object LiveSyncArea {

    /**
     * Whether live sync has to leave chunk ([cx], [cz]) of [dimension] alone, as you have it loaded from the server; yes when that
     * cannot be told, and for all of a dimension you are not in: it works around you only. A fill goes on there ([TerrainFill.loadedForFill]).
     */
    internal fun loadedForSync(dimension: String, cx: Int, cz: Int): Boolean {
        val level = Minecraft.getInstance().level ?: return true
        if (MapExposerClient.dimensionOf(level) != dimension) return true
        return runCatching { MapExposerClient.hasServersChunk(level, cx, cz) }.getOrDefault(true)
    }

    internal fun isInDimension(dimension: String): Boolean =
        MapExposerClient.here() == dimension

    /** Whether the game shows a chunk there, the server's or Bobby's: your map draws those itself, and live sync's writers leave them out. */
    internal fun isShownNow(cx: Int, cz: Int): Boolean =
        runCatching { Minecraft.getInstance().level?.chunkSource?.hasChunk(cx, cz) }.getOrNull() ?: true

    /** Whether [mods] all get every chunk under flat tile ([tx], [tz]) from the server. */
    internal fun serverHasAll(job: LiveSyncJob, mods: List<String>, tx: Int, tz: Int, tileSize: Int): Boolean {
        val range = ServerData.range ?: return false
        return mods.isNotEmpty() && mods.all { range.coversAll(it, job.dimension, (tx * tileSize) shr 4, (tz * tileSize) shr 4, (tx * tileSize + tileSize - 1) shr 4, (tz * tileSize + tileSize - 1) shr 4) }
    }

    /** Whether some mod gets some chunk under it from the server. */
    internal fun serverHasSome(job: LiveSyncJob, tx: Int, tz: Int, tileSize: Int): Boolean {
        val range = ServerData.range ?: return false
        return job.mods.any { range.coversSome(it, job.dimension, (tx * tileSize) shr 4, (tz * tileSize) shr 4, (tx * tileSize + tileSize - 1) shr 4, (tz * tileSize + tileSize - 1) shr 4) }
    }

    /** Whether Voxy has a chunk from BlueMap's 3D tiles in square [cell] of flat tile ([tx], [tz]). */
    internal fun has3dGround(job: LiveSyncJob, tx: Int, tz: Int, tileSize: Int, cell: Int): Boolean {
        val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
        return CopySync.chunksOver(x, z).any { VoxySyncIndex.isHires3d(job.session.voxySyncIndex.get(job.dimension, it.x(), it.z())) }
    }

    /** Whether you were in a chunk under a flat tile's square, not loaded now, by [until] at the latest and not since. */
    internal fun hasOlderVisit(job: LiveSyncJob, tx: Int, tz: Int, tileSize: Int, cell: Int, until: Long): Boolean {
        val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
        return CopySync.chunksOver(x, z).any {
            job.session.voxySyncIndex.get(job.dimension, it.x(), it.z()) <= 0 &&
                job.session.seenInVoxyMillis(job.dimension, it.x(), it.z()) in 1L..until && !loadedForSync(job.dimension, it.x(), it.z())
        }
    }

    /** The latest of the times in [cells], by square of a flat tile, whose square has some of chunk [pos]; 0 for none. */
    internal fun changedAfterOver(pos: ChunkPos, tx: Int, tz: Int, tileSize: Int, cells: Map<Int, Long>): Long = cells.maxOf { (cell, at) ->
        val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
        if (pos.maxBlockX >= x.first && pos.minBlockX <= x.last && pos.maxBlockZ >= z.first && pos.minBlockZ <= z.last) at else 0L
    }

    internal fun buildSurfaceSpiral(
        rendered: Set<Pair<Int, Int>>,
        tileSize: Int,
        centreChunkX: Int,
        centreChunkZ: Int,
        radiusBlocks: Int,
    ): List<Pair<Int, Int>> {
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val midTx = Math.floorDiv(bx, tileSize)
        val midTz = Math.floorDiv(bz, tileSize)
        val candidates = rendered.filter { (tx, tz) -> tileInRadius(tx, tz, tileSize, centreChunkX, centreChunkZ, radiusBlocks) }
        return MapPrep.order(candidates, midTx, midTz)
    }

    internal fun buildHiresSpiral(
        rendered: Set<Pair<Int, Int>>,
        lowresTileSize: Int,
        hires: BlueMap.HiresLayout,
        centreChunkX: Int,
        centreChunkZ: Int,
        radiusBlocks: Int,
    ): List<Pair<Int, Int>> {
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val midHx = hires.tileX(bx)
        val midHz = hires.tileZ(bz)
        return MapPrep.order(Reach(bx, bz, radiusBlocks).hiresUnder(rendered, lowresTileSize, hires), midHx, midHz)
    }

    internal fun tileInRadius(tx: Int, tz: Int, tileSize: Int, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean =
        Reach.aroundChunk(centreChunkX, centreChunkZ, radiusBlocks).overlaps(tx * tileSize, tz * tileSize, tileSize)

    internal fun hiresTileInRadius(hx: Int, hz: Int, hires: BlueMap.HiresLayout, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean =
        Reach.aroundChunk(centreChunkX, centreChunkZ, radiusBlocks).overlaps(hires.blockX(hx), hires.blockZ(hz), hires.tileSize)
}
