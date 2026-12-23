package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.isWaterBlock
import com.skystormer.skysmapexposer.sharing.SharedTerrain.SharedChunk
import com.skystormer.skysmapexposer.sharing.SharedTerrain.SharedOverlay
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.AirBlock
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DoublePlantBlock
import net.minecraft.world.level.block.FlowerBlock
import net.minecraft.world.level.block.HalfTransparentBlock
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.PitcherCropBlock
import net.minecraft.world.level.block.RenderShape
import net.minecraft.world.level.block.TallFlowerBlock
import net.minecraft.world.level.block.state.BlockState
import java.util.concurrent.ConcurrentHashMap

/**
 * What a map shows of a real chunk, seen from above: for each of its 256 columns the top block, its height, its light, its
 * biome, and what it is seen through (water, ice, glass). It comes out in the form of a shared map file, which both
 * maps already know how to take in.
 *
 * Which block counts as the top one follows what Xaero's World Map does as you walk through a chunk. Worked out by LOD
 * Server Support (`XaeroTileExtractor`, see THIRD-PARTY-NOTICES), and shortened here.
 */
internal object SurfaceColumns {

    /** Xaero keeps no more layers than this over a block. */
    private const val MAX_OVERLAYS = 10

    /** How far under a plant or a carpet the block it stands on is looked for. */
    private const val MAX_DOWN = 16

    private val AIR = Blocks.AIR.defaultBlockState()

    /** The chunk of [sections], every one from the bottom up. Null if it is nothing but air. Any thread. */
    fun of(sections: Array<Section>): SharedChunk? {
        val highest = sections.indexOfLast { !it.blocks.hasOnlyAir() }
        if (highest < 0) return null
        val column = Column(sections)
        val chunk = SharedChunk()
        for (x in 0 until 16) for (z in 0 until 16) column.scan(x, z, highest * 16 + 15, chunk)
        return chunk
    }

    /** Whether [chunk] has a column whose biome is not known. A column of nothing but air has none to know. */
    fun hasUnknownBiome(chunk: SharedChunk): Boolean = (0 until 256).any { chunk.biome[it] == null && chunk.state[it]?.isAir == false }

    /** One layer that can be seen through, from its top block down. */
    private class Layer(val state: BlockState, val light: Byte) {
        var opacity = 0
    }

    /** Heights in here count from the bottom of the world. */
    private class Column(private val sections: Array<Section>) {
        private val bottom = sections[0].y * 16

        /** The water over most of a sea is the same few layers, so they are only kept once. */
        private val kept = HashMap<List<Any>, List<SharedOverlay>>()

        private fun block(x: Int, h: Int, z: Int): BlockState = if (h < 0) AIR else sections[h shr 4].blocks.getBlockState(x, h and 15, z)

        private fun light(x: Int, h: Int, z: Int): Byte = (sections.getOrNull(h shr 4)?.blockLight?.get(x, h and 15, z) ?: 0).toByte()

        fun scan(x: Int, z: Int, from: Int, into: SharedChunk) {
            val i = x * 16 + z
            val layers = ArrayList<Layer>(1)
            var top = -1
            var floor = -1
            var h = from
            while (h >= 0 && floor < 0) {
                val state = block(x, h, z)
                val fluid = state.fluidState
                // Water that shares its block with a plant is looked at first, and then the plant.
                val liquid = if (fluid.isEmpty) null else fluid.createLegacyBlock()
                val parts = if (liquid == null || liquid.block == state.block) listOf(liquid ?: state) else listOf(liquid, state)
                for (part in parts) {
                    if (part.block is AirBlock || isInvisible(part)) continue
                    val through = isWaterBlock(part) || part.block is HalfTransparentBlock
                    if (!through && !hasColour(part)) continue
                    if (top < 0) top = h
                    if (!through) {
                        floor = h
                        break
                    }
                    if (layers.lastOrNull()?.state?.block != part.block && layers.size < MAX_OVERLAYS) layers += Layer(part, light(x, h + 1, z))
                    layers.last().opacity += part.lightDampening
                }
                h--
            }
            val state = if (floor < 0) AIR else block(x, floor, z)
            into.state[i] = state
            into.height[i] = (bottom + maxOf(floor, 0)).toShort()
            into.top[i] = (bottom + maxOf(top, 0)).toShort()
            into.biome[i] = if (top < 0) null else biome(x, top, z)
            into.light[i] = if (floor < 0) 0 else light(x, floor + 1, z)
            into.glowing[i] = state.lightEmission > 0
            if (layers.isNotEmpty()) into.overlays[i] = kept.getOrPut(layers.flatMap { listOf(it.state, it.light, it.opacity) }) {
                layers.map { SharedOverlay(it.state, it.light, it.state.lightEmission > 0, it.opacity) }
            }
            if (floor > 0 && !state.isSolidRender) {
                for (down in 1..minOf(MAX_DOWN, floor)) {
                    val under = block(x, floor - down, z)
                    if (!under.isSolidRender) continue
                    into.bed[i] = under
                    into.bedBelow[i] = down.toShort()
                    break
                }
            }
        }

        private fun biome(x: Int, h: Int, z: Int): ResourceKey<Biome>? {
            val section = sections[h shr 4]
            if (section.isUnknownBiome(x, h and 15, z)) return null
            //? if >=26.4 {
            /*return section.blocks.getBiome(x, h and 15, z).unwrapKey().orElse(null)
            *///?} else {
            return section.blocks.getNoiseBiome(x shr 2, (h and 15) shr 2, z shr 2).unwrapKey().orElse(null)
            //?}
        }
    }

    /** What Xaero looks past, with its option for flowers as it comes. */
    private fun isInvisible(state: BlockState): Boolean {
        val block = state.block
        if (block !is LiquidBlock && state.renderShape == RenderShape.INVISIBLE) return true
        if (block == Blocks.TORCH || block == Blocks.SHORT_GRASS || block == Blocks.GLASS || block == Blocks.GLASS_PANE) return true
        return block is DoublePlantBlock && !isFlower(state, block)
    }

    private fun isFlower(state: BlockState, block: Block): Boolean = block is PitcherCropBlock || block is TallFlowerBlock || block is FlowerBlock ||
        try {
            state.`is`(BlockTags.FLOWERS) && !state.`is`(BlockTags.LEAVES)
        } catch (_: IllegalStateException) {
            // The game has not read its tags yet.
            false
        }

    private val colours = ConcurrentHashMap<BlockState, Boolean>()

    /** A block without a colour on the game's own map is looked past. */
    private fun hasColour(state: BlockState): Boolean = colours.getOrPut(state) {
        try {
            state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col != 0
        } catch (_: Exception) {
            // Some modded blocks need the world around them to say.
            false
        }
    }
}
