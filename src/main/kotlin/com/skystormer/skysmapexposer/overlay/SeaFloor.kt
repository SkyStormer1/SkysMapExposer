package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.AskAgain
import com.skystormer.skysmapexposer.FirstFew
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.download.BlockPalette
import com.skystormer.skysmapexposer.tiles.TileCache
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.tiles.TileStore
import com.skystormer.skysmapexposer.terrain.FloorColumns
import com.skystormer.skysmapexposer.terrain.HiresTile
import net.minecraft.client.Minecraft
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * "Sea floor: High res": the bed under the water, from BlueMap's 3D tiles, where the
 * world map shows BlueMap's picture. BlueMap's flat pictures have one colour and one height per
 * block, the water's surface, so open sea comes out one flat blue; the 3D tiles have the bed.
 *
 * Only the 3D tiles on screen whose part of the flat picture looks like water are downloaded,
 * nearest the middle of the screen first, two at a time so the server (BlueMap usually runs on the
 * game server) is not slowed down. Of each, only what the sea floor needs is kept on disk
 * ([FloorColumns]). It is drawn only close up (the world map at a block a pixel or more); further
 * out the tiles on screen are only downloaded ahead, onto disk, so zooming in on them finds them
 * there.
 *
 * What is on disk follows BlueMap: when the regular check of BlueMap's flat picture finds part of
 * it changed ([TileStore.pictureChanged]), the 3D tiles under the changed part are downloaded again
 * next time they are on screen. Where BlueMap's server can say "not modified", each 3D tile on
 * screen is also asked about every [Config.tileCheckMinutes]; where it cannot, each is downloaded
 * whole every [Config.fullDownloadHours], spread out like the flat pictures. Meanwhile the copy on
 * disk is shown.
 *
 * Each of BlueMap's tiles being drawn gets a [Build]: the 3D tiles it needs, and, as they come in,
 * its sea floor drawn the way Xaero draws water ([FloorColumns.xaeroWater]) into [TileStore.Tile.floor],
 * which its pictures are then remade with. The rest of the work happens off the client thread.
 */
class SeaFloor(private val blueMap: BlueMap, private val folder: Path, private val tiles: TileStore) {

    private data class Hires(val map: String, val x: Int, val z: Int)

    /** A map's 3D tile layout and its textures' colours, read once. */
    private class Source(val layout: BlueMap.HiresLayout, val textures: List<FloorColumns.Texture>)

    /**
     * [ahead]: zoomed out, only downloading onto disk; nothing is kept in memory or drawn. [reuse]: the
     * tile still has the floor a finished build gave it ([finished]), drawn again only if a 3D tile under
     * it is due to be asked about.
     */
    private class Build(
        val tile: TileStore.Tile, val map: String, val originX: Int, val originZ: Int, val ahead: Boolean, val generation: Int,
        val reuse: Boolean = false,
    ) {
        @Volatile var wantedAt = 0L

        /** The block area on screen when last drawn: `minX, minZ, maxX, maxZ`. */
        @Volatile var view = DoubleArray(4)

        /** 3D tiles with water in them still to come in. */
        val waiting: MutableSet<Hires> = ConcurrentHashMap.newKeySet()
        val arrived = ConcurrentLinkedQueue<Pair<Hires, FloorColumns>>()

        @Volatile var started = false
        /** [start] has found its 3D tiles. */
        @Volatile var listed = false
        /** Not started again before this, after a start that failed ([start]). */
        @Volatile var retryAt = 0L
        @Volatile var composing = false
        var composedAt = 0L
        var queuedAt = 0L

        // The worker's: everything that has come in, laid out over the tile.
        var bedTop: ShortArray? = null
        var bedColour: IntArray? = null
        var waterTop: ShortArray? = null
        var waterColour: IntArray? = null
    }

    private val worker = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer sea floor"))
    private val sources = ConcurrentHashMap<String, Source>()
    private val sourceFailed = AskAgain<String> { SOURCE_RETRY_MS }
    private val builds = HashMap<TileStore.Key, Build>()

    /**
     * Every tile given a sea floor ([compose]), so turning the setting off ([clear]) takes it off
     * them all, not only those still being built; weakly, as the tile cache lets go of tiles.
     */
    private val withFloor: MutableSet<TileStore.Tile> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /**
     * Tiles whose build was let go of finished ([want]): their floor is whole, so drawn again they are
     * only asked about, not composed again. Weakly, as [withFloor]. Client thread.
     */
    private val finished: MutableSet<TileStore.Tile> = Collections.newSetFromMap(WeakHashMap())

    /** Bumped by [clear]: a build from before it draws no floor, even one already being drawn. */
    @Volatile private var generation = 0
    private var prunedAt = 0L

    /** 3D tiles to download, with the builds waiting on each; the downloaders take the nearest. */
    private val queued = ConcurrentHashMap<Hires, MutableSet<Build>>()

    /**
     * 3D tiles being downloaded just now. Left out of [queue]: still waited for while they are
     * fetched, they were put back on the list every second, and the other downloader fetched the
     * same tile at once, both writing its files; on Windows one move over the other failed
     * (AccessDeniedException on the temporary file).
     */
    private val fetching: MutableSet<Hires> = ConcurrentHashMap.newKeySet()

    /** 3D tiles whose download failed, not asked for again for a while; let go of once that is past ([want]). */
    private val hiresFailed = AskAgain<Hires> { FETCH_RETRY_MS }

    /**
     * 3D tiles over the size limit ([BlueMap.ReplyTooBig]): never asked for again this session (each
     * try downloads the limit's worth before failing), said once each, and no build waits for them.
     */
    private val tooBig: MutableSet<Hires> = ConcurrentHashMap.newKeySet()
    /** Wakes the downloaders when 3D tiles are asked for. */
    private val work = WorkBell<Hires>()
    @Volatile private var closed = false
    @Volatile private var centreX = 0.0
    @Volatile private var centreZ = 0.0
    private val warnings = FirstFew(LOGGED_FAILURES)

    /** Downloaded since joining, for the status line: 3D tiles and bytes. */
    val downloaded = AtomicInteger()
    val downloadedBytes = AtomicLong()

    /** BlueMap tiles whose picture changed under a build: started again when next drawn. */
    private val restart: MutableSet<TileStore.Key> = ConcurrentHashMap.newKeySet()

    /** BlueMap 3D tiles changed via live events: promoted to [restart] for overlapping active builds. */
    private val restartHires: MutableSet<Hires> = ConcurrentHashMap.newKeySet()

    init {
        tiles.pictureChanged = { key, size, before, after -> afterwards { changedUnder(key, size, before, after) } }
        // A map with no sea floor kept, nor being made: no old picture decoded for it. One that has
        // some kept is followed with the setting off too, so turning it on again draws no old floor.
        tiles.picturesWatched = ::keeps
        repeat(DOWNLOADERS) { n ->
            background("SkysMapExposer sea floor download ${n + 1}") { download() }
        }
    }

    /** How many 3D tiles are waiting to be downloaded, for the status line. */
    val waiting: Int get() = queued.size

    /**
     * [tile] of BlueMap map [map] is being drawn, with the block area [minX]..[maxX], [minZ]..[maxZ]
     * on screen around ([cameraX], [cameraZ]); [closeUp] when the sea floor is drawn at that zoom,
     * otherwise its 3D tiles are only downloaded ahead. Client thread.
     */
    fun want(
        tile: TileStore.Tile, map: String, cameraX: Double, cameraZ: Double, minX: Double, maxX: Double, minZ: Double, maxZ: Double,
        closeUp: Boolean = true,
    ) {
        if (closed || tile.state != TileStore.State.READY) return
        val now = System.currentTimeMillis()
        centreX = cameraX
        centreZ = cameraZ
        drainHiresRestarts()
        var build = builds[tile.key]
        val restarted = restart.remove(tile.key)
        // Zoomed in on a tile only downloaded ahead: started again, finding its 3D tiles on disk.
        if (build == null || build.tile !== tile || build.ahead && closeUp || restarted) {
            // Any new build drops the mark: one made zoomed out may download newer 3D tiles under it,
            // which a reuse would then never read, as they are no longer due.
            val reuse = finished.remove(tile) && closeUp && !restarted
            build = Build(tile, map, tile.key.x * tile.tileSize, tile.key.z * tile.tileSize, ahead = !closeUp, generation, reuse)
            builds[tile.key] = build
        }
        build.wantedAt = now
        build.view = doubleArrayOf(minX - MARGIN, minZ - MARGIN, maxX + MARGIN, maxZ + MARGIN)
        if (!build.started) {
            // A start that failed (BlueMap out of reach, the picture not read yet) is tried again a little later.
            if (now < build.retryAt) return
            build.started = true
            val starting = build
            worker.execute { start(starting) }
            return
        }
        // What has come in, drawn every little while; at once when the last of it is in.
        if (!build.composing && build.arrived.isNotEmpty() && (build.waiting.isEmpty() || now - build.composedAt > COMPOSE_MS)) {
            build.composing = true
            build.composedAt = now
            val composing = build
            worker.execute { compose(composing) }
        }
        // Tiles left out because they were off screen, now that the view has moved.
        if (build.waiting.isNotEmpty() && now - build.queuedAt > REQUEUE_MS) {
            build.queuedAt = now
            queue(build)
        }
        // Builds not drawn for a while let go of, with what they hold (a few MB each while part done):
        // made again from the 3D tiles on disk when next drawn. A finished one's floor stays on its tile
        // ([finished]), so that is not composed again, nor its textures made again, for nothing.
        if (now - prunedAt > PRUNE_EVERY_MS) {
            prunedAt = now
            val idle = builds.values.filter { now - it.wantedAt > IDLE_MS && it !== build }
            if (idle.isNotEmpty()) letGoOf(queued, idle.toHashSet())
            for (old in idle) {
                builds.remove(old.tile.key)
                if (!old.ahead && old.listed && !old.composing && old.waiting.isEmpty() && old.arrived.isEmpty() && old.generation == generation) {
                    finished.add(old.tile)
                }
            }
            // Failed 3D tiles past their wait: asked for again like any other, so nothing is kept of them.
            hiresFailed.forgetDue(now)
        }
    }

    /**
     * Deletes the sea floor kept on disk too ("Clear tile cache"), after [clear]. Blocking. The same
     * delete as the tile cache's, so a folder a new session wrote into meanwhile is kept, not a failure.
     */
    fun clearDisk() {
        TileCache.clear(folder)
    }

    /** Leaves BlueMap's flat picture everywhere again: the setting was switched off. Client thread. */
    fun clear() {
        synchronized(withFloor) {
            generation++
            for (tile in withFloor) tile.floor = null
            withFloor.clear()
        }
        finished.clear()
        builds.clear()
        queued.clear()
    }

    fun close() {
        closed = true
        worker.shutdownNow()
        work.close()
    }

    // ---- off the client thread from here on ----

    /** Finds the 3D tiles under water in the tile, takes the ones already on disk and asks for the rest. */
    private fun start(build: Build) {
        var done = false
        try {
            val source = source(build.map) ?: return
            val picture = tiles.picture(build.tile) ?: return
            val size = build.tile.tileSize
            val layout = source.layout
            val firstX = layout.tileX(build.originX)
            val lastX = layout.tileX(build.originX + size - 1)
            val firstZ = layout.tileZ(build.originZ)
            val lastZ = layout.tileZ(build.originZ + size - 1)
            var wet = false
            val onDisk = ArrayList<Hires>()
            for (hz in firstZ..lastZ) {
                for (hx in firstX..lastX) {
                    if (!looksWet(picture, size, build, layout, hx, hz)) continue
                    wet = true
                    val hires = Hires(build.map, hx, hz)
                    val kept = disk(hires)
                    if (kept.columns) onDisk.add(hires)
                    if (kept.due) build.waiting.add(hires)
                }
            }
            // What is on disk is shown meanwhile, even when it is due to be asked about; not read at all
            // when the tile has its whole floor already ([Build.reuse]) and nothing is due.
            if (!build.ahead && !(build.reuse && build.waiting.isEmpty())) {
                for (hires in onDisk) readColumns(hires)?.let { build.arrived.add(hires to it) }
            }
            // Nothing under water any more (the picture changed to land): nothing will be composed,
            // and the old sea floor would stay drawn over the new land.
            if (!wet && !build.ahead) build.tile.floor = null
            queue(build)
            build.listed = true
            done = true
        } catch (e: Exception) {
            warnings.warn("Sea floor: could not start on BlueMap tile {}: {}", build.tile.key, e.toString())
        } finally {
            // Not started: started again once it is next drawn, after a while, not left without its floor for good.
            if (!done) {
                build.retryAt = System.currentTimeMillis() + START_RETRY_MS
                build.started = false
            }
        }
    }

    /**
     * Whether any of the flat picture under 3D tile ([hx], [hz]) looks like water. The picture is
     * lit as Xaero lights it; water is flat, so dividing the light back out gives BlueMap's colour.
     */
    private fun looksWet(picture: IntArray, size: Int, build: Build, layout: BlueMap.HiresLayout, hx: Int, hz: Int): Boolean {
        val minX = maxOf(layout.blockX(hx) - build.originX, 0)
        val maxX = minOf(layout.blockX(hx + 1) - build.originX, size)
        val minZ = maxOf(layout.blockZ(hz) - build.originZ, 0)
        val maxZ = minOf(layout.blockZ(hz + 1) - build.originZ, size)
        for (z in minZ until maxZ) {
            for (x in minX until maxX) {
                val lit = picture[z * size + x]
                if (lit == 0) continue
                fun channel(shift: Int) = (((lit shr shift) and 0xFF) / FLAT_WATER_LIGHT).toInt().coerceIn(0, 255)
                val lab = BlockPalette.toLab((channel(16) shl 16) or (channel(8) shl 8) or channel(0))
                if (BlockPalette.isWater(lab.l, lab.a, lab.b, SEA_LEVEL, true)) return true
            }
        }
        return false
    }

    /** Puts the build's 3D tiles that are on screen on the download list. */
    private fun queue(build: Build) {
        var added = false
        val view = build.view
        val now = System.currentTimeMillis()
        for (hires in build.waiting) {
            if (hires in tooBig) {
                build.waiting.remove(hires)
                continue
            }
            if (hires in fetching || !onScreen(hires, view) || !hiresFailed.due(hires, now)) continue
            // In one step, so a downloader dropping it ([nearestWanted]) cannot drop this build with it.
            queued.compute(hires) { _, waiting -> (waiting ?: ConcurrentHashMap.newKeySet()).apply { add(build) } }
            added = true
        }
        if (added) work.ring()
    }

    /** Whether [build] is still drawn, with [hires] on its screen: not scrolled away from, nor the world map closed. */
    private fun stillWanted(hires: Hires, build: Build, now: Long): Boolean = now - build.wantedAt < STALE_MS && onScreen(hires, build.view)

    private fun onScreen(hires: Hires, view: DoubleArray): Boolean {
        val layout = sources[hires.map]?.layout ?: return false
        val minX = layout.blockX(hires.x)
        val minZ = layout.blockZ(hires.z)
        return minX + layout.tileSize > view[0] && minX < view[2] && minZ + layout.tileSize > view[1] && minZ < view[3]
    }

    /** One downloader: the queued 3D tile nearest the middle of the screen, again and again. */
    private fun download() {
        while (!closed) {
            val hires = work.next(::nearest) ?: return
            val waiting = queued.remove(hires) ?: continue
            val now = System.currentTimeMillis()
            if (waiting.none { stillWanted(hires, it, now) }) continue
            // Null: unchanged, or it could not be had this time; what is on disk stays.
            if (!fetching.add(hires)) continue
            var failed = false
            val columns = try {
                fetch(hires).also { hiresFailed.forget(hires) }
            } catch (e: Exception) {
                // Cancelled because BlueMap's connection was closed on purpose (`reload`, saved settings, leaving):
                // not a failure, so it neither warns nor uses up one of the few failures that are logged.
                val cancelled = generateSequence<Throwable>(e) { it.cause }.any { it is java.util.concurrent.CancellationException || it is BlueMap.Closed }
                val huge = generateSequence<Throwable>(e) { it.cause }.any { it is BlueMap.ReplyTooBig }
                if (huge) {
                    // Too big is too big every time: given up on for this session, said once for this tile.
                    if (tooBig.add(hires)) Log.warn("Sea floor: BlueMap 3D tile {} is over the size limit; no sea floor there", hires)
                } else if (!cancelled) {
                    warnings.warn("Sea floor: could not download BlueMap 3D tile {}: {}", hires, e.toString())
                }
                // Failed (BlueMap out of reach a moment): still waited for, and asked again after a while ([queue]).
                if (!cancelled && !huge) {
                    failed = true
                    hiresFailed.note(hires)
                }
                null
            }
            try {
                for (build in waiting) {
                    // In before it is no longer waited for, so a build never looks finished with it still to come.
                    if (columns != null && !build.ahead) build.arrived.add(hires to columns)
                    if (!failed) build.waiting.remove(hires)
                }
            } finally {
                // Only once no build waits for it: a request coming in between would queue it again.
                fetching.remove(hires)
            }
        }
    }

    private fun nearest(): Hires? {
        val cx = centreX
        val cz = centreZ
        val now = System.currentTimeMillis()
        return nearestWanted(queued, { hires, build -> stillWanted(hires, build, now) }) { hires ->
            val layout = sources[hires.map]?.layout ?: return@nearestWanted Double.MAX_VALUE
            val dx = layout.blockX(hires.x) + layout.tileSize / 2.0 - cx
            val dz = layout.blockZ(hires.z) + layout.tileSize / 2.0 - cz
            dx * dx + dz * dz
        }
    }

    /**
     * Downloads one 3D tile, or only asks whether it changed when the server gave something to ask
     * by, and keeps what the sea floor needs of it. Returns what is new ([NOTHING] when there is no
     * sea floor there now), or null when it is the same as what was kept.
     */
    private fun fetch(hires: Hires): FloorColumns? {
        val source = sources[hires.map] ?: return null
        // A change heard of while this is asked about is kept for the next time ([clearChanged]).
        return fetchNow(hires, source, System.currentTimeMillis())
    }

    /** Takes [hires]'s "changed" mark away, unless it was made after [askedAt], so newer than what came. */
    private fun clearChanged(hires: Hires, askedAt: Long) {
        val mark = fileOf(hires, CHANGED_SUFFIX)
        val madeAt = runCatching { Files.getLastModifiedTime(mark).toMillis() }.getOrNull() ?: return
        if (madeAt < askedAt) Files.deleteIfExists(mark)
    }

    /** Whether a change to [hires] is worth noting: it has something kept, or is being downloaded ([fetching]). */
    private fun follows(hires: Hires) =
        hires in fetching || Files.exists(fileOf(hires, DATA_SUFFIX)) || Files.exists(fileOf(hires, NONE_SUFFIX))

    private fun fetchNow(hires: Hires, source: Source, askedAt: Long): FloorColumns? {
        val data = fileOf(hires, DATA_SUFFIX)
        val tag = fileOf(hires, TAG_SUFFIX)
        val asked = if (Files.exists(data) && Files.exists(tag)) Files.readAllLines(tag) else emptyList()
        val reply = blueMap.fetchHires(
            hires.map, hires.x, hires.z, asked.getOrNull(0)?.ifEmpty { null }, asked.getOrNull(1)?.ifEmpty { null },
        )
        downloaded.incrementAndGet()
        val now = FileTime.fromMillis(System.currentTimeMillis())
        val columns = when (reply) {
            is BlueMap.TileReply.NotModified -> {
                Files.setLastModifiedTime(data, now)
                clearChanged(hires, askedAt)
                return null
            }
            is BlueMap.TileReply.Image -> {
                downloadedBytes.addAndGet(reply.bytes.size.toLong())
                FloorColumns.of(HiresTile.read(BlueMap.gunzipIfNeeded(reply.bytes, MAX_TILE_BYTES)), source.textures, source.layout.tileSize)
            }
            else -> NOTHING
        }
        var same: Boolean
        try {
            if (columns.count == 0) {
                same = !Files.exists(data) && Files.exists(fileOf(hires, NONE_SUFFIX))
                SafeFiles.write(fileOf(hires, NONE_SUFFIX), ByteArray(0))
                Files.deleteIfExists(data)
                Files.deleteIfExists(tag)
            } else {
                val encoded = columns.encode()
                same = Files.exists(data) && Files.readAllBytes(data).contentEquals(encoded)
                if (same) Files.setLastModifiedTime(data, now) else SafeFiles.write(data, encoded)
                val image = reply as BlueMap.TileReply.Image
                if (image.etag != null || image.lastModified != null) {
                    SafeFiles.write(tag, "${image.etag.orEmpty()}\n${image.lastModified.orEmpty()}\n".toByteArray(Charsets.UTF_8))
                } else {
                    Files.deleteIfExists(tag)
                }
                Files.deleteIfExists(fileOf(hires, NONE_SUFFIX))
            }
            clearChanged(hires, askedAt)
        } catch (e: IOException) {
            same = false
            warnings.warn("Sea floor: could not keep {} on disk: {}", hires, e.toString())
        }
        return if (same) null else if (columns.count == 0) NOTHING else columns
    }

    /** What is on disk for a 3D tile: whether it has columns to show, and whether to ask BlueMap about it. */
    private class Kept(val columns: Boolean, val due: Boolean)

    private fun disk(hires: Hires): Kept {
        val now = System.currentTimeMillis()
        val changed = Files.exists(fileOf(hires, CHANGED_SUFFIX))
        val data = fileOf(hires, DATA_SUFFIX)
        if (Files.exists(data)) {
            val age = now - Files.getLastModifiedTime(data).toMillis()
            val askable = Files.exists(fileOf(hires, TAG_SUFFIX))
            return Kept(true, changed || due(age, askable, TileStore.Schedule.spread(TileStore.Key(hires.map, 0, hires.x, hires.z))))
        }
        val none = fileOf(hires, NONE_SUFFIX)
        if (Files.exists(none)) return Kept(false, changed || now - Files.getLastModifiedTime(none).toMillis() >= KEEP_NONE_MS)
        return Kept(false, true)
    }

    /** The columns kept on disk for [hires], or null if there are none it can read. */
    private fun readColumns(hires: Hires): FloorColumns? {
        val data = fileOf(hires, DATA_SUFFIX)
        if (!Files.exists(data)) return null
        return try {
            FloorColumns.decode(Files.readAllBytes(data))
        } catch (e: Exception) {
            Files.deleteIfExists(data)
            null
        }
    }

    /** Whether anything of [map]'s sea floor is kept or being made; if not, the setting was never on here and there is nothing to follow, nor to ask BlueMap about. */
    private fun keeps(map: String): Boolean = sources[map] != null || Files.isDirectory(folder.resolve(BlueMap.folderName(map)))

    /**
     * BlueMap's picture of [key] changed from [before] to [after] (both [size] square): the 3D
     * tiles under the pixels that changed are to be downloaded again, and a build of it starts over.
     */
    private fun changedUnder(key: TileStore.Key, size: Int, before: IntArray, after: IntArray) {
        try {
            if (!keeps(key.map)) return
            val layout = (sources[key.map] ?: source(key.map))?.layout ?: return
            val changed = changedHires(layout, key.x * size, key.z * size, size, before, after)
            for ((hx, hz) in changed) {
                val hires = Hires(key.map, hx, hz)
                if (follows(hires)) SafeFiles.write(fileOf(hires, CHANGED_SUFFIX), ByteArray(0))
            }
            if (changed.isNotEmpty()) restart.add(key)
        } catch (e: Exception) {
            warnings.warn("Sea floor: could not follow a change to BlueMap tile {}: {}", key, e.toString())
        }
    }

    /** Marks a 3D tile stale when BlueMap reports an update directly for `lod 0`. */
    fun invalidateHires(map: String, x: Int, z: Int) {
        afterwards {
            try {
                if (!keeps(map)) return@afterwards
                val hires = Hires(map, x, z)
                if (follows(hires)) {
                    SafeFiles.write(fileOf(hires, CHANGED_SUFFIX), ByteArray(0))
                    restartHires.add(hires)
                }
            } catch (e: Exception) {
                warnings.warn("Sea floor: could not follow a change to BlueMap 3D tile {} ({}, {}): {}", map, x, z, e.toString())
            }
        }
    }

    /**
     * Runs [task] on [worker] unless closed. Called from other threads (TileStore's, BlueMap's live
     * events), so [close] can still shut the worker between the check and the hand-over: the task is
     * then dropped rather than thrown back at the caller.
     */
    private fun afterwards(task: () -> Unit) {
        if (closed) return
        try {
            worker.execute { task() }
        } catch (e: RejectedExecutionException) {
            // Closed meanwhile: nothing is wanted of it any more.
        }
    }

    private fun drainHiresRestarts() {
        if (restartHires.isEmpty()) return
        val iterator = restartHires.iterator()
        while (iterator.hasNext()) {
            val hires = iterator.next()
            val layout = sources[hires.map]?.layout
            if (layout != null) {
                val minX = layout.blockX(hires.x)
                val minZ = layout.blockZ(hires.z)
                val maxX = minX + layout.tileSize - 1
                val maxZ = minZ + layout.tileSize - 1
                for (build in builds.values) {
                    if (build.map != hires.map) continue
                    val size = build.tile.tileSize
                    if (maxX >= build.originX && minX < build.originX + size && maxZ >= build.originZ && minZ < build.originZ + size) {
                        restart.add(build.tile.key)
                    }
                }
            }
            iterator.remove()
        }
    }

    private fun fileOf(hires: Hires, suffix: String): Path =
        folder.resolve(BlueMap.folderName(hires.map)).resolve("${hires.x}_${hires.z}$suffix")

    private fun source(map: String): Source? {
        sources[map]?.let { return it }
        if (!sourceFailed.due(map)) return null
        return try {
            val (layout, textures) = FloorColumns.hiresOf(blueMap, map)
            Source(layout, textures).also { sources[map] = it }
        } catch (e: Exception) {
            sourceFailed.note(map)
            Log.warn("Sea floor: BlueMap map '{}' has no usable 3D tiles: {}", map, e.toString())
            null
        }
    }

    /** Lays what has come in over the tile, and draws the sea floor from all of it. */
    private fun compose(build: Build) {
        try {
            val size = build.tile.tileSize
            val bedTop = build.bedTop ?: ShortArray(size * size) { FloorColumns.NONE }.also { build.bedTop = it }
            val bedColour = build.bedColour ?: IntArray(size * size).also { build.bedColour = it }
            val waterTop = build.waterTop ?: ShortArray(size * size) { FloorColumns.NONE }.also { build.waterTop = it }
            val waterColour = build.waterColour ?: IntArray(size * size).also { build.waterColour = it }
            while (true) {
                val (hires, columns) = build.arrived.poll() ?: break
                val layout = sources[hires.map]?.layout ?: continue
                lay(
                    columns, layout.tileSize, layout.blockX(hires.x) - build.originX, layout.blockZ(hires.z) - build.originZ,
                    size, bedTop, bedColour, waterTop, waterColour,
                )
            }
            val floor = draw(size, bedTop, bedColour, waterTop, waterColour)
            // Switched off while this was drawn: left off. Checked and set under [clear]'s lock, so
            // the one never comes between the other.
            synchronized(withFloor) {
                if (build.generation != generation) return
                // The same floor as before: kept, or every texture of the tile would be made again for nothing.
                val old = build.tile.floor
                if (old == null || !old.contentEquals(floor)) build.tile.floor = floor
                withFloor.add(build.tile)
            }
            if (build.waiting.isEmpty() && build.arrived.isEmpty()) {
                build.bedTop = null
                build.bedColour = null
                build.waterTop = null
                build.waterColour = null
            }
        } catch (e: Exception) {
            warnings.warn("Sea floor: could not draw BlueMap tile {}: {}", build.tile.key, e.toString())
        } finally {
            build.composing = false
        }
    }

    companion object {
        /** Whether [dimensionId] has a roof over it: the game's word for the dimension you are in, else the Nether's. */
        fun hasCeiling(dimensionId: String): Boolean {
            val level = Minecraft.getInstance().level
            if (level != null && MapExposerClient.dimensionOf(level) == dimensionId) return level.dimensionType().hasCeiling()
            return dimensionId == Config.NETHER
        }

        /** Blocks a texture pixel, at most, for the sea floor to be drawn: the world map at a block a pixel or closer. Further out it is only downloaded ahead. */
        const val CLOSE_UP = 1

        private const val DOWNLOADERS = 2
        private const val COMPOSE_MS = 1500L
        private const val REQUEUE_MS = 1000L
        private const val STALE_MS = 10_000L
        /** A build not drawn for this long is let go of ([want]), looked for every [PRUNE_EVERY_MS]. */
        private const val IDLE_MS = 30_000L
        private const val PRUNE_EVERY_MS = 2_000L
        /** After a start or a download that failed, how long before it is tried again. */
        private const val START_RETRY_MS = 30_000L
        private const val FETCH_RETRY_MS = 30_000L
        private const val SOURCE_RETRY_MS = 10 * 60_000L
        /** How long "no sea floor here" is believed before BlueMap is asked again. */
        private const val KEEP_NONE_MS = 24L * 60 * 60 * 1000
        private const val LOGGED_FAILURES = 5
        private const val MAX_TILE_BYTES = 32 * 1024 * 1024
        private const val DATA_SUFFIX = ".floor"
        private const val NONE_SUFFIX = ".none"
        /** What BlueMap's server said to ask about the tile by: its ETag, then its Last-Modified. */
        private const val TAG_SUFFIX = ".tag"
        /** BlueMap's flat picture changed over the tile: it is downloaded again. */
        private const val CHANGED_SUFFIX = ".changed"

        /**
         * Whether a 3D tile kept for [ageMs] is due to be asked about: every [Config.tileCheckMinutes]
         * where the server can say "not modified" ([askable]); otherwise downloaded whole every
         * [Config.fullDownloadHours], each tile up to half as long again later by its [spread], and
         * never when that is off.
         */
        fun due(ageMs: Long, askable: Boolean, spread: Double): Boolean =
            if (askable) TileStore.Schedule.checkDue(ageMs) else TileStore.Schedule.downloadDue(ageMs, spread)

        /**
         * The 3D tiles of [layout] under the pixels that differ between [before] and [after], two
         * pictures of the [size]-square tile at block ([originX], [originZ]).
         */
        fun changedHires(layout: BlueMap.HiresLayout, originX: Int, originZ: Int, size: Int, before: IntArray, after: IntArray): Set<Pair<Int, Int>> {
            val out = LinkedHashSet<Pair<Int, Int>>()
            for (z in 0 until size) {
                for (x in 0 until size) {
                    val i = z * size + x
                    if (before[i] == after[i]) continue
                    out.add(layout.tileX(originX + x) to layout.tileZ(originZ + z))
                }
            }
            return out
        }

        /** Blocks around the screen's edge also fetched, so scrolling a little finds them there. */
        private const val MARGIN = 32.0

        private const val SEA_LEVEL = 62

        /** The light Xaero gives flat ground at the sea's surface: what the picture's water was lit by. */
        private val FLAT_WATER_LIGHT = TilePixels.xaeroLight(SEA_LEVEL, SEA_LEVEL, SEA_LEVEL)

        /**
         * Takes the builds [gone] off the download list [queued], and the 3D tiles none is left waiting
         * for. The list is gone through once for all of them: once for each froze the game for seconds,
         * with hundreds let go of after zooming out. One asked for again meanwhile is back on the list
         * the next time its tile is drawn ([queue]).
         */
        internal fun <T, B> letGoOf(queued: MutableMap<T, MutableSet<B>>, gone: Set<B>) {
            queued.values.removeIf { waiting ->
                waiting.removeIf { it in gone }
                waiting.isEmpty()
            }
        }

        /**
         * The 3D tile of the download list [queued] at the least [distance] that one of its builds [wanted]
         * still. Those none does go off the list on the way (they are put on it again when back on screen):
         * one gone for each search, the whole list was searched over and over for tiles long off screen.
         */
        internal fun <T : Any, B> nearestWanted(queued: ConcurrentHashMap<T, MutableSet<B>>, wanted: (T, B) -> Boolean, distance: (T) -> Double): T? {
            var best: T? = null
            var bestDistance = Double.MAX_VALUE
            for ((hires, builds) in queued) {
                if (builds.none { wanted(hires, it) }) {
                    queued.computeIfPresent(hires) { _, now -> if (now.none { wanted(hires, it) }) null else now }
                    continue
                }
                val away = distance(hires)
                if (away < bestDistance) { best = hires; bestDistance = away }
            }
            return best
        }

        /** Nothing there: no 3D tile, or no water over a bed in it. */
        private val NOTHING = FloorColumns(0)

        /**
         * Lays [columns], of a 3D tile [side] blocks wide, over [size]-square tile data from pixel ([left], [top]) on. Where it has
         * no sea floor there is none any more, whatever an older copy of it had there: BlueMap's flat picture again.
         */
        internal fun lay(
            columns: FloorColumns, side: Int, left: Int, top: Int, size: Int,
            bedTop: ShortArray, bedColour: IntArray, waterTop: ShortArray, waterColour: IntArray,
        ) {
            for (z in maxOf(0, -top) until minOf(side, size - top)) for (x in maxOf(0, -left) until minOf(side, size - left)) {
                val into = (top + z) * size + left + x
                val from = z * columns.size + x
                if (columns.size == 0 || !columns.has(from)) {
                    bedTop[into] = FloorColumns.NONE
                    waterTop[into] = FloorColumns.NONE
                    continue
                }
                bedTop[into] = columns.bedTop[from]
                bedColour[into] = columns.bedColour[from]
                waterTop[into] = columns.waterTop[from]
                waterColour[into] = columns.waterColour[from]
            }
        }

        /** The sea floor over [size]-square tile data: Xaero's water where there is any, 0 elsewhere. */
        fun draw(size: Int, bedTop: ShortArray, bedColour: IntArray, waterTop: ShortArray, waterColour: IntArray): IntArray {
            val out = IntArray(size * size)
            for (z in 0 until size) {
                for (x in 0 until size) {
                    val i = z * size + x
                    if (bedTop[i] == FloorColumns.NONE || waterTop[i] == FloorColumns.NONE) continue
                    val bedY = bedTop[i] - 1
                    // Off the tile, or no sea floor there: level with this one, as BlueMap's picture does.
                    fun yAt(j: Int, ok: Boolean) = if (ok && bedTop[j] != FloorColumns.NONE) bedTop[j] - 1 else bedY
                    val north = yAt(i - size, z > 0)
                    val northWest = yAt(i - size - 1, z > 0 && x > 0)
                    out[i] = FloorColumns.xaeroWater(waterColour[i], bedColour[i], waterTop[i] - bedTop[i], bedY, north, northWest)
                }
            }
            return out
        }
    }
}
