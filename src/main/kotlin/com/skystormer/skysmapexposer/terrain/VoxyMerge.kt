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
    val air = Blocks.AIR.defaultBlockState()
    val mapper = engine.mapper
    val ground = readGround(engine, chunk.pos, minY, height)
    val changed = BooleanArray(height / 16)
    // A new block takes the biome of the ground you saw under it; air has none in Voxy.
    var biome = -1
    val went = mergeSeen(chunk, height, hasSky, was = { cell -> ground[cell].let { if (Mapper.isAir(it)) air else mapper.getBlockStateFromBlockId(Mapper.getBlockId(it)) } }) { cell, change ->
        val y = cell shr 8
        val was = ground[cell]
        if (y == 0) biome = -1
        if (!Mapper.isAir(was)) biome = Mapper.getBiomeId(was)
        if (!change.lit) return@mergeSeen
        val state = change.state
        val light = (change.block shl 4) or change.sky
        val s = y shr 4
        val now = when {
            state == null -> Mapper.withLight(was, light)
            state.isAir -> Mapper.airWithLight(light)
            else -> {
                val (x, z) = (cell and 15) to ((cell shr 4) and 15)
                //? if >=26.4 {
                /*val guessed = chunk.sections[s].getBiome(x, y and 15, z)
                *///?} else {
                val guessed = chunk.sections[s].getNoiseBiome(x shr 2, (y and 15) shr 2, z shr 2)
                //?}
                val own = if (biome >= 0) biome else mapper.inOrder(guessed)
                Mapper.composeMappingId(light.toByte(), mapper.getIdForBlockState(state), own)
            }
        }
        if (now == was) return@mergeSeen
        ground[cell] = now
        changed[s] = true
    }
    if (!went) return false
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
