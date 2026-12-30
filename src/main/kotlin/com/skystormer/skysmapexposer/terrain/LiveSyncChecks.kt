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
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.loadedForSync
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.serverHasAll
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.serverHasSome
import com.skystormer.skysmapexposer.terrain.LiveSyncSurface.syncSurfaceTile
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.tileInRadius
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius

/**
 * Finding what changed without being told: flat tiles are compared with how they looked when the 3D ground under them
 * was last up to date ([FlatRecord]), and only the squares that differ are looked at in 3D.
 */
internal class LiveSyncChecks(private val job: LiveSyncJob, tools: LiveSyncTools, private val tiles: LiveSyncTiles) {

    private val tileSize = tools.tileSize
    private val detailed = tools.detailed
    private val guide = tools.guide
    private val worldMapGuesses = tools.worldMapGuesses
    private val surfaceBuilder = tools.surfaceBuilder
    private val emptySection = tools.emptySection

    /** [syncSurfaceTile] for flat tile ([tx], [tz]). */
    fun syncSurface(tx: Int, tz: Int, forceNetwork: Boolean, checkContentHash: Boolean, changedAfter: (ChunkPos) -> Long = { 0L }): Looked = syncSurfaceTile(
        job, tx, tz, tileSize, forceNetwork, checkContentHash,
        surfaceBuilder, tiles.lowresSource, emptySection, guide, worldMapGuesses, tiles::fetchSurfaceTile, changedAfter,
    )

    /** [syncHiresTile] for 3D tile ([hx], [hz]) and each of [mods]; nothing to do where there is no 3D ground to make. */
    fun syncHires(
        hx: Int, hz: Int, forceNetwork: Boolean, checkContentHash: Boolean, mods: List<SyncedMod> = job.far,
        fetchTile: (Int, Int, Boolean, String?) -> FetchResult<DecodedHires> = tiles::fetchHiresTile, beforeFetch: () -> Unit = {}, changedAfter: (ChunkPos) -> Long = { 0L },
    ): Looked {
        if (detailed == null || emptySection == null) return Looked(true)
        val once = FetchOnce(fetchTile)
        return mods.fold(Looked(true)) { all, mod ->
            if (job.stopped) all + Looked(false) else all + syncHiresTile(job, mod, detailed, hx, hz, forceNetwork, checkContentHash, emptySection, once.forNextMod(), beforeFetch, changedAfter)
        }
    }

    // Tried once each between checks, so a flat tile that cannot be read never holds up the 3D ones.
    val flatTried = HashSet<Pair<Int, Int>>()

    /** Before 3D tile ([hx], [hz]) is downloaded: the flat tiles over it go on record, if they are not yet. */
    fun recordFlat(hx: Int, hz: Int) {
        val hl = detailed?.layout ?: return
        val x = hl.blockX(hx)
        val z = hl.blockZ(hz)
        for (at in BlueMapPicture.tilesOver(x, z, x + hl.tileSize - 1, z + hl.tileSize - 1, tileSize)) {
            val (tx, tz) = at
            val without = job.far.filterNot { it.flat.has(job.dimension, tx, tz, tileSize) }
            if (at !in tiles.rendered || without.isEmpty() || !flatTried.add(at)) continue
            val flat = tiles.fetchFlat(tx, tz) ?: continue
            for (mod in without) mod.flat.start(job.dimension, tx, tz, FlatRecord.hashes(flat.tile), flat.fetchedAt) { has3dGround(job, mod, tx, tz, tileSize, it) }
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
        if (detailed == null || !job.far3d) return false
        val radius = HybridCore.within(job.source, syncRadius)
        return tileInRadius(tx, tz, tileSize, playerChunkX, playerChunkZ, radius)
    }

    /** Whether the 3D tiles may write over ground you explored there: past the most 3D ground, the flat ones do. */
    private fun exploredIn3d(mod: SyncedMod, tx: Int, tz: Int): Boolean = in3dRange(tx, tz) && !HybridCore.isFull(job.source, mod.index, job.dimension)

    /**
     * Whether 3D [tile], as [kept], has all that a flat tile downloaded at [seenAt] shows: it was downloaded since, or since
     * BlueMap says without a gap which 3D tiles it changes, as it tells of the flat one last. What it told of and is still waiting is old.
     */
    fun hasChange(tile: Pair<Int, Int>, kept: DecodedHires, seenAt: Long): Boolean = !job.liveHiresQueue.contains(tile) &&
        (kept.fetchedAt >= seenAt || (job.hears3d && job.heardSince in 1L until kept.fetchedAt))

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
        for (mod in job.far) if (!job.stopped) compareFlat(mod, tx, tz, flat)
    }

    /** [mod] could not say what it has under flat [tile]: compared again in a while, or once the mod is back if it is left alone. */
    private fun askAgain(mod: SyncedMod, tile: Pair<Int, Int>) {
        flatLeft += tile
        if (!mod.guard.leftAlone) flatHeld.putIfAbsent(tile, System.currentTimeMillis() + ASK_AGAIN_MS)
    }

    private fun compareFlat(mod: SyncedMod, tx: Int, tz: Int, flat: LiveSyncJobs.DecodedSurface) {
        val hashes = FlatRecord.hashes(flat.tile)
        val record = mod.flat
        // Filled by a version that kept no records: looking at all of it would download the 3D tiles of the whole fill again.
        if (mod.name != "Voxy" && !record.has(job.dimension, tx, tz, tileSize)) record.start(job.dimension, tx, tz, hashes, flat.fetchedAt) { false }
        val differing = record.compare(job.dimension, tx, tz, hashes, flat.fetchedAt)
        if (differing.isEmpty()) return
        val under = differing.keys.flatMap { FlatRecord.chunksIn(tx, tz, tileSize, it) }.distinct().filterNot { loadedForSync(job.dimension, it.x(), it.z()) }
        // Not known whose it is, or not yet: the record stays as it is.
        if (mod.guard.ask({ false }) { LiveSyncFar.learn(job, mod, under) } == null) return askAgain(mod, tx to tz)
        val in3d = in3dRange(tx, tz)
        val explored3d = exploredIn3d(mod, tx, tz)
        val fromFlat = HashMap<Int, Long>()
        for ((cell, known) in differing) {
            // A date says more than the record does.
            val changedAfter = if (known > 0L && flat.modifiedAtMs == 0L) known + SyncPolicy.KNOWN_SLACK_MS else 0L
            val blueMaps = has3dGround(job, mod, tx, tz, tileSize, cell)
            val explored = changedAfter > 0L &&
                mod.guard.ask({ false }) { hasOlderVisit(job, mod, tx, tz, tileSize, cell, changedAfter) } ?: return askAgain(mod, tx to tz)
            if (explored && !explored3d) fromFlat[cell] = changedAfter
            if (in3d && (blueMaps || (explored && explored3d))) {
                changedCells.removeIf { it.mod === mod && it.tx == tx && it.tz == tz && it.cell == cell }
                changedCells += ChangedCell(mod, tx, tz, cell, hashes.size, hashes[cell], flat.fetchedAt, changedAfter)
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
            if (!has3dGround(job, mod, tx, tz, tileSize, cell)) record.set(job.dimension, tx, tz, hashes.size, cell, hashes[cell], flat.fetchedAt)
        }
    }

    /** The flat tiles over 3D ground, the nearest first. */
    fun flatOver3d(): List<Pair<Int, Int>> {
        if (detailed == null) return emptyList()
        val radius = HybridCore.within(job.source, syncRadius)
        return buildSurfaceSpiral(tiles.rendered, tileSize, playerChunkX, playerChunkZ, radius)
    }

    private companion object {
        const val ASK_AGAIN_MS = 30_000L
    }
}

/**
 * Tiles for one mod after the other: what was just downloaded for one will do for the next. So will that it failed, or the next
 * one having it would take it off the wait for another try, which the first still needs.
 */
internal class FetchOnce<T>(private val fetchTile: (Int, Int, Boolean, String?) -> FetchResult<T>) {
    private val had = HashMap<Pair<Int, Int>, FetchResult<T>>()

    fun forNextMod(): (Int, Int, Boolean, String?) -> FetchResult<T> {
        val asked = HashSet<Pair<Int, Int>>()
        return { x, z, force, since ->
            val at = x to z
            // Asked for a second time by the same mod, the first was too old for it.
            val known = if (asked.add(at)) had[at]?.takeIf { force || it is FetchResult.Failed } else null
            known ?: fetchTile(x, z, force, since).also { if (it is FetchResult.Failed || (force && it is FetchResult.Hit)) had[at] = it }
        }
    }
}
