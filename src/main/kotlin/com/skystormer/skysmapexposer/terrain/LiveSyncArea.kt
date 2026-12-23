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
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob

/** What is around you for live sync: which tiles are within its radius, nearest first, and what is known of the ground under them. */
internal object LiveSyncArea {

    internal fun isLoadedNow(dimension: String, cx: Int, cz: Int): Boolean {
        val level = Minecraft.getInstance().level ?: return true
        if (level.dimension().identifier().toString() != dimension) return true
        return runCatching { MapExposerClient.hasServersChunk(level, cx, cz) }.getOrDefault(true)
    }

    internal fun isInDimension(dimension: String): Boolean =
        Minecraft.getInstance().level?.dimension()?.identifier()?.toString() == dimension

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
        for (cz in (z.first shr 4)..(z.last shr 4)) for (cx in (x.first shr 4)..(x.last shr 4)) {
            if (VoxySyncIndex.isHires3d(job.session.voxySyncIndex.get(job.dimension, cx, cz))) return true
        }
        return false
    }

    /** Whether you were in a chunk under a flat tile's square, not loaded now, by [until] at the latest and not since. */
    internal fun hasOlderVisit(job: LiveSyncJob, tx: Int, tz: Int, tileSize: Int, cell: Int, until: Long): Boolean {
        val (x, z) = FlatRecord.blocks(tx, tz, tileSize, cell)
        for (cz in (z.first shr 4)..(z.last shr 4)) for (cx in (x.first shr 4)..(x.last shr 4)) {
            if (job.session.voxySyncIndex.get(job.dimension, cx, cz) > 0) continue
            if (job.session.seenInVoxyMillis(job.dimension, cx, cz) in 1L..until && !isLoadedNow(job.dimension, cx, cz)) return true
        }
        return false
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
            for (hx in hires.tileX(x0)..hires.tileX(x1)) {
                for (hz in hires.tileZ(z0)..hires.tileZ(z1)) set += hx to hz
            }
        }
        return MapPrep.order(set, midHx, midHz)
    }

    internal fun tileInRadius(tx: Int, tz: Int, tileSize: Int, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean {
        if (radiusBlocks == 0) return true
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val minX = tx * tileSize
        val maxX = minX + tileSize - 1
        val minZ = tz * tileSize
        val maxZ = minZ + tileSize - 1
        return maxX >= bx - radiusBlocks && minX <= bx + radiusBlocks && maxZ >= bz - radiusBlocks && minZ <= bz + radiusBlocks
    }

    internal fun hiresTileInRadius(hx: Int, hz: Int, hires: BlueMap.HiresLayout, centreChunkX: Int, centreChunkZ: Int, radiusBlocks: Int): Boolean {
        if (radiusBlocks == 0) return true
        val bx = centreChunkX * 16 + 8
        val bz = centreChunkZ * 16 + 8
        val minX = hires.blockX(hx)
        val maxX = minX + hires.tileSize - 1
        val minZ = hires.blockZ(hz)
        val maxZ = minZ + hires.tileSize - 1
        return maxX >= bx - radiusBlocks && minX <= bx + radiusBlocks && maxZ >= bz - radiusBlocks && minZ <= bz + radiusBlocks
    }
}
