package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.terrain.LiveSync.gameBusy
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isInDimension
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.loadedForSync
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection

/**
 * What live sync does the same with a 3D tile and a flat one, and for every far terrain mod: planning what may be done with
 * the chunks under it ([plan]), and writing them ([write]).
 */
internal object LiveSyncFar {

    /** The chunks something may be done with, and when to look again at those you were in too recently ([SyncPolicy.lookAgainAt]), or 0. */
    internal class Planned(val chunks: List<SyncChunk>, val againAt: Long)

    /**
     * Looks at what [mod] has at those of [positions] it has no record of, and puts that on record: BlueMap's land filled in
     * before there was one, and what is not ours, so it is not asked again. Returns the empty ones, or null once [job] has stopped.
     */
    internal fun learn(job: LiveSyncJob, mod: SyncedMod, positions: List<ChunkPos>): Set<ChunkPos>? {
        val unknown = positions.filter { mod.index.get(job.dimension, it.x(), it.z()) == 0 }
        if (unknown.isEmpty()) return emptySet()
        val has = mod.sync.has(unknown)
        // Stopping, Voxy is closed and says "not empty" of everything.
        if (job.stopped) return null
        val empty = HashSet<ChunkPos>()
        for ((i, pos) in unknown.withIndex()) when (has[i]) {
            Has.NOTHING -> empty += pos
            // What it was made from is not known, so the next change BlueMap has there goes in.
            Has.BLUEMAPS -> mod.index.put(job.dimension, pos.x(), pos.z(), 0, MOST_SECTIONS, hires3d = true)
            Has.OTHERS -> mod.index.markExternal(job.dimension, pos.x(), pos.z())
        }
        return empty
    }

    /**
     * Plans [candidates], none of them loaded. The mod is only asked about those with no record ([learn]); a fill asks about
     * them all ([FillDelivery.collectPieceChunks]). [leaveOut] says, by its sync record too, which not to look at;
     * [downgrade] where flat ground may take the place of 3D.
     */
    internal fun plan(
        job: LiveSyncJob,
        mod: SyncedMod,
        candidates: List<ChunkPos>,
        hires3d: Boolean,
        live: Boolean,
        checkContent: Boolean,
        nowMs: Long,
        changedAfter: (ChunkPos) -> Long,
        leaveOut: (ChunkPos, Int) -> Boolean,
        downgrade: (ChunkPos) -> Boolean,
    ): Planned {
        val index = mod.index
        var againAt = 0L
        val planned = ArrayList<SyncChunk>(candidates.size)
        val wanted = candidates.filterNot { leaveOut(it, index.get(job.dimension, it.x(), it.z())) }
        val empty = learn(job, mod, wanted) ?: return Planned(planned, againAt)
        for (pos in wanted) {
            val synced = index.get(job.dimension, pos.x(), pos.z())
            val isEmpty = pos in empty
            val seenMs = mod.sync.seenMillis(pos, synced)
            val chunk = SyncChunk.plan(job.session, job.dimension, pos, synced, seenMs, isEmpty, hires3d, downgrade(pos), nowMs, live, checkContent)
            if (synced <= 0 && !isEmpty) againAt = maxOf(againAt, SyncPolicy.lookAgainAt(chunk.seenMs, changedAfter(pos), nowMs))
            if (chunk.action != SyncPolicy.ChunkAction.SKIP) planned += chunk
        }
        return Planned(planned, againAt)
    }

    /** Whether [mod] still has to take in what it was given. Not where it can't say: writing to it then tells why ([SyncGuard]). */
    internal fun isBehind(mod: SyncedMod): Boolean = try {
        mod.sync.isBehind()
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }

    /** Whether every chunk that was to be written was, whether there was any to write, and when to try those again the mod had no room for, or 0. */
    internal class Written(val settled: Boolean, val any: Boolean, val againAt: Long)

    /**
     * Writes [planned] into [mod], those that share a piece of Voxy's world together: [hashOf] says for a chunk what BlueMap has
     * there now, or null to leave it as it is, and [build] makes the chunks. Null if the job was stopped before the end.
     */
    internal fun write(
        job: LiveSyncJob,
        mod: SyncedMod,
        planned: List<SyncChunk>,
        hires3d: Boolean,
        emptySection: LevelChunkSection,
        hashOf: (SyncChunk) -> Int?,
        build: (List<ChunkPos>) -> List<BuiltChunk>,
    ): Written? {
        var settled = true
        var any = false
        var againAt = 0L
        for ((_, group) in planned.groupBy { (it.pos.x() shr 1) to (it.pos.z() shr 1) }) {
            if (job.stopped) return null
            while (!job.stopped && (gameBusy || isBehind(mod))) Thread.sleep(150)
            if (job.stopped) return null

            val hashes = HashMap<ChunkPos, Int>(group.size)
            for (item in group) hashOf(item)?.let { hashes[item.pos] = it }
            val toBuild = group.filter { it.pos in hashes }.associateBy { it.pos }
            if (toBuild.isEmpty()) continue
            any = true
            for (chunk in build(toBuild.keys.toList())) {
                if (job.stopped) return null
                val (x, z) = chunk.pos.x() to chunk.pos.z()
                // You may have come there since this was planned, so it is looked at once more right before writing.
                if (loadedForSync(job.dimension, x, z)) {
                    // A 3D tile is looked at again then, a flat one only if it was because you changed dimension.
                    if (hires3d || !isInDimension(job.dimension)) settled = false
                    continue
                }
                // Noted only once the mod took all of it, or a chunk it refused would never be tried again.
                val went = mod.sync.deliver(job.session.visits, job.dimension, chunk, toBuild.getValue(chunk.pos), hashes.getValue(chunk.pos), hires3d, emptySection) {
                    !job.stopped && !loadedForSync(job.dimension, x, z) && !ServerData.covers(mod.name, job.dimension, x, z)
                }
                when (went) {
                    Delivered.TAKEN -> job.syncedNow.incrementAndGet()
                    Delivered.REFUSED -> settled = false
                    Delivered.LATER -> {
                        settled = false
                        againAt = System.currentTimeMillis() + LATER_MS
                    }
                    Delivered.LEFT -> {}
                }
            }
        }
        return Written(settled, any, againAt)
    }

    /** For a chunk whose highest section is not known: more than any world has, so all above the new one is cleared. */
    private const val MOST_SECTIONS = 31

    /** How long a mod is given to take in the last chunk it got for a place. */
    private const val LATER_MS = 10_000L
}
