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

    // Found the same way as the fill finds them, so both agree on which tiles there are.
    val rendered = FillPieces.discoverSurfaceTiles(
        job.blueMap, job.map, layout, playerChunkX * 16 + 8, playerChunkZ * 16 + 8, syncRadius,
    ) { job.stopped }.tiles.toMutableSet()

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

    /**
     * One kind of tile: the last [keep] of them, null for one that is not there, and downloading more with [gapMs] between.
     * [ask] is BlueMap's own way of getting one, given a date to compare with and whether an old copy on the way here will not
     * do. [read] turns what came into a tile, with when it was asked for.
     */
    private inner class Source<T : Any>(
        private val what: String,
        keep: Int,
        private val gapMs: Long,
        private val ask: (Int, Int, String?, Boolean) -> BlueMap.TileReply,
        private val read: (Int, Int, BlueMap.TileReply.Image, Long) -> T,
    ) {
        val cache = lruMap<Pair<Int, Int>, T?>(keep)
        private var lastFetchAt = 0L

        /** What is known of a tile without asking, or null. */
        fun known(at: Pair<Int, Int>): FetchResult<T>? = synchronized(cache) {
            if (at in cache) cache[at]?.let { FetchResult.Hit(it) } ?: FetchResult.Empty else null
        }

        /** Asks BlueMap, and keeps the tile that comes. [answered] is called before it is read. Null once live sync has stopped. */
        fun download(at: Pair<Int, Int>, since: String?, revalidate: Boolean, answered: () -> Unit = {}): FetchResult<T>? {
            val wait = lastFetchAt + gapMs - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            if (job.stopped) return null
            val (x, z) = at
            return try {
                val askedAt = System.currentTimeMillis()
                val reply = ask(x, z, since, revalidate || checkContentOnSpiral || looking)
                lastFetchAt = System.currentTimeMillis()
                answered()
                val result = when (reply) {
                    is BlueMap.TileReply.Image -> FetchResult.Hit(read(x, z, reply, askedAt).also { synchronized(cache) { cache[at] = it } })
                    is BlueMap.TileReply.NotModified -> FetchResult.NotModified
                    is BlueMap.TileReply.Empty -> FetchResult.Empty
                }
                recordTileSuccess()
                result
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                // One bad tile must not stop live sync.
                recordTileFailure("$what tile ($x, $z)", e)
                FetchResult.Failed
            } catch (e: OutOfMemoryError) {
                MemoryGuard.game.ranOut()
                FetchResult.Failed
            }
        }

        /** [download] for a tile that is wanted itself: that there is none is kept too, and one that failed is tried again by [retry], unless BlueMap told of it ([forceNetwork]). */
        fun fetch(at: Pair<Int, Int>, forceNetwork: Boolean, since: String?, retry: RetryLater<Pair<Int, Int>>): FetchResult<T> {
            // BlueMap just said it changed, so an old copy kept on the way here must not do.
            val result = download(at, since, revalidate = forceNetwork) ?: return FetchResult.Empty
            if (result is FetchResult.Empty) synchronized(cache) { cache[at] = null }
            if (result !is FetchResult.Failed) retry.done(at)
            else if (!forceNetwork) retry.failed(at, System.currentTimeMillis())
            return result
        }
    }

    private val surface = Source(
        "surface", MAX_DECODED_TILES, SURFACE_HTTP_GAP_MS,
        ask = { x, z, since, revalidate -> job.blueMap.fetchTile(job.map, 1, x, z, lastModified = since, revalidate = revalidate) },
        read = { x, z, reply, askedAt -> DecodedSurface(BlueMapPicture.decode(x, z, tileSize, reply.bytes), reply.modifiedAtMs, askedAt) },
    )
    val tileCache get() = surface.cache

    fun fetchSurfaceTile(tx: Int, tz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedSurface> {
        val at = tx to tz
        if (!forceNetwork) {
            surface.known(at)?.let { return it }
            job.shared.take(at)?.let { shared ->
                rendered.add(at)
                synchronized(tileCache) { tileCache[at] = shared }
                return FetchResult.Hit(shared)
            }
        }
        return surface.fetch(at, forceNetwork, ifModifiedSince, job.surfaceRetry).also { if (it is FetchResult.Hit) rendered.add(at) }
    }

    /**
     * A flat tile for [FlatRecord], or null when it could not be had. Apart from
     * [fetchSurfaceTile], which would use up a picture the map sync is still to write.
     */
    fun fetchFlat(tx: Int, tz: Int): DecodedSurface? {
        val at = tx to tz
        (surface.known(at) as? FetchResult.Hit)?.let { return it.value }
        val result = surface.download(at, since = null, revalidate = false, answered = ::recordTileSuccess)
        if (result is FetchResult.Failed) checkedOnce = false // looked at in another check
        return (result as? FetchResult.Hit)?.value
    }

    /** Null without 3D tiles. */
    private val hires = tools.detailed?.layout?.let { layout ->
        Source(
            "hires", MAX_DECODED_HIRES, HIRES_HTTP_GAP_MS,
            ask = { x, z, since, revalidate -> job.blueMap.fetchHires(job.map, x, z, lastModified = since, revalidate = revalidate) },
            read = { x, z, reply, askedAt ->
                job.hiresUndated = reply.modifiedAtMs == 0L
                val faces = HiresTile.read(BlueMap.gunzipIfNeeded(reply.bytes, MAX_HIRES_BYTES))
                DecodedHires(ChunkRebuilder.Tile(faces, layout.blockX(x), layout.blockZ(z)), VoxySyncIndex.bytesHash24(reply.bytes), reply.modifiedAtMs, askedAt)
            },
        )
    }
    val hiresCache: MutableMap<Pair<Int, Int>, DecodedHires?> = hires?.cache ?: HashMap()

    fun fetchHiresTile(hx: Int, hz: Int, forceNetwork: Boolean, ifModifiedSince: String?): FetchResult<DecodedHires> {
        val source = hires ?: return FetchResult.Empty
        val at = hx to hz
        if (!forceNetwork) source.known(at)?.let { return it }
        val result = source.fetch(at, forceNetwork, ifModifiedSince, job.hiresRetry)
        // Not changed: the one kept is still right.
        return if (result is FetchResult.NotModified) source.known(at) as? FetchResult.Hit ?: result else result
    }

    val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
        if ((tx to tz) !in rendered) return@LowresSource null
        (fetchSurfaceTile(tx, tz, forceNetwork = false, ifModifiedSince = null) as? FetchResult.Hit)?.value?.tile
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
