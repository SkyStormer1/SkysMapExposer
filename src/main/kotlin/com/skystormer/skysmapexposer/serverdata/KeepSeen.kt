package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.terrain.DrawnGround
import com.skystormer.skysmapexposer.terrain.setInCopy
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection

/**
 * The underground of chunks you explored. The same rules for Bobby, Voxy and Distant Horizons.
 *
 * The server sends the real chunk, but it may hide blocks. It puts the most common block around in place of ores,
 * chests or whatever its owner lists. Where you saw one of those, yours is kept. Whole sections sent as one single
 * block are kept too. A block that was mined comes as air, which is not hiding, so that change is taken.
 *
 * An example. You saw a diamond ore, and the server sends deepslate there because it hides ores:
 *
 * | You saw | The server sends | Result |
 * |---|---|---|
 * | diamond ore | deepslate, the most common block there | diamond ore: it is being hidden |
 * | diamond ore | air | air: it was mined |
 * | stone | dirt | dirt: nobody hides stone, so this is a real change |
 * | a chest at the surface | grass | grass: only blocks under the ground are ever hidden |
 *
 * Only for land you explored. Anywhere else there is nothing of yours to keep.
 */
object KeepSeen {

    /**
     * [sent] with your blocks put back where the server seems to hide them, in a world of [count] sections from
     * [minSectionY] up. [own] gives your block, by the number [DrawnGround.cell] gives. Sections that should not be
     * touched at all are missing from the result. [sent] itself is never changed: other mods may be given the same one.
     */
    fun merge(sent: List<Section>, minSectionY: Int, count: Int, own: (cell: Int) -> BlockState): List<Section> {
        // The highest block of each column. Only what is below it can be hidden.
        val tops = IntArray(256) { -1 }
        for (section in sent) {
            val s = section.y - minSectionY
            if (s !in 0 until count || section.blocks.hasOnlyAir()) continue
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                if (s * 16 + y > tops[z * 16 + x] && !section.blocks.getBlockState(x, y, z).isAir) tops[z * 16 + x] = s * 16 + y
            }
        }
        val topSection = Math.floorDiv(tops.max(), 16)
        return sent.mapNotNull { now ->
            val s = now.y - minSectionY
            if (s !in 0 until count) return@mapNotNull now
            val counts = Reference2IntOpenHashMap<BlockState>()
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) counts.addTo(now.blocks.getBlockState(x, y, z), 1)
            if (counts.size == 1 && s < topSection && hidesAll(counts.keys.first(), s, own)) return@mapNotNull null
            val filler = counts.reference2IntEntrySet().filter { !it.key.isAir }.maxByOrNull { it.intValue }?.key ?: return@mapNotNull now
            var changed: LevelChunkSection? = null
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                if (s * 16 + y >= tops[z * 16 + x] || now.blocks.getBlockState(x, y, z) !== filler) continue
                val mine = own(DrawnGround.cell(x, s * 16 + y, z))
                if (mine.isAir || mine.block == filler.block || mine.block in ORDINARY) continue
                (changed ?: now.blocks.copy().also { changed = it }).setInCopy(x, y, z, mine)
            }
            changed?.let { it.recalcBlockCounts(); Section(now.y, it, now.blockLight, now.skyLight) } ?: now
        }
    }

    /** The same for a whole chunk, every section from the bottom up. Sections that should not be touched come from [old]. */
    fun merge(sent: Array<Section>, old: Array<Section>): Array<Section> {
        val min = sent.first().y
        val merged = merge(sent.asList(), min, sent.size) { old[it shr 12].blocks.getBlockState(it and 15, (it shr 8) and 15, (it shr 4) and 15) }.associateBy { it.y }
        return Array(sent.size) { merged[min + it] ?: old[it] }
    }

    /**
     * Whether section [s], sent as nothing but [only] with more ground above it, is one the server does not show. That is
     * so when yours has more than one block there and, if air was sent, is mostly solid.
     */
    private fun hidesAll(only: BlockState, s: Int, own: (cell: Int) -> BlockState): Boolean {
        val first = own(s * SECTION_BLOCKS)
        var solid = 0
        var varied = false
        for (cell in s * SECTION_BLOCKS until (s + 1) * SECTION_BLOCKS) {
            val mine = own(cell)
            if (!mine.isAir) solid++
            if (mine !== first) varied = true
        }
        return if (only.isAir) solid > SECTION_BLOCKS / 2 else varied
    }

    private const val SECTION_BLOCKS = 16 * 16 * 16

    /** Plain ground. Nobody hides it, so a different block in its place is a real change. */
    private val ORDINARY: Set<Block> = setOf(
        Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.CALCITE,
        Blocks.DRIPSTONE_BLOCK, Blocks.SMOOTH_BASALT, Blocks.BEDROCK, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.ROOTED_DIRT,
        Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM, Blocks.MUD, Blocks.GRAVEL, Blocks.SAND, Blocks.RED_SAND,
        Blocks.SANDSTONE, Blocks.RED_SANDSTONE, Blocks.TERRACOTTA, Blocks.SNOW_BLOCK, Blocks.ICE, Blocks.PACKED_ICE,
        Blocks.WATER, Blocks.LAVA, Blocks.NETHERRACK, Blocks.BASALT, Blocks.BLACKSTONE, Blocks.SOUL_SAND, Blocks.SOUL_SOIL,
        Blocks.MAGMA_BLOCK, Blocks.END_STONE,
    )
}
