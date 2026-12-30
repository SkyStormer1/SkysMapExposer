package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.DhTarget
import com.skystormer.skysmapexposer.terrain.ServerSideChunks
import com.skystormer.skysmapexposer.terrain.VoxyInLine
import com.skystormer.skysmapexposer.terrain.VoxyTarget
import com.skystormer.skysmapexposer.terrain.blocksOf
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.concurrent.ConcurrentHashMap

/** A chunk the server sent, from second [time]. Its blocks are only unpacked if some mod wants them. */
internal class SentChunk(val pos: ChunkPos, val time: Long, unpack: () -> Array<Section>) {
    /** Every section from the bottom up. Several mods get the same ones, so they must not be changed. */
    val sections: Array<Section> by lazy(unpack)
    val allAir: Boolean get() = sections.all { it.blocks.hasOnlyAir() }
}

/** The mod is too busy right now. Nothing is wrong with the chunk, so it is asked for again. */
internal class TryLater : Exception("busy")

/** The mod can't say what blocks it has where you were, so it is left as it is. Asked for again after a while, a few times. */
internal class CantRead : Exception("it can't say what it has there")

/** How saving a chunk to every ticked mod went. */
internal sealed interface Saved {
    /** Every mod has it, or had something better. The oldest copy is from second [time], 0 if we can't tell. */
    class At(val time: Long) : Saved
    data object LATER : Saved

    /** One could not say what it has there ([CantRead]). */
    data object UNREAD : Saved
    data object FAILED : Saved
}

/**
 * Gives [chunk] to each of [mods] that may have it ([Rules]). It only counts as saved once all of them took it, so the server
 * is asked again if one did not. One that fails does not keep the others from getting it. [about] is called before the
 * first write, and [went] is told about a mod that failed: IllegalStateException or LinkageError if it could not even say what it has.
 */
internal fun saveTo(mods: List<LandTarget>, chunk: SentChunk, about: () -> Unit, mayWrite: () -> Boolean, went: (LandTarget, Throwable) -> Unit): Saved {
    var worst: Saved? = null
    val now = ArrayList<Held>()
    for (mod in mods) {
        val result = try {
            val held = try {
                mod.held(listOf(chunk.pos)).single()
            } catch (e: IllegalStateException) {
                went(mod, e)
                throw TryLater()
            }
            val action = Rules.action(held, chunk.time)
            if (action == Rules.Action.KEEP) {
                now += held
                null
            } else {
                chunk.sections
                about()
                now += Held(Origin.SERVER, chunk.time)
                // The game may have loaded the real chunk in the meantime. That one is always better, so [mayWrite] is asked last.
                if (mod.write(chunk, merge = action == Rules.Action.MERGE, mayWrite)) null else Saved.LATER
            }
        } catch (_: TryLater) {
            Saved.LATER
        } catch (e: CantRead) {
            went(mod, e)
            Saved.UNREAD
        } catch (e: LinkageError) {
            went(mod, e)
            Saved.LATER
        } catch (e: Exception) {
            went(mod, if (e is IllegalStateException) RuntimeException(e.message, e) else e)
            Saved.FAILED
        }
        if (result != null && (worst == null || worst == Saved.LATER || result == Saved.FAILED)) worst = result
    }
    return worst ?: Saved.At(Rules.askWith(now) ?: 0L)
}

/** One of your mods, as a place to save the server's land. Not for the client thread, except where it says so. */
internal interface LandTarget {
    val name: String

    /** Whether it has so much waiting that nothing more should be asked for. Any thread, and quick. */
    val full: Boolean

    /**
     * What the mod has at each of [positions]. [Held.UNKNOWN] where it can't tell. Throws [TryLater] if it is busy, and
     * IllegalStateException if it has no world open.
     */
    fun held(positions: List<ChunkPos>): List<Held>

    /**
     * Saves [chunk], with [merge] keeping your blocks that the server hides. [mayWrite] is asked right before writing, and
     * nothing is written if it says no. False if the mod did not take all of it.
     */
    fun write(chunk: SentChunk, merge: Boolean, mayWrite: () -> Boolean): Boolean

    /** About once a second. [dropped] is told of chunks the mod threw away after all. */
    fun settle(dropped: (ChunkPos) -> Unit) {}

    /** Client thread, every tick. */
    fun tick() {}

    fun close()
}

/** Voxy. It takes chunks in some time after it is given them, so one only counts as saved once [VoxyInLine] says Voxy has it. */
internal class VoxyLand(private val level: ClientLevel, private val dimension: String, private val records: ServerRecords, private val voxy: VoxyTarget) : LandTarget {
    override val name = voxy.name
    override val full: Boolean get() = voxy.busy()

    override fun held(positions: List<ChunkPos>): List<Held> = voxy.empty(positions).mapIndexed { i, empty ->
        val (x, z) = positions[i].x() to positions[i].z()
        // From another of the server's worlds they say nothing about this one.
        if (!records.voxyWorlds.isAbout(dimension, x, z, voxy.worldId)) Rules.heldByRecords(empty, blueMaps = false, records.visits.lastSeen(dimension, x, z), kept = 0, served = 0, servedTime = 0)
        else Rules.heldByRecords(
            empty, records.voxySyncIndex.get(dimension, x, z) > 0, records.visits.lastSeen(dimension, x, z),
            records.keptGround.lastSeen(dimension, x, z), records.servedGround.lastSeen(dimension, x, z), records.voxyServed.lastSeen(dimension, x, z),
        )
    }

    /** Whether your blocks are kept is decided by [ServerSideChunks.forVoxy] from the same records, as it is with Voxy Server Side installed. */
    override fun write(chunk: SentChunk, merge: Boolean, mayWrite: () -> Boolean): Boolean {
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        val nothingThere = voxy.empty(listOf(chunk.pos)).single()
        if (!mayWrite()) return true
        val sections = ServerSideChunks.forVoxy(level, dimension, x, z, chunk.sections.asList()) ?: return false
        // Where Voxy has nothing, air does not have to be written.
        val given = if (nothingThere) sections.filter { !it.blocks.hasOnlyAir() || it.blockLight?.isEmpty == false } else sections
        // Reading what Voxy has there takes a while: the game may have loaded the real chunk since.
        if (!mayWrite()) return true
        // Until Voxy has it, the note says "as old as can be", so a chunk lost in between is asked for again.
        records.voxyServed.note(dimension, x, z, GIVEN)
        if (!voxy.giveSent(x, z, given)) return false
        val time = chunk.time.toInt() * if (chunk.allAir) -1 else 1
        // Taken out of this object, or the waiting line would keep the whole level in memory.
        val (log, where) = records.voxyServed to dimension
        VoxyInLine.game.gave(where, x, z, record = 0) { log.note(where, x, z, time) }
        return true
    }

    override fun close() = voxy.close()
}

/**
 * Distant Horizons. It has a waiting line too, and throws chunks away when that gets too long or when another chunk for
 * the same place is in it. Its own hash of the chunk shows whether it really took one.
 */
internal class DhLand(
    private val level: ClientLevel, private val dimension: String, private val records: ServerRecords, private val dh: DhTarget,
    private val factory: PalettedContainerFactory,
) : LandTarget {
    override val name = dh.name

    private class Given(val hash: Int?, val time: Int, val at: Long, @Volatile var inLine: Boolean = true)

    private val given = ConcurrentHashMap<ChunkPos, Given>()

    /** How many were in DH's line when last looked at, and how many it was given since. */
    @Volatile private var inLine = 0

    override val full: Boolean get() = inLine > MAX_IN_LINE || given.size > MAX_GIVEN

    override fun held(positions: List<ChunkPos>): List<Held> = positions.map { pos ->
        val (x, z) = pos.x() to pos.z()
        val hash = dh.hashOrNull(pos) ?: 0
        // A hash means DH once took a chunk there. Looking at the land itself takes much longer. Where you or the server
        // brought it land, it is looked at as it is now, or it would look empty and be written over.
        val mayHave = records.visits.lastSeen(dimension, x, z) != 0 || records.dhServed.lastSeen(dimension, x, z) != 0
        val empty = hash == 0 && synchronized(dh) { if (mayHave) dh.wantsNow(pos) else dh.wants(pos) }
        Rules.heldByRecords(
            empty, records.dhGround.isOurs(dimension, x, z, hash), records.visits.lastSeen(dimension, x, z),
            kept = 0, served = 0, servedTime = if (records.dhWorlds.isAbout(dimension, x, z, dh.worldId)) records.dhServed.lastSeen(dimension, x, z) else 0,
        )
    }

    override fun write(chunk: SentChunk, merge: Boolean, mayWrite: () -> Boolean): Boolean {
        val (pos, x, z) = Triple(chunk.pos, chunk.pos.x(), chunk.pos.z())
        if (isInLine(pos)) throw TryLater()
        // The last one is not in what DH can be asked for yet, and would be missing from the merge.
        if (merge && given.containsKey(pos)) throw TryLater()
        val sections = if (merge) KeepSeen.merge(chunk.sections, own(chunk) ?: throw CantRead()) else chunk.sections
        val prepared = dh.prepare(
            BuiltChunk(pos, sections.first().y, Array(sections.size) { sections[it].blocks }, Array(sections.size) { sections[it].skyLight ?: DataLayer() }, Array(sections.size) { sections[it].blockLight ?: DataLayer() }),
        )
        if (!mayWrite()) return true
        records.dhServed.note(dimension, x, z, GIVEN)
        records.dhWorlds.note(dimension, x, z, dh.worldId)
        records.dhGround.forget(dimension, x, z)
        records.dhSyncIndex.remove(dimension, x, z)
        dh.giveSent(prepared)
        given[pos] = Given(dh.hashOfPrepared(prepared), chunk.time.toInt() * if (chunk.allAir) -1 else 1, System.currentTimeMillis())
        inLine++
        return true
    }

    /** What DH has there, in the form [KeepSeen] compares. Biomes are the server's, as the ground did not move. Null if DH can't give every block. */
    private fun own(chunk: SentChunk): Array<Section>? {
        val blocks: Array<BlockState> = synchronized(dh) { dh.blocks(chunk.pos, chunk.sections.size) } ?: return null
        return Array(chunk.sections.size) { s ->
            val states = blocksOf(factory) { cell -> blocks[s * 16 * 16 * 16 + cell].takeUnless { it.isAir } }
            Section(chunk.sections[s].y, LevelChunkSection(states, chunk.sections[s].blocks.copy().biomes).also { it.recalcBlockCounts() }, null, null)
        }
    }

    /** Not part of DH's API. A version without it just can't be asked. */
    private fun isInLine(pos: ChunkPos): Boolean = try {
        dh.isInLine(pos)
    } catch (_: LinkageError) {
        false
    }

    override fun settle(dropped: (ChunkPos) -> Unit) {
        var waiting = 0
        for ((pos, chunk) in given) {
            if (chunk.inLine) {
                if (isInLine(pos)) {
                    waiting++
                    continue
                }
                chunk.inLine = false
            }
            // DH only writes its hash down when it saves that land, some seconds later.
            val hash = dh.hashOrNull(pos)
            when {
                chunk.hash == null || hash == chunk.hash -> records.dhServed.note(dimension, pos.x(), pos.z(), chunk.time)
                System.currentTimeMillis() - chunk.at < DROPPED_AFTER_MS -> continue
                else -> dropped(pos)
            }
            given.remove(pos, chunk)
        }
        inLine = waiting
    }

    override fun close() = synchronized(dh) { dh.close() }

    private companion object {
        const val MAX_IN_LINE = 300
        const val MAX_GIVEN = 4000
        const val DROPPED_AFTER_MS = 2 * 60_000L
    }
}

/** The note for a chunk that was given to a mod but maybe not taken in: the server's, and older than any other copy. */
private const val GIVEN = 1
