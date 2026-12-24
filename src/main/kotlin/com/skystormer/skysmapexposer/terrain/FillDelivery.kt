package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.serverdata.ServerData
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import kotlin.math.abs
import com.skystormer.skysmapexposer.terrain.TerrainFill.BATCH
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.TerrainFill.loadedForFill
import com.skystormer.skysmapexposer.terrain.TerrainFill.nowIn

/** Handing rebuilt chunks to the mods: which chunks of a piece each still wants ([collectPieceChunks]), and giving them ([deliverChunks]). */
internal object FillDelivery {

    /** What each of [targets] makes of [chunk] ([FillTarget.prepare]), or the failure to, thrown when it is handed over. */
    internal fun prepare(chunk: BuiltChunk, targets: List<FillTarget>): Map<FillTarget, Any?> =
        targets.associateWith { target -> try { target.prepare(chunk) } catch (e: Exception) { e } }

    internal fun deliverChunks(
        job: FillJob,
        chunks: List<BuiltChunk>,
        plan: PiecePlan,
        emptySection: LevelChunkSection,
        is3d: Boolean,
        prepared: Map<ChunkPos, Map<FillTarget, Any?>>? = null,
        hashFor: (ChunkPos) -> Int,
    ) {
        val progress = job.progress
        for (chunk in chunks) {
            if (job.cancelled) return
            val targets = plan.wanted[chunk.pos] ?: continue
            // Re-check live dimension, loaded state, visit grace, and index right before delivery.
            if (loadedForFill(job.dimension, chunk.pos.x(), chunk.pos.z())) continue
            val plannedSeenMs = plan.voxySeenMs[chunk.pos] ?: 0L
            val made = prepared?.get(chunk.pos) ?: prepare(chunk, targets.filter { it !is VoxyTarget })
            for (target in targets) {
                if (target !in progress.active || serverSends(job, target, chunk.pos.x(), chunk.pos.z())) continue
                if (target is VoxyTarget) {
                    val action = plan.voxyActions[chunk.pos] ?: continue
                    val plannedPacked = plan.voxySynced[chunk.pos] ?: 0
                    // Record index ownership only when Voxy accepted every section.
                    val accepted = progress.use(target, nowIn()) {
                        target.deliver(job.session, job.dimension, chunk, action, plannedPacked, plannedSeenMs, hashFor(chunk.pos), is3d,
                            plan.oldMax[chunk.pos], emptySection,
                            canStillIngest = { !job.cancelled && !loadedForFill(job.dimension, chunk.pos.x(), chunk.pos.z()) },
                        )
                    } == true
                    if (accepted) {
                        synchronized(job.sent) { job.sent[target.name] = (job.sent[target.name] ?: 0) + 1 }
                    }
                } else {
                    val form = made[target]
                    val ok = progress.use(target, nowIn()) {
                        if (form is Throwable) throw form
                        // Pieces are planned well ahead: where you went since, the mod has the real chunk by now, or is saving it.
                        val visits = job.session.visits
                        val (x, z) = chunk.pos.x() to chunk.pos.z()
                        FillTarget.giveUnlessSeen(
                            visits, { target.askFirst(chunk, form) },
                            { visits.seenSince(job.dimension, x, z, plan.at) || loadedForFill(job.dimension, x, z) || ServerData.sentDuringFill(job.dimension, x, z) },
                        ) { target.accept(chunk, form) }
                    } == true
                    if (ok) synchronized(job.sent) { job.sent[target.name] = (job.sent[target.name] ?: 0) + 1 }
                }
            }
        }
    }

    internal fun collectPieceChunks(
        piece: Pair<Int, Int>,
        job: FillJob,
        targetHires3d: Boolean,
        allowQualityDowngrade: Boolean,
        nowMs: Long,
    ): PiecePlan {
        val plan = PiecePlan()
        val r = job.radiusChunks
        val c = job.centre
        val minSectionY = Math.floorDiv(job.minY, 16)
        val progress = job.progress
        val index = job.session.voxySyncIndex
        val visits = job.session.visits
        val coverBeforeMs = job.session.server.coverBefore[job.dimension] ?: 0L
        val voxyOnly = progress.active.singleOrNull() as? VoxyTarget

        if (voxyOnly != null) {
            for (sz in piece.second * 2 until piece.second * 2 + 2) {
                for (sx in piece.first * 2 until piece.first * 2 + 2) {
                    val mask = progress.use(voxyOnly, nowIn()) { voxyOnly.wantsSectionColumn(sx, sz) } ?: continue
                    for (dz in 0..1) for (dx in 0..1) {
                        val cx = sx * 2 + dx
                        val cz = sz * 2 + dz
                        if (r > 0 && (abs(cx - c.x()) > r || abs(cz - c.z()) > r)) continue
                        if (loadedForFill(job.dimension, cx, cz) || serverSends(job, voxyOnly, cx, cz)) continue
                        val pos = ChunkPos(cx, cz)
                        val emptyInVoxy = (mask and (1 shl ((dz shl 1) or dx))) != 0
                        val synced = index.get(job.dimension, cx, cz)
                        val seenMs = job.session.seenInVoxyMillis(job.dimension, cx, cz)
                        val action = VoxySyncPolicy.planChunk(
                            isLoadedNow = false,
                            emptyInVoxy = emptyInVoxy,
                            syncedPacked = synced,
                            visitSeenMs = seenMs,
                            coverBeforeMs = coverBeforeMs,
                            targetHires3d = targetHires3d,
                            allowQualityDowngrade = allowQualityDowngrade,
                            isLiveSse = false,
                            checkContentHash = false,
                            nowMs = nowMs,
                        )
                        if (action != VoxySyncPolicy.ChunkAction.SKIP) {
                            plan.chunks += pos
                            plan.wanted[pos] = mutableListOf(voxyOnly)
                            plan.voxyActions[pos] = action
                            plan.voxySeenMs[pos] = seenMs
                            plan.voxySynced[pos] = synced
                            if (synced > 0) plan.oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(synced)
                        }
                    }
                }
            }
            return plan
        }

        val inPiece = ArrayList<ChunkPos>(BATCH * BATCH)
        for (x in piece.first * BATCH until piece.first * BATCH + BATCH) {
            for (z in piece.second * BATCH until piece.second * BATCH + BATCH) {
                if (r > 0 && (abs(x - c.x()) > r || abs(z - c.z()) > r)) continue
                if (!loadedForFill(job.dimension, x, z)) inPiece += ChunkPos(x, z)
            }
        }
        val others = HashMap<FillTarget, Set<ChunkPos>>()
        for (target in progress.active.toList()) {
            if (target is VoxyTarget) continue
            others[target] = progress.use(target, nowIn()) { target.wanted(inPiece.filterNot { serverSends(job, target, it.x(), it.z()) }) } ?: continue
        }
        for (pos in inPiece) {
            val x = pos.x()
            val z = pos.z()
            val wanting = ArrayList<FillTarget>(progress.active.size)
            for (target in progress.active.toList()) {
                if (target is VoxyTarget) {
                    if (serverSends(job, target, x, z)) continue
                    val emptyInVoxy = progress.use(target, nowIn()) { target.wants(pos) } ?: continue
                    val synced = index.get(job.dimension, x, z)
                    val seenMs = job.session.seenInVoxyMillis(job.dimension, x, z)
                    val action = VoxySyncPolicy.planChunk(
                        isLoadedNow = false,
                        emptyInVoxy = emptyInVoxy,
                        syncedPacked = synced,
                        visitSeenMs = seenMs,
                        coverBeforeMs = coverBeforeMs,
                        targetHires3d = targetHires3d,
                        allowQualityDowngrade = allowQualityDowngrade,
                        isLiveSse = false,
                        checkContentHash = false,
                        nowMs = nowMs,
                    )
                    if (action != VoxySyncPolicy.ChunkAction.SKIP) {
                        wanting += target
                        plan.voxyActions[pos] = action
                        plan.voxySeenMs[pos] = seenMs
                        plan.voxySynced[pos] = synced
                        if (synced > 0) plan.oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(synced)
                    }
                } else {
                    if (pos !in others[target].orEmpty()) continue
                    // Not into Bobby where you have been: your map would take the chunk's guessed
                    // biomes over the ones you saw. Bobby gets it the next time you go there.
                    if (target is BobbyTarget && visits.lastSeen(job.dimension, x, z) != 0) continue
                    wanting += target
                }
            }
            if (wanting.isNotEmpty()) {
                plan.chunks += pos
                plan.wanted[pos] = wanting
            }
        }
        return plan
    }

    /** Whether [target] gets the chunk from the server, so it needs nothing from BlueMap. */
    private fun serverSends(job: FillJob, target: FillTarget, x: Int, z: Int): Boolean =
        ServerData.covers(target.name, job.dimension, x, z).also { if (it) job.leftToServer = true }

    internal fun ifModifiedSinceForTile(overlapping: List<ChunkPos>, plan: PiecePlan, clockOffsetMs: Long?): String? {
        if (overlapping.isEmpty()) return null
        if (overlapping.any { plan.voxyActions[it] != VoxySyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }) return null
        val minSeen = overlapping.minOf { plan.voxySeenMs[it] ?: 0L }
        return VoxySyncPolicy.ifModifiedSinceHeader(minSeen, clockOffsetMs)
    }

    internal class PiecePlan(
        /** When it was looked at what each mod has there. */
        val at: Long = System.currentTimeMillis(),
        val chunks: ArrayList<ChunkPos> = ArrayList(BATCH * BATCH),
        val wanted: HashMap<ChunkPos, MutableList<FillTarget>> = HashMap(),
        val voxyActions: HashMap<ChunkPos, VoxySyncPolicy.ChunkAction> = HashMap(),
        val voxySeenMs: HashMap<ChunkPos, Long> = HashMap(),
        val voxySynced: HashMap<ChunkPos, Int> = HashMap(),
        val oldMax: HashMap<ChunkPos, Int> = HashMap(),
    )
}
