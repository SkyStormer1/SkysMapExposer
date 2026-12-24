package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.terrain.LiveSync.MAX_INGEST_QUEUE
import com.skystormer.skysmapexposer.terrain.LiveSync.gameBusy
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isInDimension
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.loadedForSync
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection

/** What live sync does the same with a 3D tile and a flat one: writing the chunks planned under it into Voxy ([write]). */
internal object LiveSyncVoxy {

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
            while (!job.stopped && (gameBusy || VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE)) Thread.sleep(150)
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
