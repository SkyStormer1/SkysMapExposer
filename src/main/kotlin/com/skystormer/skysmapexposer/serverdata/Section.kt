package com.skystormer.skysmapexposer.serverdata

import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection

/**
 * One 16-block-high piece of a chunk, at section height [y]. [unknownBiomes] marks the places whose biome this version of the
 * game does not have, one bit for every 4 x 4 x 4 blocks. [blocks] has plains there, because the game needs some biome.
 */
class Section @JvmOverloads constructor(
    val y: Int, val blocks: LevelChunkSection, val blockLight: DataLayer?, val skyLight: DataLayer?, val unknownBiomes: Long = 0L,
) {
    fun isUnknownBiome(x: Int, y: Int, z: Int): Boolean = unknownBiomes ushr (((y shr 2) shl 4) or ((z shr 2) shl 2) or (x shr 2)) and 1L != 0L
}
