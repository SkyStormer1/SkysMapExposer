package com.skystormer.skysmapexposer.terrain

import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.biome.Biome
import net.minecraft.core.Holder
import me.cortex.voxy.common.voxelization.VoxelizedSection
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper
import me.cortex.voxy.common.world.WorldEngine
import me.cortex.voxy.common.world.WorldSection
import me.cortex.voxy.common.world.WorldUpdater
import me.cortex.voxy.common.world.other.Mapper
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks

private const val SECTION_BLOCKS = 16 * 16 * 16

/**
 * Writes only what BlueMap shows of [chunk] into the ground [engine] has there; every other block keeps
 * its block, biome and light. Voxy's own ingest takes whole sections of the game's blocks, so this does what
 * its ingest does after that step. False if [canWrite] or Voxy closing stopped it part way.
 */
internal fun mergeSeen(engine: WorldEngine, chunk: BuiltChunk, minY: Int, height: Int, hasSky: Boolean, canWrite: () -> Boolean): Boolean {
    val seen = chunk.seen ?: return false
    // Without sky light (the Nether) a flat tile shows the ground under the roof, not the top.
    if (seen is FlatGround && !hasSky) return true
    val air = Blocks.AIR.defaultBlockState()
    val mapper = engine.mapper
    val ground = readGround(engine, chunk.pos, minY, height)
    val changed = BooleanArray(height / 16)
    val old = Array(height) { air }
    val built = Array(height) { air }
    val change = ColumnChange(height)
    for (z in 0 until 16) for (x in 0 until 16) {
        for (y in 0 until height) {
            val id = ground[DrawnGround.cell(x, y, z)]
            old[y] = if (Mapper.isAir(id)) air else mapper.getBlockStateFromBlockId(Mapper.getBlockId(id))
            built[y] = chunk.sections[y shr 4].getBlockState(x, y and 15, z)
        }
        change.clear()
        seen.column(x, z, old, built, change)
        // A new block takes the biome of the ground you saw under it; air has none in Voxy.
        var biome = -1
        for (y in 0 until height) {
            val cell = DrawnGround.cell(x, y, z)
            val was = ground[cell]
            if (!Mapper.isAir(was)) biome = Mapper.getBiomeId(was)
            val state = change.states[y]
            if (state == null && !change.light[y]) continue
            val s = y shr 4
            val sky = if (hasSky && y >= change.skyFrom) 15 else chunk.skyLight[s].get(x, y and 15, z)
            val light = (chunk.blockLight[s].get(x, y and 15, z) shl 4) or sky
            val now = when {
                state == null -> Mapper.withLight(was, light)
                state.isAir -> Mapper.airWithLight(light)
                else -> {
                    //? if >=26.4 {
                    /*val guessed = chunk.sections[s].getBiome(x, y and 15, z)
                    *///?} else {
                    val guessed = chunk.sections[s].getNoiseBiome(x shr 2, (y and 15) shr 2, z shr 2)
                    //?}
                    val own = if (biome >= 0) biome else mapper.inOrder(guessed)
                    Mapper.composeMappingId(light.toByte(), mapper.getIdForBlockState(state), own)
                }
            }
            if (now == was) continue
            ground[cell] = now
            changed[s] = true
        }
    }
    for (s in changed.indices) {
        if (!changed[s]) continue
        if (!engine.isLive || !canWrite()) return false
        val section = VoxelizedSection.createEmpty().setPosition(chunk.pos.x(), chunk.minSectionY + s, chunk.pos.z())
        ground.copyInto(section.section, 0, s * SECTION_BLOCKS, (s + 1) * SECTION_BLOCKS)
        section.lvl0NonAirCount = (0 until SECTION_BLOCKS).count { !Mapper.isAir(section.section[it]) }
        WorldVoxilizedSectionMipper.mipSection(section, mapper)
        WorldUpdater.insertUpdate(engine, section)
    }
    return true
}

/** Everything Voxy has of chunk [pos], in its own numbers, in the order [DrawnGround.cell] gives. */
internal fun readGround(engine: WorldEngine, pos: ChunkPos, minY: Int, height: Int): LongArray {
    val ground = LongArray(height * 256)
    val offsetX = (pos.x() and 1) * 16
    val offsetZ = (pos.z() and 1) * 16
    for (cubeY in Math.floorDiv(minY, 32)..Math.floorDiv(minY + height - 1, 32)) {
        val cube = engine.acquireIfExists(0, pos.x() shr 1, cubeY, pos.z() shr 1) ?: continue
        try {
            val data = cube._unsafeGetRawDataArray()
            for (cy in 0 until 32) {
                val y = cubeY * 32 + cy - minY
                if (y !in 0 until height) continue
                for (z in 0 until 16) for (x in 0 until 16) {
                    ground[DrawnGround.cell(x, y, z)] = data[WorldSection.getIndex(offsetX + x, cy, offsetZ + z)]
                }
            }
        } finally {
            cube.release()
        }
    }
    return ground
}

private val biomeOrder = Any()

/**
 * Voxy's number for [biome], given it now if it has none. Voxy numbers biomes on the threads that take chunks in, and hears
 * of each from them a moment later: of two new at once it may hear of the second first, and it then crashes if it works
 * out the colour of a leaf before the other (`ModelFactory`, "biome is null", 0.2.21). So what this mod gives it is made
 * known here first, one biome after the other ([tellBiomes]). What you explore yourself is still up to Voxy.
 */
internal fun Mapper.inOrder(biome: Holder<Biome>): Int = synchronized(biomeOrder) { getIdForBiome(biome) }

/** Makes the biomes of [section] known, before Voxy is given it. */
internal fun Mapper.tellBiomes(section: LevelChunkSection) = section.biomes.getAll { inOrder(it) }
