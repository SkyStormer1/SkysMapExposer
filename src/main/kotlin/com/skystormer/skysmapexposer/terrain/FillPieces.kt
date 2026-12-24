package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import net.minecraft.world.level.ChunkPos
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.max
import com.skystormer.skysmapexposer.terrain.TerrainFill.BATCH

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
     * Surface tile discovery shared by [TerrainFill] and [LiveSync]: uses [CoarseScan] when multiple LODs exist, and consistently falls
     * back to a bounded [HybridCore.BLOCKS] grid when `lodCount <= 1` or the scan returns empty.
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
                return SurfaceDiscovery(scan.finest, limited = scan.limited, usedFallbackRadius = false)
            }
        }
        val span = if (blocks == 0) HybridCore.BLOCKS else blocks
        val fallback = BlueMapPicture.tilesOver(x - span, z - span, x + span, z + span, layout.tileSize).toHashSet()
        return SurfaceDiscovery(fallback, limited = blocks == 0, usedFallbackRadius = blocks == 0)
    }

    /** The chunks of [piece] within [radiusChunks] of [centre] (0: all of them), as the first and last x and z; null for none. */
    private fun chunksOf(piece: Pair<Int, Int>, centre: ChunkPos, radiusChunks: Int): Pair<IntRange, IntRange>? {
        fun along(piece: Int, centre: Int): IntRange {
            val all = piece * BATCH until (piece + 1) * BATCH
            return if (radiusChunks == 0) all else maxOf(all.first, centre - radiusChunks)..minOf(all.last, centre + radiusChunks)
        }
        return (along(piece.first, centre.x()) to along(piece.second, centre.z())).takeUnless { (x, z) -> x.isEmpty() || z.isEmpty() }
    }

    internal fun pieceHiresTiles(piece: Pair<Int, Int>, layout: BlueMap.HiresLayout, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        val (x, z) = chunksOf(piece, centre, radiusChunks) ?: return emptyList()
        return layout.tilesOver(x.first * 16, z.first * 16, x.last * 16 + 15, z.last * 16 + 15)
    }

    internal fun pieceSurfaceTiles(piece: Pair<Int, Int>, tileSize: Int, renderedTiles: Set<Pair<Int, Int>>, centre: ChunkPos, radiusChunks: Int): List<Pair<Int, Int>> {
        val (x, z) = chunksOf(piece, centre, radiusChunks) ?: return emptyList()
        return BlueMapPicture.tilesOver(x.first * 16 - 1, z.first * 16 - 1, x.last * 16 + 16, z.last * 16 + 16, tileSize).filter { it in renderedTiles }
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
        val effectiveChunks = if (radiusChunks == 0) HybridCore.BLOCKS / 16 else radiusChunks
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
            for (bx in bx0..bx1) for (bz in bz0..bz1) if (chunksOf(bx to bz, centre, radiusChunks) != null) out.add(bx to bz)
        }
        return out.toList()
    }
}
