package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Session
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import kotlin.math.abs

/**
 * Distant Horizons, for live sync. It keeps no note of where its land is from, but its own hash of the last chunk it took in
 * tells whether that was one of this mod's ([DhGround]). It has a waiting line, and may throw away what is in it.
 */
internal class DhSync(private val session: Session, private val dimension: String, private val dh: DhTarget, private val hasSky: Boolean) : SyncTarget {
    override val name = dh.name
    override val records = session.records.syncOf(name)

    /** The hash of the chunk being handed over; null for one that changes nothing. */
    private var hash: Int? = null

    override fun unfit(): String? = DhTarget.whyNotKept()

    override fun isBehind(): Boolean = dh.busy()

    override fun has(positions: List<ChunkPos>): List<Has> = positions.map { pos ->
        val hash = dh.hashNow(pos)
        when {
            session.visits.seenJustNow(dimension, pos.x(), pos.z()) -> Has.OTHERS
            isOurs(pos, hash) -> Has.BLUEMAPS
            hash != 0 -> Has.OTHERS
            // Where you or the server brought it land, it is looked at as it is now, or it would look empty and be written over.
            session.visits.lastSeen(dimension, pos.x(), pos.z()) != 0 || sentAt(pos) != 0L -> if (dh.wantsNow(pos)) Has.NOTHING else Has.OTHERS
            else -> if (dh.wants(pos)) Has.NOTHING else Has.OTHERS
        }
    }

    private fun isOurs(pos: ChunkPos, hash: Int): Boolean =
        session.dhGround.knows(dimension, pos.x(), pos.z()) && session.dhGround.isOurs(dimension, pos.x(), pos.z(), hash)

    /** The time the server's copy is from, or 0 if it sent none, or in another world. */
    private fun sentAt(pos: ChunkPos): Long =
        if (!session.records.dhWorlds.isAbout(dimension, pos.x(), pos.z(), dh.worldId)) 0L
        else abs(session.records.dhServed.lastSeen(dimension, pos.x(), pos.z()).toLong()) * 1000L

    override fun seenMillis(pos: ChunkPos, synced: Int): Long {
        val sent = sentAt(pos)
        // BlueMap can be that far behind, so only what it draws later is surely newer than the server's copy.
        return maxOf(session.visits.lastSeenMillis(dimension, pos.x(), pos.z()), if (sent == 0L) 0L else sent + SyncPolicy.UNDATED_GRACE_MS)
    }

    override fun mayHoldReal(pos: ChunkPos, synced: Int): Boolean {
        val hash = dh.hashNow(pos)
        // It has none for a place it never took a chunk in for, such as one it threw away: that is empty, if DH says so.
        return !isOurs(pos, hash) && (hash != 0 || !dh.wantsNow(pos))
    }

    /** DH drops a chunk while it has another for the same place in line, whoever gave it. */
    private fun isWaiting(pos: ChunkPos) = session.records.dhInLine.isWaiting(dimension, pos) || dh.isInLine(pos) || session.dhGround.isTakingIn(dimension, pos.x(), pos.z(), dh.hashNow(pos))

    override fun whole(chunk: BuiltChunk, planned: SyncChunk, emptySection: LevelChunkSection): Write {
        if (isWaiting(chunk.pos)) return Write.Later
        val prepared = dh.prepare(chunk)
        val will = dh.hashOfPrepared(prepared) ?: return Write.Never
        // It would be thrown away as nothing new.
        hash = will.takeIf { it != dh.hashNow(chunk.pos) } ?: return Write.Ready { true }.also { hash = null }
        dh.askFirst(chunk, prepared)
        return Write.Ready { true.also { dh.accept(chunk, prepared) } }
    }

    override fun merged(chunk: BuiltChunk, planned: SyncChunk, canWrite: () -> Boolean): Write? {
        // What is still in line is not in what DH can be asked for, and would be missing.
        if (isWaiting(chunk.pos)) return Write.Later
        val own = dh.sections(chunk) ?: return Write.Never
        val merged = mergeSeen(own, chunk, hasSky) ?: return null
        hash = null
        if (merged === own) return Write.Ready { true }
        val prepared = dh.prepare(BuiltChunk(chunk.pos, chunk.minSectionY, Array(merged.size) { merged[it].blocks }, chunk.skyLight, chunk.blockLight))
        // Without it there is no telling whether DH took it in.
        hash = dh.hashOfPrepared(prepared) ?: return Write.Never
        return Write.Ready {
            dh.giveSent(prepared)
            // It is not all BlueMap's, so the next change is merged in too.
            session.dhGround.forget(dimension, chunk.pos.x(), chunk.pos.z())
            true
        }
    }

    override fun taken(pos: ChunkPos, planned: SyncChunk, record: Int, whole: Boolean) {
        session.records.dhInLine.gave(dimension, pos, hash ?: return, record)
    }

    override fun settle() = dh.settle()

    override fun close() = dh.close()
}
