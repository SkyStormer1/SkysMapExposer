package com.skystormer.skysmapexposer.terrain

import net.minecraft.world.level.ChunkPos
import com.skystormer.skysmapexposer.terrain.LiveSyncHires.syncHiresTile
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.ChangedCell
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedHires
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.Looked
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.buildSurfaceSpiral
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.changedAfterOver
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.has3dGround
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.hasOlderVisit
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.serverHasAll
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.serverHasSome
import com.skystormer.skysmapexposer.terrain.LiveSyncSurface.syncSurfaceTile
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.tileInRadius
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius
import com.skystormer.skysmapexposer.terrain.LiveSync.LIVE_RETRY_FOR_MS
import com.skystormer.skysmapexposer.terrain.LiveSync.LIVE_RETRY_WAIT_MS

/**
 * Finding what changed without being told: flat tiles are compared with how they looked when the 3D ground under them
 * was last up to date ([FlatRecord]), and only the squares that differ are looked at in 3D.
 */
internal class LiveSyncChecks(private val job: LiveSyncJob, tools: LiveSyncTools, private val tiles: LiveSyncTiles) {

    private val tileSize = tools.tileSize
    private val hiresLayout = tools.hiresLayout
    private val guide = tools.guide
    private val worldMapGuesses = tools.worldMapGuesses
    private val surfaceBuilder = tools.surfaceBuilder
    private val hiresTextures = tools.hiresTextures
    private val rebuilder = tools.rebuilder
    private val emptySection = tools.emptySection
    private val minSectionY = tools.minSectionY

    /** [syncSurfaceTile] for flat tile ([tx], [tz]). */
    fun syncSurface(tx: Int, tz: Int, forceNetwork: Boolean, checkContentHash: Boolean, changedAfter: (ChunkPos) -> Long = { 0L }): Looked = syncSurfaceTile(
        job, tx, tz, tileSize, forceNetwork, checkContentHash,
        minSectionY, surfaceBuilder, tiles.lowresSource, emptySection, guide, worldMapGuesses, tiles::fetchSurfaceTile, changedAfter,
    )

    /** [syncHiresTile] for 3D tile ([hx], [hz]); nothing to do where there is no 3D ground to make. */
    fun syncHires(
        hx: Int, hz: Int, forceNetwork: Boolean, checkContentHash: Boolean,
        fetchTile: (Int, Int, Boolean, String?) -> FetchResult<DecodedHires> = tiles::fetchHiresTile, beforeFetch: () -> Unit = {}, changedAfter: (ChunkPos) -> Long = { 0L },
    ): Looked {
        if (hiresLayout == null || hiresTextures == null || rebuilder == null || emptySection == null) return Looked(true)
        return syncHiresTile(job, hiresLayout, hiresTextures, hx, hz, forceNetwork, checkContentHash, minSectionY, rebuilder, emptySection, fetchTile, beforeFetch, changedAfter)
    }

    // Tried once each between checks, so a flat tile that cannot be read never holds up the 3D ones.
    val flatTried = HashSet<Pair<Int, Int>>()

    /** Before 3D tile ([hx], [hz]) is downloaded: the flat tiles over it go on record, if they are not yet. */
    fun recordFlat(hx: Int, hz: Int) {
        val hl = hiresLayout ?: return
        val x = hl.blockX(hx)
        val z = hl.blockZ(hz)
        for (at in BlueMapPicture.tilesOver(x, z, x + hl.tileSize - 1, z + hl.tileSize - 1, tileSize)) {
            val (tx, tz) = at
            if (at !in tiles.rendered || job.session.flatRecord.has(job.dimension, tx, tz, tileSize) || !flatTried.add(at)) continue
            val flat = tiles.fetchFlat(tx, tz) ?: continue
            job.session.flatRecord.start(job.dimension, tx, tz, FlatRecord.hashes(flat.tile), flat.fetchedAt) { has3dGround(job, tx, tz, tileSize, it) }
        }
    }

    // The check's own work: flat tiles to compare with the record, then the squares that differ.
    val flatToCheck = ArrayDeque<Pair<Int, Int>>()
    val changedCells = ArrayDeque<ChangedCell>()

    // Compared since the check began; those with 3D ground changed that was out of its range then; and those
    // to compare again once you have been gone long enough. The world map's are apart, as it has no 3D ground.
    val flatChecked = CheckedTiles(tileSize)
    val flatLeft = HashSet<Pair<Int, Int>>()
    val surfaceChecked = CheckedTiles(tileSize)
    val flatHeld = HashMap<Pair<Int, Int>, Long>()

    /** Not all of a flat tile's 3D ground could be written: looked at again as you move, or once all of it is within the radius. */
    fun flatLeftOver(tile: Pair<Int, Int>) {
        val wasWhole = !flatChecked.due(tile, playerChunkX, playerChunkZ, syncRadius)
        if (wasWhole) flatChecked.changed(tile)
    }

    /** Whether what live sync may write there is 3D ground, not made from the flat tiles. */
    fun in3dRange(tx: Int, tz: Int): Boolean {
        if (hiresLayout == null || rebuilder == null || hiresTextures == null || !job.voxy3d) return false
        val radius = if (job.source != Config.TerrainFillSource.HYBRID) syncRadius
        else if (syncRadius == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(syncRadius, TerrainFill.HYBRID_3D_RADIUS)
        return tileInRadius(tx, tz, tileSize, playerChunkX, playerChunkZ, radius)
    }

    /** Whether the 3D tiles may write over ground you explored there: past the most 3D ground, the flat ones do. */
    fun exploredIn3d(tx: Int, tz: Int): Boolean = in3dRange(tx, tz) && !(
        job.source == Config.TerrainFillSource.HYBRID &&
            job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
        )

    // How often in a row the ground of a copy under a flat tile could not be brought up to date.
    val copyTries = HashMap<Pair<Int, Int>, Int>()

    fun holdFlat(at: Pair<Int, Int>, again: Boolean) {
        if (!again) return
        val tries = copyTries.merge(at, 1, Int::plus) ?: 1
        flatHeld[at] = System.currentTimeMillis() + minOf(LIVE_RETRY_WAIT_MS shl minOf(tries - 1, 10), LIVE_RETRY_FOR_MS)
    }

    /**
     * Whether 3D [tile], as [kept], has all that a flat tile downloaded at [seenAt] shows: it was downloaded since, or since
     * BlueMap says without a gap which 3D tiles it changes, as it tells of the flat one last. What it told of and is still waiting is old.
     */
    fun hasChange(tile: Pair<Int, Int>, kept: DecodedHires, seenAt: Long): Boolean = !job.liveHiresQueue.contains(tile) &&
        (kept.fetchedAt >= seenAt || (job.hears3d && job.heardSince in 1L until kept.fetchedAt))

    /** Brings what [among] have of 3D tile ([hx], [hz]) up to date, from tiles that have what a flat one shows at [seenAt]. */
    fun syncCopies(among: List<LiveCopy>, hx: Int, hz: Int, seenAt: Long, oldUntil: Long): CopySync.Looked {
        if (hiresLayout == null || rebuilder == null || hiresTextures == null) return CopySync.Looked(true)
        return job.copySync.update(
            among, hiresLayout, hx, hz,
            tileAt = { tx, tz ->
                val recent = synchronized(tiles.hiresCache) { tiles.hiresCache[tx to tz] }?.takeIf { hasChange(tx to tz, it, seenAt) }
                when (val reply = if (recent != null) FetchResult.Hit(recent) else tiles.fetchHiresTile(tx, tz, forceNetwork = true, ifModifiedSince = null)) {
                    is FetchResult.Hit -> CopySync.Got(reply.value.tile)
                    is FetchResult.Failed -> CopySync.Got(null, failed = true)
                    is FetchResult.NotModified, is FetchResult.Empty -> CopySync.Got(null)
                }
            },
            build = { chunks, tiles -> rebuilder.build(chunks, tiles, hiresTextures) },
            stopped = { job.stopped },
            oldUntil = oldUntil,
        )
    }

    // Tiles with land in them that the server sends now. BlueMap's changes there are looked at once it no longer does.
    val leftToServer = HashSet<Pair<Int, Int>>()

    fun compareFlat(tx: Int, tz: Int) {
        // Nothing to do there, so it is not downloaded, and stays unchecked for when you move on.
        if (serverHasAll(job, job.farMods, tx, tz, tileSize)) return
        if (serverHasSome(job, tx, tz, tileSize)) leftToServer += tx to tz
        val chunkX = playerChunkX
        val chunkZ = playerChunkZ
        val radius = syncRadius
        tiles.looking = true
        val flat = try {
            tiles.fetchFlat(tx, tz)
        } finally {
            tiles.looking = false
        }
        if (flat == null) return
        flatChecked.checked(tx to tz, chunkX, chunkZ, radius)
        flatLeft -= tx to tz
        if (job.copies.isNotEmpty() && rebuilder != null) {
            val told = job.copySync.compare(tx, tz, tileSize, FlatRecord.hashes(flat.tile), flat.fetchedAt)
            if (told && job.copySync.cells.none { it.tx == tx && it.tz == tz }) copyTries.remove(tx to tz)
            holdFlat(tx to tz, again = !told)
        }
        if (!job.voxyEnabled) return
        val hashes = FlatRecord.hashes(flat.tile)
        val record = job.session.flatRecord
        val in3d = in3dRange(tx, tz)
        val explored3d = exploredIn3d(tx, tz)
        val fromFlat = HashMap<Int, Long>()
        for ((cell, known) in record.compare(job.dimension, tx, tz, hashes, flat.fetchedAt)) {
            // A date says more than the record does.
            val changedAfter = if (known > 0L && flat.modifiedAtMs == 0L) known + VoxySyncPolicy.KNOWN_SLACK_MS else 0L
            val blueMaps = has3dGround(job, tx, tz, tileSize, cell)
            val explored = changedAfter > 0L && hasOlderVisit(job, tx, tz, tileSize, cell, changedAfter)
            if (explored && !explored3d) fromFlat[cell] = changedAfter
            if (in3d && (blueMaps || (explored && explored3d))) {
                changedCells += ChangedCell(tx, tz, cell, hashes.size, hashes[cell], flat.fetchedAt, changedAfter)
            } else if (!blueMaps && cell !in fromFlat) {
                record.set(job.dimension, tx, tz, hashes.size, cell, hashes[cell], flat.fetchedAt)
            } else if (blueMaps) flatLeft += tx to tz
        }
        if (fromFlat.isEmpty()) return
        val looked = syncSurface(tx, tz, forceNetwork = false, checkContentHash = true) { changedAfterOver(it, tx, tz, tileSize, fromFlat) }
        if (looked.againAt > 0L) flatHeld[tx to tz] = looked.againAt
        if (looked.failed) flatChecked.changed(tx to tz)
        if (!looked.done || job.stopped) return
        for (cell in fromFlat.keys) {
            if (!has3dGround(job, tx, tz, tileSize, cell)) record.set(job.dimension, tx, tz, hashes.size, cell, hashes[cell], flat.fetchedAt)
        }
    }

    /** The flat tiles over 3D ground, the nearest first. */
    fun flatOver3d(): List<Pair<Int, Int>> {
        if (rebuilder == null || hiresTextures == null) return emptyList()
        val radius = if (job.source != Config.TerrainFillSource.HYBRID || job.copies.isNotEmpty()) syncRadius
        else if (syncRadius == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(syncRadius, TerrainFill.HYBRID_3D_RADIUS)
        return buildSurfaceSpiral(tiles.rendered, tileSize, playerChunkX, playerChunkZ, radius)
    }
}
