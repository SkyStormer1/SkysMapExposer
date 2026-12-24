package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.download.BlockGuesser
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory

/** Makes what turns BlueMap's tiles into chunks of one dimension, for a fill and for live sync. [standingBiome] is used where no biome can be told. */
internal class ChunkMakers(
    private val dimension: String,
    private val factory: PalettedContainerFactory,
    private val registries: RegistryAccess,
    private val standingBiome: Holder<Biome>,
    private val minY: Int,
    private val height: Int,
) {
    /** Nothing but air. Voxy gets it where there is no ground any more. */
    val emptySection by lazy { LevelChunkSection(factory.createForBlockStates(), factory.createForBiomes()) }

    private val biomes by lazy { BiomePicker.build(registries, dimension, standingBiome) }

    /** For 3D tiles. Each thread needs its own, as each keeps its own working space. */
    fun rebuilder(blocks: TextureBlocks) = ChunkRebuilder(blocks, biomes, factory, minY, height, filterDeepCaves = true)

    /** For flat tiles, [tileSize] blocks a side. */
    fun surfaceBuilder(colours: (BlockState) -> Int, guide: BiomeGuide?, tileSize: Int) =
        SurfaceChunkBuilder(BlockGuesser(registries, dimension, colours), guide, factory, registries, tileSize, minY, height, standingBiome)

    companion object {
        /** What guesses the biomes of flat tiles in [dimension], or null if that is switched off or cannot be done there. */
        fun guideFor(dimension: String): BiomeGuide? = if (Config.guessBiomes) BiomeGuide.forDimension(dimension) else null
    }
}
