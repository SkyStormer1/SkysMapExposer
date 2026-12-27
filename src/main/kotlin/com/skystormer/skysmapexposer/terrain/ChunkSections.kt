package com.skystormer.skysmapexposer.terrain

import net.minecraft.core.Holder
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.PalettedContainerFactory

/** Ground with dirt under it, where only its top is known. */
internal val DIRT_TOPS: Set<Block> = setOf(
    Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM, Blocks.DIRT_PATH, Blocks.FARMLAND, Blocks.SNOW, Blocks.MOSS_CARPET, Blocks.ROOTED_DIRT,
)

/**
 * All sections of a chunk with these [blocks] ([DrawnGround.cell], from its lowest block up; null is air). Only the sections
 * [occupied] have any. [biomes] has one for each 4 × 4 columns (z * 4 + x); where unknown it is the chunk's most common, or
 * [otherwise] if none is known.
 */
internal fun sectionsOf(
    factory: PalettedContainerFactory, blocks: Array<BlockState?>, occupied: IntRange, biomes: Array<Holder<Biome>?>, otherwise: Holder<Biome>,
): Array<LevelChunkSection> {
    val main = biomes.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: otherwise
    return Array(blocks.size / SECTION_BLOCKS) { s ->
        val states = if (s in occupied) blocksOf(factory) { blocks[s * SECTION_BLOCKS + it] } else factory.createForBlockStates()
        val biomeStates = factory.createForBiomes().also { fillBiomes(it, biomes, main) }
        LevelChunkSection(states, biomeStates).also { if (s in occupied) it.recalcBlockCounts() }
    }
}

/** The blocks of one section: [at] gives each by its place in it ([DrawnGround.cell]), or null for air. */
internal inline fun blocksOf(factory: PalettedContainerFactory, at: (Int) -> BlockState?): PalettedContainer<BlockState> {
    val states = factory.createForBlockStates()
    for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
        states.getAndSetUnchecked(x, y, z, at(DrawnGround.cell(x, y, z)) ?: continue)
    }
    return states
}

/**
 * Changes a block of a section that was copied, to be followed by [LevelChunkSection.recalcBlockCounts] once all are. Not with
 * its `setBlockState`: Lithium keeps data beside a section that a copy does not have, and throws there.
 */
internal fun LevelChunkSection.setInCopy(x: Int, y: Int, z: Int, state: BlockState) {
    states.getAndSetUnchecked(x, y, z, state)
}

/** Puts the biome of each 4 × 4 cell of columns ([cells], z * 4 + x; [fallback] where unknown) into a section, at every height. */
private fun fillBiomes(into: PalettedContainer<Holder<Biome>>, cells: Array<Holder<Biome>?>, fallback: Holder<Biome>) {
    for (cell in 0 until 16) {
        val biome = cells[cell] ?: fallback
        val x = cell and 3
        val z = cell shr 2
        //? if >=26.4 {
        /*// 26.4 keeps a biome per block.
        into.fillUnchecked(x * 4, 0, z * 4, x * 4 + 3, 15, z * 4 + 3, biome)
        *///?} else {
        for (y in 0 until 4) into.getAndSetUnchecked(x, y, z, biome)
        //?}
    }
}

private const val SECTION_BLOCKS = 16 * 16 * 16
