package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.isWaterBlock
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory

/**
 * Makes the chunks this mod puts in JourneyMap's chunk cache ([JourneyMapCacheWrites]), between the
 * build heights [minBuild] and [maxBuild]: from downloaded or shared columns, from one of its own as
 * it is in the cache already, or from both. [topOf] says what a column's top block is for a topo map.
 */
internal class JourneyMapCacheChunkBuilder(
    registries: RegistryAccess, private val minBuild: Int, private val maxBuild: Int, private val topOf: (BlockState?) -> JourneyMapGroundUnder.Top,
) {
    /** A chunk's sections and their block light from the bottom, and the height just above each column (`x + z * 16`; [minBuild] for an empty one). */
    class Built(val sections: Array<LevelChunkSection>, val surface: IntArray, val light: Array<DataLayer?>)

    private val factory = PalettedContainerFactory.create(registries)
    private val biomes = registries.lookupOrThrow(Registries.BIOME)
    private val holders = HashMap<ResourceKey<Biome>, Holder<Biome>?>()

    /**
     * The columns of [added] that [keep] (`x * 16 + z`) allows over those of [base], one of this
     * mod's own chunks, whose other columns stay just as they are, every block of them. Null if
     * there are none at all, unless [evenIfEmpty].
     *
     * Under each added column's top is what BlueMap has there (its bed), else dirt under a plant. The
     * topo map looks past a treetop for the ground, so under one is dirt at the ground's height
     * ([JourneyMapGroundUnder]), not a bed; but [forDayMap], which looks no further than just below the leaves, the bed.
     */
    fun build(
        base: JourneyMapChunkCache.Chunk?, added: SharedTerrain.SharedChunk?, keep: (Int) -> Boolean, evenIfEmpty: Boolean = false, forDayMap: Boolean = false,
    ): Built? {
        val count = (maxBuild - minBuild) shr 4
        val minSection = minBuild shr 4
        val biomeLayers = Array(count) { factory.createForBiomes() }
        val sections = Array(count) { LevelChunkSection(factory.createForBlockStates(), biomeLayers[it]) }
        val light = arrayOfNulls<DataLayer>(count)
        val surface = IntArray(256) { minBuild }
        val cellBiome = arrayOfNulls<ResourceKey<Biome>>(16)
        var any = false
        fun set(x: Int, y: Int, z: Int, state: BlockState) {
            if (y < minBuild || y >= maxBuild) return
            sections[(y shr 4) - minSection].setBlockState(x, y and 15, z, state, false)
        }
        fun light(x: Int, y: Int, z: Int, level: Int) {
            if (level <= 0 || y >= maxBuild) return
            (light[(y shr 4) - minSection] ?: DataLayer().also { light[(y shr 4) - minSection] = it }).set(x, y and 15, z, level)
        }

        val old = base?.takeIf { it.minBuild == minBuild && it.maxBuild == maxBuild }
        val oldSurface = old?.surface
        fun replaced(i: Int) = added?.state?.get(i) != null && keep(i)
        // First, so a cell of columns keeps the biome of those of its columns that stay.
        if (old != null && oldSurface != null) for (x in 0 until 16) for (z in 0 until 16) {
            val top = oldSurface[x + z * 16]
            if (top <= minBuild || replaced(x * 16 + z)) continue
            any = true
            surface[x + z * 16] = top
            for (section in 0 until count) {
                val from = minBuild + section * 16
                if (from >= top) break
                if (!old.hasBlocks(from)) continue
                for (y in from until minOf(from + 16, top)) old.blockAt(x, y, z).let { if (!it.isAir) set(x, y, z, it) }
            }
            if (top < maxBuild) light(x, top, z, old.lightAt(x, top, z))
            val cell = (x shr 2) * 4 + (z shr 2)
            if (cellBiome[cell] == null) cellBiome[cell] = old.biomeAt(x, z, top - 1)
        }

        if (added != null) {
            val tops = Array(256) { i -> topOf(added.state[i]) }
            fun below(i: Int) = if (added.bed[i] == null) 1 else added.bedBelow[i].toInt().coerceAtLeast(1)
            val under = JourneyMapGroundUnder.heights(tops, added.height, ::below)
            for (x in 0 until 16) for (z in 0 until 16) {
                val i = x * 16 + z
                val state = added.state[i] ?: continue
                if (!keep(i)) continue
                any = true
                val ground = added.height[i].toInt()
                set(x, ground, z, state)
                val bed = if (!forDayMap && isIce(state)) underIce(added.biome[i]) else added.bed[i]?.takeIf { forDayMap || tops[i] != JourneyMapGroundUnder.Top.TREE }
                if (bed != null) {
                    // A tall plant fills the water down to it: the bed is where JourneyMap's sea floor is.
                    val floor = ground - below(i)
                    for (y in floor + 1 until ground) set(x, y, z, state)
                    set(x, floor, z, bed)
                    // JourneyMap looks through some blocks: with nothing under them it would find the bottom of the world.
                    // The topo map looks past more, planks and all else of wood among it.
                    if (!bed.isSolidRender || !forDayMap && topOf(bed) != JourneyMapGroundUnder.Top.GROUND) set(x, floor - 1, z, Blocks.STONE.defaultBlockState())
                } else if (under[i] != JourneyMapGroundUnder.NONE) set(x, under[i], z, Blocks.DIRT.defaultBlockState())
                // Over the ground, as deep as the file has it: water from the bottom, and any other
                // layer (ice, glass, leaves) a block each at the top.
                val overlays = added.overlays[i].orEmpty()
                var top = maxOf(ground, added.top[i].toInt())
                if (top == ground && overlays.isNotEmpty()) top = ground + overlays.sumOf { if (isWaterBlock(it.state)) it.opacity.coerceAtLeast(1) else 1 }
                val solid = overlays.filterNot { isWaterBlock(it.state) }
                val water = overlays.firstOrNull { isWaterBlock(it.state) }
                var y = ground + 1
                val waterTop = top - solid.size
                if (water != null) while (y <= waterTop) set(x, y++, z, water.state)
                for (layer in solid) set(x, y++, z, layer.state)
                val highest = maxOf(ground, y - 1)
                surface[x + z * 16] = (highest + 1).coerceIn(minBuild, maxBuild)
                light(x, highest + 1, z, added.light[i].toInt() and 15)
                val cell = (x shr 2) * 4 + (z shr 2)
                if (cellBiome[cell] == null) cellBiome[cell] = added.biome[i]
            }
        }
        if (!any && !evenIfEmpty) return null
        // Each 4 × 4 cell of columns gets the biome of the first column of it known, at every height.
        for (cell in 0 until 16) {
            val biome = cellBiome[cell]?.let(::holder) ?: continue
            //? if >=26.4 {
            /*// 26.4 keeps a biome per block: the cell's 4 × 4 columns, every height of each section.
            val bx = (cell shr 2) * 4
            val bz = (cell and 3) * 4
            for (layer in biomeLayers) layer.fillUnchecked(bx, 0, bz, bx + 3, 15, bz + 3, biome)
            *///?} else {
            for (layer in biomeLayers) for (by in 0 until 4) layer.set(cell shr 2, by, cell and 3, biome)
            //?}
        }
        return Built(sections, surface, light)
    }

    /** JourneyMap looks through any of these for what is under it, and with nothing there leaves its biome map empty. */
    private fun isIce(state: BlockState) = state.block.let { it == Blocks.ICE || it == Blocks.PACKED_ICE || it == Blocks.BLUE_ICE || it == Blocks.FROSTED_ICE }

    /** What ice in [biome] lies on: water, which gives it the water's colour on the biome map as where you have been, or the ground. */
    private fun underIce(biome: ResourceKey<Biome>?): BlockState =
        (if (biome?.identifier()?.path.orEmpty().let { "ocean" in it || "river" in it }) Blocks.WATER else Blocks.STONE).defaultBlockState()

    private fun holder(key: ResourceKey<Biome>): Holder<Biome>? = holders.getOrPut(key) { biomes.get(key).orElse(null) }
}
