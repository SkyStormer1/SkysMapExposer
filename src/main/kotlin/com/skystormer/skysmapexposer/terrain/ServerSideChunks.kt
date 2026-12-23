package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.serverdata.KeepSeen
import com.skystormer.skysmapexposer.serverdata.Section
import dev.vox.lss.api.VoxelColumnData
import dev.vox.lss.api.VoxelColumnData.SectionData
import me.cortex.voxy.common.world.other.Mapper
import me.cortex.voxy.commonImpl.WorldIdentifier
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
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

    /** [KeepSeen.merge], for chunks in the form that mod hands them over in. */
    internal fun keepExplored(sections: Array<SectionData>, minSectionY: Int, count: Int, own: (cell: Int) -> BlockState): Array<SectionData> =
        KeepSeen.merge(sections.map { Section(it.sectionY(), it.section(), it.blockLight(), it.skyLight()) }, minSectionY, count, own)
            .map { SectionData(it.y, it.blocks, it.blockLight, it.skyLight) }.toTypedArray()
}
