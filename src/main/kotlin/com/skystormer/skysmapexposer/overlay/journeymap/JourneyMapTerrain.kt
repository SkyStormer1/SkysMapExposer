package com.skystormer.skysmapexposer.overlay.journeymap

import com.skystormer.skysmapexposer.terrain.CopySync
import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.journeymap.JourneyMapMapMenus
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.overlay.CoverDates
import com.skystormer.skysmapexposer.overlay.RegionAges
import com.skystormer.skysmapexposer.PictureUploads
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.packXZ
import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.FrameBudget
import com.skystormer.skysmapexposer.tiles.FramePacer
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.overlay.TerrainTarget
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.tiles.TileIndex
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.tiles.TileStore
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.REGION
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.common.Context
import journeymap.client.model.map.MapType
import journeymap.client.model.region.RegionImageSet
import net.minecraft.client.Minecraft
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrainPlan.Made
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrainPlan.Sources
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrainPlan.Job
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.Executors

/**
 * BlueMap's terrain on JourneyMap's full-screen map and minimap: pictures over squares of the
 * world, showing BlueMap only where it is needed and see-through everywhere else, so JourneyMap's
 * own map shows through wherever it is good.
 *
 * BlueMap is shown where it has something and JourneyMap is showing nothing just then, or your map
 * there is out of date by the same rule as on Xaero's map ([com.skystormer.skysmapexposer.overlay.TerrainRules]):
 * dated before the dimension's [Config.Server.coverBefore], or longer ago than [Config.staleDays]
 * with BlueMap's picture newer; dated by your visits, else by its region's picture in the map shown
 * (the day map, or that cave slice's), as Xaero's map dates by the layer it shows.
 *
 * "Showing nothing" is read from the region pictures JourneyMap holds in memory, the very ones it
 * draws ([JourneyMapFiles.heldRegions]): a region it has not loaded yet is a gap on its map, and BlueMap fills
 * it until JourneyMap has loaded it, as Xaero's map never shows a gap while it loads. Nothing is
 * asked of JourneyMap's one task thread, which it needs for loading its own map.
 *
 * Built to keep up with Xaero's map however far out you zoom, and never to show a gap while zooming:
 *  - A picture covers more of the world the further out you are ([groupFor]): one JourneyMap region
 *    close up, up to 32 by 32 regions far out, so there are tens of pictures on screen, each a few
 *    hundred pixels across.
 *  - The client thread only gathers what a square is made from; which pixels show BlueMap is worked
 *    out with the picture, on threads of their own.
 *  - Zoomed out, BlueMap's coarsest tile is asked where its finest ones have anything before they
 *    are ([TileIndex]), and tiles are not checked with the server, as on Xaero's map.
 *  - Pictures fill in nearest first; a tile still on its way is stood in for by the coarsest one,
 *    blurry, where JourneyMap shows nothing.
 *  - A picture zoomed or panned away from is kept aside, off the map, and goes straight back up when
 *    wanted again; once all on screen is up, the next zoom out is built ahead, kept aside too, over
 *    twice the room. So zooming out shows it at once, as Xaero's map has its tiles ready at every
 *    size, and zooming in shows the coarser pictures until the sharper ones are up.
 *
 * Pictures come from the tiles [TileStore] keeps on disk. Kept here: the pictures on screen, within
 * the texture budget ([Config.textureBudgetMb]); those kept aside or built ahead, off the map, up to
 * half of it, the longest unwanted let go first; by region, what JourneyMap was showing and when
 * you last saw each chunk ([mapped], [seen]), read again as they go out of date; and the dates of
 * its region pictures, listed off the client thread ([regionAges]). All of it is
 * let go once you leave. Pictures of the last zoom stay up until the new ones over them are ready,
 * so zooming never blanks the map.
 */
internal object JourneyMapTerrain {

    /** [group] by [group] JourneyMap regions starting at region (`x * group`, `z * group`), on the full-screen map or the minimap. */
    internal data class Square(val dimension: String, val x: Int, val z: Int, val group: Int, val ui: Context.UI) {
        val span: Int get() = REGION * group
        val westX: Int get() = x * span
        val northZ: Int get() = z * span

        fun overlaps(other: Square): Boolean =
            westX < other.westX + other.span && other.westX < westX + span &&
                northZ < other.northZ + other.span && other.northZ < northZ + other.span
    }

    /** A square on screen: its picture if it has one, and when and from what it was last decided. */
    private class State {
        var picture: JourneyMapRegionPicture? = null
        var made: Made? = null
        var fingerprint = 0L
        var scale = 0
        var checkedAt = 0L
        var decidedAt = 0L
        var refreshBefore = 0L
        var preferBlueMap = false
        var complete = false
        /** The tiles still on their way under a gap in JourneyMap's map: each one's corner, x and z ([loadingOn]). */
        var loading = NO_TILES
        /** Built or kept off the map: a square of the next zoom out made ahead, or one zoomed away from. */
        var hidden = false
        /** When it was last on screen (or built ahead), for letting the oldest kept ones go. */
        var lastWanted = 0L
    }

    private val squares = HashMap<Square, State>()

    /** Squares whose picture is being worked out. */
    private val building = HashMap<Square, Job>()

    /**
     * The pictures up on each map, by dimension: kept as they go up and come down ([unhide], [hide],
     * [remove]), so drawing them every frame ([pictures]) never looks through every square.
     */
    private val shown = java.util.EnumMap<Context.UI, HashMap<String, LinkedHashSet<JourneyMapRegionPicture>>>(Context.UI::class.java)

    /** Pictures are worked out and built here rather than on the session's workers, so they never wait behind tile downloads. */
    private val builder = Executors.newFixedThreadPool((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4), daemonThreads("SkysMapExposer JourneyMap terrain", Thread.NORM_PRIORITY - 1))

    /** One map of JourneyMap's: a dimension's day map, or one of its cave slices. */
    private data class Folder(val dimension: String, val type: Context.MapType, val slice: Int?)

    /** A JourneyMap region of one of its maps. */
    private data class Region(val folder: Folder, val x: Int, val z: Int)

    /** What JourneyMap was showing of a region, by chunk, when last read at [at]; [stamp]: its picture then. */
    private class Mapped(val chunks: BitSet, val at: Long, val stamp: Long)

    private val mapped = HashMap<Region, Mapped>()

    /** When you were last seen in each chunk of a region (by chunk, z by x), read at [at]: the date rules run off the client thread from this. */
    private class Seen(val minutes: IntArray, val at: Long)

    private val seen = HashMap<Region, Seen>()

    /** When JourneyMap last wrote each region picture of the maps shown, listed off the client thread as on Xaero's map. */
    private var regionAges = RegionAges(builder, JourneyMapFiles.REGION_NAMES)

    /** Bumped on leaving, so a picture meant for the last world is thrown away when it arrives. */
    private var generation = 0

    private val lastActive = HashMap<Context.UI, Long>()

    /** Client thread, every tick. */
    fun tick(api: IClientAPI, session: Session?) {
        tickFor(api, session, Context.UI.Fullscreen)
        tickFor(api, session, Context.UI.Minimap)
        // Tiles neither map has drawn for a while are let go, as on Xaero's map.
        session?.tiles?.trim(budget())
    }

    private fun tickFor(api: IClientAPI, session: Session?, ui: Context.UI) {
        val fullscreen = ui == Context.UI.Fullscreen
        fun say(text: String) { if (fullscreen) note = text else minimapNote = text }
        val now = System.currentTimeMillis()
        val state = api.getUIState(ui)
        val off = TerrainTarget.offReason(session) ?: when {
            state == null -> Ui.text("skysmapexposer.jm.not_said_what_shows")
            !state.active -> if (fullscreen) Ui.text("skysmapexposer.jm.full_screen_map_closed") else Ui.text("skysmapexposer.jm.minimap_hidden")
            state.mapType != Context.MapType.Day && state.mapType != Context.MapType.Underground -> Ui.text("skysmapexposer.jm.bluemap_shows_on_journeymaps")
            else -> null
        }
        say(off ?: "")
        if (off != null || session == null || state == null) {
            // Kept while the map is only closed for a moment, and let go once it has stayed closed;
            // switched off, no BlueMap, or another kind of map: gone at once, as on Xaero's map.
            val closedOnly = session != null && Config.enabled && state != null && !state.active
            if (squares.keys.any { it.ui == ui } && (!closedOnly || now - (lastActive[ui] ?: 0L) > KEEP_CLOSED_MS)) clear(ui)
            return
        }
        lastActive[ui] = now
        // Only on the layer BlueMap's picture belongs in, as on Xaero's map: the surface (JourneyMap's
        // day map), or in the Nether whichever of the roof or the inside BlueMap's map shows.
        val target = TerrainTarget.of(session, JourneyMapDimension.of(state), JourneyMapAdapter.layerOf(state)) { say(it); clear(ui) }
            ?: return
        val dimension = target.dimensionId
        val map = target.mapId
        val layout = target.layout
        // What is on screen, worked out here: JourneyMap's own account of it lags a moved full-screen
        // map and is never kept up to date for the minimap.
        val area = JourneyMapMapMenus.areaOf(ui, state)
            ?: return say(if (fullscreen) Ui.text("skysmapexposer.jm.not_said_what_on_screen") else Ui.text("skysmapexposer.jm.waiting_for_minimap_draw"))
        val (minX, minZ, maxX, maxZ) = area

        // The tile's own size for this zoom, as on Xaero's map ([TilePixels.factorsFor]); coarser
        // only while the pictures on screen would not fit the budget.
        val factors = TilePixels.factorsFor(layout.tileSize)
        val pixelsPerBlock = if (fullscreen) JourneyMapMapMenus.pixelsPerBlock(state) else state.blockSize
        val blocksPerPixel = if (pixelsPerBlock > 0) 1 / pixelsPerBlock else 1.0
        var step = factors.indexOfLast { it <= blocksPerPixel.coerceAtLeast(1.0) }.coerceAtLeast(0)
        fun bytesAt(scale: Int): Long {
            val span = REGION * groupFor(scale)
            return Squares(area, span).count * pictureBytes(span, scale)
        }
        while (step < factors.lastIndex && bytesAt(factors[step]) > budget()) step++
        val scale = factors[step]
        val group = groupFor(scale)
        val span = REGION * group

        val centreX = (minX + maxX) / 2
        val centreZ = (minZ + maxZ) / 2
        val wanted = Squares(area, span).nearestFirst().take(MAX_SQUARES).map { (x, z) -> Square(dimension, x, z, group, ui) }
        val wantedSet = wanted.toHashSet()

        // Off screen: kept aside, or gone. A picture of another zoom stays up until every new one over it is.
        for ((square, held) in squares.entries.filter { (it, held) -> it.ui == ui && it !in wantedSet && !held.hidden }) {
            val onScreen = square.dimension == dimension && square.westX < maxX && square.westX + square.span > minX &&
                square.northZ < maxZ && square.northZ + square.span > minZ
            val replaced = !onScreen || square.group == group || held.picture == null ||
                wanted.none { it.overlaps(square) && squares[it]?.let { new -> new.made == null } ?: true }
            if (replaced) keepAside(square, held, dimension)
        }
        // Back on screen: a kept picture goes straight back up, as Xaero's tiles do, and is checked as usual.
        for (square in wanted) {
            val held = squares[square] ?: continue
            held.lastWanted = now
            if (!held.hidden) continue
            held.hidden = false
            held.picture?.let { unhide(square, it) }
        }
        if (fullscreen) letGoOfKept()

        // What JourneyMap holds of this map just now, by region: what it is drawing.
        val folder = Folder(dimension, state.mapType, if (state.mapType == Context.MapType.Underground) state.chunkY else null)
        val dimensionFolder = JourneyMapFiles.dimensionFolder(dimension) ?: return say(Ui.text("skysmapexposer.jm.journeymaps_map_folder_not"))
        val holding = JourneyMapFiles.heldRegions(dimensionFolder)

        // Around you JourneyMap is mapping as you go.
        val player = Minecraft.getInstance().player
        val near = player != null && MapExposerClient.dimensionOf(player.level()) == dimension
        val playerRegionX = player?.let { Math.floorDiv(it.blockX, REGION) } ?: 0
        val playerRegionZ = player?.let { Math.floorDiv(it.blockZ, REGION) } ?: 0
        fun isNear(regionX: Int, regionZ: Int) = near && Math.abs(regionX - playerRegionX) <= 1 && Math.abs(regionZ - playerRegionZ) <= 1
        // Whether any region of the square [isNear]: its regions and the three by three around you overlap.
        fun isNearSquare(square: Square): Boolean {
            val firstX = square.x * square.group
            val firstZ = square.z * square.group
            return near && firstX <= playerRegionX + 1 && firstX + square.group - 1 >= playerRegionX - 1 &&
                firstZ <= playerRegionZ + 1 && firstZ + square.group - 1 >= playerRegionZ - 1
        }

        val refresh = session.tiles.visibleRefresh(fullscreen, map) {
            layout.tilesUnder(minX, maxX) to layout.tilesUnder(minZ, maxZ)
        }
        val pass = Pass(session, map, layout, scale, holding, mapTypeOf(folder), JourneyMapFiles.mapFolder(dimensionFolder, folder.slice),
            target.wantsSeaFloor, now, ::isNear, minX, maxX, minZ, maxZ, centreX, centreZ, refresh, Config.preferBlueMapTerrain)

        // Nearest first, within a slice of each tick, as Xaero spreads its masks over frames; the
        // minimap, up all through play, gets the smaller slice, as Xaero's does.
        val slice = if (fullscreen) FrameBudget.WORLD_MAP_SLICE_NS else FrameBudget.MINIMAP_SLICE_NS
        val started = System.nanoTime()
        var waiting = 0
        for (square in wanted) {
            val held = squares[square]
            if (square in building) { waiting++; continue }
            val nearYou = isNearSquare(square)
            val due = held == null || held.scale != scale || held.refreshBefore != (refresh?.before ?: 0L) ||
                held.preferBlueMap != pass.preferBlueMap ||
                (!held.complete && now - held.checkedAt > INCOMPLETE_MS) ||
                now - held.checkedAt > (if (nearYou) RECHECK_MS else HELD_RECHECK_MS) ||
                now - held.decidedAt > (if (nearYou) RECHECK_MS else FAR_RECHECK_MS)
            if (!due) {
                if (!held.complete) waiting++
                continue
            }
            if (System.nanoTime() - started > slice) { waiting++; continue }
            decide(square, held ?: State().also { squares[square] = it }, pass, folder, nearYou)
            if (squares[square]?.complete != true) waiting++
        }
        say(if (waiting > 0) Ui.plural("skysmapexposer.jm.filling_in_squares", wanted.size, waiting) else "")
        // Once everything on screen is up: the next zoom out, over twice the room, built ahead and kept
        // aside, so zooming out shows it at once rather than filling in from the middle.
        if (fullscreen && waiting == 0 && building.isEmpty()) {
            buildAhead(pass, dimension, folder, factors, step, blocksPerPixel, started)
        }
        if (mapped.size > MAX_REMEMBERED) mapped.entries.removeIf { now - it.value.at > FORGET_MS }
        if (seen.size > MAX_REMEMBERED) seen.entries.removeIf { now - it.value.at > FORGET_MS }
    }

    /** What every square on screen this tick is decided against; [regionFolder]: the folder of the map shown. */
    private data class Pass(
        val session: Session, val map: String, val layout: BlueMap.MapLayout, val scale: Int,
        val holding: Map<Long, RegionImageSet>, val mapType: MapType?, val regionFolder: Path, val seaFloor: Boolean, val now: Long,
        val isNear: (Int, Int) -> Boolean,
        val minX: Double, val maxX: Double, val minZ: Double, val maxZ: Double, val centreX: Double, val centreZ: Double,
        val refresh: TileStore.VisibleRefresh?, val preferBlueMap: Boolean,
    ) {
        /** Over many tiles, BlueMap's index says which have anything before any is asked for ([TileIndex]). */
        val useIndex = TileIndex.worthReading(layout, layout.tilesUnder(minX, maxX).count().toLong() * layout.tilesUnder(minZ, maxZ).count())
        val index by lazy { TileIndex.Reader(session.tiles, layout, map, refresh) }
    }

    /**
     * Gathers what [square]'s picture is made from and, if any of it changed since it was last
     * decided (or the date rules are due again), hands it to a builder.
     */
    private fun decide(square: Square, held: State, pass: Pass, folder: Folder, nearYou: Boolean) {
        val session = pass.session
        val layout = pass.layout
        val size = layout.tileSize
        val scale = pass.scale
        val now = pass.now
        held.checkedAt = now
        held.refreshBefore = pass.refresh?.before ?: 0L
        held.preferBlueMap = pass.preferBlueMap
        var complete = true
        val coming = ArrayList<Pair<Int, Int>>()
        var fingerprint = scale.toLong()
        fun mix(value: Long) { fingerprint = fingerprint * 1_000_003L + value }
        mix(if (pass.preferBlueMap) 1 else 0)
        // A season date changed ([Session.settingsChanged]): decided again at once, not on the next recheck.
        mix(CoverDates.coverBefore(session, square.dimension).toLong())

        // The tiles.
        val firstX = Math.floorDiv(square.westX, size)
        val firstZ = Math.floorDiv(square.northZ, size)
        val across = Math.floorDiv(square.westX + square.span - 1, size) - firstX + 1
        val down = Math.floorDiv(square.northZ + square.span - 1, size) - firstZ + 1
        val tiles = arrayOfNulls<TileStore.Tile>(across * down)
        val standIn = BooleanArray(across * down)
        for (z in 0 until down) for (x in 0 until across) {
            val tileX = firstX + x
            val tileZ = firstZ + z
            if (pass.useIndex) {
                when (pass.index.says(tileX, tileZ)) {
                    null -> { complete = false; continue }
                    false -> {
                        val coarseKey = TileIndex.coarsestKey(layout, pass.map, tileX, tileZ)
                        if (session.tiles.isRevalidating(coarseKey, pass.refresh?.cutoff(coarseKey, layout.coarsestRatio) ?: 0)) complete = false
                        continue
                    }
                    true -> {}
                }
            }
            val key = TileStore.Key(pass.map, 1, tileX, tileZ)
            val cutoff = pass.refresh?.cutoff(key) ?: 0
            val tile = session.tiles.finest(key, size, scale, cutoff)
            if (session.tiles.isRevalidating(key, cutoff)) complete = false
            val slot = z * across + x
            when (tile.state) {
                TileStore.State.READY -> {
                    tiles[slot] = tile
                    if (pass.seaFloor) {
                        session.seaFloor.want(tile, pass.map, pass.centreX, pass.centreZ, pass.minX, pass.maxX, pass.minZ, pass.maxZ,
                            closeUp = scale <= SeaFloor.CLOSE_UP)
                    }
                }
                TileStore.State.LOADING -> {
                    complete = false
                    coming += tileX * size to tileZ * size
                    if (layout.lodCount > 1) {
                        val index = TileIndex.over(session, layout, pass.map, tileX, tileZ, pass.refresh)
                        if (index.state == TileStore.State.READY) {
                            tiles[slot] = index
                            standIn[slot] = true
                        }
                    }
                }
                TileStore.State.EMPTY, TileStore.State.FAILED -> {}
            }
        }
        val sources = Sources(firstX, firstZ, across, down, tiles, standIn)
        sources.versions.forEach(::mix)

        // What JourneyMap shows, region by region, and your visits where it shows anything. Ground you
        // have not seen is dated by its region's picture in the map shown, as on Xaero's map; not at
        // all while that folder is still being listed ([TerrainRules.wanted]).
        val group = square.group
        val regions = Array(group * group) { NOTHING }
        val seens = arrayOfNulls<IntArray>(group * group)
        val regionsKnown = regionAges.isKnown(pass.regionFolder)
        mix(if (regionsKnown) 1 else 0)
        val regionMinutes = if (regionsKnown) IntArray(group * group) else null
        for (z in 0 until group) for (x in 0 until group) {
            val regionX = square.x * group + x
            val regionZ = square.z * group + z
            val region = Region(folder, regionX, regionZ)
            val near = pass.isNear(regionX, regionZ)
            val chunks = mappedIn(region, pass, near)
            regions[z * group + x] = chunks
            mix(System.identityHashCode(chunks).toLong())
            if (!chunks.isEmpty) {
                seens[z * group + x] = seenIn(region, pass, near).minutes
                regionMinutes?.set(z * group + x, regionAges.minuteOf(pass.regionFolder, regionX, regionZ))
            }
        }

        // Only where JourneyMap has nothing, as on Xaero's map: over what you have explored nothing seems to be missing.
        held.loading = if (coming.isEmpty()) NO_TILES else coming.filter { (x, z) ->
            CopySync.chunksOver(maxOf(x, square.westX)..minOf(x + size, square.westX + square.span) - 1, maxOf(z, square.northZ)..minOf(z + size, square.northZ + square.span) - 1).any {
                val at = ((it.z() shr 5) - square.z * group) * group + (it.x() shr 5) - square.x * group
                !regions[at].get(InRegion.index(it.x(), it.z()))
            }
        }.flatMap { (x, z) -> listOf(x, z) }.toIntArray()

        // Nothing changed since it was last decided, and not due for the date rules: it stands.
        val timeDue = now - held.decidedAt > (if (nearYou) RECHECK_MS else FAR_RECHECK_MS)
        held.complete = complete
        if (held.made != null && held.scale == scale && held.fingerprint == fingerprint && !timeDue) return
        held.fingerprint = fingerprint
        held.scale = scale
        held.decidedAt = now

        val job = Job(
            square, sources, size, scale, regions, seens, regionMinutes, CoverDates.of(session, square.dimension),
            pass.preferBlueMap, held.made.takeIf { held.picture != null }, generation,
        )
        building[square] = job
        try {
            builder.execute { build(session, job) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            building.remove(square)
        }
    }

    /**
     * What JourneyMap is showing of [region], by chunk: read from the picture it holds, again
     * whenever that picture changes (and around you every [RECHECK_MS], where it maps); nothing
     * where it holds no picture, which is a gap on its map.
     */
    private fun mappedIn(region: Region, pass: Pass, near: Boolean): BitSet {
        val set = pass.holding[packXZ(region.x, region.z)]
        val holder = try {
            pass.mapType?.let { set?.getExistingHolder(it) }
        } catch (e: LinkageError) {
            null
        }
        if (holder == null) {
            mapped.remove(region)
            return NOTHING
        }
        val known = mapped[region]
        val image = holder.image ?: return NOTHING
        val stamp = holder.imageTimestamp * 31 + System.identityHashCode(image)
        if (known != null && known.stamp == stamp && !(near && pass.now - known.at > RECHECK_MS)) return known.chunks
        val chunks = BitSet(CHUNKS * CHUNKS)
        val width = image.width
        val height = image.height
        if (width >= CHUNKS && height >= CHUNKS) {
            // A chunk counts as shown if the middle of it is not see-through.
            for (chunkZ in 0 until CHUNKS) for (chunkX in 0 until CHUNKS) {
                val x = (chunkX * width + width / 2) / CHUNKS
                val y = (chunkZ * height + height / 2) / CHUNKS
                if (image.getPixel(x, y) ushr 24 != 0) chunks.set(chunkZ * CHUNKS + chunkX)
            }
        }
        // The same picture as before: the same set, so the square's fingerprint stands.
        val result = if (known != null && known.chunks == chunks) known.chunks else if (chunks.isEmpty) NOTHING else chunks
        mapped[region] = Mapped(result, pass.now, stamp)
        return result
    }

    /** When you last saw each chunk of [region], read again every [FAR_RECHECK_MS] (around you, [RECHECK_MS]). */
    private fun seenIn(region: Region, pass: Pass, near: Boolean): Seen {
        val known = seen[region]
        if (known != null && pass.now - known.at < (if (near) RECHECK_MS else FAR_RECHECK_MS)) return known
        val minutes = IntArray(CHUNKS * CHUNKS)
        for (chunkZ in 0 until CHUNKS) for (chunkX in 0 until CHUNKS) {
            minutes[chunkZ * CHUNKS + chunkX] = pass.session.visits.lastSeen(region.folder.dimension, region.x * CHUNKS + chunkX, region.z * CHUNKS + chunkZ)
        }
        return Seen(minutes, pass.now).also { seen[region] = it }
    }

    /** JourneyMap's own name for [folder]'s map, to find its pictures by; null if this JourneyMap has none. */
    private fun mapTypeOf(folder: Folder): MapType? = try {
        val key = levelKey(folder.dimension)
        if (folder.type == Context.MapType.Underground) MapType.underground(folder.slice ?: 0, key) else MapType.day(key)
    } catch (e: LinkageError) {
        null
    }

    /**
     * Region ([regionX], [regionZ]) of [dimension] was just written into ([JourneyMapRegionJob]): its
     * squares are decided again at once.
     */
    fun changed(dimension: String, regionX: Int, regionZ: Int) {
        mapped.keys.removeIf { it.folder.dimension == dimension && it.x == regionX && it.z == regionZ }
        squares.forEach { (square, held) ->
            if (square.dimension == dimension && regionX in square.x * square.group until (square.x + 1) * square.group &&
                regionZ in square.z * square.group until (square.z + 1) * square.group) {
                held.checkedAt = 0L
                held.decidedAt = 0L
            }
        }
    }

    /**
     * A square no longer on screen: on the full-screen map its picture is kept aside, off the map, to
     * go straight back up if it is wanted again (zooming back, panning back); anything else is let go.
     */
    private fun keepAside(square: Square, held: State, dimension: String) {
        val picture = held.picture
        if (square.ui != Context.UI.Fullscreen || square.dimension != dimension || picture == null) return forget(square)
        // A picture being made again is cancelled: what was decided for it is forgotten too, or coming
        // back it would look decided already and the old picture would stay up until rechecked.
        if (building.remove(square) != null) held.fingerprint = 0L
        hide(square, picture)
        held.hidden = true
    }

    /** Puts [square]'s [picture] on the map, and among those [pictures] draws. */
    private fun unhide(square: Square, picture: JourneyMapRegionPicture) {
        picture.unhide()
        shown.getOrPut(square.ui) { HashMap() }.getOrPut(square.dimension) { LinkedHashSet() }.add(picture)
    }

    /** Takes [square]'s [picture] off the map, keeping its texture. */
    private fun hide(square: Square, picture: JourneyMapRegionPicture) {
        picture.hide()
        shown[square.ui]?.get(square.dimension)?.remove(picture)
    }

    /** Takes [square]'s [picture] off the map and frees it. */
    private fun remove(square: Square, picture: JourneyMapRegionPicture) {
        picture.remove()
        shown[square.ui]?.get(square.dimension)?.remove(picture)
    }

    /** Kept-aside pictures beyond half the texture budget are let go, those wanted longest ago first. */
    private fun letGoOfKept() {
        val kept = squares.entries.filter { (square, held) -> held.hidden && square.ui == Context.UI.Fullscreen }
        var bytes = kept.sumOf { (_, held) -> held.picture?.let { it.side.toLong() * it.side * 4 } ?: 0L }
        if (bytes <= budget() / 2) return
        for ((square, held) in kept.sortedBy { it.value.lastWanted }) {
            if (bytes <= budget() / 2) break
            bytes -= held.picture?.let { it.side.toLong() * it.side * 4 } ?: 0L
            forget(square)
        }
    }

    /**
     * The squares of the next zoom out, around what is on screen and twice as wide, worked out and
     * built off the map, nearest first within what is left of this tick's slice; skipped if they would
     * not fit half the texture budget.
     */
    private fun buildAhead(onScreen: Pass, dimension: String, folder: Folder, factors: List<Int>, step: Int, blocksPerPixel: Double, started: Long) {
        val aheadStep = factors.indexOfLast { it <= (blocksPerPixel * 2).coerceAtLeast(1.0) }
        if (aheadStep <= step) return
        val scale = factors[aheadStep]
        val group = groupFor(scale)
        val span = REGION * group
        val width = onScreen.maxX - onScreen.minX
        val height = onScreen.maxZ - onScreen.minZ
        val pass = with(onScreen) {
            copy(scale = scale, minX = centreX - width, maxX = centreX + width, minZ = centreZ - height, maxZ = centreZ + height, refresh = null)
        }
        val ahead = ArrayList<Square>()
        val area = Squares(doubleArrayOf(pass.minX, pass.minZ, pass.maxX, pass.maxZ), span)
        for (z in area.top..area.bottom) for (x in area.left..area.right) ahead.add(Square(dimension, x, z, group, Context.UI.Fullscreen))
        if (ahead.size > MAX_SQUARES || ahead.size * pictureBytes(span, scale) > budget() / 2) return
        ahead.sortBy { val dx = it.westX + it.span / 2.0 - pass.centreX; val dz = it.northZ + it.span / 2.0 - pass.centreZ; dx * dx + dz * dz }
        for (square in ahead) {
            if (System.nanoTime() - started > FrameBudget.WORLD_MAP_SLICE_NS) return
            if (square in building || squares.containsKey(square)) continue
            val held = State().also { it.hidden = true; it.lastWanted = pass.now; squares[square] = it }
            decide(square, held, pass, folder, nearYou = false)
        }
    }

    /** Leaving a world: JourneyMap drops our overlays ([JourneyMapAdapter.leave]); this frees the pictures. */
    fun forget() {
        generation++
        squares.values.forEach { it.picture?.release() }
        squares.clear()
        shown.clear()
        building.clear()
        mapped.clear()
        seen.clear()
        regionAges = RegionAges(builder, JourneyMapFiles.REGION_NAMES)
    }

    private fun clear(ui: Context.UI) {
        squares.keys.filter { it.ui == ui }.forEach { forget(it) }
    }

    private fun forget(square: Square) {
        val gone = squares.remove(square) ?: return
        building.remove(square)
        gone.picture?.let { remove(square, it) }
    }

    /**
     * Off the client thread: which cells of the square show BlueMap, by the rules above, and the
     * picture of them, BlueMap in those cells and see-through elsewhere. A cell is a chunk close up,
     * and a pixel once a pixel covers a chunk or more, so a far-out square costs what its picture
     * does, not what its chunks do.
     */
    private fun build(session: Session, job: Job) {
        val square = job.square
        // Anything thrown, out of memory for the picture included, still finishes the job: one left
        // in [building] would keep the square "filling in" and stop building ahead until you zoom.
        try {
            val wanted = JourneyMapTerrainPlan.wanted(job)
            val made = Made(wanted, job.scale, job.sources.versions)
            if (wanted.isEmpty || job.old?.matches(made) == true) {
                Minecraft.getInstance().execute { settle(job, made, keep = !wanted.isEmpty) }
                return
            }
            val image = JourneyMapTerrainPlan.paint(job, wanted, session.tiles)
            PictureUploads.add { show(job, image, made) }
        } catch (e: Throwable) {
            Minecraft.getInstance().execute { finish(job) }
            if (job.sources.current()) Log.warn("Could not build BlueMap's picture at {}, {} for JourneyMap: {}", square.westX, square.northZ, e.toString())
        }
    }

    private fun finish(job: Job): State? {
        if (job.generation != generation || building[job.square] !== job) return null
        building.remove(job.square)
        val held = squares[job.square] ?: return null
        if (job.sources.current()) return held
        held.checkedAt = 0L
        held.decidedAt = 0L
        return null
    }

    /** Client thread: a square decided with no new picture: the one up stays ([keep]), or nothing is shown. */
    private fun settle(job: Job, made: Made, keep: Boolean) {
        val held = finish(job) ?: return
        held.made = made
        if (!keep) {
            held.picture?.let { remove(job.square, it) }
            held.picture = null
        }
    }

    /** Client thread: puts the finished picture up, replacing the square's old one. */
    private fun show(job: Job, image: NativeImage, made: Made) {
        val held = finish(job)
        if (held == null) {
            image.close()
            return
        }
        val square = job.square
        val picture = JourneyMapRegionPicture.show("terrain", square.westX, square.northZ, job.scale, image, square.ui, visible = false)
        if (!held.hidden) unhide(square, picture)
        held.picture?.let { remove(square, it) }
        held.picture = picture
        held.made = made
    }

    /** The tiles on their way that the full-screen map of [dimension] has a gap for: each one's corner, x and z, and how big they are. Null for none. */
    fun loadingOn(dimension: String): Pair<IntArray, Int>? {
        if (note.isEmpty()) return null
        val tiles = LinkedHashSet<Pair<Int, Int>>()
        for ((square, held) in squares) {
            if (square.ui != Context.UI.Fullscreen || square.dimension != dimension || held.hidden || held.complete) continue
            for (i in held.loading.indices step 2) tiles += held.loading[i] to held.loading[i + 1]
        }
        val size = Session.current?.let { it.server.mapFor(dimension)?.let(it::layout) }?.tileSize ?: return null
        return if (tiles.isEmpty()) null else tiles.flatMap { (x, z) -> listOf(x, z) }.toIntArray() to size
    }

    private val NO_TILES = IntArray(0)

    /** Why nothing is being drawn just now, if anything stops it, on the full-screen map and the minimap. */
    private var note = ""
    private var minimapNote = ""

    /** "6 pictures of terrain" on JourneyMap now, and why not more if something is in the way, for `/mapexposer`. */
    fun summary(): String {
        val full = squares.count { (square, held) -> square.ui == Context.UI.Fullscreen && held.picture != null && !held.hidden }
        val mini = squares.count { (square, held) -> square.ui == Context.UI.Minimap && held.picture != null }
        return Ui.plural("skysmapexposer.jm.pictures_of_terrain", full) + (if (note.isEmpty()) "" else " ($note)") +
            Ui.text("skysmapexposer.jm.on_the_minimap", mini) + (if (minimapNote.isEmpty()) "" else " ($minimapNote)")
    }

    /** [ui]'s pictures of [dimension] on the map just now, for [JourneyMapPictures] to draw every frame: kept, not gathered. */
    fun pictures(ui: Context.UI, dimension: String): Collection<JourneyMapRegionPicture> = shown[ui]?.get(dimension) ?: emptySet()

    /**
     * Regions a picture covers along each side at [scale] blocks a pixel: about half as many as
     * blocks a pixel, so a picture is 200 to 500 pixels across whatever the zoom.
     */
    private fun groupFor(scale: Int): Int {
        var group = 1
        while (group * 2 <= scale / 2 && group < MAX_GROUP) group *= 2
        return group
    }

    /** The texture budget, halved while Java memory is low, as on Xaero's map. */
    private fun budget(): Long = FramePacer.game.budgetBytes()

    private fun pictureBytes(span: Int, scale: Int): Long = ((span + scale - 1) / scale).toLong().let { it * it * 4 }

    /** JourneyMap shows nothing of a region: shared, never changed. */
    private val NOTHING = BitSet(0)

    private const val CHUNKS = REGION / 16
    private const val MAX_GROUP = 32
    /** Squares drawn at most, nearest first, as Xaero draws at most 1024 tiles. */
    private const val MAX_SQUARES = 1024

    /** How often a square is decided again around you, where JourneyMap is mapping, and further off, where only dates move on. */
    private const val RECHECK_MS = 5_000L
    private const val FAR_RECHECK_MS = 30_000L
    /** How often what JourneyMap holds under a square is looked at again: it loads and lets go of regions as you look around. */
    private const val HELD_RECHECK_MS = 1_000L
    /** How often a square still waiting for tiles is looked at again. */
    private const val INCOMPLETE_MS = 300L
    private const val KEEP_CLOSED_MS = 30_000L
    private const val MAX_REMEMBERED = 20_000
    private const val FORGET_MS = 10 * 60_000L
}
