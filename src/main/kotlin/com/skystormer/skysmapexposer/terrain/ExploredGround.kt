package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Session
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.RenderShape
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection

/**
 * What BlueMap really shows of a chunk, as opposed to what the rebuilder guessed to fill it up. Over
 * ground you explored only this is written, so caves, spawners and everything else BlueMap cannot see
 * stay as you saw them. Heights here count from the bottom of the world (0 = its lowest block).
 */
interface SeenGround {
    /**
     * Puts what changes in column ([x], [z]) into [change]. [old] is what is there now, [built] what the
     * rebuilder made of it, bottom to top (air where there is nothing).
     */
    fun column(x: Int, z: Int, old: Array<BlockState>, built: Array<BlockState>, change: ColumnChange)
}

/** The changes to one column of blocks, reused from column to column. */
class ColumnChange(height: Int) {
    /** The new block, or null to keep the one that is there. */
    val states = arrayOfNulls<BlockState>(height)

    /** Whether the block space takes the rebuilt chunk's light. */
    val light = BooleanArray(height)

    /** From here up is open sky. */
    var skyFrom = height

    fun clear() {
        states.fill(null)
        light.fill(false)
        skyFrom = states.size
    }

    internal fun set(y: Int, state: BlockState) {
        states[y] = state
        light[y] = true
    }
}

/**
 * A chunk rebuilt from 3D tiles: [marks] says for each block space (in the order [cell] gives) how
 * BlueMap showed it, and [fits] whether a block could be the one drawn in that space.
 */
class DrawnGround(
    private val height: Int,
    private val marks: ByteArray,
    /** Per column (z * 16 + x), whether BlueMap shows open sky above its highest block. */
    private val openSky: BooleanArray,
    private val removable: (BlockState) -> Boolean,
    private val fits: (cell: Int, state: BlockState) -> Boolean,
) : SeenGround {

    override fun column(x: Int, z: Int, old: Array<BlockState>, built: Array<BlockState>, change: ColumnChange) {
        val top = (height - 1 downTo 0).firstOrNull { marks[cell(x, it, z)] == DRAWN || marks[cell(x, it, z)] == UNREAD } ?: return
        val oldTop = old.indexOfLast { !it.isAir }
        val sky = openSky[z * 16 + x]
        if (sky) change.skyFrom = top + 1
        for (y in 0 until height) {
            val cell = cell(x, y, z)
            val was = old[y]
            val now = built[y]
            when {
                // Over everything you saw there is nothing to lose, and new ground gets its inside.
                y > oldTop -> if (!now.isAir) change.set(y, now) else if (marks[cell] == LOOKED_INTO) change.light[y] = true
                y > top -> if (sky && !was.isAir && removable(was)) change.set(y, AIR)
                marks[cell] == DRAWN -> if (!fits(cell, was)) change.set(y, now)
                marks[cell] == LOOKED_INTO || marks[cell] == BETWEEN -> when {
                    now.isAir && was.isAir -> if (marks[cell] == LOOKED_INTO) change.light[y] = true
                    !now.isAir && liquidOf(was) == liquidOf(now) -> Unit
                    was.isAir || removable(was) -> change.set(y, now)
                }
            }
        }
    }

    companion object {
        /** BlueMap says nothing about this space: hidden inside the ground, or a cave it leaves out. */
        const val HIDDEN: Byte = 0

        /** A block BlueMap drew and the rebuilder recognised. */
        const val DRAWN: Byte = 1

        /** A block BlueMap drew that the rebuilder could not name. */
        const val UNREAD: Byte = 2

        /** Air or water, as the side of a block next to it is drawn. */
        const val LOOKED_INTO: Byte = 3

        /** Air or water between a drawn underside (or water surface) and the drawn floor below it. */
        const val BETWEEN: Byte = 4

        fun cell(x: Int, y: Int, z: Int): Int = (y * 16 + z) * 16 + x
    }
}

/**
 * A chunk rebuilt from flat tiles, which only know how high each column is ([tops], z * 16 + x; below 0
 * where unknown) and its colour. The block is guessed from that colour, so what you saw is better:
 * a column changes only where the ground got higher or lower.
 */
class FlatGround(private val tops: IntArray, private val removable: (BlockState) -> Boolean) : SeenGround {

    override fun column(x: Int, z: Int, old: Array<BlockState>, built: Array<BlockState>, change: ColumnChange) {
        val top = tops[z * 16 + x]
        if (top < 0) return
        val oldTop = old.indexOfLast { !it.isAir }
        // BlueMap may count a plant or thin snow on top, or not: one block says nothing.
        if (oldTop >= 0 && top - oldTop in -1..1) return
        change.skyFrom = top + 1
        for (y in top + 1..oldTop) if (!old[y].isAir && removable(old[y])) change.set(y, AIR)
        if (top <= oldTop) {
            val was = old[top]
            val now = built[top]
            val newWater = liquidOf(now) != null && liquidOf(was) != liquidOf(now) && removable(was)
            if (!now.isAir && (was.isAir || newWater)) change.set(top, now)
        }
        for (y in oldTop + 1..top) if (!built[y].isAir) change.set(y, built[y])
    }
}

private val AIR: BlockState get() = Blocks.AIR.defaultBlockState()

/** The liquid [state] is or stands in, flowing or not: the water or lava block, or null for none. */
internal fun liquidOf(state: BlockState): Block? =
    if (state.fluidState.isEmpty) null else state.fluidState.createLegacyBlock().block

/**
 * Whether BlueMap not drawing [state] means it is gone. Chests, signs, spawners and the like are drawn in ways
 * the rebuilder does not read, so those stay until you see for yourself.
 */
internal fun goneIfNotDrawn(state: BlockState): Boolean =
    state.block is LiquidBlock || (!state.hasBlockEntity() && state.renderShape != RenderShape.INVISIBLE)

/**
 * Whether Voxy may hold ground you saw yourself at a chunk. Given its sync record [synced] and the minutes, 0 for never,
 * it was [visited], [kept] under what was written there later, and [served] by the server. Ground that did
 * not come from BlueMap is yours unless the server is known to have sent it.
 */
internal fun seenByYou(synced: Int, visited: Int, kept: Int, served: Int): Boolean =
    visited != 0 || kept != 0 || (synced <= 0 && served == 0)

/** Whether Voxy may hold real ground at the chunk, seen by you or sent by the server: more than BlueMap knows. */
internal fun Session.mayHoldExplored(dimension: String, chunkX: Int, chunkZ: Int, synced: Int): Boolean =
    synced <= 0 || mayHoldSeen(dimension, chunkX, chunkZ, synced) || servedGround.lastSeen(dimension, chunkX, chunkZ) != 0

/**
 * Gives [chunk] to Voxy and records it as synced: whole where Voxy has nothing or only BlueMap's ground,
 * and only what BlueMap shows ([SeenGround]) where it may hold ground you explored, as it may where the records are about
 * another of the server's worlds ([FarWorlds]). False if it was not
 * (fully) taken, or if you have been there since it was planned.
 */
internal fun VoxyTarget.deliver(
    session: Session,
    dimension: String,
    chunk: BuiltChunk,
    planned: VoxyChunk,
    hash24: Int,
    hires3d: Boolean,
    emptySection: LevelChunkSection,
    canStillIngest: () -> Boolean,
): Boolean {
    val index = session.voxySyncIndex
    val cx = chunk.pos.x()
    val cz = chunk.pos.z()
    val synced = planned.synced
    val seenAtPlanning = planned.seenMs
    // Nor over what the server sent for Voxy since the plan was made.
    val canIngest = { canStillIngest() && session.seenInVoxyMillis(dimension, cx, cz) <= seenAtPlanning }
    val fillsEmpty = planned.action == VoxySyncPolicy.ChunkAction.FILL_EMPTY
    val worlds = session.records.voxyWorlds
    val known = worlds.isAbout(dimension, cx, cz, worldId)
    if (fillsEmpty || (known && !session.mayHoldExplored(dimension, cx, cz, synced))) {
        val given = index.ingestIfCurrent(session.visits, dimension, chunk, synced, seenAtPlanning, hash24, hires3d, canIngest) {
            accept(chunk, planned.oldMaxSectionY(chunk.minSectionY), emptySection, replaceExisting = !fillsEmpty)
        }
        if (given) {
            // Only now: until then they tell whether the server sent something since this was planned.
            if (fillsEmpty) {
                session.keptGround.forget(dimension, cx, cz)
                session.servedGround.forget(dimension, cx, cz)
                session.records.voxyServed.forget(dimension, cx, cz)
            }
            worlds.note(dimension, cx, cz, worldId)
            VoxyInLine.game.gave(dimension, cx, cz, VoxySyncIndex.pack(hash24, chunk.maxOccupiedSection, hires3d))
        }
        return given
    }
    // Reading and writing Voxy's ground can wait on the disk, so not under the visit log's lock, which
    // the client thread needs. Written first and recorded after: a visit in between leaves it unrecorded.
    if (!index.isCurrent(session.visits, dimension, chunk.pos, synced, seenAtPlanning) || !canIngest()) return false
    // From here on the record says "from BlueMap", so what is under it has to be remembered apart.
    if (!known || session.mayHoldSeen(dimension, cx, cz, synced)) session.keptGround.record(dimension, cx, cz, (System.currentTimeMillis() / 60_000L).toInt())
    if (!merge(chunk, canIngest)) return false
    return index.ingestIfCurrent(session.visits, dimension, chunk, synced, seenAtPlanning, hash24, hires3d, canIngest) { true }.also { if (it) worlds.note(dimension, cx, cz, worldId) }
}
