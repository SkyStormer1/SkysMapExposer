package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.terrain.LiveSync.MAX_INGEST_QUEUE
import com.skystormer.skysmapexposer.terrain.LiveSync.gameBusy
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isInDimension
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.loadedForSync
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection

/** What live sync does the same with a 3D tile and a flat one: planning what may be done with the chunks under it ([plan]), and writing them into Voxy ([write]). */
internal object LiveSyncVoxy {

    /** The chunks something may be done with, and when to look again at those you were in too recently ([VoxySyncPolicy.lookAgainAt]), or 0. */
    internal class Planned(val chunks: List<VoxyChunk>, val againAt: Long)

    /**
     * Plans [candidates], none of them loaded. Voxy is only asked about those with no record, and what it has without one is
     * noted as not ours, so it is not asked again; a fill asks about them all ([FillDelivery.collectPieceChunks]). [leaveOut] says, by
     * its sync record too, which not to look at; [downgrade] where flat ground may take the place of 3D.
     */
    internal fun plan(
        job: LiveSyncJob,
        target: VoxyTarget,
        candidates: List<ChunkPos>,
        hires3d: Boolean,
        live: Boolean,
        checkContent: Boolean,
        nowMs: Long,
        changedAfter: (ChunkPos) -> Long,
        leaveOut: (ChunkPos, Int) -> Boolean,
        downgrade: (ChunkPos) -> Boolean,
    ): Planned {
        val index = job.session.voxySyncIndex
        var againAt = 0L
        val planned = ArrayList<VoxyChunk>(candidates.size)
        for ((section, group) in candidates.groupBy { (it.x() shr 1) to (it.z() shr 1) }) {
            var mask = -1
            for (pos in group) {
                var synced = index.get(job.dimension, pos.x(), pos.z())
                if (leaveOut(pos, synced)) continue
                val emptyInVoxy = when {
                    synced > 0 -> false
                    index.isExternal(job.dimension, pos.x(), pos.z()) -> false
                    else -> {
                        if (mask == -1) mask = target.wantsSectionColumn(section.first, section.second)
                        // Stopping, Voxy is closed and says "not empty" of everything.
                        if (job.stopped) return Planned(planned, againAt)
                        val isAir = VoxyTarget.isEmptyIn(mask, pos)
                        if (!isAir) {
                            index.markExternal(job.dimension, pos.x(), pos.z())
                            synced = index.get(job.dimension, pos.x(), pos.z())
                        }
                        isAir
                    }
                }
                val chunk = VoxyChunk.plan(job.session, job.dimension, pos, synced, emptyInVoxy, hires3d, downgrade(pos), nowMs, live, checkContent)
                if (synced <= 0 && !emptyInVoxy) againAt = maxOf(againAt, VoxySyncPolicy.lookAgainAt(chunk.seenMs, changedAfter(pos), nowMs))
                if (chunk.action != VoxySyncPolicy.ChunkAction.SKIP) planned += chunk
            }
        }
        return Planned(planned, againAt)
    }

    /** Whether Voxy still has to take in what it was given. Not where it can't say: writing to it then tells why ([VoxyGuard]). */
    internal fun isBehind(): Boolean = try {
        VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }

    /** Whether every chunk that was to be written was, and whether there was any to write. */
    internal class Written(val settled: Boolean, val any: Boolean)

    /**
     * Writes [planned] into Voxy, those that share a piece of its world together: [hashOf] says for a chunk what BlueMap has
     * there now, or null to leave it as it is, and [build] makes the chunks. Null if the job was stopped before the end.
     */
    internal fun write(
        job: LiveSyncJob,
        target: VoxyTarget,
        planned: List<VoxyChunk>,
        hires3d: Boolean,
        emptySection: LevelChunkSection,
        hashOf: (VoxyChunk) -> Int?,
        build: (List<ChunkPos>) -> List<BuiltChunk>,
    ): Written? {
        var settled = true
        var any = false
        for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
            if (job.stopped) return null
            while (!job.stopped && (gameBusy || isBehind())) Thread.sleep(150)
            if (job.stopped) return null

            val hashes = HashMap<ChunkPos, Int>(group.size)
            for (item in group) hashOf(item)?.let { hashes[item.pos] = it }
            val toBuild = group.filter { it.pos in hashes }.associateBy { it.pos }
            if (toBuild.isEmpty()) continue
            any = true
            for (chunk in build(toBuild.keys.toList())) {
                if (job.stopped) return null
                // You may have come there since this was planned, so it is looked at once more right before writing.
                if (loadedForSync(job.dimension, chunk.pos.x(), chunk.pos.z())) {
                    // A 3D tile is looked at again then, a flat one only if it was because you changed dimension.
                    if (hires3d || !isInDimension(job.dimension)) settled = false
                    continue
                }
                // Noted only once Voxy took every section, or a chunk it refused would never be tried again.
                val taken = target.deliver(job.session, job.dimension, chunk, toBuild.getValue(chunk.pos), hashes.getValue(chunk.pos), hires3d, emptySection) {
                    !job.stopped && !loadedForSync(job.dimension, chunk.pos.x(), chunk.pos.z()) && !ServerData.covers("Voxy", job.dimension, chunk.pos.x(), chunk.pos.z())
                }
                if (taken) job.syncedNow.incrementAndGet() else settled = false
            }
        }
        return Written(settled, any)
    }
}
