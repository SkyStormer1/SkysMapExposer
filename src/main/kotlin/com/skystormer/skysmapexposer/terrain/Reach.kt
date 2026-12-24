package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.bluemap.BlueMap
import kotlin.math.abs

/** The square [blocks] to each side of block ([x], [z]) that a fill or live sync works in; everything with 0. */
internal class Reach(private val x: Int, private val z: Int, private val blocks: Int) {
    private val minX get() = if (blocks == 0) Int.MIN_VALUE else x - blocks
    private val maxX get() = if (blocks == 0) Int.MAX_VALUE else x + blocks
    private val minZ get() = if (blocks == 0) Int.MIN_VALUE else z - blocks
    private val maxZ get() = if (blocks == 0) Int.MAX_VALUE else z + blocks

    /** Whether any of the [size] blocks a side from ([fromX], [fromZ]) on are in it. */
    fun overlaps(fromX: Int, fromZ: Int, size: Int): Boolean = fromX + size - 1 >= minX && fromX <= maxX && fromZ + size - 1 >= minZ && fromZ <= maxZ

    /** The 3D tiles over the parts of [flat] tiles, [flatSize] blocks a side, that are in it. */
    fun hiresUnder(flat: Set<Pair<Int, Int>>, flatSize: Int, hires: BlueMap.HiresLayout): Set<Pair<Int, Int>> {
        val under = HashSet<Pair<Int, Int>>()
        for ((tx, tz) in flat) {
            if (!overlaps(tx * flatSize, tz * flatSize, flatSize)) continue
            under += hires.tilesOver(
                maxOf(tx * flatSize, minX), maxOf(tz * flatSize, minZ), minOf((tx + 1) * flatSize - 1, maxX), minOf((tz + 1) * flatSize - 1, maxZ),
            )
        }
        return under
    }

    companion object {
        /** Around the middle of a chunk. */
        fun aroundChunk(chunkX: Int, chunkZ: Int, blocks: Int) = Reach(chunkX * 16 + 8, chunkZ * 16 + 8, blocks)
    }
}

/** What [Config.TerrainFillSource.HYBRID] makes from 3D tiles: only ground near you, and no more than so much of it. Flat tiles do the rest. */
internal object HybridCore {
    /** How far from the middle it goes at most, in blocks. */
    const val BLOCKS = 5_000

    /** How many chunks of it there may be. */
    const val MOST_CHUNKS = 400_000

    /** How far 3D ground goes where all goes [blocks] far; 0 is no limit. */
    fun within(blocks: Int): Int = if (blocks == 0) BLOCKS else minOf(blocks, BLOCKS)

    /** The same for what is made from [source]. */
    fun within(source: Config.TerrainFillSource, blocks: Int): Int = if (source == Config.TerrainFillSource.HYBRID) within(blocks) else blocks

    /** Whether anything [blocks] far is past it. */
    fun hasMore(blocks: Int): Boolean = blocks == 0 || blocks > BLOCKS

    /** Whether block ([x], [z]) is past it, from the middle ([centreX], [centreZ]). */
    fun isPast(x: Int, z: Int, centreX: Int, centreZ: Int): Boolean = abs(x - centreX) > BLOCKS || abs(z - centreZ) > BLOCKS

    /** Whether the middle of flat tile ([tx], [tz]) is. */
    fun isTilePast(tx: Int, tz: Int, size: Int, centreX: Int, centreZ: Int): Boolean = isPast(tx * size + size / 2, tz * size + size / 2, centreX, centreZ)

    /** Whether [index] has as much of it in [dimension] as there may be. Never for another [source]. */
    fun isFull(source: Config.TerrainFillSource, index: VoxySyncIndex, dimension: String): Boolean =
        source == Config.TerrainFillSource.HYBRID && index.countHires3d(dimension) >= MOST_CHUNKS
}
