package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config.TerrainFillSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.terrain.FillHires.FlatBefore
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillPieces.buildHiresPieces
import com.skystormer.skysmapexposer.terrain.FillPieces.buildPiecesFromTiles
import com.skystormer.skysmapexposer.terrain.FillPieces.discoverSurfaceTiles
import com.skystormer.skysmapexposer.terrain.FillPieces.pieceHiresTiles
import com.skystormer.skysmapexposer.terrain.FillPieces.pieceSurfaceTiles
import com.skystormer.skysmapexposer.terrain.TerrainFill.BATCH
import kotlin.math.abs

/** What a fill works through: pieces made from 3D tiles, from flat ones, or both, by its source. Asks BlueMap for it, so not on the client thread. */
internal class FillPlan(job: FillJob, blueMap: BlueMap) {

    /** What 3D tiles are read with. */
    class Detailed(val layout: BlueMap.HiresLayout, val textures: ChunkRebuilder.Textures)

    /** The flat tiles there are, and putting them on record. */
    class Flat(val layout: BlueMap.MapLayout, val rendered: Set<Pair<Int, Int>>, val before: FlatBefore)

    /** Null for a fill from flat tiles only. */
    val detailed: Detailed? =
        if (job.source == TerrainFillSource.SURFACE) null else Detailed(blueMap.hiresLayout(job.map), ChunkRebuilder.Textures(blueMap.textures(job.map)))

    /** Null if BlueMap has none, which only a fill from 3D tiles goes on without. */
    val flat: Flat?

    /** The pieces made from 3D tiles, and those made from flat ones, each with the tiles it needs. */
    val hiresPieces: Map<Pair<Int, Int>, Set<Pair<Int, Int>>>
    val surfacePieces: Map<Pair<Int, Int>, Set<Pair<Int, Int>>>

    init {
        val radius = job.radiusChunks * 16
        val lowres = if (job.source == TerrainFillSource.DETAILED_3D) runCatching { blueMap.layout(job.map) }.getOrNull() else blueMap.layout(job.map)
        flat = lowres?.let {
            val rendered = discoverSurfaceTiles(blueMap, job.map, it, job.centre.minBlockX + 8, job.centre.minBlockZ + 8, radius) { job.cancelled }.tiles
            Flat(it, rendered, FlatBefore(job, blueMap, it.tileSize, rendered))
        }
        val radius3d = HybridCore.within(job.source, radius) / 16
        hiresPieces = if (detailed == null) emptyMap() else {
            buildHiresPieces(detailed.layout, flat?.layout, flat?.rendered, job.centre, radius3d)
                .associateWith { pieceHiresTiles(it, detailed.layout, job.centre, radius3d).toSet() }
        }
        val fromFlat = when (job.source) {
            TerrainFillSource.SURFACE -> true
            TerrainFillSource.DETAILED_3D -> false
            TerrainFillSource.HYBRID -> HybridCore.hasMore(radius)
        }
        surfacePieces = if (flat == null || !fromFlat) emptyMap() else {
            fun past3d(at: Int, centre: Int) = abs(at * BATCH + BATCH / 2 - centre) > radius3d
            flatTiles(
                job,
                buildPiecesFromTiles(flat.rendered, flat.layout.tileSize, job.centre, job.radiusChunks)
                    .filter { (x, z) -> detailed == null || past3d(x, job.centre.x()) || past3d(z, job.centre.z()) },
            )
        }
    }

    /** [pieces], each with the flat tiles it needs. */
    fun flatTiles(job: FillJob, pieces: Collection<Pair<Int, Int>>): Map<Pair<Int, Int>, Set<Pair<Int, Int>>> = if (flat == null) emptyMap() else
        pieces.associateWith { pieceSurfaceTiles(it, flat.layout.tileSize, flat.rendered, job.centre, job.radiusChunks).toSet() }
}
