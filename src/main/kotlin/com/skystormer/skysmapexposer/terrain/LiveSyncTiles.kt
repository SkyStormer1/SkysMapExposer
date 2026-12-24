package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedHires
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.DecodedSurface
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.FetchResult
import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkX
import com.skystormer.skysmapexposer.terrain.LiveSync.playerChunkZ
import com.skystormer.skysmapexposer.terrain.LiveSync.syncRadius

/**
 * BlueMap's tiles for live sync: which there are ([rendered]), fetched one at a time with a pause between, and the last
 * few kept. After an error nothing is fetched until [nextRetryAt].
 */
internal class LiveSyncTiles(private val job: LiveSyncJob, tools: LiveSyncTools) {

    private val layout = tools.layout
    private val tileSize = tools.tileSize
    private val hiresLayout = tools.hiresLayout

    // Found the same way as the fill finds them, so both agree on which tiles there are.
    val rendered = FillPieces.discoverSurfaceTiles(
        job.blueMap, job.map, layout, playerChunkX * 16 + 8, playerChunkZ * 16 + 8, syncRadius,
    ) { job.stopped }.tiles.toMutableSet()

    val tileCache = lruMap<Pair<Int, Int>, DecodedSurface?>(MAX_DECODED_TILES)
    val hiresCache = lruMap<Pair<Int, Int>, DecodedHires?>(MAX_DECODED_HIRES)
    private var lastSurfaceFetchAt = 0L
    private var lastHiresFetchAt = 0L
    private var backoffMs = 0L
    var nextRetryAt = 0L
    var checkContentOnSpiral = false
    var checkedOnce = false
    // While looking for changes, no copy kept somewhere between BlueMap and here will do.
    var looking = false

    private fun recordTileSuccess() {
        backoffMs = 0L
        job.error = null
    }

    private fun recordTileFailure(what: String, e: Exception) {
        if (job.stopped) return
        backoffMs = if (backoffMs == 0L) FIRST_BACKOFF_MS else minOf(backoffMs * 2, MAX_BACKOFF_MS)
        nextRetryAt = System.currentTimeMillis() + backoffMs
        job.error = e.said
        Log.warn("Live sync: temporary error for {} (retrying after {}s): {}", what, backoffMs / 1000, e.toString())
    }

    fun fetchSurfaceTile(tx: Int, tz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedSurface> {
        if (!forceNetwork) {
            synchronized(tileCache) {
                if (tileCache.containsKey(tx to tz)) {
                    val cached = tileCache[tx to tz]
                    return if (cached != null) FetchResult.Hit(cached) else FetchResult.Empty
                }
            }
            val shared = job.shared.take(tx to tz)
            if (shared != null) {
                rendered.add(tx to tz)
                synchronized(tileCache) { tileCache[tx to tz] = shared }
                return FetchResult.Hit(shared)
            }
        }
        val wait = lastSurfaceFetchAt + SURFACE_HTTP_GAP_MS - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        if (job.stopped) return FetchResult.Empty
        val result: FetchResult<DecodedSurface> = try {
            // BlueMap just said it changed, so an old copy kept on the way here must not do.
            val askedAt = System.currentTimeMillis()
            val reply = job.blueMap.fetchTile(job.map, 1, tx, tz, lastModified = ifModifiedSince, revalidate = forceNetwork || checkContentOnSpiral || looking)
            lastSurfaceFetchAt = System.currentTimeMillis()
            when (reply) {
                is BlueMap.TileReply.Image -> {
                    val entry = DecodedSurface(BlueMapPicture.decode(tx, tz, tileSize, reply.bytes), reply.modifiedAtMs, askedAt)
                    rendered.add(tx to tz)
                    synchronized(tileCache) { tileCache[tx to tz] = entry }
                    recordTileSuccess()
                    FetchResult.Hit(entry)
                }
                is BlueMap.TileReply.NotModified -> {
                    recordTileSuccess()
                    FetchResult.NotModified
                }
                is BlueMap.TileReply.Empty -> {
                    synchronized(tileCache) { tileCache[tx to tz] = null }
                    recordTileSuccess()
                    FetchResult.Empty
                }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // One bad tile must not stop live sync.
            recordTileFailure("surface tile ($tx, $tz)", e)
            FetchResult.Failed
        } catch (e: OutOfMemoryError) {
            MemoryGuard.game.ranOut()
            FetchResult.Failed
        }
        if (result !is FetchResult.Failed) job.surfaceRetry.done(tx to tz)
        else if (!forceNetwork) job.surfaceRetry.failed(tx to tz, System.currentTimeMillis())
        return result
    }

    fun fetchHiresTile(hx: Int, hz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedHires> {
        val hl = hiresLayout ?: return FetchResult.Empty
        if (!forceNetwork) {
            synchronized(hiresCache) {
                if (hiresCache.containsKey(hx to hz)) {
                    val cached = hiresCache[hx to hz]
                    return if (cached != null) FetchResult.Hit(cached) else FetchResult.Empty
                }
            }
        }
        val wait = lastHiresFetchAt + HIRES_HTTP_GAP_MS - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        if (job.stopped) return FetchResult.Empty
        val result: FetchResult<DecodedHires> = try {
            val askedAt = System.currentTimeMillis()
            val reply = job.blueMap.fetchHires(job.map, hx, hz, lastModified = ifModifiedSince, revalidate = forceNetwork || checkContentOnSpiral || looking)
            lastHiresFetchAt = System.currentTimeMillis()
            when (reply) {
                is BlueMap.TileReply.Image -> {
                    job.hiresUndated = reply.modifiedAtMs == 0L
                    val faces = HiresTile.read(BlueMap.gunzipIfNeeded(reply.bytes, MAX_HIRES_BYTES))
                    val entry = DecodedHires(
                        ChunkRebuilder.Tile(faces, hl.blockX(hx), hl.blockZ(hz)),
                        VoxySyncIndex.bytesHash24(reply.bytes),
                        reply.modifiedAtMs,
                        askedAt,
                    )
                    synchronized(hiresCache) { hiresCache[hx to hz] = entry }
                    recordTileSuccess()
                    FetchResult.Hit(entry)
                }
                is BlueMap.TileReply.NotModified -> {
                    val cached = synchronized(hiresCache) { hiresCache[hx to hz] }
                    recordTileSuccess()
                    if (cached != null) FetchResult.Hit(cached) else FetchResult.NotModified
                }
                is BlueMap.TileReply.Empty -> {
                    synchronized(hiresCache) { hiresCache[hx to hz] = null }
                    recordTileSuccess()
                    FetchResult.Empty
                }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            recordTileFailure("hires tile ($hx, $hz)", e)
            FetchResult.Failed
        } catch (e: OutOfMemoryError) {
            MemoryGuard.game.ranOut()
            FetchResult.Failed
        }
        if (result !is FetchResult.Failed) job.hiresRetry.done(hx to hz)
        else if (!forceNetwork) job.hiresRetry.failed(hx to hz, System.currentTimeMillis())
        return result
    }

    val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
        if ((tx to tz) !in rendered) return@LowresSource null
        (fetchSurfaceTile(tx, tz, forceNetwork = false, ifModifiedSince = null) as? FetchResult.Hit)?.value?.tile
    }

    /**
     * A flat tile for [FlatRecord], or null when it could not be had. Apart from
     * [fetchSurfaceTile], which would use up a picture the map sync is still to write.
     */
    fun fetchFlat(tx: Int, tz: Int): DecodedSurface? {
        synchronized(tileCache) { tileCache[tx to tz] }?.let { return it }
        val wait = lastSurfaceFetchAt + SURFACE_HTTP_GAP_MS - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        if (job.stopped) return null
        return try {
            val askedAt = System.currentTimeMillis()
            val reply = job.blueMap.fetchTile(job.map, 1, tx, tz, revalidate = checkContentOnSpiral || looking)
            lastSurfaceFetchAt = System.currentTimeMillis()
            recordTileSuccess()
            (reply as? BlueMap.TileReply.Image)?.let {
                DecodedSurface(BlueMapPicture.decode(tx, tz, tileSize, it.bytes), it.modifiedAtMs, askedAt)
            }?.also { synchronized(tileCache) { tileCache[tx to tz] = it } }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            recordTileFailure("surface tile ($tx, $tz)", e)
            checkedOnce = false // looked at in another check
            null
        } catch (e: OutOfMemoryError) {
            MemoryGuard.game.ranOut()
            checkedOnce = false
            null
        }
    }

    /** Every tile kept is let go of, those from the map on screen too. */
    fun letGo() {
        synchronized(tileCache) { tileCache.clear() }
        synchronized(hiresCache) { hiresCache.clear() }
        job.shared.freeMemory()
        lowresSource.clear()
    }

    private companion object {
        const val SURFACE_HTTP_GAP_MS = 350L
        const val HIRES_HTTP_GAP_MS = 120L
        const val MAX_HIRES_BYTES = 32 * 1024 * 1024
        const val MAX_DECODED_TILES = 12
        const val MAX_DECODED_HIRES = 32
        const val FIRST_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 30_000L
    }
}
