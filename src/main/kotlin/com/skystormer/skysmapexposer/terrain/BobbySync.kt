package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.serverdata.Origin
import com.skystormer.skysmapexposer.serverdata.SavedChunk
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection

/** Bobby, for live sync. Each chunk it has says itself where it came from ([SavedChunk.held]). */
internal class BobbySync(
    private val session: Session, private val dimension: String, private val bobby: BobbyTarget, private val savedChunks: SavedChunk, private val hasSky: Boolean,
    /** Keeps a chunk you visited before BlueMap's land first changes it. False if there is no room for it. */
    private val keep: (ChunkPos, CompoundTag) -> Boolean,
) : SyncTarget {
    override val name = bobby.name
    override val records = session.records.syncOf(name)

    /** From which time the server's copy of a chunk is, 0 for none, by what [has] last found. */
    private val served = lruMap<ChunkPos, Long>(MAX_KNOWN)

    /** What was just given, to be shown once the game no longer waits for it. */
    private var given: CompoundTag? = null

    /** [SyncIndex.rewrites] from before it was last looked at what Bobby has: what is written goes by that look. */
    private var lookedAt = 0

    /** Whether a chunk of yours was put back since ([com.skystormer.skysmapexposer.serverdata.BobbyPutBack]): then nothing is written before it was looked at again. */
    private val isOutdated: Boolean get() = records.index.rewrites != lookedAt

    override fun has(positions: List<ChunkPos>): List<Has> = looked(positions).mapIndexed { i, saved ->
        val pos = positions[i]
        note(pos, saved)
        val held = saved.held
        when {
            session.visits.seenJustNow(dimension, pos.x(), pos.z()) -> Has.OTHERS
            // Not where you have been: your map would take the chunk's guessed biomes over the ones you saw.
            held.origin == Origin.NOTHING -> if (session.visits.lastSeen(dimension, pos.x(), pos.z()) != 0) Has.OTHERS else Has.NOTHING
            held.origin == Origin.BLUEMAP -> if (saved.mayFill) Has.NOTHING else Has.BLUEMAPS
            else -> Has.OTHERS
        }
    }

    private fun looked(positions: List<ChunkPos>): List<BobbyTarget.Copy> {
        lookedAt = records.index.rewrites
        return bobby.saved(positions)
    }

    private fun note(pos: ChunkPos, saved: BobbyTarget.Copy): Long {
        val held = saved.held
        val time = if (held.origin == Origin.SERVER || held.origin == Origin.SERVER_OVER_SEEN) held.time * 1000L else 0L
        return synchronized(served) { time.also { served[pos] = it } }
    }

    override fun seenMillis(pos: ChunkPos, synced: Int): Long {
        val seen = session.visits.lastSeenMillis(dimension, pos.x(), pos.z())
        // What the server sends takes the record away, so where there is one it is older.
        if (synced > 0) return seen
        val sent = synchronized(served) { served[pos] } ?: note(pos, bobby.saved(listOf(pos)).single())
        return SyncPolicy.seenOrSent(seen, sent)
    }

    override fun mayHoldReal(pos: ChunkPos, synced: Int): Boolean = looked(listOf(pos)).single().held.origin.let { it != Origin.NOTHING && it != Origin.BLUEMAP }

    override fun whole(chunk: BuiltChunk, planned: SyncChunk, emptySection: LevelChunkSection): Write? {
        val tag = bobby.tag(chunk)
        // Looked at again right before: the server may have sent it since it was planned, or a copy was put back.
        if (mayHoldReal(chunk.pos, planned.synced)) return null
        return Write.Ready {
            if (isOutdated) return@Ready false
            bobby.accept(chunk, tag)
            given = tag
            true
        }
    }

    override fun merged(chunk: BuiltChunk, planned: SyncChunk, canWrite: () -> Boolean): Write? {
        val saved = bobby.saved(listOf(chunk.pos)).single()
        val old = saved.tag ?: return Write.Never
        val own = savedChunks.read(old) ?: return Write.Never
        val merged = mergeSeen(own, chunk, hasSky) ?: return null
        given = null
        if (merged === own) return Write.Ready { true }
        val held = saved.held
        val tag = savedChunks.write(chunk.pos, merged, SavedChunk.blockEntitiesStillThere(old, own, merged, chunk.minSectionY)) { SavedChunk.noteOver(it, old) }
        // Without room for a copy your land stays as it is.
        if (held.origin == Origin.SEEN) {
            if (!canWrite()) return null
            if (!keep(chunk.pos, old)) return Write.Never
        }
        return Write.Ready {
            if (isOutdated) return@Ready false
            bobby.storage.save(chunk.pos, tag)
            given = tag
            true
        }
    }

    override fun taken(pos: ChunkPos, planned: SyncChunk, record: Int, whole: Boolean) {
        given?.let { bobby.showNow(pos, it) }
        given = null
    }

    override fun tick() = bobby.tick()

    companion object {
        private const val MAX_KNOWN = 65_536
    }
}
