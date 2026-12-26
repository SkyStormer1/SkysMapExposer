package com.skystormer.skysmapexposer.sharing.journeymap

import com.skystormer.skysmapexposer.multiplyColour
import com.skystormer.skysmapexposer.overColour
import com.skystormer.skysmapexposer.shadeColour
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapGroundUnder
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.REGION
import journeymap.client.model.block.BlockFlag
import journeymap.client.model.block.BlockMD
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.CropBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import kotlin.math.roundToInt

/**
 * A shared map file's region ([SharedTerrain]) as JourneyMap's day map would show it, so it sits in
 * JourneyMap's map looking like the rest: each column's top block in JourneyMap's own colour for it
 * ([BlockMD]), tinted by its biome where JourneyMap tints that block (grass, foliage, water), lit by
 * the slope to its north as JourneyMap shades the surface, with water and other see-through layers
 * laid over the ground beneath, deeper water darker. Under a plant JourneyMap leaves off, the ground
 * it stands on ([Ground]).
 *
 * The file keeps every block as Xaero records it (block, height, biome, light, layers over it), so
 * the picture is made from those, not copied from another map's colours.
 */
internal object JourneyMapShared {

    /** [region]'s picture, `REGION` square ARGB, see-through where the file has nothing. Off the client thread. */
    fun picture(region: SharedTerrain.Region): IntArray {
        val out = IntArray(REGION * REGION)
        val biomes = HashMap<ResourceKey<Biome>, Biome?>()
        val registry = Minecraft.getInstance().level?.registryAccess()?.lookupOrThrow(Registries.BIOME)
        fun biome(key: ResourceKey<Biome>?): Biome? = key?.let { k -> biomes.getOrPut(k) { registry?.getValue(k) } }
        val grounds = Array(32 * 32) { index -> region.chunks[index]?.let(::Ground) }
        fun heightAt(px: Int, pz: Int): Int? {
            if (px !in 0 until REGION || pz !in 0 until REGION) return null
            return grounds[(pz shr 4) * 32 + (px shr 4)]?.height((px and 15) * 16 + (pz and 15))
        }
        for (chunkIndex in 0 until 32 * 32) {
            val chunk = region.chunks[chunkIndex] ?: continue
            val under = grounds[chunkIndex] ?: continue
            val chunkX = chunkIndex and 31
            val chunkZ = chunkIndex shr 5
            for (x in 0 until 16) for (z in 0 until 16) {
                val i = x * 16 + z
                val px = chunkX * 16 + x
                val pz = chunkZ * 16 + z
                val state = under.state(i) ?: continue
                val biome = biome(chunk.biome[i])
                val ground = colourOf(state, biome)
                // A floor JourneyMap leaves off (an underwater plant, say) still has the water over it.
                if (ground == null && chunk.overlays[i].isNullOrEmpty()) continue
                var colour = ground ?: 0
                // The slope to the north and west, as JourneyMap's surface is shaded.
                val height = under.height(i)
                val north = heightAt(px, pz - 1) ?: height
                val west = heightAt(px - 1, pz) ?: height
                colour = shadeColour(colour, 1f + ((height - north) + (height - west)).coerceIn(-6, 6) * SLOPE) and 0xFFFFFF
                chunk.overlays[i]?.let { layers ->
                    val depth = (chunk.top[i] - chunk.height[i]).coerceAtLeast(1)
                    // Ground that is a plant (kelp, seagrass) reaches up near the surface: the water over it at its thickest.
                    val plantBelow = BlockMD.get(state).hasFlag(BlockFlag.Plant)
                    for (layer in layers) {
                        val md = BlockMD.get(layer.state)
                        // Kelp and seagrass stand in the water as layers of their own; JourneyMap shows the water.
                        if (md.hasFlag(BlockFlag.Plant)) continue
                        val over = colourOf(layer.state, biome) ?: continue
                        val alpha = when {
                            ground == null -> 1f
                            !md.isWater -> md.alpha.coerceIn(0.2f, 1f)
                            plantBelow -> WATER_MAX
                            else -> (WATER_ALPHA + depth * WATER_DEPTH).coerceAtMost(WATER_MAX)
                        }
                        colour = overColour(colour, over, (alpha * 255).roundToInt())
                    }
                }
                out[pz * REGION + px] = colour or OPAQUE
            }
        }
        return out
    }

    /**
     * What JourneyMap's day map shows of each column of [chunk] (`x * 16 + z`). Most plants it leaves off and shows what
     * they stand on, which a file from Xaero's map does not have: farmland under crops, else the nearest open ground of the
     * chunk, or grass if it has none. Where the block under is known (a download's), that.
     */
    private class Ground(private val chunk: SharedTerrain.SharedChunk) {
        private val under = arrayOfNulls<BlockState>(256)

        init {
            val plants = (0 until 256).filter { i -> chunk.overlays[i].isNullOrEmpty() && chunk.state[i]?.let { !it.isAir && BlockMD.get(it).isIgnore } == true }
            if (plants.isNotEmpty()) {
                val open = (0 until 256).filter { i -> chunk.overlays[i].isNullOrEmpty() && chunk.state[i]?.let(::isOpen) == true }
                for (i in plants) under[i] = chunk.bed[i] ?: when {
                    chunk.state[i]?.block is CropBlock -> Blocks.FARMLAND.defaultBlockState()
                    else -> JourneyMapGroundUnder.nearest(open, i)?.let { chunk.state[it] } ?: Blocks.GRASS_BLOCK.defaultBlockState()
                }
            }
        }

        fun state(i: Int): BlockState? = under[i] ?: chunk.state[i]

        fun height(i: Int): Int = chunk.height[i] - when {
            under[i] == null -> 0
            chunk.bed[i] != null -> chunk.bedBelow[i].toInt()
            chunk.state[i]?.getOptionalValue(BlockStateProperties.DOUBLE_BLOCK_HALF)?.orElse(null) == DoubleBlockHalf.UPPER -> 2
            else -> 1
        }

        /** Whether a plant may stand on [state], as far as the map can tell: not a tree, water or another plant. */
        private fun isOpen(state: BlockState) =
            !state.isAir && !BlockMD.get(state).isIgnore && !state.`is`(BlockTags.LEAVES) && !state.`is`(BlockTags.LOGS) && state.fluidState.isEmpty
    }

    /** [state]'s colour in JourneyMap before any biome tint, 0xRRGGBB; 0 for one it leaves off the map. */
    fun baseColour(state: BlockState): Int {
        if (state.isAir) return 0
        val md = BlockMD.get(state)
        if (md.isIgnore) return 0
        // JourneyMap works out a block's colour from its texture the first time it maps one; one it
        // has not met yet has none, and takes the game's own map colour for it instead.
        return (if (md.hasColor()) md.textureColor else 0).and(0xFFFFFF).takeIf { it != 0 }
            ?: state.block.defaultMapColor().col
    }

    /** [state]'s colour in JourneyMap, tinted by [biome] where JourneyMap tints it; null for a block it leaves off the map. */
    private fun colourOf(state: BlockState, biome: Biome?): Int? {
        val texture = baseColour(state).takeIf { it != 0 } ?: return null
        val md = BlockMD.get(state)
        val tint = when {
            md.isWater -> biome?.waterColor ?: DEFAULT_WATER
            md.isGrass -> biome?.getGrassColor(0.0, 0.0) ?: DEFAULT_GRASS
            md.isFoliage -> biome?.foliageColor ?: DEFAULT_FOLIAGE
            else -> return texture
        }
        return multiplyColour(texture, tint and 0xFFFFFF)
    }

    private const val OPAQUE = 0xFF000000.toInt()
    private const val SLOPE = 0.07f
    private const val WATER_ALPHA = 0.55f
    private const val WATER_DEPTH = 0.04f
    private const val WATER_MAX = 0.9f

    /** The plains' colours, for a column whose biome the game does not know. */
    private const val DEFAULT_GRASS = 0x91BD59
    private const val DEFAULT_FOLIAGE = 0x77AB2F
    private const val DEFAULT_WATER = 0x3F76E4
}
