package com.skystormer.skysmapexposer.biomes.journeymap

import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.REGION
import java.nio.file.Path

/**
 * JourneyMap's biomes, a [Grid] for each region ([Area]): made from its chunk cache and the biomes kept beside it
 * ([JourneyMapImportedBiomes]), and saved so a region need not be read again. Xaero keeps the biome of each pixel in
 * its map, so nothing like it is needed there. Which are read when, and drawing them, is [JourneyMapBiomes]'s.
 */
internal object JourneyMapBiomeGrids {

    /**
     * An area's [biomes], one cell per 4 blocks, as the overlay's guesses and shared map files keep
     * them ([BiomeGrids]); on the surface, the height of each cell's middle column ([NO_HEIGHT] where
     * unknown); and when JourneyMap last wrote the cache file they were read from. Coarse ([coarse])
     * as its biomes are, for regions drawn only zoomed far out.
     */
    internal class Grid(val biomes: BiomeGrids.Grid, val heights: ShortArray?, val fileTime: Long) {
        /** The files' part of [fileTime] ([fileStamp]) and when the guesses in it were made, set as it is read. */
        var filePart = 0L
        var guessedAt = 0L

        val shift: Int get() = biomes.shift

        /** The height at cell ([cellX], [cellZ]), or null where unknown. */
        fun height(cellX: Int, cellZ: Int): Int? =
            heights?.get((cellZ shr shift) * (CELLS shr shift) + (cellX shr shift))?.toInt()?.takeIf { it != NO_HEIGHT.toInt() }

        /** This grid with a cell per 16 blocks, each its middle fine cell ([BiomeGrids.coarseCells]): a sixteenth of the memory. */
        fun coarse(): Grid {
            if (shift == COARSE) return this
            return Grid(biomes.coarse(), heights?.let(BiomeGrids::coarseCells), fileTime).also {
                it.filePart = filePart
                it.guessedAt = guessedAt
            }
        }

        /** Whether every cell has a biome, worked out once: asked of every region on screen twice a second. */
        val complete: Boolean by lazy(LazyThreadSafetyMode.NONE) { biomes.complete }
    }

    internal fun gridOf(chunks: Array<JourneyMapChunkCache.Chunk?>, layer: Int?, fileTime: Long): Grid {
        val heights = if (layer == null) ShortArray(CELLS * CELLS) { NO_HEIGHT } else null
        val y = sliceY(layer)
        // Each cell read at its middle block, and on the surface that column's height kept beside it.
        val biomes = BiomeGrids.merged(null, overKept = false) { x, z ->
            val chunk = chunks[(z shr 4) * CHUNKS + (x shr 4)] ?: return@merged null
            chunk.biomeAt(x and 15, z and 15, y)?.also {
                chunk.surface?.let { surface -> heights?.set(cellIndex(x shr 2, z shr 2), (surface[(x and 15) + (z and 15) * 16] - 1).toShort()) }
            }
        }
        return Grid(biomes ?: BiomeGrids.blank(), heights, fileTime)
    }

    /** [grid] with a shared map file's (or the overlay's) biomes where JourneyMap knows none. */
    internal fun withImported(grid: Grid, imported: BiomeGrids.Grid): Grid =
        if (imported.isEmpty) grid else BiomeGrids.merged(grid.biomes, overKept = false) { x, z -> imported.atBlock(x, z) }?.let { Grid(it, grid.heights, grid.fileTime) } ?: grid

    /** Where [area]'s grid is kept between games, in this mod's folder for the server; null outside one. Client thread. */
    internal fun saved(area: Area): Path? = Session.folderHere()?.resolve("journeymap-biome-grids")?.resolve(SafeFiles.name(Session.keyHere(area.dimension)))
        ?.resolve(area.layer?.let { "cave$it" } ?: "surface")?.resolve("${area.x},${area.z}.grid")

    /**
     * The grid kept in [file], if it was read from JourneyMap's files as they are now ([fileTime]);
     * else null. "SMEG", format 2, then deflated: the file time, the biomes as [BiomeGrids] keeps them
     * ([BiomeGrids.writeBody]), and on the surface each cell's height. Format 1 files are read again
     * from JourneyMap's.
     */
    internal fun loadSaved(file: Path?, fileTime: Long): Grid? {
        if (file == null) return null
        return try {
            BiomeGrids.readFramed(file, SAVED_MAGIC, SAVED_FORMAT) { input ->
                if (input.readLong() != fileTime) return@readFramed null
                val biomes = BiomeGrids.readBody(input) ?: return@readFramed null
                val heights = if (input.readBoolean()) ShortArray(CELLS * CELLS) { input.readShort() } else null
                Grid(biomes, heights, fileTime)
            }
        } catch (e: Exception) {
            null
        }
    }

    internal fun save(file: Path, grid: Grid) {
        try {
            BiomeGrids.writeFramed(file, SAVED_MAGIC, SAVED_FORMAT) { out ->
                out.writeLong(grid.fileTime)
                BiomeGrids.writeBody(out, grid.biomes)
                out.writeBoolean(grid.heights != null)
                grid.heights?.forEach { out.writeShort(it.toInt()) }
            }
        } catch (e: Exception) {
            Log.warn("Could not keep the biomes of {}: {}", file.fileName, e.toString())
        }
    }

    internal fun cacheFile(folder: Path, area: Area): Path = JourneyMapChunkCache.file(folder, area.x, area.z)

    /** When JourneyMap last wrote [area]'s cache file, or 0 if it has none. */
    internal fun fileTime(folder: Path, area: Area): Long = BiomeGrids.fileTime(cacheFile(folder, area))

    /** The height a cave slice is read at: its middle. */
    internal fun sliceY(layer: Int?): Int? = layer?.let { it * 16 + 8 }

    internal fun cellIndex(x: Int, z: Int) = z * CELLS + x

    /** A region of a dimension, at the surface ([layer] null) or a cave slice. */
    internal data class Area(val dimension: String, val x: Int, val z: Int, val layer: Int?)

    /** A coarse grid's cell is this many fine ones across, as a shift: 16 blocks. */
    internal const val COARSE = BiomeGrids.COARSE
    internal const val NO_HEIGHT: Short = Short.MIN_VALUE
    /** The height a block of unknown height is taken at, for the game's jitter. */
    internal const val SEA_LEVEL = 63
    internal const val SAVED_MAGIC = 0x534D4547
    internal const val SAVED_FORMAT = 2
    internal const val CELLS = REGION / 4
    internal const val CHUNKS = REGION / 16
}
