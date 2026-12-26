package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.serverdata.Section
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.DataLayer

/** What becomes of one block space. [state] is null where the block stays; [lit] is whether it takes the light [block] and [sky]. */
internal class SeenChange {
    var state: BlockState? = null
    var lit = false
    var block = 0
    var sky = 0
}

/**
 * Goes through a chunk of [height] blocks, column by column from the bottom up, and says for every block space what BlueMap
 * shows differently in [chunk]. [was] is the block there now, by [DrawnGround.cell]. False if [chunk] does not say what of it
 * BlueMap showed. The same for every far terrain mod, whatever form it keeps its land in.
 */
internal inline fun mergeSeen(chunk: BuiltChunk, height: Int, hasSky: Boolean, was: (cell: Int) -> BlockState, each: (cell: Int, change: SeenChange) -> Unit): Boolean {
    val seen = chunk.seen ?: return false
    // Without sky light (the Nether) a flat tile shows the ground under the roof, not the top.
    if (seen is FlatGround && !hasSky) return true
    val air = Blocks.AIR.defaultBlockState()
    val old = Array(height) { air }
    val built = Array(height) { air }
    val column = ColumnChange(height)
    val change = SeenChange()
    for (z in 0 until 16) for (x in 0 until 16) {
        for (y in 0 until height) {
            old[y] = was(DrawnGround.cell(x, y, z))
            built[y] = chunk.sections[y shr 4].getBlockState(x, y and 15, z)
        }
        column.clear()
        seen.column(x, z, old, built, column)
        for (y in 0 until height) {
            val s = y shr 4
            change.state = column.states[y]
            change.lit = change.state != null || column.light[y]
            if (change.lit) {
                change.sky = if (hasSky && y >= column.skyFrom) 15 else chunk.skyLight[s].get(x, y and 15, z)
                change.block = chunk.blockLight[s].get(x, y and 15, z)
            }
            each(DrawnGround.cell(x, y, z), change)
        }
    }
    return true
}

/**
 * [own], every section of a chunk from the bottom up, with only what BlueMap shows in [chunk] changed. Biomes stay yours.
 * [own] itself where nothing is different, and null if it can't be told what BlueMap showed. [own] is never changed.
 */
internal fun mergeSeen(own: Array<Section>, chunk: BuiltChunk, hasSky: Boolean): Array<Section>? {
    val merged = arrayOfNulls<Section>(own.size)
    var changed = false
    val topSection = own.indexOfLast { !it.blocks.hasOnlyAir() }
    val went = mergeSeen(chunk, own.size * 16, hasSky, was = { own[it shr 12].blocks.getBlockState(it and 15, (it shr 8) and 15, (it shr 4) and 15) }) { cell, change ->
        val state = change.state ?: return@mergeSeen
        val s = cell shr 12
        val (x, y, z) = Triple(cell and 15, (cell shr 8) and 15, (cell shr 4) and 15)
        val now = own[s]
        if (now.blocks.getBlockState(x, y, z) === state) return@mergeSeen
        val into = merged[s] ?: Section(
            now.y, now.blocks.copy(), now.blockLight?.copy() ?: DataLayer(),
            // Bobby leaves the light out over the top of the land: that is open sky.
            now.skyLight?.copy() ?: if (hasSky && s > topSection) DataLayer(ByteArray(2048) { -1 }) else DataLayer(),
        ).also { merged[s] = it }
        into.blocks.setBlockState(x, y, z, state, false)
        into.blockLight?.set(x, y, z, change.block)
        into.skyLight?.set(x, y, z, change.sky)
        changed = true
    }
    if (!went) return null
    return if (changed) Array(own.size) { merged[it] ?: own[it] } else own
}
