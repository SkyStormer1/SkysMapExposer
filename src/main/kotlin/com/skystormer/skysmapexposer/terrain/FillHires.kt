package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import com.skystormer.skysmapexposer.terrain.TerrainFill.BUILDERS
import com.skystormer.skysmapexposer.terrain.FillTracker.Counts
import com.skystormer.skysmapexposer.terrain.FillJobs.FillJob
import com.skystormer.skysmapexposer.terrain.TerrainFill.LOGGED_FAILURES
import com.skystormer.skysmapexposer.terrain.TerrainFill.PIECE_WAIT_MINUTES
import com.skystormer.skysmapexposer.terrain.FillDelivery.PiecePlan
import com.skystormer.skysmapexposer.terrain.TerrainFill.RETRY_WAITS_MS
import com.skystormer.skysmapexposer.terrain.FillTracker.TransferTracker
import com.skystormer.skysmapexposer.terrain.FillJobs.beforePiece
import com.skystormer.skysmapexposer.terrain.FillJobs.checkBatch
import com.skystormer.skysmapexposer.terrain.FillDelivery.collectPieceChunks
import com.skystormer.skysmapexposer.terrain.TerrainFill.deleteFolder
import com.skystormer.skysmapexposer.terrain.FillDelivery.deliverChunks
import com.skystormer.skysmapexposer.terrain.FillJobs.holdUp
import com.skystormer.skysmapexposer.terrain.FillJobs.nextPiece
import com.skystormer.skysmapexposer.terrain.TerrainFill.nowIn
import com.skystormer.skysmapexposer.terrain.FillDelivery.prepare
import com.skystormer.skysmapexposer.terrain.TerrainFill.sparesOf
import com.skystormer.skysmapexposer.terrain.FillPieces.tilesUnder
import com.skystormer.skysmapexposer.terrain.FillTracker.updateFillMessage
import com.skystormer.skysmapexposer.terrain.FillJobs.waitForRetries
import com.skystormer.skysmapexposer.terrain.FillJobs.waitWhileBusy

/** The part of a fill that rebuilds BlueMap's 3D tiles: downloaded and rebuilt a few pieces ahead, on threads of their own. */
internal object FillHires {

    internal class HiresTileEntry(val tile: ChunkRebuilder.Tile, val hash24: Int, val modifiedAtMs: Long)

    /**
     * Puts what the flat tiles look like on the records of the mods live sync can keep up to date ([LiveCopy.flat]), before ground
     * is filled under them: only then does a change made during the fill, or before live sync first looks, stand out later.
     * Kept whether live sync is on or not. On the fill's own thread.
     */
    internal class FlatBefore(private val job: FillJob, private val blueMap: BlueMap, private val tileSize: Int, private val rendered: Set<Pair<Int, Int>>) {
        private val copies = job.targets.filterIsInstance<LiveCopy>().filter { it.unfit() == null }

        /** What each tile was last put on record as, this fill. */
        private val done = HashMap<Pair<Int, Int>, Int>()

        /** Before the 3D tiles under [chunks] are downloaded. One that cannot be had stays off the record: all of its ground is looked at then. */
        fun download(chunks: List<ChunkPos>) {
            if (copies.isEmpty()) return
            for (at in tilesOver(chunks)) {
                if (at in done || at !in rendered || job.cancelled) continue
                done[at] = 0
                try {
                    val asked = System.currentTimeMillis()
                    val reply = job.outage.ask(packXZ(at.first, at.second)) { blueMap.fetchTile(job.map, 1, at.first, at.second, revalidate = true) }
                    if (reply is BlueMap.TileReply.Image) put(at, BlueMapPicture.decode(at.first, at.second, tileSize, reply.bytes), asked)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    Log.warn("Terrain fill: BlueMap surface tile {} is not on record for live sync: {}", at, e.toString())
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                }
            }
        }

        /** Before [chunks] built from the flat tiles themselves are handed over. */
        fun use(chunks: List<ChunkPos>, tile: (Int, Int) -> BlueMapPicture.Tile?) {
            if (copies.isEmpty()) return
            for (at in tilesOver(chunks)) tile(at.first, at.second)?.let { put(at, it, System.currentTimeMillis()) }
        }

        private fun put(at: Pair<Int, Int>, tile: BlueMapPicture.Tile, seenAt: Long) {
            val hashes = FlatRecord.hashes(tile)
            // The same again: what was filled under it since is no older ground.
            if (done.put(at, hashes.contentHashCode()) == hashes.contentHashCode()) return
            for (copy in copies) {
                val ours by lazy { oursUnder(copy, at) }
                copy.flat.beforeFill(job.dimension, at.first, at.second, hashes, seenAt) { cell ->
                    ours?.let { known -> CopySync.chunksIn(at.first, at.second, tileSize, cell).any { it in known } } ?: true
                }
            }
        }

        /** What was filled there before, or null when the mod cannot say: then all of it may be. */
        private fun oursUnder(copy: LiveCopy, at: Pair<Int, Int>): Set<ChunkPos>? = try {
            copy.ours((0 until FlatRecord.cells(tileSize)).flatMap { CopySync.chunksIn(at.first, at.second, tileSize, it) }.distinct())
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            null
        }

        private fun tilesOver(chunks: List<ChunkPos>): List<Pair<Int, Int>> = if (chunks.isEmpty()) emptyList() else BlueMapPicture.tilesOver(
            chunks.minOf { it.minBlockX }, chunks.minOf { it.minBlockZ }, chunks.maxOf { it.maxBlockX }, chunks.maxOf { it.maxBlockZ }, tileSize,
        )
    }

    /** A piece of the area on its way: what is to be built of it, and the rebuild under way. */
    internal class Pending(val piece: Pair<Int, Int>, val lastTry: Boolean, val plan: PiecePlan, val pieceTiles: Set<Pair<Int, Int>>, val built: Future<Built>)

    /** A rebuilt piece: its chunks with what each mod made of them, their hashes for Voxy, and its tiles' fate. */
    internal class Built(
        val chunks: List<BuiltChunk>,
        val prepared: Map<ChunkPos, Map<FillTarget, Any?>>,
        val hashes: Map<ChunkPos, Int>,
        val empty: Int,
        val asked: Int,
        val found: Int,
        val failed: List<String>,
        /** How many of [failed] failed for want of memory, not through any fault of the tile. */
        val ranOut: Int = 0,
    )

    /**
     * A fill's 3D tiles: each downloaded once, shared by the pieces side by side, and kept in a folder
     * ([sparesOf]) only while a piece not yet started still needs it. [get], [starting] and [lastUsed]
     * on the fill's own thread.
     */
    internal class HiresTiles(
        private val job: FillJob,
        private val blueMap: BlueMap,
        private val layout: BlueMap.HiresLayout,
        private val downloads: ExecutorService,
        private val tracker: TransferTracker,
        pieces: List<Set<Pair<Int, Int>>>,
    ) {
        private val shared = SharedTiles<HiresTileEntry?>(KEPT_TILES)
        private val spare = sparesOf(job.session)

        /** How many pieces not yet started read each tile. */
        private val later = ConcurrentHashMap<Long, Int>()

        /** When BlueMap last changed each tile kept in [spare]. */
        private val modified = ConcurrentHashMap<Long, Long>()

        init {
            for (tiles in pieces) for ((tx, tz) in tiles) later.merge(packXZ(tx, tz), 1, Int::plus)
            deleteFolder(spare)
        }

        private fun file(key: Long): Path = spare.resolve("${(key shr 32).toInt()}_${key.toInt()}.prbm")

        fun get(tx: Int, tz: Int): CompletableFuture<HiresTileEntry?> {
            val key = packXZ(tx, tz)
            return shared.get(key) { CompletableFuture.supplyAsync({ read(key, tx, tz) }, downloads) }
        }

        private fun read(key: Long, tx: Int, tz: Int): HiresTileEntry? {
            val file = file(key)
            val saved = if (modified.containsKey(key)) runCatching { Files.readAllBytes(file) }.getOrNull() else null
            var modifiedAt = modified[key] ?: 0L
            val bytes = saved ?: (job.outage.ask(key) { blueMap.fetchHires(job.map, tx, tz) } as? BlueMap.TileReply.Image)?.let {
                modifiedAt = it.modifiedAtMs
                it.bytes
            }
            if (saved == null) tracker.recordHires(tx to tz, bytes?.size?.toLong() ?: 0L)
            // Read first, so a tile that does not read is never kept to be read again.
            val faces = bytes?.let { HiresTile.read(BlueMap.gunzipIfNeeded(it, MAX_TILE_BYTES)) }
            if ((later[key] ?: 0) > 0) {
                if (saved == null && bytes != null && !job.cancelled) runCatching {
                    Files.createDirectories(spare)
                    SafeFiles.write(file, bytes)
                    modified[key] = modifiedAt
                }
            } else if (saved != null) {
                runCatching { Files.deleteIfExists(file) }
            }
            if (bytes == null || faces == null) return null
            return HiresTileEntry(ChunkRebuilder.Tile(faces, layout.blockX(tx), layout.blockZ(tz)), VoxySyncIndex.bytesHash24(bytes), modifiedAt)
        }

        /** A piece starting no longer waits for its [tiles]; returns those no later piece reads, for [lastUsed]. */
        fun starting(tiles: Set<Pair<Int, Int>>): List<Long> =
            tiles.map { (tx, tz) -> packXZ(tx, tz) }.filter { key -> later.merge(key, -1, Int::plus)!! <= 0 }

        /** Lets go of the tiles held in memory; what a later piece needs is on disk. */
        fun release() = shared.release()

        /** After the piece has asked for its own: [keys] with no fetch under way go now; a fetch still under way deletes its file itself. */
        fun lastUsed(keys: List<Long>) {
            for (key in keys) if (shared.peek(key)?.isDone != false) runCatching { Files.deleteIfExists(file(key)) }
        }
    }

    internal fun runHiresPieces(
        job: FillJob,
        blueMap: BlueMap,
        downloads: ExecutorService,
        builders: ExecutorService,
        layout: BlueMap.HiresLayout,
        textures: ChunkRebuilder.Textures,
        pieces: List<Pair<Int, Int>>,
        pieceTilesList: List<Set<Pair<Int, Int>>>,
        counts: Counts,
        tracker: TransferTracker,
        flatBefore: FlatBefore?,
        chunkCap: Int,
    ) {
        val tb = job.textureBlocks ?: return
        val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
        // One rebuilder for each rebuilding thread: each keeps its own working space.
        val rebuilders = ThreadLocal.withInitial { ChunkRebuilder(tb, biomes, job.factory, job.minY, job.height, filterDeepCaves = true) }
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress
        val tiles = HiresTiles(job, blueMap, layout, downloads, tracker, pieceTilesList)
        val loggedFailures = AtomicInteger()
        val pending = ArrayDeque<Pending>()
        val tilesOf = pieces.zip(pieceTilesList).toMap()
        val left = PiecesLeft(pieces, job.aroundX, job.aroundZ, ::orderPiecesByDistance)
        val retries = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)

        // Hands a rebuilt piece to the mods, in order, here on the fill's own thread.
        fun finish(piece: Pending) {
            val built = try {
                awaitPiece(job, piece.built) ?: return
            } catch (e: OutOfMemoryError) {
                MemoryGuard.game.ranOut()
                Built(emptyList(), emptyMap(), emptyMap(), 0, 1, 0, listOf(e.toString()), ranOut = 1)
            }
            val again = built.failed.isNotEmpty() && retries.failed(piece.piece, System.currentTimeMillis())
            if (!again) retries.done(piece.piece)
            counts.asked += built.asked
            counts.found += built.found
            // Short of memory says nothing against the tiles, so it does not count towards giving up on them all.
            val fault = if (again) built.ranOut else 0
            checkBatch(job, built.asked - fault, built.failed.drop(fault), again) { Ui.text("skysmapexposer.fill.every_bluemap_3d_tile", it) }
            counts.empty += built.empty
            deliverChunks(job, built.chunks, piece.plan, emptySection, is3d = true, prepared = built.prepared) { pos -> built.hashes[pos] ?: 1 }
            counts.built += built.chunks.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            if (!again) tracker.finishHiresPiece(piece.pieceTiles)
            updateFillMessage(job)
        }

        while (!job.cancelled && progress.active.isNotEmpty()) {
            // Never more than a few pieces ahead of what the mods have taken, one with memory running
            // short; and none while one is behind.
            val short = MemoryGuard.game.level != MemoryGuard.Level.FINE
            while (pending.size >= (if (short) 1 else AHEAD)) finish(pending.removeFirst())
            // Nothing is held in memory through a wait.
            if (holdUp() != null) while (pending.isNotEmpty() && !job.cancelled) finish(pending.removeFirst())
            if (short) tiles.release()
            beforePiece(job)
            if (job.cancelled || job.session.voxySyncIndex.countHires3d(job.dimension) >= chunkCap) break
            val piece = nextPiece(job, left, retries)
            if (piece == null) {
                if (pending.isNotEmpty()) finish(pending.removeFirst()) else if (!waitForRetries(job, retries)) break
                continue
            }
            val pieceTiles = tilesOf.getValue(piece)
            val lastTry = retries.lastTry(piece)
            val done = if (retries.again(piece)) emptyList() else tiles.starting(pieceTiles)
            val plan = collectPieceChunks(piece, job, targetHires3d = true, allowQualityDowngrade = false, nowMs = System.currentTimeMillis())
            if (plan.chunks.isEmpty()) {
                tiles.lastUsed(done)
                retries.done(piece)
                tracker.finishHiresPiece(pieceTiles)
                updateFillMessage(job)
                continue
            }
            flatBefore?.download(plan.chunks)
            val needed = LinkedHashSet<Pair<Int, Int>>()
            for (pos in plan.chunks) needed += tilesUnder(pos, layout)
            val fetches = needed.map { it to tiles.get(it.first, it.second) }
            tiles.lastUsed(done)
            // Rebuilt on a rebuilding thread once its tiles are in; the mods' own forms made there too.
            val rebuild = CompletableFuture.supplyAsync({ rebuild(job, plan, layout, fetches, rebuilders.get(), textures, loggedFailures, lastTry) }, builders)
            pending.addLast(Pending(piece, lastTry, plan, pieceTiles, rebuild))
        }
        while (pending.isNotEmpty() && !job.cancelled) finish(pending.removeFirst())
        waitWhileBusy(job)
    }

    /** What came of [piece], waited for a little at a time, so a stop is heard at once; null when stopped. */
    private fun awaitPiece(job: FillJob, piece: Future<Built>): Built? {
        val giveUp = System.nanoTime() + TimeUnit.MINUTES.toNanos(PIECE_WAIT_MINUTES)
        while (!job.cancelled) {
            try {
                return piece.get(250, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                if (System.nanoTime() > giveUp) throw IOException("a piece of the fill took over $PIECE_WAIT_MINUTES minutes")
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
        return null
    }

    /** Rebuilds [plan]'s chunks from [fetches], once they are in, leaving out of it what Voxy should not take. Rebuilding thread. */
    internal fun rebuild(
        job: FillJob,
        plan: PiecePlan,
        layout: BlueMap.HiresLayout,
        fetches: List<Pair<Pair<Int, Int>, CompletableFuture<HiresTileEntry?>>>,
        rebuilder: ChunkRebuilder,
        textures: ChunkRebuilder.Textures,
        loggedFailures: AtomicInteger,
        lastTry: Boolean,
    ): Built {
        val loaded = HashMap<Pair<Int, Int>, HiresTileEntry>(fetches.size)
        val failedCoords = HashSet<Pair<Int, Int>>()
        val errors = ArrayList<String>()
        var ranOut = 0
        for ((coord, fetch) in fetches) {
            if (job.cancelled) return Built(emptyList(), emptyMap(), emptyMap(), 0, 0, 0, emptyList())
            // One tile that times out, fails to download or cannot be read is skipped, not the fill.
            try {
                fetch.get(2, TimeUnit.MINUTES)?.let { loaded[coord] = it }
            } catch (e: Exception) {
                val cause = (e as? ExecutionException)?.cause ?: e
                failedCoords += coord
                if (cause is OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                    errors.add(ranOut++, cause.toString())
                } else errors += cause.toString()
                if (loggedFailures.incrementAndGet() <= LOGGED_FAILURES) {
                    Log.warn("Terrain fill: {} BlueMap 3D tile {}: {}", if (lastTry) "skipped" else "will try again", coord, cause.toString())
                }
            }
        }
        // What a failed tile covers is left for the next try, not built with a hole in it, until the last.
        if (!lastTry && failedCoords.isNotEmpty()) plan.chunks.removeAll { pos -> tilesUnder(pos, layout).any { it in failedCoords } }

        val now = System.currentTimeMillis()
        val hashes = HashMap<ChunkPos, Int>(plan.chunks.size)
        for (pos in plan.chunks) {
            val targets = plan.wanted[pos] ?: continue
            if (targets.none { it is VoxyTarget }) continue
            val action = plan.voxyActions[pos] ?: continue
            val overlapping = tilesUnder(pos, layout)
            // Never replace an existing chunk if any 3D tile over it failed or is missing.
            val missingOverlap = overlapping.any { it in failedCoords }
            val present = overlapping.mapNotNull { loaded[it] }
            if (present.isEmpty() || (action != VoxySyncPolicy.ChunkAction.FILL_EMPTY && (missingOverlap || present.size < overlapping.size))) {
                targets.removeAll { it is VoxyTarget }
                continue
            }
            val sortedHashes = overlapping.sortedWith(compareBy({ it.first }, { it.second })).mapNotNull { loaded[it]?.hash24 }.toIntArray()
            val combinedHash = VoxySyncIndex.combineHashes24(sortedHashes)
            val apply = VoxySyncPolicy.shouldApplyTile(
                action = action,
                syncedPacked = plan.voxySynced[pos] ?: 0,
                targetHires3d = true,
                visitSeenMs = plan.voxySeenMs[pos] ?: 0L,
                tileModifiedMs = present.maxOf { it.modifiedAtMs },
                tileHash24 = combinedHash,
                isLiveSse = false,
                nowMs = now,
            )
            if (!apply) targets.removeAll { it is VoxyTarget } else hashes[pos] = combinedHash
        }

        val wanted = plan.chunks.filter { !plan.wanted[it].isNullOrEmpty() }
        val chunks = if (wanted.isEmpty()) emptyList() else rebuilder.build(wanted, loaded.values.map { it.tile }, textures)
        val prepared = chunks.associate { it.pos to prepare(it, plan.wanted[it.pos].orEmpty()) }
        return Built(chunks, prepared, hashes, wanted.size - chunks.size, fetches.size, loaded.size, errors, ranOut)
    }

    /** Pieces downloaded and rebuilt ahead of the one the mods are taking: enough to keep every thread busy, few enough to hold little memory. */
    private val AHEAD = BUILDERS + 3
    private const val KEPT_TILES = 48
    private const val MAX_TILE_BYTES = 32 * 1024 * 1024
}
