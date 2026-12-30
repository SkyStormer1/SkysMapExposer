package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.serverdata.ServerData
import net.minecraft.world.level.ChunkPos
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import com.skystormer.skysmapexposer.terrain.TerrainFill.BATCH
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillTracker.Counts
import com.skystormer.skysmapexposer.terrain.TerrainFill.loadedForFill
import com.skystormer.skysmapexposer.terrain.TerrainFill.nowIn

/** Handing rebuilt chunks to the mods: which chunks of a piece each still wants ([collectPieceChunks]), and giving them ([handOver]). */
internal object FillDelivery {

    /** What each of [targets] makes of [chunk] ([FillTarget.prepare]), or the failure to, thrown when it is handed over. */
    internal fun prepare(chunk: BuiltChunk, targets: List<FillTarget>): Map<FillTarget, Any?> =
        targets.associateWith { target -> try { target.prepare(chunk) } catch (e: Exception) { e } }

    /** Gives the mods [chunks], built from [plan] with [hashes] of what they are made from ([PiecePlan.hashes]), and counts them. [prepared] is what each mod made of them already. */
    internal fun handOver(
        job: FillJob, plan: PiecePlan, chunks: List<BuiltChunk>, hashes: Map<ChunkPos, Int>, counts: Counts, is3d: Boolean,
        prepared: Map<ChunkPos, Map<FillTarget, Any?>>? = null,
    ) {
        deliverChunks(job, chunks, plan, is3d, prepared, hashes)
        counts.built += chunks.size
        job.progress.active.toList().forEach { target -> job.progress.use(target, nowIn()) { target.afterBatch() } }
    }

    private fun deliverChunks(
        job: FillJob,
        chunks: List<BuiltChunk>,
        plan: PiecePlan,
        is3d: Boolean,
        prepared: Map<ChunkPos, Map<FillTarget, Any?>>?,
        hashes: Map<ChunkPos, Int>,
    ) {
        val progress = job.progress
        for (chunk in chunks) {
            FillJobs.waitForWorld(job)
            if (job.cancelled) return
            val targets = plan.wanted[chunk.pos] ?: continue
            // Re-check live dimension, loaded state, visit grace, and index right before delivery.
            if (loadedForFill(job.dimension, chunk.pos.x(), chunk.pos.z())) continue
            val made = prepared?.get(chunk.pos) ?: prepare(chunk, targets.filter { it !is VoxyTarget })
            for (target in targets) {
                if (target !in progress.active || serverSends(job, target, chunk.pos.x(), chunk.pos.z())) continue
                if (target is VoxyTarget) {
                    val planned = plan.voxy[chunk.pos] ?: continue
                    val hash = hashes[chunk.pos] ?: continue
                    // Record index ownership only when Voxy accepted every section.
                    val accepted = progress.use(target, nowIn()) {
                        target.sync(job.session, job.dimension).deliver(job.session.visits, job.dimension, chunk, planned, hash, is3d, job.makers.emptySection,
                            canStillIngest = { !job.cancelled && !loadedForFill(job.dimension, chunk.pos.x(), chunk.pos.z()) },
                        )
                    } == Delivered.TAKEN
                    if (accepted) went(job, target, chunk.pos, is3d)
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
                        ) {
                            target.accept(chunk, form)
                            // For live sync, which goes on from here. Now, or it could be noted after the real chunk came.
                            val hash = hashes[chunk.pos]
                            if (hash != null && target.noted(chunk.pos, form, SyncIndex.pack(hash, chunk.maxOccupiedSection, is3d))) {
                                job.session.records.syncOf(target.name).index.put(job.dimension, x, z, hash, chunk.maxOccupiedSection, is3d)
                            }
                        }
                    } == true
                    if (ok) went(job, target, chunk.pos, is3d)
                }
            }
        }
    }

    /** [target] took chunk [pos]. */
    private fun went(job: FillJob, target: FillTarget, pos: ChunkPos, is3d: Boolean) {
        synchronized(job.sent) { job.sent[target.name] = (job.sent[target.name] ?: 0) + 1 }
        if (is3d && Math.floorDiv(pos.x(), BATCH) to Math.floorDiv(pos.z(), BATCH) in job.bothWays) job.from3d.getOrPut(target) { HashSet() } += pos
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
        val progress = job.progress
        val visits = job.session.visits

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
        val columns = HashMap<Pair<Int, Int>, Int>()
        for (pos in inPiece) {
            val x = pos.x()
            val z = pos.z()
            val wanting = ArrayList<FillTarget>(progress.active.size)
            for (target in progress.active.toList()) {
                if (!targetHires3d && pos in job.from3d[target].orEmpty()) continue
                if (target is VoxyTarget) {
                    if (serverSends(job, target, x, z)) continue
                    // Voxy is asked about four chunks at once.
                    val column = (x shr 1) to (z shr 1)
                    val mask = columns[column] ?: progress.use(target, nowIn()) { target.wantsSectionColumn(column.first, column.second) } ?: continue
                    columns[column] = mask
                    val synced = job.session.voxySyncIndex.get(job.dimension, x, z)
                    val planned = SyncChunk.plan(job.session, job.dimension, pos, synced, job.session.seenInVoxyMillis(job.dimension, x, z), VoxyTarget.isEmptyIn(mask, pos), targetHires3d, allowQualityDowngrade && piece !in job.pieces3d, nowMs)
                    if (planned.action != SyncPolicy.ChunkAction.SKIP) {
                        wanting += target
                        plan.voxy[pos] = planned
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
        if (overlapping.any { plan.voxy[it]?.action != SyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER }) return null
        val minSeen = overlapping.minOf { plan.voxy[it]?.seenMs ?: 0L }
        return SyncPolicy.ifModifiedSinceHeader(minSeen, clockOffsetMs)
    }

    internal class PiecePlan(
        /** When it was looked at what each mod has there. */
        val at: Long = System.currentTimeMillis(),
        val chunks: ArrayList<ChunkPos> = ArrayList(BATCH * BATCH),
        val wanted: HashMap<ChunkPos, MutableList<FillTarget>> = HashMap(),
        /** Those of [chunks] that are for Voxy, and what may be done there. */
        val voxy: HashMap<ChunkPos, SyncChunk> = HashMap(),
    ) {
        /**
         * Leaves out the chunks under the [failed] tiles, as [tilesOver] says which those are. They wait for the next try or, after
         * the last, for the next fill: built with a hole in it, a chunk would count as there.
         */
        fun leaveOut(failed: Set<Pair<Int, Int>>, tilesOver: (ChunkPos) -> List<Pair<Int, Int>>) {
            if (failed.isNotEmpty()) chunks.removeAll { pos -> tilesOver(pos).any { it in failed } }
        }

        /**
         * Leaves out the chunks that only a tile with a date can be proven newer for, on a BlueMap that gives none: ground you
         * explored. Their tiles would be downloaded to be thrown away ([SyncPolicy.shouldApplyTile]).
         */
        fun leaveUndated() {
            for (pos in chunks) if (voxy[pos]?.action == SyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER) wanted[pos]?.removeAll { it is VoxyTarget }
            chunks.removeAll { wanted[it].isNullOrEmpty() }
        }

        /** What BlueMap has for each chunk, by [hashOf]. One that gives null is not for Voxy after all. */
        fun hashes(hashOf: (SyncChunk) -> Int?): Map<ChunkPos, Int> {
            val hashes = HashMap<ChunkPos, Int>()
            for (pos in chunks) {
                val targets = wanted[pos] ?: continue
                var hash = voxy[pos]?.takeIf { targets.any { it is VoxyTarget } }?.let(hashOf)
                if (hash == null) targets.removeAll { it is VoxyTarget }
                // The others only get a chunk where they have nothing.
                if (hash == null && targets.isNotEmpty()) hash = hashOf(SyncChunk(pos, SyncPolicy.ChunkAction.FILL_EMPTY, 0, 0L))
                if (hash != null) hashes[pos] = hash
            }
            return hashes
        }

        /** The chunks some mod still wants. */
        fun toBuild(): List<ChunkPos> = chunks.filter { !wanted[it].isNullOrEmpty() }
    }

    /** The tiles of one fill that could not be had. Only the first few go in the log, as [what] they are. Any thread. */
    internal class FailedTiles(private val what: String) {
        private val logged = AtomicInteger()

        /** Tile [coord] failed with [e]: why, without what other threads put around it. */
        fun note(coord: Pair<Int, Int>, e: Exception, lastTry: Boolean): Throwable {
            val cause = (e as? ExecutionException)?.cause ?: e
            if (cause is OutOfMemoryError) MemoryGuard.game.ranOut()
            if (logged.incrementAndGet() <= LOGGED_FAILURES) {
                Log.warn("Terrain fill: {} BlueMap {} tile {}: {}", if (lastTry) "skipped" else "will try again", what, coord, cause.toString())
            }
            return cause
        }
    }

    private const val LOGGED_FAILURES = 5
}
