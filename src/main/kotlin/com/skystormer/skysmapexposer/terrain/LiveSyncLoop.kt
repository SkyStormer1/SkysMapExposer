package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.Looked
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.buildHiresSpiral
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.buildSurfaceSpiral
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.hiresTileInRadius
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.serverHasAll
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.serverHasSome
import com.skystormer.skysmapexposer.terrain.LiveSyncHires.syncHiresTile
import com.skystormer.skysmapexposer.terrain.LiveSyncSurface.syncSurfaceTile
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.tileInRadius
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import kotlin.math.abs
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius
import com.skystormer.skysmapexposer.terrain.LiveSync.gameBusy
import com.skystormer.skysmapexposer.terrain.LiveSync.noteHeard
import com.skystormer.skysmapexposer.terrain.LiveSync.leaveOpen
import com.skystormer.skysmapexposer.terrain.LiveSync.MAX_INGEST_QUEUE
import com.skystormer.skysmapexposer.terrain.LiveSync.LIVE_RETRY_FOR_MS
import com.skystormer.skysmapexposer.terrain.LiveSync.LIVE_RETRY_WAIT_MS

/** Live sync's round: what is done next ([run]), and the ground around you in order, nearest first. */
internal class LiveSyncLoop(private val job: LiveSyncJob, tools: LiveSyncTools, private val tiles: LiveSyncTiles, private val checks: LiveSyncChecks) {

    private val layout = tools.layout
    private val tileSize = tools.tileSize
    private val hiresLayout = tools.hiresLayout
    private val guide = tools.guide
    private val worldMapGuesses = tools.worldMapGuesses
    private val surfaceBuilder = tools.surfaceBuilder
    private val hiresTextures = tools.hiresTextures
    private val rebuilder = tools.rebuilder
    private val emptySection = tools.emptySection
    private val minSectionY = tools.minSectionY

    private fun rebuildQueues(centreCx: Int, centreCz: Int, radiusBlocks: Int): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
        // Bobby and Distant Horizons are not gone through: only what changes is looked at.
        if (!job.voxyEnabled && !job.worldMapEnabled) return emptyList<Pair<Int, Int>>() to emptyList()
        val surface = buildSurfaceSpiral(tiles.rendered, tileSize, centreCx, centreCz, radiusBlocks)
        val hl = hiresLayout
        if (!job.voxy3d || hl == null || rebuilder == null || hiresTextures == null) {
            return emptyList<Pair<Int, Int>>() to surface
        }
        val hiresRadius = if (job.source == Config.TerrainFillSource.HYBRID) {
            if (radiusBlocks == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(radiusBlocks, TerrainFill.HYBRID_3D_RADIUS)
        } else radiusBlocks
        val hires = buildHiresSpiral(tiles.rendered, tileSize, hl, centreCx, centreCz, hiresRadius)
        val overCap = job.source == Config.TerrainFillSource.HYBRID &&
            job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
        val outerSurface = if (job.worldMapEnabled || overCap) {
            surface
        } else if (job.source == Config.TerrainFillSource.HYBRID && (radiusBlocks == 0 || radiusBlocks > TerrainFill.HYBRID_3D_RADIUS)) {
            surface.filter { (tx, tz) ->
                val bx = centreCx * 16 + 8
                val bz = centreCz * 16 + 8
                abs(tx * tileSize + tileSize / 2 - bx) > TerrainFill.HYBRID_3D_RADIUS ||
                    abs(tz * tileSize + tileSize / 2 - bz) > TerrainFill.HYBRID_3D_RADIUS
            }
        } else emptyList()
        return hires to outerSurface
    }

    // Whether a full check was ever begun: from then on, ground you come to is checked too.
    private var checksBegun = false

    private var spiralCenterX = playerChunkX
    private var spiralCenterZ = playerChunkZ
    private var spiralRadius = syncRadius
    private var discoveredAtX = spiralCenterX
    private var discoveredAtZ = spiralCenterZ
    private var discoveredRadius = spiralRadius
    private fun rediscover() {
        val cx = playerChunkX
        val cz = playerChunkZ
        val radius = syncRadius
        tiles.rendered.addAll(FillPieces.discoverSurfaceTiles(job.blueMap, job.map, layout, cx * 16 + 8, cz * 16 + 8, radius) { job.stopped }.tiles)
        discoveredAtX = cx
        discoveredAtZ = cz
        discoveredRadius = radius
    }
    private val first = rebuildQueues(spiralCenterX, spiralCenterZ, spiralRadius)
    private var hiresQueue = first.first
    private var surfaceQueue = first.second
    private var hiresIndex = 0
    private var surfaceIndex = 0
    private var budgetFull = job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
    // Checked soon after you join, for what changed while you were away; not again each time you change dimension.
    private val startedAt = System.currentTimeMillis()
    private var lastRevalidatedAt = FlatRecord.countFrom(startedAt, job.session.flatRecord.checkedAt[job.dimension])
    private var spiralStep = 0
    private var checkStep = 0
    private var copyStep = 0
    private var lastSavedAt = System.currentTimeMillis()
    private var heardPutAt = lastSavedAt

    init {
        // Warm the active sync indexes on the worker thread so the settings screen never reads them from disk.
        if (job.voxyEnabled) job.session.voxySyncIndex.count(job.dimension)
        if (job.worldMapEnabled) job.session.worldMapSyncIndex.count(job.dimension)
        job.totalTiles = hiresQueue.size + surfaceQueue.size
        job.doneTiles = 0
        job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
        job.totalSurfaceTiles = surfaceQueue.size
        job.doneSurfaceTiles = 0
        job.worldMapCaughtUp = surfaceQueue.isEmpty()
    }

    /** Works until it is stopped. A round does one thing, the most pressing first, so what BlueMap has just changed never waits long. */
    fun run() {
        while (!job.stopped) {
            waitForRoom()
            if (job.stopped) break

            val now = System.currentTimeMillis()
            saveNowAndThen(now)
            beginCheck(now)
            if (changedHires(now)) continue
            val worldMapQueueFull = job.worldMapEnabled && MapMods.adapter?.liveSyncQueueFull() == true
            if (!worldMapQueueFull && (changedSurface(now) || tileFromScreen())) continue
            if (hiresAgain(now) || surfaceAgain(now, worldMapQueueFull)) continue
            if (changedCell() || changedCopyCell() || flatTile(now)) continue
            followYou()
            nextGround(now, worldMapQueueFull)
        }
    }

    /** Waits while the game is busy or short of memory, the fill has its turn, BlueMap does not answer, or the maps are behind. */
    private fun waitForRoom() {
        while (!job.stopped && (
            gameBusy ||
                MemoryGuard.game.low ||
                !TerrainFill.syncMayWork() ||
                job.session.tiles.busy.get() > 0 ||
                System.currentTimeMillis() < tiles.nextRetryAt ||
                (job.voxyEnabled && VoxyTarget.ingestQueueSize() > MAX_INGEST_QUEUE) ||
                (!job.voxyEnabled && job.worldMapEnabled && MapMods.adapter?.liveSyncQueueFull() == true)
            )
        ) {
            if (MemoryGuard.game.low) {
                synchronized(tiles.tileCache) { tiles.tileCache.clear() }
                synchronized(tiles.hiresCache) { tiles.hiresCache.clear() }
                job.shared.freeMemory()
                tiles.lowresSource.clear()
            }
            Thread.sleep(200)
        }
    }

    /** The records, now and then. */
    private fun saveNowAndThen(now: Long) {
        // Seldom, as it touches the whole record and that is then written whole ([Session.saveRecords]).
        noteHeard(job, put = now - heardPutAt >= PUT_HEARD_EVERY_MS)
        if (now - heardPutAt >= PUT_HEARD_EVERY_MS) heardPutAt = now
        if (now - lastSavedAt >= SAVE_EVERY_MS) {
            lastSavedAt = now
            job.session.saveVoxySync()
            job.session.records.saveMapSync()
            job.session.dhGround.save()
        }
    }

    /** Begins a full check when one is due: all ground is compared with what BlueMap has now. */
    private fun beginCheck(now: Long) {
        // Everything is looked at again after live updates were missed, and now and then anyway.
        if (FlatRecord.checkDue(now - lastRevalidatedAt, job.revalidateRequested, job.caughtUp, tiles.checkedOnce, job.session.hearsChangesOf(job.map))) {
            tiles.checkedOnce = true
            checksBegun = true
            job.revalidateRequested = false
            lastRevalidatedAt = now
            job.session.flatRecord.checkedAt[job.dimension] = now
            tiles.checkContentOnSpiral = true
            // A missed event can mean both changed and newly rendered tiles. Drop cached
            // revisions before checking content, otherwise the periodic pass compares old hashes.
            synchronized(tiles.tileCache) { tiles.tileCache.clear() }
            synchronized(tiles.hiresCache) { tiles.hiresCache.clear() }
            job.shared.freeMemory()
            tiles.lowresSource.clear()
            worldMapGuesses.clear()
            if (now - startedAt >= SAVE_EVERY_MS) rediscover() // else just done
            val updated = rebuildQueues(playerChunkX, playerChunkZ, syncRadius)
            hiresQueue = updated.first
            surfaceQueue = updated.second
            hiresIndex = 0
            surfaceIndex = 0
            job.totalTiles = hiresQueue.size + surfaceQueue.size
            job.doneTiles = 0
            job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
            job.totalSurfaceTiles = surfaceQueue.size
            job.doneSurfaceTiles = 0
            job.worldMapCaughtUp = surfaceQueue.isEmpty()
            // The 3D ground is checked by the flat tiles over it, not by downloading all of it again.
            checks.flatTried.clear()
            checks.flatToCheck.clear()
            checks.changedCells.clear()
            job.copySync.cells.clear()
            checks.copyTries.clear()
            checks.flatChecked.clear()
            checks.flatLeft.clear()
            checks.surfaceChecked.clear()
            checks.leftToServer.clear()
            checks.flatToCheck += checks.flatOver3d()
        }
    }

    /** A 3D tile BlueMap said has changed. */
    private fun changedHires(now: Long): Boolean {
        val liveHires = if (hiresLayout != null && rebuilder != null && hiresTextures != null && (!job.voxy3d || emptySection != null)) {
            job.liveHiresQueue.pollReady(now, HIRES_DEBOUNCE_MS, HIRES_MAX_DEBOUNCE_MS)
        } else null
        if (liveHires != null) {
            val saidAt = job.liveHiresQueue.polledSaidAt
            job.hiresInWork = liveHires to saidAt
            var left = job.voxy3d
            val effectiveLimit = if (job.source == Config.TerrainFillSource.HYBRID) {
                if (syncRadius == 0) TerrainFill.HYBRID_3D_RADIUS else minOf(syncRadius, TerrainFill.HYBRID_3D_RADIUS)
            } else syncRadius
            // Kept from before this change.
            synchronized(tiles.hiresCache) { tiles.hiresCache[liveHires]?.let { if (it.fetchedAt <= saidAt) tiles.hiresCache.remove(liveHires) } }
            var copiesLeft = job.copies.isNotEmpty()
            if (job.voxy3d && hiresTileInRadius(liveHires.first, liveHires.second, hiresLayout!!, playerChunkX, playerChunkZ, effectiveLimit)) {
                // Downloaded since, as a neighbour of another: it has the change already.
                var kept = synchronized(tiles.hiresCache) { tiles.hiresCache[liveHires] }
                val looked = syncHiresTile(
                    job, hiresLayout, hiresTextures!!, liveHires.first, liveHires.second,
                    forceNetwork = true, checkContentHash = true, minSectionY, rebuilder!!, emptySection!!, { x, z, force, since ->
                        val known = kept.takeIf { force && x to z == liveHires }
                        kept = null // once: asked again, it is not new enough
                        if (known != null) FetchResult.Hit(known) else tiles.fetchHiresTile(x, z, force, since)
                    },
                ) { saidAt }
                // Still the news of [saidAt], however late it is written: you may have been there since.
                if (looked.failed && now - saidAt < LIVE_RETRY_FOR_MS) job.liveHiresQueue.again(liveHires.first, liveHires.second, saidAt, now + LIVE_RETRY_WAIT_MS)
                else if (looked.againAt > 0L) job.liveHiresQueue.again(liveHires.first, liveHires.second, saidAt, looked.againAt)
                left = !looked.done && !job.liveHiresQueue.contains(liveHires)
            }
            // After Voxy, whose download is used again.
            if (job.copies.isNotEmpty() && hiresTileInRadius(liveHires.first, liveHires.second, hiresLayout!!, playerChunkX, playerChunkZ, syncRadius)) {
                val looked = checks.syncCopies(job.copies, liveHires.first, liveHires.second, seenAt = now, oldUntil = saidAt)
                if ((looked.failed || looked.later) && now - saidAt < LIVE_RETRY_FOR_MS) {
                    job.liveHiresQueue.again(liveHires.first, liveHires.second, saidAt, now + LIVE_RETRY_WAIT_MS)
                }
                copiesLeft = !looked.settled && !job.liveHiresQueue.contains(liveHires)
            }
            // Out of range or not written: found again by its flat tile, when you get there.
            if (left || copiesLeft) leaveOpen(job, liveHires.first, liveHires.second, saidAt, left, copiesLeft).forEach(checks.flatChecked::changed)
            if (!job.stopped) job.hiresInWork = null
            return true
        }
        return false
    }

    /** A flat tile BlueMap said has changed. */
    private fun changedSurface(now: Long): Boolean {
        val live = job.liveQueue.pollReady(now, DEBOUNCE_MS, MAX_DEBOUNCE_MS)
        if (live != null) {
            // Before LowresSource reads it, or it would still get the old tile from one of the two caches.
            tiles.rendered.add(live)
            synchronized(tiles.tileCache) { tiles.tileCache.remove(live) }
            tiles.lowresSource.invalidate(live.first, live.second)
            surfaceBuilder?.invalidateTile(live.first, live.second)
            // Out of range it is checked when you get there.
            checks.flatChecked.changed(live)
            checks.surfaceChecked.changed(live)
            val chunkX = playerChunkX
            val chunkZ = playerChunkZ
            val radius = syncRadius
            if (tileInRadius(live.first, live.second, tileSize, chunkX, chunkZ, radius)) {
                val saidAt = job.liveQueue.polledSaidAt
                val looked = syncSurfaceTile(
                    job, live.first, live.second, tileSize, forceNetwork = true, checkContentHash = true,
                    minSectionY, surfaceBuilder, tiles.lowresSource, emptySection, guide, worldMapGuesses, tiles::fetchSurfaceTile,
                )
                if (serverHasSome(job, live.first, live.second, tileSize)) checks.leftToServer += live
                if (!looked.failed && !serverHasAll(job, job.mods, live.first, live.second, tileSize)) checks.surfaceChecked.checked(live, chunkX, chunkZ, radius)
                if (looked.failed && now - saidAt < LIVE_RETRY_FOR_MS) job.liveQueue.again(live.first, live.second, saidAt, now + LIVE_RETRY_WAIT_MS)
                // Which of its squares changed: those may be ground you explored. And what it looks like
                // now goes on record, so a change made while you are away stands out.
                else if ((job.voxyEnabled || job.copies.isNotEmpty()) && live !in checks.flatToCheck) checks.flatToCheck += live
            }
            return true
        }
        return false
    }

    /** A flat tile the map on screen downloaded ([ScreenTiles]). */
    private fun tileFromScreen(): Boolean {
        val next = job.shared.next()
        if (next != null) {
            val sharedCoord = next.tile
            if (tileInRadius(sharedCoord.first, sharedCoord.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                tiles.rendered.add(sharedCoord)
                if (next.isNew) {
                    synchronized(tiles.tileCache) { tiles.tileCache.remove(sharedCoord) }
                    tiles.lowresSource.invalidate(sharedCoord.first, sharedCoord.second)
                    surfaceBuilder?.invalidateTile(sharedCoord.first, sharedCoord.second)
                }
                syncSurfaceTile(
                    job, sharedCoord.first, sharedCoord.second, tileSize, forceNetwork = false, checkContentHash = true,
                    minSectionY, surfaceBuilder, tiles.lowresSource, emptySection, guide, worldMapGuesses, tiles::fetchSurfaceTile,
                )
            }
            return true
        }
        return false
    }

    /** A 3D tile that failed a while ago. */
    private fun hiresAgain(now: Long): Boolean {
        // Tiles that failed a while ago, by content: a chunk may have been built without them.
        val hiresAgain = if (job.voxy3d && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null) {
            job.hiresRetry.next(now)
        } else null
        if (hiresAgain != null) {
            if (hiresTileInRadius(hiresAgain.first, hiresAgain.second, hiresLayout!!, playerChunkX, playerChunkZ, syncRadius)) {
                syncHiresTile(
                    job, hiresLayout, hiresTextures!!, hiresAgain.first, hiresAgain.second,
                    forceNetwork = false, checkContentHash = true, minSectionY, rebuilder!!, emptySection!!, tiles::fetchHiresTile,
                )
            } else job.hiresRetry.done(hiresAgain)
            return true
        }
        return false
    }

    /** A flat tile that failed a while ago. */
    private fun surfaceAgain(now: Long, worldMapQueueFull: Boolean): Boolean {
        val surfaceAgain = if (worldMapQueueFull) null else job.surfaceRetry.next(now)
        if (surfaceAgain != null) {
            if (tileInRadius(surfaceAgain.first, surfaceAgain.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) {
                syncSurfaceTile(
                    job, surfaceAgain.first, surfaceAgain.second, tileSize, forceNetwork = false, checkContentHash = true,
                    minSectionY, surfaceBuilder, tiles.lowresSource, emptySection, guide, worldMapGuesses, tiles::fetchSurfaceTile,
                )
            } else job.surfaceRetry.done(surfaceAgain)
            return true
        }
        return false
    }

    /** A square of 3D ground that the flat tile over it shows has changed. */
    private fun changedCell(): Boolean {
        // In turns with new ground, so neither waits for all of the other.
        val cell = if (hiresIndex < hiresQueue.size && ++checkStep % 2 != 0) null else checks.changedCells.removeFirstOrNull()
        if (cell != null && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null) {
            synchronized(tiles.hiresCache) { tiles.hiresCache.entries.removeIf { (tile, kept) -> kept == null || !checks.hasChange(tile, kept, cell.seenAt) } }
            val (x, z) = FlatRecord.blocks(cell.tx, cell.tz, tileSize, cell.cell)
            var looked = Looked(true)
            tiles.looking = true
            for ((hx, hz) in FlatRecord.hiresOver(x, z, hiresLayout)) {
                looked += syncHiresTile(
                    job, hiresLayout, hiresTextures, hx, hz, forceNetwork = false, checkContentHash = true,
                    minSectionY, rebuilder, emptySection, tiles::fetchHiresTile,
                ) { pos ->
                    // The square changed, not all that its 3D tiles cover.
                    if (pos.maxBlockX >= x.first && pos.minBlockX <= x.last && pos.maxBlockZ >= z.first && pos.minBlockZ <= z.last) cell.changedAfter else 0L
                }
            }
            tiles.looking = false
            if (looked.againAt > 0L) checks.flatHeld[cell.tx to cell.tz] = looked.againAt
            // Anything not looked at, held back or not written stays off the record, for the next check.
            if (!looked.settled) checks.flatLeftOver(cell.tx to cell.tz)
            if (looked.done && !job.stopped) job.session.flatRecord.set(job.dimension, cell.tx, cell.tz, cell.cells, cell.cell, cell.hash, cell.seenAt)
            return true
        }
        return false
    }

    /** The same for Bobby or Distant Horizons. */
    private fun changedCopyCell(): Boolean {
        val copyCell = if (hiresIndex < hiresQueue.size && ++copyStep % 2 != 0) null else job.copySync.cells.removeFirstOrNull()
        if (copyCell != null && hiresLayout != null) {
            val (x, z) = FlatRecord.blocks(copyCell.tx, copyCell.tz, tileSize, copyCell.cell)
            var settled = true
            var again = false
            for ((hx, hz) in FlatRecord.hiresOver(x, z, hiresLayout)) {
                val looked = checks.syncCopies(listOf(copyCell.copy), hx, hz, seenAt = copyCell.seenAt, oldUntil = copyCell.oldUntil)
                settled = looked.settled && settled
                again = again || looked.failed || looked.later
            }
            checks.holdFlat(copyCell.tx to copyCell.tz, again)
            // As with Voxy's: what is not up to date stays off the record.
            if (settled && job.isHere()) {
                copyCell.copy.flat.set(job.dimension, copyCell.tx, copyCell.tz, copyCell.cells, copyCell.cell, copyCell.hash, copyCell.seenAt)
            }
            return true
        }
        return false
    }

    /** A flat tile to compare with the record. */
    private fun flatTile(now: Long): Boolean {
        checks.flatHeld.entries.firstOrNull { it.value <= now }?.key?.let { due ->
            checks.flatHeld.remove(due)
            synchronized(tiles.tileCache) { tiles.tileCache.remove(due) }
            if (due !in checks.flatToCheck) checks.flatToCheck += due
        }
        val flat = checks.flatToCheck.removeFirstOrNull()
        if (flat != null) {
            if (tileInRadius(flat.first, flat.second, tileSize, playerChunkX, playerChunkZ, syncRadius)) checks.compareFlat(flat.first, flat.second)
            else checks.flatChecked.changed(flat)
            return true
        }
        return false
    }

    /** Starts over from where you are, once you have moved on, the radius changed, or there is as much 3D ground as there may be. */
    private fun followYou() {
        val reachedBudget = job.source == Config.TerrainFillSource.HYBRID && !budgetFull &&
            job.session.voxySyncIndex.countHires3d(job.dimension) >= TerrainFill.HYBRID_3D_CHUNK_CAP
        if (reachedBudget || abs(playerChunkX - spiralCenterX) >= REORDER_CHUNKS || abs(playerChunkZ - spiralCenterZ) >= REORDER_CHUNKS || spiralRadius != syncRadius) {
            if (reachedBudget) budgetFull = true
            spiralCenterX = playerChunkX
            spiralCenterZ = playerChunkZ
            spiralRadius = syncRadius
            if (discoveredRadius != spiralRadius || (spiralRadius > 0 && (
                    abs(spiralCenterX - discoveredAtX) >= maxOf(1, tileSize / 16) ||
                        abs(spiralCenterZ - discoveredAtZ) >= maxOf(1, tileSize / 16)
                    ))) rediscover()
            val updated = rebuildQueues(spiralCenterX, spiralCenterZ, spiralRadius)
            hiresQueue = updated.first
            surfaceQueue = updated.second
            hiresIndex = 0
            surfaceIndex = 0
            job.totalTiles = hiresQueue.size + surfaceQueue.size
            job.doneTiles = 0
            job.caughtUp = hiresQueue.isEmpty() && surfaceQueue.isEmpty()
            job.totalSurfaceTiles = surfaceQueue.size
            job.doneSurfaceTiles = 0
            job.worldMapCaughtUp = surfaceQueue.isEmpty()
            checks.leftToServer.removeIf { tile ->
                val out = !serverHasSome(job, tile.first, tile.second, tileSize)
                if (out) {
                    checks.flatChecked.changed(tile)
                    checks.surfaceChecked.changed(tile)
                }
                out
            }
            // While BlueMap is listened to there is no other full check, so ground you come to is checked now.
            if (checksBegun) {
                val waiting = checks.flatToCheck.toHashSet()
                checks.flatOver3d().filterTo(checks.flatToCheck) {
                    it !in waiting && ((it in checks.flatLeft && checks.in3dRange(it.first, it.second)) || checks.flatChecked.due(it, spiralCenterX, spiralCenterZ, spiralRadius))
                }
            }
        }
    }

    /** The next tile outwards from you; nothing left, and it rests a moment. */
    private fun nextGround(now: Long, worldMapQueueFull: Boolean) {
        val canHires = job.voxy3d && hiresIndex < hiresQueue.size && hiresLayout != null && rebuilder != null && hiresTextures != null && emptySection != null
        val canSurface = surfaceIndex < surfaceQueue.size && !worldMapQueueFull
        val pickSurface = canSurface && (!canHires || (++spiralStep % 2 == 0))
        if (pickSurface) {
            val (tx, tz) = surfaceQueue[surfaceIndex++]
            val chunkX = playerChunkX
            val chunkZ = playerChunkZ
            val radius = syncRadius
            val check = tiles.checkContentOnSpiral || (checksBegun && checks.surfaceChecked.due(tx to tz, chunkX, chunkZ, radius))
            if (check && job.voxyEnabled && checks.flatChecked.due(tx to tz, chunkX, chunkZ, radius)) checks.compareFlat(tx, tz)
            tiles.looking = check
            val looked = syncSurfaceTile(
                job, tx, tz, tileSize, forceNetwork = false, checkContentHash = check,
                minSectionY, surfaceBuilder, tiles.lowresSource, emptySection, guide, worldMapGuesses, tiles::fetchSurfaceTile,
            )
            tiles.looking = false
            if (serverHasSome(job, tx, tz, tileSize)) checks.leftToServer += tx to tz
            if (check && !looked.failed && !serverHasAll(job, job.mods, tx, tz, tileSize)) checks.surfaceChecked.checked(tx to tz, chunkX, chunkZ, radius)
            job.doneTiles = hiresIndex + surfaceIndex
            job.doneSurfaceTiles = surfaceIndex
            if (surfaceIndex >= surfaceQueue.size) job.worldMapCaughtUp = true
            if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
        } else if (canHires) {
            val (hx, hz) = hiresQueue[hiresIndex++]
            syncHiresTile(
                job, hiresLayout, hiresTextures, hx, hz, forceNetwork = false,
                checkContentHash = false, minSectionY, rebuilder, emptySection, tiles::fetchHiresTile,
                beforeFetch = { checks.recordFlat(hx, hz) },
            )
            job.doneTiles = hiresIndex + surfaceIndex
            if (hiresIndex >= hiresQueue.size && surfaceIndex >= surfaceQueue.size) job.caughtUp = true
        } else {
            if (!canHires && surfaceIndex >= surfaceQueue.size) {
                job.caughtUp = true
                job.worldMapCaughtUp = true
                // Counted from the end of a check, so a long one is not followed at once by the next.
                if (tiles.checkContentOnSpiral) {
                    lastRevalidatedAt = now
                    job.session.flatRecord.checkedAt[job.dimension] = now
                }
                tiles.checkContentOnSpiral = false
            }
            Thread.sleep(if (worldMapQueueFull) 150 else 500)
        }
    }

    private companion object {
        const val DEBOUNCE_MS = 15_000L
        const val MAX_DEBOUNCE_MS = 30_000L
        const val HIRES_DEBOUNCE_MS = 10_000L
        const val HIRES_MAX_DEBOUNCE_MS = 25_000L
        const val SAVE_EVERY_MS = 60_000L
        const val PUT_HEARD_EVERY_MS = 10 * 60_000L
        const val REORDER_CHUNKS = 8
    }
}
