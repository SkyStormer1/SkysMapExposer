package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Session
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection

/** Voxy, for live sync. It keeps no note of where its land is from, so this mod's records say it. */
internal class VoxySync(private val session: Session, private val dimension: String, private val voxy: VoxyTarget) : SyncTarget {
    override val name = voxy.name
    override val records = session.records.syncOf(name)
    private val worlds = session.records.voxyWorlds

    override fun isBehind(): Boolean = VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE

    override fun has(positions: List<ChunkPos>): List<Has> = voxy.empty(positions).map { if (it) Has.NOTHING else Has.OTHERS }

    override fun seenMillis(pos: ChunkPos, synced: Int): Long = session.seenInVoxyMillis(dimension, pos.x(), pos.z())

    override fun mayHoldReal(pos: ChunkPos, synced: Int): Boolean =
        !isAbout(pos) || session.mayHoldExplored(dimension, pos.x(), pos.z(), synced)

    /** Whether the records are about the world you are in, not another of the server's ([FarWorlds]). */
    private fun isAbout(pos: ChunkPos) = worlds.isAbout(dimension, pos.x(), pos.z(), voxy.worldId)

    override fun whole(chunk: BuiltChunk, planned: SyncChunk, emptySection: LevelChunkSection) = Write.Ready {
        voxy.accept(chunk, planned.oldMaxSectionY(chunk.minSectionY), emptySection, replaceExisting = planned.action != SyncPolicy.ChunkAction.FILL_EMPTY)
    }

    override fun merged(chunk: BuiltChunk, planned: SyncChunk, canWrite: () -> Boolean): Write? {
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        // From here on the record says "from BlueMap", so what is under it has to be remembered apart.
        if (!isAbout(chunk.pos) || session.mayHoldSeen(dimension, x, z, planned.synced)) session.keptGround.record(dimension, x, z, Clock.nowMinutes())
        // Written now and recorded after: a visit in between leaves it unrecorded.
        return if (voxy.merge(chunk, canWrite)) Write.Ready { true } else null
    }

    override fun taken(pos: ChunkPos, planned: SyncChunk, record: Int, whole: Boolean) {
        val (x, z) = pos.x() to pos.z()
        worlds.note(dimension, x, z, voxy.worldId)
        if (!whole) return
        // Only now: until then they tell whether the server sent something since this was planned.
        if (planned.action == SyncPolicy.ChunkAction.FILL_EMPTY) {
            session.keptGround.forget(dimension, x, z)
            session.servedGround.forget(dimension, x, z)
            session.records.voxyServed.forget(dimension, x, z)
        }
        VoxyInLine.game.gave(dimension, x, z, record)
    }

    override fun close() = voxy.close()

    companion object {
        /** So many sections in Voxy's queue, and live sync waits. */
        private const val MAX_INGEST_QUEUE = 400
    }
}
