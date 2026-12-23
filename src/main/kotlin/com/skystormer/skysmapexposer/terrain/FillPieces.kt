package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import net.minecraft.world.level.ChunkPos
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.max
import com.skystormer.skysmapexposer.terrain.TerrainFill.BATCH
import com.skystormer.skysmapexposer.terrain.TerrainFill.HYBRID_3D_RADIUS

/**
 * Orders surface pieces by nearest BlueMap surface tile first, grouping all pieces belonging to
 * the same tile contiguously so the decoded surface tile LRU cache does not thrash.
 */
internal fun orderSurfacePiecesByTile(
    pieces: List<Pair<Int, Int>>,
    tileSize: Int,
    centreChunkX: Int,
    centreChunkZ: Int,
    batch: Int = 4,
): List<Pair<Int, Int>> {
    if (pieces.size <= 1 || tileSize <= 0) return pieces
    val centreBx = centreChunkX * 16 + 8
    val centreBz = centreChunkZ * 16 + 8
    return pieces.sortedWith(
        compareBy<Pair<Int, Int>>(
            { (bx, bz) ->
                val midX = bx * batch * 16 + batch * 8
                val midZ = bz * batch * 16 + batch * 8
                val tx = Math.floorDiv(midX, tileSize)
                val tz = Math.floorDiv(midZ, tileSize)
                val tileMidX = tx * tileSize + tileSize / 2
                val tileMidZ = tz * tileSize + tileSize / 2
                max(abs(tileMidX - centreBx), abs(tileMidZ - centreBz))
            },
            { (bx, _) -> Math.floorDiv(bx * batch * 16 + batch * 8, tileSize) },
            { (_, bz) -> Math.floorDiv(bz * batch * 16 + batch * 8, tileSize) },
            { (bx, bz) -> max(abs(bx * batch + batch / 2 - centreChunkX), abs(bz * batch + batch / 2 - centreChunkZ)) },
        ),
    )
}

/** Result of resolving the rendered surface tile set for a fill or live sync ([FillPieces.discoverSurfaceTiles]). */
internal data class SurfaceDiscovery(
    val tiles: Set<Pair<Int, Int>>,
    val limited: Boolean = false,
    val usedFallbackRadius: Boolean = false,
)

/** What a fill works through: the tiles BlueMap has, cut into pieces of a few chunks. */
internal object FillPieces {

    /**
     * Surface tile discovery shared by [TerrainFill] and [VoxyLiveSync]: uses [CoarseScan] when multiple LODs exist, and consistently falls
     * back to a bounded [HYBRID_3D_RADIUS] grid when `lodCount <= 1` or the scan returns empty.
     */
    internal fun discoverSurfaceTiles(
        blueMap: BlueMap,
        map: String,
        layout: BlueMap.MapLayout,
        x: Int,
        z: Int,
        blocks: Int,
        coarsest: (Int, Int) -> BitSet? = CoarseScan.fromBlueMap(blueMap, map, layout),
        cancelled: () -> Boolean = { false },
    ): SurfaceDiscovery {
        if (layout.lodCount > 1) {
            val scan = if (blocks == 0) {
                CoarseScan.scan(layout, x, z, cancelled, coarsest)
            } else {
                CoarseScan.over(layout, x - blocks, z - blocks, x + blocks, z + blocks, cancelled, coarsest)
            }
            if (scan != null && scan.finest.isNotEmpty()) {
                val tiles = if (blocks == 0) {
                    scan.finest
                } else {
                    scan.finest.filterTo(HashSet()) { (tx, tz) ->
                        val minX = tx * layout.tileSize
                        val maxX = minX + layout.tileSize - 1
                        val minZ = tz * layout.tileSize
                        val maxZ = minZ + layout.tileSize - 1
                        maxX >= x - blocks && minX <= x + blocks && maxZ >= z - blocks && minZ <= z + blocks
                    }
                }
                return SurfaceDiscovery(tiles, limited = scan.limited, usedFallbackRadius = false)
            }
        }
        val span = if (blocks == 0) HYBRID_3D_RADIUS else blocks
        val minTx = Math.floorDiv(x - span, layout.tileSize)
        val maxTx = Math.floorDiv(x + span, layout.tileSize)
        val minTz = Math.floorDiv(z - span, layout.tileSize)
        val maxTz = Math.floorDiv(z + span, layout.tileSize)
        val fallback = HashSet<Pair<Int, Int>>()
        for (tx in minTx..maxTx) for (tz in minTz..maxTz) fallback += tx to tz
        return SurfaceDiscovery(fallback, limited = blocks == 0, usedFallbackRadius = blocks == 0)
    }

    internal fun tilesUnder(pos: ChunkPos, layout: BlueMap.HiresLayout): List<Pair<Int, Int>> = buildList {
        for (tx in layout.tileX(pos.minBlockX)..layout.tileX(pos.maxBlockX)) {
            for (tz in layout.tileZ(pos.minBlockZ)..layout.tileZ(pos.maxBlockZ)) add(tx to tz)
        }
    }

    internal fun pieceHiresTiles(piece: Pair<Int, Int>, layout: BlueMap.HiresLayout, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        var minCx = piece.first * BATCH
        var maxCx = minCx + BATCH - 1
        var minCz = piece.second * BATCH
        var maxCz = minCz + BATCH - 1
        if (radiusChunks > 0) {
            minCx = maxOf(minCx, centre.x() - radiusChunks)
            maxCx = minOf(maxCx, centre.x() + radiusChunks)
            minCz = maxOf(minCz, centre.z() - radiusChunks)
            maxCz = minOf(maxCz, centre.z() + radiusChunks)
        }
        if (minCx > maxCx || minCz > maxCz) return emptyList()
        val out = ArrayList<Pair<Int, Int>>(4)
        for (tx in layout.tileX(minCx * 16)..layout.tileX(maxCx * 16 + 15)) {
            for (tz in layout.tileZ(minCz * 16)..layout.tileZ(maxCz * 16 + 15)) out.add(tx to tz)
        }
        return out
    }

    internal fun pieceSurfaceTiles(piece: Pair<Int, Int>, tileSize: Int, renderedTiles: Set<Pair<Int, Int>>, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        var minCx = piece.first * BATCH
        var maxCx = minCx + BATCH - 1
        var minCz = piece.second * BATCH
        var maxCz = minCz + BATCH - 1
        if (radiusChunks > 0) {
            minCx = maxOf(minCx, centre.x() - radiusChunks)
            maxCx = minOf(maxCx, centre.x() + radiusChunks)
            minCz = maxOf(minCz, centre.z() - radiusChunks)
            maxCz = minOf(maxCz, centre.z() + radiusChunks)
        }
        if (minCx > maxCx || minCz > maxCz) return emptyList()
        return BlueMapPicture.tilesOver(minCx * 16 - 1, minCz * 16 - 1, maxCx * 16 + 16, maxCz * 16 + 16, tileSize).filter { it in renderedTiles }
    }

    internal fun buildHiresPieces(
        hires: BlueMap.HiresLayout,
        lowres: BlueMap.MapLayout?,
        renderedTiles: Set<Pair<Int, Int>>?,
        centre: ChunkPos,
        radiusChunks: Int,
    ): List<Pair<Int, Int>> {
        val c = centre
        if (lowres != null && renderedTiles != null) {
            return buildPiecesFromTiles(renderedTiles, lowres.tileSize, centre, radiusChunks)
        }
        val effectiveChunks = if (radiusChunks == 0) HYBRID_3D_RADIUS / 16 else radiusChunks
        val bx0 = Math.floorDiv(c.x() - effectiveChunks, BATCH)
        val bx1 = Math.floorDiv(c.x() + effectiveChunks, BATCH)
        val bz0 = Math.floorDiv(c.z() - effectiveChunks, BATCH)
        val bz1 = Math.floorDiv(c.z() + effectiveChunks, BATCH)
        return buildList { for (bx in bx0..bx1) for (bz in bz0..bz1) add(bx to bz) }
    }

    internal fun buildPiecesFromTiles(tiles: Set<Pair<Int, Int>>, tileSize: Int, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        val out = HashSet<Pair<Int, Int>>()
        val blockBatch = BATCH * 16
        for ((tx, tz) in tiles) {
            val bx0 = Math.floorDiv(tx * tileSize, blockBatch)
            val bx1 = Math.floorDiv((tx + 1) * tileSize - 1, blockBatch)
            val bz0 = Math.floorDiv(tz * tileSize, blockBatch)
            val bz1 = Math.floorDiv((tz + 1) * tileSize - 1, blockBatch)
            for (bx in bx0..bx1) for (bz in bz0..bz1) {
                if (radiusChunks > 0) {
                    val minCx = bx * BATCH
                    val maxCx = minCx + BATCH - 1
                    val minCz = bz * BATCH
                    val maxCz = minCz + BATCH - 1
                    if (maxCx < centre.x() - radiusChunks || minCx > centre.x() + radiusChunks ||
                        maxCz < centre.z() - radiusChunks || minCz > centre.z() + radiusChunks
                    ) continue
                }
                out.add(bx to bz)
            }
        }
        return out.toList()
    }
}
