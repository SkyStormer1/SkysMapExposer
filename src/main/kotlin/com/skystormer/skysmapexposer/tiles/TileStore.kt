package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.ModTexture
import com.skystormer.skysmapexposer.FailurePause
import com.skystormer.skysmapexposer.Once
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.mojang.blaze3d.platform.NativeImage
//? if >=26.3 {
import com.mojang.renderpearl.api.textures.GpuTextureView
//?} else {
/*import com.mojang.blaze3d.textures.GpuTextureView
*///?}
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.BitSet
import java.util.HexFormat
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * BlueMap tiles: fetched on demand, kept on disk, decoded off the client thread, and turned into
 * textures on it.
 *
 * Only the finest tiles are ever drawn. Zoomed out, each is shrunk here by averaging blocks
 * together ([requestFactor]), the way Xaero shrinks its own map, rather than switching to
 * BlueMap's coarser tiles, which are rendered differently and would change the picture as you
 * zoom. The coarsest tiles are still fetched, but only as an index of where BlueMap has anything,
 * so that zooming out does not ask the server for thousands of empty tiles.
 *
 * Each tile also carries the one date BlueMap does not give: when its current picture first
 * appeared. BlueMap's server sends no Last-Modified header, so a tile is dated by the first time
 * this mod saw its current contents. A tile fetched for the first time is therefore dated "now",
 * which is correct as far as anything here can tell: it is at least as new as any map you made
 * before installing the mod. When a later fetch brings different contents, the date moves on.
 *
 * Tiles are kept on disk ready to draw ([TileFile]): shaded and shrunk to every zoom factor once,
 * when they arrive, so loading one is a read and an inflate. Older caches of BlueMap's own PNGs are
 * converted the first time each tile loads, without downloading it again. A tile's first row and
 * column are lit with the ground of the tiles north and west of it; one that arrives before them is
 * lit again when they do ([relightAround]).
 *
 * Tiles on screen are asked about every [Config.tileCheckMinutes] ("has it changed?", which costs
 * nothing when the server can answer "not modified") and downloaded whole every
 * [Config.fullDownloadHours] whatever the checks said, each tile up to half as long again later
 * ([Schedule.spread]) so they do not all come due together; empty tiles too, so newly rendered
 * areas appear. Zoomed far out these routine checks are suppressed. Explicit refreshes and live
 * events can still force a download of visible tiles at any zoom.
 *
 * Nothing is kept that does not decode: a reply is decoded before it is saved, and a saved tile
 * that no longer reads is deleted and fetched again. A tile is only taken as gone from BlueMap on
 * its word ([BlueMap.TileReply]), and one that had a picture only after two checks say so.
 *
 * Tiles stay in memory while either map has drawn them in the last few minutes, within a budget
 * of video memory ([Eviction]), so closing and reopening the world map finds them still there.
 */
class TileStore(
    private val blueMap: BlueMap,
    private val folder: Path,
    private val workers: ExecutorService,
) {

    data class Key(val map: String, val lod: Int, val x: Int, val z: Int)

    enum class State { LOADING, READY, EMPTY, FAILED }

    /**
     * @property blocksPerPixel of the image as BlueMap sends it.
     * @property tileSize pixels along a side, not counting BlueMap's one-pixel overlap.
     */
    class Tile(val key: Key, val blocksPerPixel: Int, val tileSize: Int) {
        @Volatile
        var state: State = State.LOADING

        /** When the current picture was first seen, in [Clock] minutes. Set before [state] turns READY. */
        var contentMinute: Int = 0

        /** Changes with the tile contents, even when two pictures arrive during the same minute. */
        @Volatile
        var contentVersion: Long = 0
            private set

        /** Also changes when the sea floor is added to or removed from the picture. */
        @Volatile
        var pictureVersion: Long = 0
            private set

        /** Side of BlueMap's image: `tileSize + 1`. */
        var imageSize: Int = 0

        /** Which image pixels BlueMap has anything at. */
        @Volatile
        var present: BitSet? = null

        /**
         * For an index tile: per finest tile inside it, 0 unknown, 1 nothing there, 2 something.
         * Worked out from [present] as asked ([TileIndex]), so forgotten whenever that changes.
         */
        @Volatile
        var finerPresence: ByteArray? = null

        /**
         * Textures by blocks per pixel. The world map and the minimap usually want different ones
         * and are drawn in the same frames, so each keeps its own.
         */
        internal val textures = HashMap<Int, Texture>()

        /** Shrunk pictures made on a worker, waiting to become [textures]. */
        internal val pending = HashMap<Int, IntArray>()

        /** Factors a worker is already making or has made, so each is only asked for once. */
        internal val requested = HashSet<Int>()

        /** When the server was last asked about this tile (epoch milliseconds). */
        @Volatile
        var checkedAt: Long = 0

        /** When it was last downloaded whole, rather than only asked about. */
        @Volatile
        var hardAt: Long = 0

        /** Not checked before this: it was due, but BlueMap is not answering ([NotAnswering]). */
        @Volatile
        var checkAgainAt: Long = 0

        @Volatile
        var refreshing: Boolean = false

        @Volatile
        var failedAt: Long = 0

        /** The last manual refresh attempted, even if the request failed. */
        @Volatile
        var visibleAttempt: Long = 0

        @Volatile
        var revalidatedAt: Long = 0

        /** When a live update last had it downloaded again (epoch milliseconds), to space them out. */
        @Volatile
        var liveAt: Long = 0

        /** The drawing plan for this tile; rebuilt by [XaeroTerrainPlan] from time to time. */
        var mask: Mask? = null

        /** The plan last drawn with a texture, drawn on until a changed picture's texture is up. */
        var drawn: Mask? = null

        /** While this tile is on its way: where a coarser tile stands in for it, and which level that is. */
        var standIn: Mask? = null
        var standInLod: Int = 0

        /**
         * The sea floor from BlueMap's 3D tiles ([SeaFloor]), `tileSize` square: drawn over the
         * picture wherever it is not 0. Null with the setting off or nothing in yet.
         */
        @Volatile
        var floor: IntArray? = null
            set(value) {
                synchronized(this) {
                    if (field === value) return
                    field = value
                    redraw()
                }
            }

        /** When either map last drew it (epoch milliseconds). */
        var lastUsed: Long = 0

        /** Video memory its [textures] take. */
        var bytes: Long = 0

        fun hasDataAt(pixelX: Int, pixelZ: Int): Boolean =
            present?.get(pixelZ * imageSize + pixelX) ?: false

        /** Which chunks of the picture [present] have something at every pixel: 0 not looked at, 1 not all, 2 all. */
        private class Chunks(val present: BitSet, val across: Int) {
            val known = ByteArray(across * across)
        }

        private var chunks: Chunks? = null

        /**
         * Whether there is something at every pixel of a chunk of this finest tile, or of as much of one
         * as is in it: from ([minX], [minZ]) up to, not at, ([maxX], [maxZ]). Looked at once for each
         * picture, as Xaero's map asks for every chunk again and again. Client thread.
         */
        fun hasWholeChunk(minX: Int, minZ: Int, maxX: Int, maxZ: Int): Boolean {
            val present = present ?: return false
            val chunks = chunks?.takeIf { it.present === present } ?: Chunks(present, tileSize / 16 + 2).also { chunks = it }
            // Rounded up: the first may start before the tile, and be cut off at 0.
            val slot = (minZ + 15) / 16 * chunks.across + (minX + 15) / 16
            if (chunks.known[slot] == 0.toByte()) chunks.known[slot] = if (allPresent(minX, minZ, maxX, maxZ)) 2 else 1
            return chunks.known[slot] == 2.toByte()
        }

        private fun allPresent(minX: Int, minZ: Int, maxX: Int, maxZ: Int): Boolean {
            for (z in minZ until maxZ) for (x in minX until maxX) if (!hasDataAt(x, z)) return false
            return true
        }

        /** Its file was lit again at the edges, the picture otherwise the same ([relight]): its textures are made again. */
        internal fun repainted() = synchronized(this) { if (state == State.READY) redraw() }

        /** Called under this tile's lock when its underlying BlueMap pixels change. */
        internal fun contentChanged() {
            finerPresence = null
            redraw()
            contentVersion = pictureVersion
        }

        private fun redraw() {
            pending.clear()
            requested.clear()
            pictureVersion = versions.incrementAndGet()
        }
    }

    internal class Texture(val image: ModTexture, val contentVersion: Long)

    /** Inserted and removed on the client thread; preparation can revalidate the same instance. */
    private val tiles = ConcurrentHashMap<Key, Tile>(256)

    /** A tile's lock, there only while someone holds it or waits for it ([locked]). */
    private class KeyLock {
        val lock = ReentrantLock()
        var users = 0
    }

    private val keyLocks = ConcurrentHashMap<Key, KeyLock>()

    /**
     * Runs [block] holding [key]'s lock: a tile's files are read and written, and the tile fetched,
     * under it, so two workers never interleave on one tile; one tile's slow fetch holds up no other.
     */
    private inline fun <T> locked(key: Key, interruptibly: Boolean = false, block: () -> T): T {
        val held = keyLocks.compute(key) { _, existing -> (existing ?: KeyLock()).also { it.users++ } }!!
        try {
            if (interruptibly) held.lock.lockInterruptibly() else held.lock.lock()
            try {
                return block()
            } finally {
                held.lock.unlock()
            }
        } finally {
            keyLocks.computeIfPresent(key) { _, still -> if (--still.users == 0) null else still }
        }
    }

    /** Loads and checks under way for the maps, which background preparation waits for. */
    val busy = AtomicInteger()

    private val forced = AtomicInteger()

    /**
     * Live updates download a tile again at most once in this long (milliseconds): a busy area
     * BlueMap renders over and over is fetched every so often, not on every event. An event in
     * between waits, and is taken when the time is up.
     */
    internal var liveRepeatMs = LIVE_REPEAT_MS
    private var liveSecond = 0L
    private var liveThisSecond = 0
    private val invalidated = lruMap<Key, Invalidation>(MAX_INVALIDATED)
    private data class Invalidation(val retryAt: Long = 0)

    /** An event is remembered until this tile is next needed; repeated events replace the one mark. */
    fun invalidate(key: Key) {
        synchronized(invalidated) {
            invalidated[key] = Invalidation()
            anyInvalidated = true
        }
    }

    /**
     * Whether any event is remembered, read without the lock: zoomed out, every tile on screen is
     * asked about each frame, and there usually are none.
     */
    @Volatile private var anyInvalidated = false

    private fun invalidation(key: Key): Invalidation? =
        if (!anyInvalidated) null else synchronized(invalidated) { invalidated[key] }

    private fun finishInvalidation(key: Key, event: Invalidation?, success: Boolean) {
        if (event == null) return
        synchronized(invalidated) {
            if (invalidated[key] !== event) return
            if (success) invalidated.remove(key)
            else invalidated[key] = Invalidation(System.currentTimeMillis() + RETRY_MS)
            anyInvalidated = invalidated.isNotEmpty()
        }
    }

    /** Finest tiles in the first view after a manual refresh, and the index over them. */
    class VisibleRefresh(val before: Long, private val map: String, private val x: IntRange, private val z: IntRange) {
        /** [before] for [key], a tile [ratio] finest tiles across, if it is over the view; else 0. */
        fun cutoff(key: Key, ratio: Int = 1): Long =
            if (key.map == map && key.x in BlueMap.MapLayout.coarser(x.first, ratio)..BlueMap.MapLayout.coarser(x.last, ratio) &&
                key.z in BlueMap.MapLayout.coarser(z.first, ratio)..BlueMap.MapLayout.coarser(z.last, ratio)) before else 0
    }

    private var visibleRefreshBefore = 0L
    private val visibleViews = arrayOfNulls<VisibleRefresh>(2)

    /** Client thread. Capture a view when it is next drawn, so panning does not expand the refresh. */
    fun refreshVisible(now: Long) {
        visibleRefreshBefore = now
        visibleViews.fill(null)
    }

    fun visibleRefresh(fullscreen: Boolean, map: String, bounds: () -> Pair<IntRange, IntRange>): VisibleRefresh? {
        val view = if (fullscreen) 0 else 1
        if (visibleRefreshBefore == 0L || System.currentTimeMillis() - visibleRefreshBefore >= MapRefresh.COOLDOWN_MS) {
            visibleViews.fill(null)
            return null
        }
        if (visibleViews[view] == null) {
            val (x, z) = bounds()
            visibleViews[view] = VisibleRefresh(visibleRefreshBefore, map, x, z)
        }
        return visibleViews[view]
    }

    /** A cached or explicitly invalidated fine tile may have more current data than its index. */
    fun checkDespiteIndex(key: Key, cutoff: Long): Boolean =
        invalidation(key) != null || tiles[key]?.let {
            it.state == State.READY ||
                cutoff > maxOf(it.visibleAttempt, it.revalidatedAt)
        } == true

    /** Whether [key] is currently refreshing or still waiting for a manual/live revalidation slot. */
    fun isRevalidating(key: Key, cutoff: Long = 0): Boolean =
        pendingInvalidation(key, System.currentTimeMillis()) != null || tiles[key]?.let {
            it.refreshing || cutoff > maxOf(it.revalidatedAt, it.visibleAttempt)
        } == true

    /**
     * Told when a finest tile's picture is replaced by a different one, with both pictures at a
     * block a pixel (`tileSize` square), so what depends on it can find what changed ([SeaFloor]).
     * Called on a worker thread.
     */
    @Volatile
    var pictureChanged: ((key: Key, tileSize: Int, before: IntArray, after: IntArray) -> Unit)? = null

    /** Whether [pictureChanged] wants telling about a tile of this map; when not, the old picture is not decoded for it. */
    @Volatile
    var picturesWatched: (map: String) -> Boolean = { true }

    /**
     * Told when a finest tile already on disk turns out to have changed: a different picture, or
     * none now, so what was worked out from the old one can be worked out again ([OverlayBiomes]).
     * Called on a worker thread.
     */
    @Volatile
    var lowresChanged: ((key: Key) -> Unit)? = null

    /**
     * Told of every new picture of a lowres tile, at any level, as BlueMap sent it, already read
     * ([TilePixels.read]): one not seen before, or different from the last. What BlueMap has can be
     * told from it, live updates or not ([OverlayBiomes.pictureArrived]). Called on a worker thread.
     */
    @Volatile
    var pictureArrived: ((key: Key, source: IntArray) -> Unit)? = null

    /**
     * Told of every newly downloaded LOD-1 lowres tile with the already-decoded [source] pixel array
     * and the server's normalized `Last-Modified` timestamp ([modifiedAtMs], `0L` if unknown), so
     * live sync never decodes the same PNG twice. Called on a worker thread.
     */
    @Volatile
    var lowresArrived: ((key: Key, tileSize: Int, source: IntArray, modifiedAtMs: Long) -> Unit)? = null

    /**
     * What is on disk for [key]: the SHA-1 of BlueMap's picture, "" if BlueMap has nothing there,
     * or null if this tile was never fetched (or was let go of). Without the tile's lock, so never
     * held up by its fetch: the meta file is replaced whole ([SafeFiles]), so it reads as before or
     * after a write, never half way. Any thread but the client's.
     */
    fun storedHash(key: Key): String? {
        val meta = readMeta(metaOf(key))
        return if (meta.getProperty("empty") == "true") "" else meta.getProperty("hash")
    }

    val size: Int get() = tiles.size

    fun countIn(state: State): Int = tiles.values.count { it.state == state }

    /** Video memory all the textures take, for the settings screen. */
    var heldBytes: Long = 0
        private set

    /** How many zoom factors coarser than asked tiles are drawn, while those on screen are over the budget. */
    var coarser: Int = 0
        private set

    /** Tiles that failed, each logged once. */
    private val warnings = Once<Key>()

    /** Not while leaving the world, which stops the work still going: that is no fault of the tile. */
    private fun warnOnce(key: Key, message: String, error: Throwable) {
        if (Thread.currentThread().isInterrupted || error is NotAnswering) return
        warnings.warn(key, "{} {}: {} (said once per tile)", message, key, error.toString())
    }

    /** A finest tile ([get]) for any map drawn at [factor] blocks a pixel: zoomed out past 4, too many are on screen to check with the server. */
    fun finest(key: Key, tileSize: Int, factor: Int, refreshBefore: Long): Tile = get(key, 1, tileSize, factor <= 4, refreshBefore)

    /**
     * The tile, starting its load if it is not in memory. Unless [mayCheck] is false (zoomed far
     * out), a tile due for a check is asked about too; BlueMap's coarser tiles always are, being
     * few. Manual or live revalidation is allowed at any zoom. Client thread only.
     */
    fun get(key: Key, blocksPerPixel: Int, tileSize: Int, mayCheck: Boolean = true, refreshBefore: Long = 0): Tile {
        var tile = tiles[key]
        val now = System.currentTimeMillis()
        val live = pendingInvalidation(key, now) != null && (tile == null || now - tile.liveAt >= liveRepeatMs)
        val manual = refreshBefore > maxOf(tile?.revalidatedAt ?: 0, tile?.visibleAttempt ?: 0)
        if (tile == null || tile.state == State.FAILED && !tile.refreshing && (live || manual || now - tile.failedAt > RETRY_MS)) {
            tile?.let(::release)
            tile = Tile(key, blocksPerPixel, tileSize)
            tiles[key] = tile
            val loading = tile
            runLoad {
                locked(key) {
                    if (loading.state == State.LOADING) load(loading, if (manual) refreshBefore else 0)
                }
            }
        } else if ((tile.state == State.READY || tile.state == State.EMPTY) && !tile.refreshing) {
            val revalidate = manual || live && liveSlot(now)
            val repair = tile.state == State.READY && tile.failedAt > 0L && now - tile.failedAt >= RETRY_MS
            val due = if (revalidate || repair) Schedule.Due.DOWNLOAD else if ((mayCheck || key.lod > 1) && now >= tile.checkAgainAt) {
                Schedule.due(tile.checkedAt, tile.hardAt, now, Schedule.spread(key))
            } else Schedule.Due.NO
            if (due != Schedule.Due.NO) queueCheck(tile, due == Schedule.Due.DOWNLOAD, revalidate, if (manual) refreshBefore else 0)
        }
        // Gone from BlueMap, or no longer readable: its old picture goes too.
        if (tile.state != State.READY && tile.textures.isNotEmpty()) release(tile)
        tile.lastUsed = now
        return tile
    }

    private fun pendingInvalidation(key: Key, now: Long): Invalidation? = invalidation(key)?.takeIf { it.retryAt <= now }

    /** Whether one more live re-download may start this second ([MAX_LIVE_PER_SECOND]). Client thread. */
    private fun liveSlot(now: Long): Boolean {
        if (now - liveSecond >= 1000L || now < liveSecond) {
            liveSecond = now
            liveThisSecond = 0
        }
        if (liveThisSecond >= MAX_LIVE_PER_SECOND || forced.get() >= MAX_FORCED) return false
        liveThisSecond++
        return true
    }

    private fun queueCheck(tile: Tile, hard: Boolean, revalidate: Boolean, refreshBefore: Long) {
        if (revalidate && forced.get() >= MAX_FORCED) return
        tile.refreshing = true
        if (revalidate) forced.incrementAndGet()
        fun finished() {
            if (revalidate) forced.decrementAndGet()
            tile.refreshing = false
        }
        if (!runLoad {
                try {
                    locked(tile.key) {
                        val now = System.currentTimeMillis()
                        val event = pendingInvalidation(tile.key, now)
                            // A manual refresh answers it at once; otherwise live downloads keep their spacing.
                            ?.takeIf { refreshBefore != 0L || now - tile.liveAt >= liveRepeatMs }
                        if (event != null) tile.liveAt = now
                        if (refreshBefore != 0L) tile.visibleAttempt = refreshBefore
                        if (event != null || refreshBefore == 0L || tile.revalidatedAt < refreshBefore) {
                            refresh(tile, hard || event != null, revalidate || event != null, event)
                        }
                    }
                } finally {
                    finished()
                }
            }) finished()
    }

    private fun runLoad(task: () -> Unit): Boolean {
        busy.incrementAndGet()
        try {
            workers.execute { try { task() } finally { busy.decrementAndGet() } }
        } catch (_: RejectedExecutionException) {
            busy.decrementAndGet()
            return false
        }
        return true
    }

    /**
     * Asks for the tile's texture at [factor] blocks per pixel. An existing size of the current
     * picture can be drawn while the wanted size is prepared. If reading the file fails, preserve
     * that picture and fetch its replacement again, rather than dropping the whole tile.
     */
    fun requestFactor(tile: Tile, factor: Int) {
        val version = synchronized(tile) {
            if (tile.state != State.READY || tile.failedAt != 0L || !tile.requested.add(factor)) return
            tile.pictureVersion
        }
        // Closing: refused, and not left marked as asked for, or that size would never be asked for again.
        submit(tile, factor) {
            try {
                val pixels = drawnPicture(tile, factor) ?: throw IOException(Ui.text("skysmapexposer.core.tile_file_has_no", factor))
                synchronized(tile) {
                    if (tile.state == State.READY && tile.pictureVersion == version) tile.pending[factor] = pixels
                }
            } catch (e: Exception) {
                synchronized(tile) {
                    if (tile.state == State.READY && !tile.refreshing && tile.pictureVersion == version) {
                        warnOnce(tile.key, "Could not read BlueMap tile back from disk; loading it again in a minute", e)
                        tile.failedAt = System.currentTimeMillis()
                    }
                    if (tile.pictureVersion == version) tile.requested.remove(factor)
                }
            }
        }
    }

    /** Runs [work] on the workers; false, with [factor] no longer marked asked for, if they refuse it (closing). Client thread. */
    private fun submit(tile: Tile, factor: Int, work: () -> Unit): Boolean = try {
        workers.execute(work)
        true
    } catch (e: java.util.concurrent.RejectedExecutionException) {
        synchronized(tile) { tile.requested.remove(factor) }
        false
    }

    /**
     * The tile's texture, first swapping in a newly shrunk one if there is one and [mayUpload]
     * (uploads are rationed per frame). Client thread only.
     */
    fun textureOf(tile: Tile, factor: Int, mayUpload: Boolean, contentVersion: Long): GpuTextureView? {
        val upload = synchronized(tile) {
            if (tile.state == State.READY && tile.contentVersion == contentVersion && mayUpload) {
                tile.pending.remove(factor)?.let { it to tile.pictureVersion }
            } else null
        }
        if (upload != null) {
            val (pixels, version) = upload
            val side = tile.tileSize / factor
            val image = NativeImage(side, side, false)
            for (z in 0 until side) {
                for (x in 0 until side) image.setPixel(x, z, pixels[z * side + x] or TilePixels.OPAQUE)
            }
            synchronized(tile) {
                if (tile.state != State.READY || version != tile.pictureVersion) {
                    image.close()
                    return textureAtVersion(tile, factor, contentVersion)
                }
                val replacement = try {
                    Texture(ModTexture("skysmapexposer ${tile.key} at 1:$factor", image), contentVersion)
                } catch (e: RuntimeException) {
                    image.close()
                    tile.requested.remove(factor)
                    warnOnce(tile.key, "Could not upload BlueMap tile's new texture", e)
                    return textureAtVersion(tile, factor, contentVersion)
                }
                close(tile, factor)
                tile.textures[factor] = replacement
                account(tile, textureBytes(side))
                // Three sizes at most: the minimap's, the world map's, and the one it is zooming to;
                // and over the memory budget, only this one.
                val most = if (coarser > 0) 1 else 3
                if (tile.textures.size > most) {
                    tile.textures.keys.filter { it != factor && (coarser > 0 || it != 1) }.take(tile.textures.size - most).forEach { old ->
                        close(tile, old)
                        tile.requested.remove(old)
                    }
                }
            }
        }
        // Until the wanted size is ready, any size will do: better blurry than a hole.
        return textureAtVersion(tile, factor, contentVersion)
    }

    private fun textureAtVersion(tile: Tile, factor: Int, version: Long): GpuTextureView? =
        (tile.textures[factor]?.takeIf { it.contentVersion == version }
            ?: tile.textures.values.firstOrNull { it.contentVersion == version })?.image?.view

    /** [tile]'s picture at a block a pixel, `tileSize` square, as it is drawn; null if it has none. Blocking. */
    fun picture(tile: Tile): IntArray? = picture(tile, 1)

    /** [tile]'s picture at [factor], `tileSize / factor` square, from its file; null if it has no such size. Blocking. */
    fun picture(tile: Tile, factor: Int): IntArray? = TileFile.pixels(tileFile(tile.key), factor)

    /** [tile]'s picture at [factor] as it is drawn: with its sea floor in, once it has one. Blocking. */
    fun drawnPicture(tile: Tile, factor: Int): IntArray? {
        val floor = tile.floor
        return if (floor == null) picture(tile, factor) else withFloor(tile, floor, factor)
    }

    /** The picture at [factor] with the sea floor [floor] in, where the picture has anything. */
    private fun withFloor(tile: Tile, floor: IntArray, factor: Int): IntArray? {
        val pixels = picture(tile) ?: return null
        for (i in pixels.indices) if (floor[i] != 0 && pixels[i] != 0) pixels[i] = floor[i]
        return if (factor == 1) pixels else TilePixels.shrink(pixels, tile.tileSize, tile.tileSize, factor)
    }

    /** Whether [tile] has a texture of [factor] waiting to be uploaded. */
    fun hasUploadWaiting(tile: Tile, factor: Int): Boolean = synchronized(tile) { tile.pending.containsKey(factor) }

    private var trimmedAt = 0L

    /**
     * Textures taken out of use, with when: closed for real only after [RETIRE_MS], since a map may
     * still draw this frame with a view of a texture a later piece of work replaced. Closing it at
     * once can make that tile flash blank. They stay in [heldBytes] until closed, since until then
     * they still take video memory.
     */
    private val retired = ArrayDeque<Retired>()

    private class Retired(val texture: ModTexture, val bytes: Long, val at: Long)

    /**
     * Tiles whose file was lit again ([relight]), with when their textures may be made again: put off
     * while their neighbours keep arriving, so a tile on screen is refreshed once, not once per neighbour.
     */
    private val repaintDue = ConcurrentHashMap<Key, Long>()

    /**
     * Drops tiles neither map has drawn for a while, and the least recently drawn ones while their
     * textures are over [budget] bytes; never one on screen or on its way ([Eviction]). That runs at
     * most once a second, however often it is called; replaced textures are closed on every call,
     * so they are not held longer than [RETIRE_MS] while the map draws.
     */
    fun trim(budget: Long, now: Long = System.currentTimeMillis()) {
        closeRetired(now)
        if (now - trimmedAt < 1000L) return
        trimmedAt = now
        for ((key, due) in repaintDue) {
            if (due <= now && repaintDue.remove(key, due)) tiles[key]?.repainted()
        }
        val result = Eviction.choose(
            tiles.values.map { Eviction.Entry(it.key, it.bytes, it.lastUsed, it.state == State.LOADING || it.refreshing) }, now, budget,
        )
        for (key in result.drop) {
            tiles.remove(key)?.let(::release)
        }
        coarser = Eviction.coarser(coarser, result.inViewOverBudget, result.kept, budget)
    }

    fun clear() {
        tiles.values.forEach(::release)
        tiles.clear()
        repaintDue.clear()
        closeRetired(Long.MAX_VALUE)
        refreshVisible(0L)
        synchronized(invalidated) {
            invalidated.clear()
            anyInvalidated = false
        }
    }

    private fun release(tile: Tile) {
        for (factor in tile.textures.keys.toList()) close(tile, factor)
        synchronized(tile) {
            tile.pending.clear()
            tile.requested.clear()
        }
    }

    private fun close(tile: Tile, factor: Int) {
        val texture = tile.textures.remove(factor) ?: return
        val bytes = textureBytes(tile.tileSize / factor)
        // Off the tile now, so eviction stops counting it; off [heldBytes] once really closed.
        tile.bytes -= bytes
        synchronized(retired) { retired.addLast(Retired(texture.image, bytes, System.currentTimeMillis())) }
    }

    /** Closes the [retired] textures that were taken out of use [RETIRE_MS] before [now]. */
    private fun closeRetired(now: Long) {
        while (true) {
            val old = synchronized(retired) {
                val first = retired.firstOrNull() ?: return
                if (now != Long.MAX_VALUE && now - first.at < RETIRE_MS) return
                retired.removeFirst()
            }
            old.texture.close()
            heldBytes -= old.bytes
        }
    }

    private fun account(tile: Tile, bytes: Long) {
        tile.bytes += bytes
        heldBytes += bytes
    }

    private fun base(key: Key): Path = folder.resolve(BlueMap.folderName(key.map)).resolve(key.lod.toString())

    private fun tileFile(key: Key): Path = base(key).resolve("${key.x}_${key.z}.smet")

    /** BlueMap's own picture, as caches before the tile files kept it; converted when found. */
    private fun oldPicture(key: Key): Path = base(key).resolve("${key.x}_${key.z}.png")

    private fun metaOf(key: Key): Path = base(key).resolve("${key.x}_${key.z}.meta")

    // ---- worker threads from here on ----

    /**
     * BlueMap's answer for [key], only asking whether it changed when [etag] or [lastModified] is
     * given. A 404 counts as "nothing there" only while the map's settings still load
     * ([BlueMap.fetchTile]): otherwise the address or the server is wrong, and it is an error.
     */
    private fun fetch(key: Key, etag: String? = null, lastModified: String? = null, revalidate: Boolean = false): BlueMap.TileReply {
        val alone = synchronized(failing) {
            if (trying || !failing.mayTry()) throw NotAnswering()
            failing.isPaused.also { trying = it }
        }
        try {
            val reply = blueMap.fetchTile(key.map, key.lod, key.x, key.z, etag, lastModified, revalidate)
            synchronized(failing) { failing.succeeded() }
            return reply
        } catch (e: IOException) {
            synchronized(failing) {
                when {
                    // An answer, if not the one hoped for: that is this tile's trouble alone.
                    e is BlueMap.ReplyTooBig || e is BlueMap.HttpStatus && e.status < 500 -> failing.succeeded()
                    e !is BlueMap.Closed && !Thread.currentThread().isInterrupted -> failing.failed()
                }
            }
            throw e
        } finally {
            if (alone) synchronized(failing) { trying = false }
        }
    }

    /** Not asked for, as BlueMap has not been answering ([fetch]). */
    class NotAnswering : IOException(Ui.text("skysmapexposer.bluemap.stopped_answering"))

    /**
     * After some failures in a row nothing is asked for a while, then one tile alone, to see whether BlueMap is back.
     * Else each tile on screen would wait out its own timeout, every minute. Also the lock for [trying].
     */
    private val failing = FailurePause(FAILURES_BEFORE_PAUSE, FIRST_PAUSE_NS, LONGEST_PAUSE_NS, System::nanoTime)

    /** Whether that one tile is under way. */
    private var trying = false

    /**
     * The finest picture of tile ([x], [z]) of [map] as BlueMap has it now, or null where it has
     * nothing: for guessing biomes ([OverlayBiomes]), with a 404 believed only as for the map
     * ([fetch]), so a restarting BlueMap never passes for an empty map. Blocking; off the client thread.
     */
    @Throws(IOException::class)
    fun finestPicture(map: String, x: Int, z: Int, revalidate: Boolean = false): ByteArray? = (fetch(Key(map, 1, x, z), revalidate = revalidate) as? BlueMap.TileReply.Image)?.bytes

    private fun load(tile: Tile, refreshBefore: Long) {
        val key = tile.key
        val event = pendingInvalidation(key, System.currentTimeMillis())
        try {
            // What is on disk is shown at once rather than waiting on the server, and asked about
            // once it is due ([get]).
            val (meta, onDisk) = readyFromDisk(tile)
            if (!onDisk) {
                // Downloaded now, so this is the live download the next one keeps its spacing from.
                // Shown from disk instead, the event is still pending: [get] checks it at once.
                if (event != null) tile.liveAt = System.currentTimeMillis()
                if (refreshBefore != 0L) tile.visibleAttempt = refreshBefore
                val revalidate = refreshBefore != 0L || event != null
                download(tile, meta, System.currentTimeMillis(), revalidate)
                finishInvalidation(key, event, success = true)
            }
        } catch (e: Exception) {
            if (refreshBefore != 0L) tile.visibleAttempt = refreshBefore
            finishInvalidation(key, event, success = false)
            // Not even asked for: looked at again sooner, as that costs nothing until BlueMap is back.
            tile.failedAt = System.currentTimeMillis() - if (e is NotAnswering) RETRY_MS - NOT_ASKED_RETRY_MS else 0L
            tile.state = State.FAILED
            warnOnce(key, "Could not load BlueMap tile; trying again in a minute", e)
        }
    }

    /**
     * Puts on [tile] when its meta file says it was last asked about, then readies it from disk: as
     * empty if it was, else from its file ([fromDisk]). The meta file, and whether anything usable
     * was on disk. Under the tile's lock ([locked]).
     */
    private fun readyFromDisk(tile: Tile): Pair<Properties, Boolean> {
        val meta = readMeta(metaOf(tile.key))
        val fetchedAt = meta.getProperty("fetched")?.toLongOrNull() ?: 0L
        tile.checkedAt = fetchedAt
        // Caches from before checks were cheap were downloaded whole every time.
        tile.hardAt = meta.getProperty("hard")?.toLongOrNull() ?: fetchedAt
        tile.revalidatedAt = meta.getProperty("revalidated")?.toLongOrNull() ?: 0L
        if (meta.getProperty("empty") == "true") {
            tile.state = State.EMPTY
            return meta to true
        }
        return meta to fromDisk(tile, meta, meta.getProperty("since")?.toIntOrNull() ?: 0)
    }

    /**
     * Readies [tile] from its file on disk, converting an old PNG cache first. False if there is
     * nothing usable on disk; anything that does not read is deleted, to be downloaded again (a
     * file from an earlier version of the mod quietly: [TileFile.OutOfDate]).
     */
    private fun fromDisk(tile: Tile, meta: Properties, contentMinute: Int): Boolean {
        val key = tile.key
        val file = tileFile(key)
        val old = oldPicture(key)
        try {
            if (Files.exists(file)) {
                val (header, present) = TileFile.presence(file)
                val hash = meta.getProperty("hash")
                if (header.tileSize != tile.tileSize) throw IOException(Ui.text("skysmapexposer.core.made_for_block_tiles", header.tileSize, tile.tileSize))
                if (hash != null && header.hash != hash) throw IOException(Ui.text("skysmapexposer.core.made_from_another_picture"))
                tile.imageSize = header.imageSize
                ready(tile, present, contentMinute)
                return true
            }
            if (Files.exists(old)) {
                val bytes = Files.readAllBytes(old)
                val modifiedAtMs = BlueMap.parseModifiedAtMs(meta.getProperty("modified"), null)
                build(tile, TilePixels.read(bytes, tile.tileSize), meta.getProperty("hash") ?: sha1(bytes), contentMinute, modifiedAtMs)
                return true
            }
        } catch (e: Exception) {
            // Stopped on leaving, not a bad file: kept for next time.
            if (Thread.currentThread().isInterrupted) throw e
            if (e !is TileFile.OutOfDate) warnOnce(key, "A saved BlueMap tile does not read; fetching it again", e)
            Files.deleteIfExists(file)
        } finally {
            // Converted, or not readable: either way not wanted again.
            if (!Thread.currentThread().isInterrupted) Files.deleteIfExists(old)
        }
        return false
    }

    /**
     * Shades BlueMap's picture [source], already read ([TilePixels.read]: a junk reply, a proxy's
     * page or a cut-off file, failed there and nothing of it is kept), writes the tile file for it,
     * and readies [tile]. Its edges are lit with the tiles north and west of it on disk, and the
     * tiles lit before it arrived are lit again ([relightAround]).
     */
    private fun build(tile: Tile, source: IntArray, hash: String, contentMinute: Int, modifiedAtMs: Long = 0L) {
        val key = tile.key
        val (rim, lit) = rim(key, tile.tileSize)
        val colours = TilePixels.decode(source, tile.tileSize, tile.blocksPerPixel, rim)
        val imageSize = tile.tileSize + 1
        val edges = TilePixels.Edges.of(source, tile.tileSize, tile.blocksPerPixel)
        val file = tileFile(key)
        val isNew = !Files.exists(file)
        SafeFiles.write(file, TileFile.encode(hash, colours, imageSize, tile.tileSize, TilePixels.factorsFor(tile.tileSize), lit, edges))
        if (isNew) runCatching { added.addAndGet(Files.size(file)) }
        tile.imageSize = imageSize
        ready(tile, TilePixels.presence(colours), contentMinute)
        relightAround(key, tile.tileSize to lit)
        if (key.lod == 1) lowresArrived?.invoke(key, tile.tileSize, source, modifiedAtMs)
    }

    /**
     * After [key]'s picture was written or let go of: lights again, on a worker, the edges of it and
     * of the tiles south and east of it whose files were lit with other neighbours than are on disk
     * now ([relight]). A relight changes no picture, so it never sets off another: nothing loops.
     * [own]: the size of [key]'s file just written ([build]) and what it was lit with, so it is not read
     * back. Only the neighbours' headers are read to tell ([litBy]), their edges only for a tile to light.
     */
    private fun relightAround(key: Key, own: Pair<Int, List<String>>? = null) {
        for ((dx, dz) in AROUND) {
            val near = key.copy(x = key.x + dx, z = key.z + dz)
            val (tileSize, litWith) = (if (dx == 0 && dz == 0) own else null) ?: try {
                TileFile.header(tileFile(near)).let { it.tileSize to it.lit }
            } catch (e: IOException) {
                continue
            }
            if (litBy(near, tileSize) == litWith) continue
            val (rim, lit) = rim(near, tileSize)
            if (lit == litWith) continue
            // Not counted in [busy]: no map is waiting on it, and background work need not wait for it.
            try {
                workers.execute { relight(near, tileSize, rim, lit) }
            } catch (_: RejectedExecutionException) {
                // Closing: lit again when it is next written.
            }
        }
    }

    /**
     * Lights [key]'s edges again with [rim], the ground of the neighbours [lit] names, worked out for a
     * file [tileSize] blocks across ([relightAround]), unless it is lit with those already. A
     * neighbour changed since then is read again, so an older rim is never written over a newer one.
     */
    private fun relight(key: Key, tileSize: Int, rim: TilePixels.Rim, lit: List<String>) = locked(key) {
        try {
            val file = tileFile(key)
            val (header, edges) = TileFile.edges(file)
            if (edges == null) return@locked
            val now = litBy(key, header.tileSize)
            if (now == header.lit) return@locked
            val (useRim, useLit) = if (now == lit && header.tileSize == tileSize) rim to lit else rim(key, header.tileSize)
            if (useLit == header.lit) return@locked
            val pixels = TileFile.pixels(file, 1) ?: return@locked
            val colours = TilePixels.relit(pixels, TileFile.presence(file).second, header.tileSize, edges, useRim)
            SafeFiles.write(file, TileFile.encode(header.hash, colours, header.imageSize, header.tileSize, TilePixels.factorsFor(header.tileSize), useLit, edges))
            if (tiles.containsKey(key)) repaintDue[key] = System.currentTimeMillis() + REPAINT_QUIET_MS
        } catch (e: Exception) {
            // Let go of or replaced meanwhile, or stopped on leaving: nothing to light.
            if (e is NoSuchFileException || e is TileFile.OutOfDate || Thread.currentThread().isInterrupted) return@locked
            warnOnce(key, "Could not light the edges of a BlueMap tile again", e)
        }
    }

    /**
     * The ground just outside [key] from the tiles north, west and north-west of it on disk
     * ([NEIGHBOURS]), to light its edges with, and those tiles' hashes ([TileFile.Header.lit]).
     */
    private fun rim(key: Key, tileSize: Int): Pair<TilePixels.Rim, List<String>> {
        val found = neighbours(key, tileSize, { TileFile.edges(it) }) { it.first }
        return TilePixels.Rim.of(found[0]?.second, found[1]?.second, found[2]?.second) to found.map { it?.first?.hash ?: "" }
    }

    /** What [rim] would say [key] is lit with now, from the neighbours' headers alone: cheap, to tell whether a relight is needed. */
    private fun litBy(key: Key, tileSize: Int): List<String> = neighbours(key, tileSize, { TileFile.header(it) }) { it }.map { it?.hash ?: "" }

    /**
     * What [read] gives of the files of [key]'s [NEIGHBOURS], in their order; null for one not on disk,
     * not readable, of another tile size, or without what lighting edges takes, which lights nothing.
     */
    private fun <T : Any> neighbours(key: Key, tileSize: Int, read: (Path) -> T, header: (T) -> TileFile.Header): List<T?> =
        NEIGHBOURS.map { (dx, dz) ->
            try {
                read(tileFile(key.copy(x = key.x + dx, z = key.z + dz))).takeIf { header(it).let { h -> h.tileSize == tileSize && h.hasEdges } }
            } catch (e: IOException) {
                null
            }
        }

    /** A whole download, as for a tile not on disk. */
    private fun download(tile: Tile, meta: Properties, now: Long, revalidate: Boolean = false): Long {
        val reply = fetch(tile.key, revalidate = revalidate)
        applyReply(tile, meta, reply, now, full = true, revalidate = revalidate)
        tile.checkedAt = now
        tile.hardAt = now
        if (revalidate) tile.revalidatedAt = now
        return (reply as? BlueMap.TileReply.Image)?.bytes?.size?.toLong() ?: 0L
    }

    /**
     * Takes BlueMap's new picture for [tile] if it differs from the last one, dating it now. An
     * unchanged picture changes nothing but the dates.
     */
    private fun changed(tile: Tile, meta: Properties, reply: BlueMap.TileReply.Image, now: Long) {
        val hash = sha1(reply.bytes)
        // Read once, for the tile file and for whoever is told of it; not at all when unchanged.
        val source by lazy(LazyThreadSafetyMode.NONE) { TilePixels.read(reply.bytes, tile.tileSize) }
        var minute = meta.getProperty("since")?.toIntOrNull() ?: 0
        val same = hash == meta.getProperty("hash") && tile.state == State.READY && tile.failedAt == 0L
        val wasOnDisk = meta.getProperty("hash") != null || meta.getProperty("empty") == "true"
        if (!same) {
            if (hash != meta.getProperty("hash") || minute == 0) minute = Clock.nowMinutes()
            val listener = pictureChanged?.takeIf { tile.key.lod == 1 && tile.state == State.READY && picturesWatched(tile.key.map) }
            val before = listener?.let { runCatching { picture(tile) }.getOrNull() }
            build(tile, source, hash, minute, reply.modifiedAtMs)
            if (listener != null && before != null) picture(tile)?.let { after -> listener(tile.key, tile.tileSize, before, after) }
        }
        if (wasOnDisk && hash != meta.getProperty("hash") && tile.key.lod == 1) lowresChanged?.invoke(tile.key)
        if (hash != meta.getProperty("hash")) pictureArrived?.invoke(tile.key, source)
        meta.remove("empty")
        meta.remove("emptyAt")
        meta.setProperty("hash", hash)
        meta.setProperty("since", minute.toString())
        meta.setProperty("fetched", now.toString())
        meta.setProperty("hard", now.toString())
        if (reply.etag != null) meta.setProperty("etag", reply.etag) else meta.remove("etag")
        if (reply.lastModified != null) meta.setProperty("modified", reply.lastModified) else meta.remove("modified")
        writeMeta(metaOf(tile.key), meta)
    }

    /**
     * Asks the server whether a tile has changed: only asks, when the server gave something to ask
     * by and no whole download is due; otherwise downloads it and compares. A change replaces the
     * picture at once. A tile BlueMap now has nothing for loses its picture on the second check
     * that says so; an empty tile that has something now gets it. Every way out counts as checked,
     * but for one that was not asked about, as BlueMap is not answering: that is tried again soon.
     * Whether BlueMap sent a picture.
     */
    private fun refresh(
        tile: Tile, hard: Boolean, revalidate: Boolean = false, event: Invalidation? = null,
        reportFailure: Boolean = false, cacheEmpty: Boolean = true, onBytes: (Long) -> Unit = {},
    ): Boolean {
        val key = tile.key
        val now = System.currentTimeMillis()
        var asked = true
        try {
            val meta = readMeta(metaOf(key))
            val etag = meta.getProperty("etag")
            val modified = meta.getProperty("modified")
            val full = hard || tile.state != State.READY || etag == null && modified == null
            val reply = if (full) fetch(key, revalidate = revalidate) else fetch(key, etag, modified)
            val confirmed = applyReply(tile, meta, reply, now, full, revalidate, cacheEmpty)
            if (tile.failedAt != 0L) tile.failedAt = now
            if (revalidate) tile.revalidatedAt = now
            finishInvalidation(key, event, success = confirmed)
            if (full) tile.hardAt = now
            if (reply is BlueMap.TileReply.Image) onBytes(reply.bytes.size.toLong())
            return reply is BlueMap.TileReply.Image
        } catch (e: Exception) {
            if (e is NotAnswering) {
                asked = false
                tile.checkAgainAt = now + NOT_ASKED_RETRY_MS
            }
            if (tile.failedAt != 0L) tile.failedAt = now
            finishInvalidation(key, event, success = false)
            if (reportFailure) throw e
            warnOnce(key, "Could not check BlueMap tile for changes", e)
            return false
        } finally {
            if (asked) tile.checkedAt = now
            // A scheduled hard refresh failing should not queue again every frame.
            if (asked && hard && !revalidate) tile.hardAt = now
        }
    }

    private fun applyReply(
        tile: Tile, meta: Properties, reply: BlueMap.TileReply, now: Long,
        full: Boolean, revalidate: Boolean, cacheEmpty: Boolean = true,
    ): Boolean {
        if (revalidate) meta.setProperty("revalidated", now.toString())
        when (reply) {
            is BlueMap.TileReply.Image -> changed(tile, meta, reply, now)
            is BlueMap.TileReply.NotModified -> {
                if (full) throw IOException(Ui.text("skysmapexposer.core.bluemap_answered_304_plain"))
                meta.setProperty("fetched", now.toString())
                meta.remove("emptyAt")
                writeMeta(metaOf(tile.key), meta)
            }
            else -> {
                val firstSaid = meta.getProperty("emptyAt")?.toLongOrNull()
                if (tile.state != State.READY || firstSaid != null && firstSaid < now) {
                    if (cacheEmpty) markEmpty(tile, meta, now)
                } else {
                    // Once could be BlueMap re-rendering; the picture stays until the next check.
                    meta.setProperty("emptyAt", now.toString())
                    meta.setProperty("fetched", now.toString())
                    writeMeta(metaOf(tile.key), meta)
                    return false
                }
            }
        }
        return true
    }

    /** The bytes of the tiles new on disk since this was made. */
    val added = AtomicLong()

    /** Whether [key] was ever fetched and is still kept. Any thread but the client's. */
    fun isOnDisk(key: Key): Boolean = Files.exists(metaOf(key))

    /** What [prepare] did. */
    enum class Prepared { NOT_ASKED, ASKED, FAILED }

    /**
     * For background preparation ([MapPrep]): makes sure [key] is on disk, ready to draw and within
     * its schedule, without keeping it in memory. A tile on disk is only asked about when a whole
     * download is due, or a check is and the server can answer it without one. [Prepared.FAILED]
     * when the server could not be asked or answered wrongly, so preparation can wait for it.
     * Blocking.
     */
    fun prepare(key: Key, blocksPerPixel: Int, tileSize: Int, onBytes: (Long) -> Unit = {}): Prepared = locked(key) {
        if (tiles.containsKey(key)) return Prepared.NOT_ASKED
        try {
            if (readyForPreparation(Tile(key, blocksPerPixel, tileSize), onBytes)) Prepared.ASKED else Prepared.NOT_ASKED
        } catch (e: Exception) {
            if (Thread.currentThread().isInterrupted) throw e
            warnOnce(key, "Could not prepare BlueMap tile", e)
            Prepared.FAILED
        }
    }

    /**
     * For background preparation's scan ([MapPrep]): an index tile [key] made sure of as [prepare]
     * does, from memory if it is there, and where BlueMap has anything in it, `tileSize + 1` wide
     * (null where it has nothing); and whether BlueMap was asked. Throws when it could not be asked
     * or answered wrongly. Blocking.
     */
    fun prepareIndex(key: Key, blocksPerPixel: Int, tileSize: Int): Pair<BitSet?, Boolean> = locked(key) {
        tiles[key]?.let { held ->
            if (held.state == State.READY) return held.present to false
            if (held.state == State.EMPTY) return null to false
        }
        val tile = Tile(key, blocksPerPixel, tileSize)
        val asked = readyForPreparation(tile)
        (if (tile.state == State.READY) tile.present else null) to asked
    }

    /**
     * Readies [tile] from disk, downloading it if it is not there, or asking about it if a whole
     * download is due, or a check is and the server can answer it without one. Whether BlueMap was
     * asked; throws if that failed. Under [tile]'s lock.
     */
    private fun readyForPreparation(tile: Tile, onBytes: (Long) -> Unit = {}): Boolean {
        val (meta, onDisk) = readyFromDisk(tile)
        val now = System.currentTimeMillis()
        if (!onDisk) {
            val bytes = download(tile, meta, now)
            if (bytes > 0L) onBytes(bytes)
            return true
        }
        val cheap = meta.getProperty("etag") != null || meta.getProperty("modified") != null
        val due = Schedule.due(tile.checkedAt, tile.hardAt, now, Schedule.spread(tile.key))
        when (due) {
            Schedule.Due.NO -> return false
            Schedule.Due.CHECK -> if (!cheap) return false
            Schedule.Due.DOWNLOAD -> {}
        }
        refresh(tile, due == Schedule.Due.DOWNLOAD, reportFailure = true, onBytes = onBytes)
        return true
    }

    /**
     * Revalidates [key] once for a whole-map refresh. Returns where BlueMap's new picture has
     * anything (`tileSize + 1` wide), null if it sent none, so the same request can also be used to
     * scan the index. Reuses RAM tiles if present, including those queued to load.
     */
    fun refreshForPreparation(
        key: Key, blocksPerPixel: Int, tileSize: Int, cacheEmpty: Boolean = true,
        onBytes: (Long) -> Unit = {}, cancelled: () -> Boolean,
    ): BitSet? = locked(key, interruptibly = true) {
        if (cancelled()) return null
        val hadCache = tiles.containsKey(key) || Files.exists(metaOf(key)) || Files.exists(tileFile(key)) || Files.exists(oldPicture(key))
        val tile = tiles[key] ?: Tile(key, blocksPerPixel, tileSize)
        if (tile.state == State.LOADING) readyFromDisk(tile)
        if (cancelled()) return null
        refresh(tile, hard = true, revalidate = true, event = invalidation(key), reportFailure = true, cacheEmpty = cacheEmpty || hadCache, onBytes = onBytes)
        if (tile.state == State.READY) tile.present else null
    }

    /** RAM and cached disk keys, including empty tiles the index cannot see. Worker thread only. */
    fun knownKeys(map: String, lodCount: Int, cancelled: () -> Boolean): Set<Key> {
        val known = tiles.keys.filterTo(HashSet()) { it.map == map && it.lod in 1..lodCount }
        synchronized(invalidated) { invalidated.keys.filterTo(known) { it.map == map && it.lod in 1..lodCount } }
        val parent = folder.resolve(BlueMap.folderName(map))
        for (lod in 1..lodCount) {
            if (cancelled()) break
            val directory = parent.resolve(lod.toString())
            if (!Files.isDirectory(directory)) continue
            Files.newDirectoryStream(directory).use { entries ->
                for (file in entries) {
                    if (cancelled()) return known
                    val name = file.fileName.toString()
                    if (name.substringAfterLast('.') !in CACHE_EXTENSIONS) continue
                    val stem = name.substringBeforeLast('.')
                    val sep = stem.indexOf('_')
                    if (sep <= 0 || stem.indexOf('_', sep + 1) >= 0) continue
                    val x = stem.substring(0, sep).toIntOrNull() ?: continue
                    val z = stem.substring(sep + 1).toIntOrNull() ?: continue
                    known.add(Key(map, lod, x, z))
                }
            }
        }
        return known
    }

    /** Records that BlueMap has nothing for a tile, and deletes its picture. */
    private fun markEmpty(tile: Tile, meta: Properties, now: Long) {
        if (meta.getProperty("hash") != null && tile.key.lod == 1) lowresChanged?.invoke(tile.key)
        // The tiles south and east lit with its ground are lit again as level there.
        if (Files.deleteIfExists(tileFile(tile.key))) relightAround(tile.key)
        Files.deleteIfExists(oldPicture(tile.key))
        meta.setProperty("empty", "true")
        meta.setProperty("fetched", now.toString())
        meta.setProperty("hard", now.toString())
        meta.remove("emptyAt")
        meta.remove("hash")
        meta.remove("etag")
        meta.remove("modified")
        writeMeta(metaOf(tile.key), meta)
        synchronized(tile) {
            if (tile.present != null) tile.contentChanged()
            tile.present = null
            tile.failedAt = 0L
            tile.state = State.EMPTY
        }
    }

    private fun ready(tile: Tile, present: BitSet, contentMinute: Int) {
        synchronized(tile) {
            tile.present = present
            tile.contentMinute = contentMinute
            tile.failedAt = 0L
            tile.contentChanged()
            tile.state = State.READY
        }
    }

    private fun readMeta(file: Path): Properties = SafeFiles.readProperties(file)

    private fun writeMeta(file: Path, meta: Properties) = SafeFiles.writeProperties(file, meta)

    private fun sha1(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes))

    /** When a tile is next asked about, and whether that is a whole download. */
    object Schedule {
        enum class Due { NO, CHECK, DOWNLOAD }

        /** How much later than [Config.fullDownloadHours] a tile's whole download may fall, as a share of it. */
        const val SPREAD = 0.5

        /**
         * [spread] (0 to 1) puts the tile's whole download that far into [SPREAD] past the interval,
         * so tiles downloaded together come due over a stretch of time instead of all at once.
         */
        fun due(checkedAt: Long, hardAt: Long, now: Long, spread: Double = 0.0): Due = when {
            downloadDue(now - hardAt, spread) -> Due.DOWNLOAD
            checkDue(now - checkedAt) -> Due.CHECK
            else -> Due.NO
        }

        /**
         * Whether a whole download is due [ageMs] after the last one: [Config.fullDownloadHours], and
         * up to [SPREAD] of it again by [spread]. Never with whole downloads off. Sea floor tiles too.
         */
        fun downloadDue(ageMs: Long, spread: Double): Boolean {
            val hours = Config.fullDownloadHours
            return hours > 0 && ageMs >= (hours * 3_600_000L * (1 + SPREAD * spread)).toLong()
        }

        /** Whether asking "has it changed?" is due [ageMs] after the last time: [Config.tileCheckMinutes]. */
        fun checkDue(ageMs: Long): Boolean = ageMs >= Config.tileCheckMinutes * 60_000L

        /** 0 to 1, the same for [key] every time and scattered between neighbours. */
        fun spread(key: Key): Double {
            var h = (key.map.hashCode().toLong() shl 32) xor (key.lod.toLong() * 0x9E3779B97F4A7C15uL.toLong()) xor
                (key.x.toLong() shl 16) xor key.z.toLong()
            h = (h xor (h ushr 33)) * -0xae502812aa7333L
            h = (h xor (h ushr 33)) * -0x3b314601e57a13adL
            h = h xor (h ushr 33)
            return (h ushr 11).toDouble() / (1L shl 53)
        }
    }

    companion object {
        private val versions = AtomicLong()
        private val CACHE_EXTENSIONS = setOf("meta", "png", "smet")
        /** Limit the number of manual and live checks queued for the visible maps. */
        private const val MAX_FORCED = 4
        private const val MAX_INVALIDATED = 16_384
        /** See [liveRepeatMs]. */
        const val LIVE_REPEAT_MS = 10_000L
        /** Live re-downloads started a second at most, over all tiles, however many changed at once. */
        private const val MAX_LIVE_PER_SECOND = 8
        private const val RETRY_MS = 60_000L
        private const val NOT_ASKED_RETRY_MS = 5_000L
        private const val FAILURES_BEFORE_PAUSE = 5
        private const val FIRST_PAUSE_NS = 10_000_000_000L
        private const val LONGEST_PAUSE_NS = 60_000_000_000L

        /** The tiles whose edges are lit with a tile's ground ([relightAround]): itself, east, south and south-east. */
        private val AROUND = listOf(0 to 0, 1 to 0, 0 to 1, 1 to 1)

        /** How long a replaced texture is kept before it is closed ([retired]). */
        private const val RETIRE_MS = 500L

        /** How long a relit tile waits for more neighbours before its textures are made again ([repaintDue]). */
        private const val REPAINT_QUIET_MS = 2_000L

        /** The tiles a tile's edges are lit with, in [TileFile.Header.lit]'s order: north, west, north-west. */
        private val NEIGHBOURS = listOf(0 to -1, -1 to 0, -1 to -1)

        /** Video memory of a [side]-pixel square texture. */
        fun textureBytes(side: Int): Long = side.toLong() * side * 4
    }

    /**
     * Rectangles to draw for one tile, as `minX, minZ, maxX, maxZ` in block coordinates, four
     * floats per rectangle.
     */
    class Mask(
        val builtAt: Long, val contentVersion: Long, val rectangles: FloatArray, val count: Int, val xaeroGaps: Int,
        val preferBlueMap: Boolean = false,
    )
}
