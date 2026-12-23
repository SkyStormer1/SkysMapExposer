package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.skystormer.skysmapexposer.terrain.FillTracker.Counts
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.FillHires.FlatBefore
import com.skystormer.skysmapexposer.terrain.TerrainFill.LOGGED_FAILURES
import com.skystormer.skysmapexposer.terrain.TerrainFill.PIECE_WAIT_MINUTES
import com.skystormer.skysmapexposer.terrain.TerrainFill.RETRY_WAITS_MS
import com.skystormer.skysmapexposer.terrain.FillTracker.TransferTracker
import com.skystormer.skysmapexposer.terrain.FillJobs.beforePiece
import com.skystormer.skysmapexposer.terrain.FillJobs.checkBatch
import com.skystormer.skysmapexposer.terrain.FillDelivery.collectPieceChunks
import com.skystormer.skysmapexposer.terrain.FillDelivery.deliverChunks
import com.skystormer.skysmapexposer.terrain.FillDelivery.ifModifiedSinceForTile
import com.skystormer.skysmapexposer.terrain.FillJobs.nextPiece
import com.skystormer.skysmapexposer.terrain.TerrainFill.nowIn
import com.skystormer.skysmapexposer.terrain.FillTracker.updateFillMessage
import com.skystormer.skysmapexposer.terrain.FillJobs.waitForRetries
import com.skystormer.skysmapexposer.terrain.FillJobs.waitWhileBusy

/** The part of a fill made from BlueMap's flat pictures, for the horizon. */
internal object FillSurface {

    internal class CachedSurface(val tile: BlueMapPicture.Tile, val modifiedAtMs: Long)

    internal fun runSurfacePieces(
        job: FillJob,
        blueMap: BlueMap,
        downloads: ExecutorService,
        layout: BlueMap.MapLayout,
        renderedTiles: Set<Pair<Int, Int>>,
        pieces: List<Pair<Int, Int>>,
        pieceTilesList: List<Set<Pair<Int, Int>>>,
        counts: Counts,
        tracker: TransferTracker,
        flatBefore: FlatBefore,
    ) {
        val tileSize = layout.tileSize
        val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
        val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
        val builder = SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress
        val loggedFailures = AtomicInteger()

        val tileCache = lruMap<Pair<Int, Int>, CachedSurface?>(MAX_DECODED_LOWRES)
        // The tiles this piece could not get: nothing is built under them, and the next piece asks again.
        val failedHere = HashSet<Pair<Int, Int>>()
        val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
            if (tx to tz !in renderedTiles || tx to tz in failedHere) return@LowresSource null
            synchronized(tileCache) {
                if (tileCache.containsKey(tx to tz)) return@LowresSource tileCache[tx to tz]?.tile
            }
            val reply = job.outage.ask(packXZ(tx, tz)) { blueMap.fetchTile(job.map, 1, tx, tz) }
            if (reply is BlueMap.TileReply.Image) {
                tracker.recordSurface(tx to tz, reply.bytes.size.toLong())
                val decoded = BlueMapPicture.decode(tx, tz, tileSize, reply.bytes)
                synchronized(tileCache) { tileCache[tx to tz] = CachedSurface(decoded, reply.modifiedAtMs) }
                decoded
            } else {
                tracker.recordSurface(tx to tz, 0L)
                synchronized(tileCache) { tileCache[tx to tz] = null }
                null
            }
        }

        val tilesOf = pieces.zip(pieceTilesList).toMap()
        val left = PiecesLeft(pieces, job.aroundX, job.aroundZ) { some, x, z -> orderSurfacePiecesByTile(some, tileSize, x, z) }
        val retries = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)

        // [piece] is over: done with, unless [missed] some of it that gets another try.
        fun settle(piece: Pair<Int, Int>, missed: Boolean) {
            if (!missed || !retries.failed(piece, System.currentTimeMillis())) {
                retries.done(piece)
                tracker.finishSurfacePiece(tilesOf.getValue(piece))
            }
            updateFillMessage(job)
        }

        while (!job.cancelled && progress.active.isNotEmpty()) {
            if (MemoryGuard.game.low) {
                synchronized(tileCache) { tileCache.clear() }
                lowresSource.clear()
            }
            beforePiece(job)
            if (job.cancelled) break
            val piece = nextPiece(job, left, retries)
            if (piece == null) {
                if (!waitForRetries(job, retries)) break
                continue
            }
            val lastTry = retries.lastTry(piece)
            for ((tx, tz) in failedHere) lowresSource.invalidate(tx, tz)
            failedHere.clear()
            val nowMs = System.currentTimeMillis()
            val plan = collectPieceChunks(piece, job, targetHires3d = false, allowQualityDowngrade = true, nowMs = nowMs)
            if (plan.chunks.isEmpty()) {
                settle(piece, missed = false)
                continue
            }

            val minX = plan.chunks.minOf { it.minBlockX } - 1
            val maxX = plan.chunks.maxOf { it.maxBlockX } + 1
            val minZ = plan.chunks.minOf { it.minBlockZ } - 1
            val maxZ = plan.chunks.maxOf { it.maxBlockZ } + 1
            val neededTiles = BlueMapPicture.tilesOver(minX, minZ, maxX, maxZ, tileSize).filter { it in renderedTiles }
            val missingTiles = neededTiles.filter { key -> synchronized(tileCache) { !tileCache.containsKey(key) } }
            val fetches = missingTiles.map { (tx, tz) ->
                val overlapping = plan.chunks.filter { pos ->
                    Math.floorDiv(pos.minBlockX + 8, tileSize) == tx && Math.floorDiv(pos.minBlockZ + 8, tileSize) == tz
                }
                val ims = ifModifiedSinceForTile(overlapping, plan, blueMap.serverClockOffsetMs)
                Triple(tx to tz, ims != null, downloads.submit<CachedSurface?> {
                    when (val reply = job.outage.ask(packXZ(tx, tz)) { blueMap.fetchTile(job.map, 1, tx, tz, lastModified = ims) }) {
                        is BlueMap.TileReply.Image -> {
                            tracker.recordSurface(tx to tz, reply.bytes.size.toLong())
                            CachedSurface(BlueMapPicture.decode(tx, tz, tileSize, reply.bytes), reply.modifiedAtMs)
                        }
                        else -> {
                            tracker.recordSurface(tx to tz, 0L)
                            null
                        }
                    }
                })
            }
            val errors = ArrayList<String>()
            for ((coord, usedIms, future) in fetches) {
                counts.asked++
                try {
                    val result = future.get(PIECE_WAIT_MINUTES, TimeUnit.MINUTES)
                    if (result != null) {
                        synchronized(tileCache) { tileCache[coord] = result }
                        lowresSource.invalidate(coord.first, coord.second)
                        counts.found++
                    } else if (!usedIms) {
                        synchronized(tileCache) { tileCache[coord] = null }
                    }
                } catch (e: Exception) {
                    if (job.cancelled) return
                    val cause = (e as? ExecutionException)?.cause ?: e
                    if (cause is OutOfMemoryError) MemoryGuard.game.ranOut()
                    if (cause !is OutOfMemoryError || lastTry) errors += cause.toString()
                    failedHere += coord
                    if (loggedFailures.incrementAndGet() <= LOGGED_FAILURES) {
                        Log.warn("Terrain fill: {} BlueMap surface tile {}: {}", if (lastTry) "skipped" else "will try again", coord, cause.toString())
                    }
                }
            }
            if (job.cancelled) break
            checkBatch(job, fetches.size, errors, again = !lastTry) { Ui.text("skysmapexposer.fill.every_bluemap_surface_tile", it) }
            if (failedHere.isNotEmpty()) {
                plan.chunks.removeAll { pos -> BlueMapPicture.tilesOver(pos.minBlockX, pos.minBlockZ, pos.maxBlockX, pos.maxBlockZ, tileSize).any { it in failedHere } }
            }

            val stage2Now = System.currentTimeMillis()
            val surfaceHashes = HashMap<ChunkPos, Int>()
            for (pos in plan.chunks) {
                val action = plan.voxyActions[pos] ?: continue
                val targets = plan.wanted[pos] ?: continue
                if (targets.none { it is VoxyTarget }) continue
                val overlappingCoords = BlueMapPicture.tilesOver(pos.minBlockX, pos.minBlockZ, pos.maxBlockX, pos.maxBlockZ, tileSize)
                val overlappingCached = synchronized(tileCache) { overlappingCoords.mapNotNull { tileCache[it] } }
                val tiles = overlappingCoords.mapNotNull { (x, z) -> lowresSource.tile(x, z)?.tile }
                val apply = if (overlappingCached.isEmpty() || (action != VoxySyncPolicy.ChunkAction.FILL_EMPTY &&
                        !VoxySyncIndex.hasCompleteSurface(tiles, pos.x(), pos.z()))) false else {
                    val hash = VoxySyncIndex.chunkHash24(tiles, pos.x(), pos.z())
                    val modifiedMs = overlappingCached.minOfOrNull { it.modifiedAtMs } ?: 0L
                    surfaceHashes[pos] = hash
                    VoxySyncPolicy.shouldApplyTile(
                        action = action,
                        syncedPacked = plan.voxySynced[pos] ?: 0,
                        targetHires3d = false,
                        visitSeenMs = plan.voxySeenMs[pos] ?: 0L,
                        tileModifiedMs = modifiedMs,
                        tileHash24 = hash,
                        isLiveSse = false,
                        nowMs = stage2Now,
                    )
                }
                if (!apply) targets.removeAll { it is VoxyTarget }
            }
            val buildChunks = plan.chunks.filter { !plan.wanted[it].isNullOrEmpty() }
            if (buildChunks.isEmpty()) {
                settle(piece, missed = failedHere.isNotEmpty())
                continue
            }

            val done = try {
                builder.build(buildChunks, lowresSource)
            } catch (e: OutOfMemoryError) {
                MemoryGuard.game.ranOut()
                if (lastTry) progress.batch(1, listOf(e.toString()))
                settle(piece, missed = true)
                continue
            }
            counts.empty += buildChunks.size - done.size
            flatBefore.use(done.map { it.pos }) { x, z -> lowresSource.tile(x, z)?.tile }
            deliverChunks(job, done, plan, emptySection, is3d = false) { pos ->
                surfaceHashes.getValue(pos)
            }
            counts.built += done.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            settle(piece, missed = failedHere.isNotEmpty())
        }
        waitWhileBusy(job)
    }

    private const val MAX_DECODED_LOWRES = 16
}
