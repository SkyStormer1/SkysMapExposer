package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.ServerRecords
import dev.vox.lss.api.VoxelColumnData
import dev.vox.lss.api.VoxelColumnData.SectionData
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import me.cortex.voxy.common.world.other.Mapper
import me.cortex.voxy.commonImpl.WorldIdentifier
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory

/**
 * Chunks a server sends for Voxy (Voxy Server Side, also called LOD Server Support), changed on their
 * way in ([com.skystormer.skysmapexposer.mixin.lss.VoxyCompatMixin]) so that what you explored is not lost.
 *
 * Such a chunk is the real one, so it is taken as it comes, but the server may hide blocks from it: it puts the
 * most common block around in place of ores, chests or whatever its owner lists. Where you saw one of
 * those, yours is kept. So are whole pieces of ground sent as one single block. A block that was mined comes
 * as air, not as hidden, and is taken. Ground only the server ever sent is not yours, and is taken as it comes.
 */
object ServerSideChunks {

    /** What Voxy gets instead of [column]. Called on that mod's own thread; what it throws, that mod logs and asks for again. */
    @JvmStatic
    fun beforeVoxy(level: ClientLevel, dimension: String, chunkX: Int, chunkZ: Int, column: VoxelColumnData): VoxelColumnData {
        val engine = WorldIdentifier.of(level)?.getOrCreateEngine() ?: return column
        val records = ServerRecords.current
        val synced = records?.voxySyncIndex?.get(dimension, chunkX, chunkZ) ?: 0
        val explored = records == null || records.mayHoldSeen(dimension, chunkX, chunkZ, synced)
        val mapper = engine.mapper
        engine.acquireRef()
        val ground = try {
            readGround(engine, ChunkPos(chunkX, chunkZ), level.minY, level.height)
        } finally {
            engine.releaseRef()
        }
        val air = Blocks.AIR.defaultBlockState()
        val empty = ground.all(Mapper::isAir)
        val minute = (System.currentTimeMillis() / 60_000L).toInt()
        // Remembered apart: after this the record says "from the server".
        if (explored && !empty) records?.keptGround?.record(dimension, chunkX, chunkZ, minute)
        val sections = if (empty) column.sections() else {
            // Sections of nothing but air are not sent; what Voxy has there would stay.
            val all = withAir(column.sections(), Math.floorDiv(level.minY, 16), level.height / 16) {
                LevelChunkSection(PalettedContainerFactory.create(level.registryAccess()))
            }
            if (!explored) all
            else keepExplored(all, Math.floorDiv(level.minY, 16), level.height / 16) { cell ->
                ground[cell].let { if (Mapper.isAir(it)) air else mapper.getBlockStateFromBlockId(Mapper.getBlockId(it)) }
            }
        }
        // From now on it is the server's ground, not BlueMap's, as new as a visit.
        records?.servedGround?.record(dimension, chunkX, chunkZ, minute)
        records?.voxySyncIndex?.remove(dimension, chunkX, chunkZ)
        return VoxelColumnData(sections, column.columnTimestamp())
    }

    /** [sections] with one of air, from [empty], for each of the world's that is not there. */
    internal fun withAir(sections: Array<SectionData>, minSectionY: Int, count: Int, empty: () -> LevelChunkSection): Array<SectionData> {
        val there = sections.mapTo(HashSet()) { it.sectionY() }
        val missing = (minSectionY until minSectionY + count).filter { it !in there }
        return sections + missing.map { SectionData(it, empty(), null, null) }
    }

    /**
     * [sections] with your blocks put back where the server seems to hide them. [own] is what you have, in the order
     * [DrawnGround.cell] gives. Sections not to be touched at all are left out. Never changes [sections]
     * themselves: other mods are given the same ones.
     */
    internal fun keepExplored(sections: Array<SectionData>, minSectionY: Int, count: Int, own: (cell: Int) -> BlockState): Array<SectionData> {
        val tops = IntArray(256) { -1 }
        for (data in sections) {
            val s = data.sectionY() - minSectionY
            if (s !in 0 until count || data.section().hasOnlyAir()) continue
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                if (s * 16 + y > tops[z * 16 + x] && !data.section().getBlockState(x, y, z).isAir) tops[z * 16 + x] = s * 16 + y
            }
        }
        val topSection = Math.floorDiv(tops.max(), 16)
        val kept = ArrayList<SectionData>(sections.size)
        for (data in sections) {
            val s = data.sectionY() - minSectionY
            if (s !in 0 until count) {
                kept += data
                continue
            }
            val counts = Reference2IntOpenHashMap<BlockState>()
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) counts.addTo(data.section().getBlockState(x, y, z), 1)
            if (counts.size == 1 && s < topSection && hidesAll(counts.keys.first(), s, own)) continue
            val filler = counts.reference2IntEntrySet().filter { !it.key.isAir }.maxByOrNull { it.intValue }?.key
            var section: LevelChunkSection? = null
            if (filler != null) for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                if (s * 16 + y >= tops[z * 16 + x] || data.section().getBlockState(x, y, z) !== filler) continue
                val mine = own(DrawnGround.cell(x, s * 16 + y, z))
                if (mine.isAir || mine.block == filler.block || mine.block in ORDINARY) continue
                val copy = section ?: data.section().copy().also { section = it }
                copy.setBlockState(x, y, z, mine, false)
            }
            kept += section?.let { SectionData(data.sectionY(), it, data.blockLight(), data.skyLight()) } ?: data
        }
        return kept.toTypedArray()
    }

    /**
     * Whether section [s], sent as [only] throughout with more ground above it, stands for ground the server does not
     * show: yours has more than one block there and, for air, is mostly solid.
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

    /** Plain ground: nobody hides it, so another block in its place is a real change. */
    private val ORDINARY: Set<Block> = setOf(
        Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.CALCITE,
        Blocks.DRIPSTONE_BLOCK, Blocks.SMOOTH_BASALT, Blocks.BEDROCK, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.ROOTED_DIRT,
        Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM, Blocks.MUD, Blocks.GRAVEL, Blocks.SAND, Blocks.RED_SAND,
        Blocks.SANDSTONE, Blocks.RED_SANDSTONE, Blocks.TERRACOTTA, Blocks.SNOW_BLOCK, Blocks.ICE, Blocks.PACKED_ICE,
        Blocks.WATER, Blocks.LAVA, Blocks.NETHERRACK, Blocks.BASALT, Blocks.BLACKSTONE, Blocks.SOUL_SAND, Blocks.SOUL_SOIL,
        Blocks.MAGMA_BLOCK, Blocks.END_STONE,
    )
}
