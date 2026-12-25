package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.download.MapLayers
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
import net.minecraft.world.level.material.PushReaction
import java.util.concurrent.ConcurrentHashMap

/**
 * What a map shows of a real chunk, seen from above: for each of its 256 columns the top block, its height, its light, its
 * biome, and what it is seen through (water, ice, glass). It comes out in the form of a shared map file, which both
 * maps already know how to take in.
 *
 * Which block counts as the top one follows what Xaero's World Map does as you walk through a chunk. Worked out by LOD
 * Server Support (`XaeroTileExtractor`, see THIRD-PARTY-NOTICES), and shortened here.
 *
 * On a cave layer it is the floor under a ceiling instead. Xaero goes down from the layer's height, past the rock it starts
 * in, and takes the first ground after some air, lava or water. It gives up some blocks further down, and the map is black there.
 */
internal object SurfaceColumns {

    /** Xaero keeps no more layers than this over a block. */
    private const val MAX_OVERLAYS = 10

    /** How far under a plant or a carpet the block it stands on is looked for. */
    private const val MAX_DOWN = 16

    private val AIR = Blocks.AIR.defaultBlockState()

    /**
     * The chunk of [sections], every one from the bottom up, as [drawn] shows it, or null for the surface. Null if it is
     * nothing but air. Any thread.
     */
    fun of(sections: Array<Section>, drawn: MapLayers.Drawn? = null): SharedChunk? {
        val highest = sections.indexOfLast { !it.blocks.hasOnlyAir() }
        if (highest < 0) return null
        val column = Column(sections)
        val chunk = SharedChunk()
        val cave = drawn?.takeIf { it.layer != MapLayers.SURFACE }?.let { Cave(it, sections, highest * 16 + 15) }
        for (x in 0 until 16) for (z in 0 until 16) column.scan(x, z, highest * 16 + 15, chunk, cave)
        return chunk
    }

    /** Where to look on a cave layer, in heights that count from the bottom of the world. [highest] is the top of the highest section with blocks. */
    private class Cave(private val drawn: MapLayers.Drawn, sections: Array<Section>, private val highest: Int) {
        private val bottom = sections[0].y * 16
        private val top = sections.size * 16 - 1

        /** Xaero's "Full" cave mode: all caves on one layer, from the surface down. */
        val full = drawn.start == Int.MIN_VALUE

        /** Whether the dimension has sky light. It counts for the light on a cave map. */
        val hasSky = sections.any { it.skyLight != null }
        val low = if (full) 0 else (drawn.start + 1 - drawn.depth - bottom).coerceIn(0, top)

        /** The height to start at in a column with its top block at [surface], -1 for none. */
        fun from(surface: Int): Int = when {
            !full -> minOf(drawn.start - bottom, top)
            drawn.ignoresHeightmaps || surface < 0 -> highest
            else -> surface
        }

        /** Whether it starts over the top block of the column, where Xaero takes full daylight. */
        fun isOpen(surface: Int): Boolean = !full && !drawn.ignoresHeightmaps && from(surface) >= surface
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

        private fun skyLight(x: Int, h: Int, z: Int): Byte = (sections.getOrNull(h shr 4)?.skyLight?.get(x, h and 15, z) ?: 0).toByte()

        fun scan(x: Int, z: Int, from: Int, into: SharedChunk, cave: Cave?) {
            val i = x * 16 + z
            val layers = ArrayList<Layer>(1)
            var top = -1
            var floor = -1
            var h = from
            val low = cave?.low ?: 0
            var surface = -1
            if (cave != null) {
                surface = from
                while (surface >= 0 && block(x, surface, z).isAir) surface--
                h = cave.from(surface)
            }
            // On a cave layer nothing counts until there was some room above it, and in the "Full" mode not until it was under the ground.
            var underAir = cave == null || cave.full
            var findGround = cave?.full == true
            while (h >= low && floor < 0) {
                val state = block(x, h, z)
                val fluid = state.fluidState
                // Water that shares its block with a plant is looked at first, and then the plant.
                val liquid = if (fluid.isEmpty) null else fluid.createLegacyBlock()
                val parts = if (liquid == null || liquid.block == state.block) listOf(liquid ?: state) else listOf(liquid, state)
                for (part in parts) {
                    if (part.block is AirBlock) underAir = true
                    if (cave != null && part === liquid) {
                        if (findGround) continue
                        underAir = true
                    } else if (!underAir) continue
                    else if (findGround) {
                        if (isGround(part)) {
                            underAir = false
                            findGround = false
                        }
                        continue
                    }
                    if (part.block is AirBlock || isInvisible(part)) continue
                    val through = isWaterBlock(part) || part.block is HalfTransparentBlock
                    if (!through && !hasColour(part)) continue
                    if (top < 0) top = h
                    if (!through) {
                        floor = h
                        break
                    }
                    if (layers.lastOrNull()?.state?.block != part.block && layers.size < MAX_OVERLAYS) layers += Layer(part, if (layers.isEmpty()) caveLight(x, h + 1, z, cave, surface) else light(x, h + 1, z))
                    layers.last().opacity += part.lightDampening
                }
                h--
            }
            val state = if (floor < 0) AIR else block(x, floor, z)
            into.state[i] = state
            into.height[i] = (bottom + maxOf(floor, 0)).toShort()
            into.top[i] = (bottom + maxOf(top, low)).toShort()
            into.biome[i] = if (top < 0 && cave == null) null else biome(x, maxOf(top, low), z)
            into.light[i] = if (floor < 0) 0 else if (layers.isEmpty()) caveLight(x, floor + 1, z, cave, surface) else light(x, floor + 1, z)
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

        /** Block light, and on a cave layer sky light too where that is brighter. */
        private fun caveLight(x: Int, h: Int, z: Int, cave: Cave?, surface: Int): Byte {
            val light = light(x, h, z)
            if (cave == null || !cave.hasSky || light >= 15) return light
            return maxOf(light, if (cave.isOpen(surface)) 15 else skyLight(x, h, z))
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

    /** What Xaero's "Full" cave mode takes for the ground the caves are under. */
    private fun isGround(state: BlockState): Boolean {
        //? if >=26.3 {
        val breaks = state.pistonPushReaction == PushReaction.POPPED
        //?} else {
        /*val breaks = state.pistonPushReaction == PushReaction.DESTROY
        *///?}
        return !state.isAir && !state.ignitedByLava() && !state.canBeReplaced() && !breaks && !isWaterBlock(state) && state.block !is HalfTransparentBlock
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
