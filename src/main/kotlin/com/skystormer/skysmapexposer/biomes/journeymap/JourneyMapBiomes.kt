package com.skystormer.skysmapexposer.biomes.journeymap

import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapEdits
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.journeymap.JourneyMapMenus
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapMinimap
import com.skystormer.skysmapexposer.overlay.journeymap.RegionPicture
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.PictureUploads
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.trimTo
import com.skystormer.skysmapexposer.packXZ
import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.biomes.BiomeZoom
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.REGION
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.client.util.UIState
import journeymap.api.v2.common.Context
import net.minecraft.client.Minecraft
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import net.minecraft.world.level.biome.Biome
import net.minecraft.core.RegistryAccess
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors

/**
 * Tints JourneyMap's full-screen map and minimap wherever one of the picked biomes ([BiomePicks])
 * is, as Xaero's maps are tinted ([com.skystormer.skysmapexposer.biomes.xaero.BiomeHighlight]); the minimap
 * by the same switch ([Config.minimapBiomes]).
 *
 * Xaero keeps the biome of every pixel of its map; JourneyMap does not, but it keeps the chunks it
 * has mapped in its chunk cache (`<world>/<dimension>/chunk_cache`, one file per region), biomes
 * included. Those files are read ([JourneyMapChunkCache]), read-only and off the client thread, a
 * region (32 by 32 chunks) at a time, into a small grid of the biome every 4 blocks (the game keeps
 * biomes no finer): at the top block on the surface maps, at the slice shown on the cave map. Any
 * dimension the map shows, as on Xaero's. A region is read when it first comes on screen, and
 * again only once JourneyMap has written its cache file since.
 *
 * The game keeps biomes only every 4 blocks, but shows each block the biome of one of the nearest
 * of those cells, picked by a jitter from the world's seed, so borders wander block by block; Xaero's
 * map records each block's biome that way. So each pixel of the tint takes its biome by the same
 * rule ([BiomeZoom]), at the surface height kept with the grid, and the borders come out as on
 * Xaero's map rather than in 4-block steps.
 *
 * The tint is see-through pictures ([RegionPicture]) over BlueMap's terrain and under the grid,
 * outlines and pins: one per region close up, a pixel per block; zoomed out, one per square of
 * regions at a coarser pixel, so the whole screen is tinted at any zoom, as on Xaero's map. Pictures
 * are made off the client thread. Regions are read a few at a time, nearest first, and each grid is
 * kept in a small file of this mod's ([saved]), so a region is read from JourneyMap's cache only
 * once for each time JourneyMap writes it.
 */
internal object JourneyMapBiomes {

    /** A region of a dimension, at the surface ([layer] null) or a cave slice. */
    private data class Area(val dimension: String, val x: Int, val z: Int, val layer: Int?)

    /**
     * An area's [biomes], one cell per 4 blocks, as the overlay's guesses and shared map files keep
     * them ([BiomeGrids]); on the surface, the height of each cell's middle column ([NO_HEIGHT] where
     * unknown); and when JourneyMap last wrote the cache file they were read from. Coarse ([coarse])
     * as its biomes are, for regions drawn only zoomed far out.
     */
    private class Grid(val biomes: BiomeGrids.Grid, val heights: ShortArray?, val fileTime: Long) {
        /** The files' part of [fileTime] ([fileStamp]) and when the guesses in it were made, set as it is read. */
        var filePart = 0L
        var guessedAt = 0L

        val shift: Int get() = biomes.shift

        /** The height at cell ([cellX], [cellZ]), or null where unknown. */
        fun height(cellX: Int, cellZ: Int): Int? =
            heights?.get((cellZ shr shift) * (CELLS shr shift) + (cellX shr shift))?.toInt()?.takeIf { it != NO_HEIGHT.toInt() }

        /** This grid with a cell per 16 blocks, each its middle fine cell ([BiomeGrids.coarseCells]): a sixteenth of the memory. */
        fun coarse(): Grid {
            if (shift == COARSE) return this
            return Grid(biomes.coarse(), heights?.let(BiomeGrids::coarseCells), fileTime).also {
                it.filePart = filePart
                it.guessedAt = guessedAt
            }
        }

        /** Whether every cell has a biome, worked out once: asked of every region on screen twice a second. */
        val complete: Boolean by lazy(LazyThreadSafetyMode.NONE) { biomes.complete }
    }

    /**
     * Grids read: at most [MAX_GRIDS] besides those on screen ([onScreen]), the longest read let go
     * of first. Not least lately used, as before: looking up each square's regions and the ring
     * around them kept regions off screen fresh, so zoomed out the ones on screen were let go, read
     * again and their square's picture made again, over and over, and the tint flickered.
     * Client thread only.
     */
    private val grids = LinkedHashMap<Area, Grid>()

    /**
     * Regions on screen beyond the nearest [MAX_GRIDS], zoomed far out: kept coarse ([Grid.coarse]),
     * at most [MAX_COARSE] besides those on screen ([farOnScreen]). Without them, only the regions
     * nearest the middle were tinted. Client thread only.
     */
    private val coarseGrids = LinkedHashMap<Area, Grid>()
    private val farOnScreen = HashMap<Context.UI, Set<Area>>()

    /** [area]'s grid, fine if there is one. Client thread. */
    private fun gridAt(area: Area): Grid? = grids[area] ?: coarseGrids[area]

    /**
     * [grids] and [coarseGrids] as one map, fine over coarse, as of the last tick they changed in:
     * for the biome under the mouse ([biomeAt]), which JourneyMap works out on its own thread while
     * the client thread changes those two. Never changed once published, only swapped whole.
     */
    @Volatile private var published: Map<Area, Grid> = emptyMap()
    private var publishDue = false

    /**
     * Where [biomeAt] and [JourneyMapImportedBiomes.biomeFor] look past the grids, for one dimension:
     * JourneyMap's chunk cache, shared files' biomes, the overlay's guesses.
     */
    internal data class Folders(val cache: Path?, val imported: Path?, val guesses: Path?) {
        /** Asked about ([foldersFor]) since worked out, so kept at the next refresh though not shown. Not part of equality. */
        @Volatile var asked = false
    }

    /**
     * [Folders] by dimension, worked out on the client thread, whose the session and JourneyMap's
     * world folder are: [biomeAt] runs on JourneyMap's. Only swapped whole.
     */
    @Volatile private var folders: Map<String, Folders> = emptyMap()

    /** Dimensions asked about ([foldersFor]) that [folders] has none for: worked out at the next tick. */
    private val foldersWanted: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var foldersAge = 0

    /** [foldersStamp] when [folders] was last worked out. */
    private var foldersStamped: List<Any?> = emptyList()

    /** The world you are in's registries and dimension, as the client thread last saw them, for JourneyMap's threads. */
    @Volatile private var world: Pair<RegistryAccess, ResourceKey<Level>>? = null

    /** The world you are in's registries, as the client thread last saw them ([world]). Any thread. */
    fun registries(): RegistryAccess? = world?.first

    /**
     * [dimension]'s [Folders] as the client thread last worked them out; null for one new to it,
     * until the next tick. Any thread; called for each block JourneyMap asks about, so it writes
     * nothing shared once a dimension is known, past marking it [Folders.asked] once.
     */
    fun foldersFor(dimension: String): Folders? {
        val known = folders[dimension] ?: return null.also { foldersWanted.add(dimension) }
        if (!known.asked) known.asked = true
        return known
    }

    /**
     * What [folders] are worked out from that may change while you play, cheap enough to look at
     * every tick: the session (joining, connecting BlueMap), its map for each dimension, the
     * guesses setting and the server's folder. A change refreshes them at once.
     */
    private fun foldersStamp(dimensions: Collection<String>): List<Any?> {
        val session = Session.current
        return listOf(session, JourneyMapEdits.serverFolder(), Config.guessBiomes) + dimensions.sorted().map { session?.server?.mapFor(it) }
    }

    /**
     * Client thread, once a tick: [folders] for the dimensions JourneyMap shows (the full-screen map's
     * and the world you are in), so they are ready before the first hover, and for any other asked
     * about; at once when one is new or [foldersStamp] changed, else about once a second (JourneyMap's
     * own world folder can change too). One neither shown nor asked about since is dropped, so
     * nothing is worked out again for dimensions long left. Also publishes [world].
     */
    private fun publishFolders(api: IClientAPI) {
        val level = Minecraft.getInstance().level
        world = level?.let { it.registryAccess() to it.dimension() }
        val shown = listOfNotNull(api.getUIState(Context.UI.Fullscreen)?.dimension, level?.dimension())
            .mapTo(HashSet()) { it.identifier().toString() }
        val known = folders
        if (foldersWanted.isEmpty() && known.keys.containsAll(shown) && foldersStamp(known.keys) == foldersStamped && ++foldersAge < FOLDERS_TICKS) return
        foldersAge = 0
        val dimensions = shown + foldersWanted + known.filterValues { it.asked }.keys
        foldersWanted.removeAll(dimensions)
        folders = dimensions.associateWith { Folders(JourneyMapFiles.chunkCacheFolder(it), JourneyMapImportedBiomes.folder(it), guessFolder(it)) }
        foldersStamped = foldersStamp(dimensions)
    }

    /** Client thread, once a tick: [published] made again if the grids changed. */
    private fun publish() {
        if (!publishDue) return
        publishDue = false
        published = HashMap<Area, Grid>(coarseGrids.size + grids.size).apply {
            putAll(coarseGrids)
            putAll(grids)
        }
    }

    /** The regions each map has on screen just now, never let go of to make room. */
    private val onScreen = HashMap<Context.UI, Set<Area>>()

    /** What a map showed when last looked at: the [regions] read fine, and [all] of them, nearest first. */
    private class Look(val bounds: DoubleArray, val dimension: String, val layer: Int?, val regions: List<Area>, val all: List<Area>)

    /** Each map's [Look], kept while its view is the same: worked out at every tick, it held the game up. */
    private val looks = HashMap<Context.UI, Look>()

    /** [group] by [group] regions of a dimension from region (`x * group`, `z * group`): one picture's worth, [side] pixels across. */
    private data class Square(val dimension: String, val x: Int, val z: Int, val layer: Int?, val group: Int, val side: Int) {
        val span: Int get() = REGION * group
    }

    /**
     * A square's tint on one of the maps, from grids of [stamp] with the picks of [version], made at
     * [madeAt]; no [picture] where nothing picked is, or nothing could be read.
     */
    private class Tint(val stamp: Long, val version: Int, val picture: RegionPicture?, val madeAt: Long = System.currentTimeMillis())

    /** Squares whose regions were read again since their picture was made, so it is made again. Client thread. */
    private val staleSquares = HashSet<Pair<Square, Context.UI>>()

    /** Regions read again since each map last looked, for it to find their squares. Client thread. */
    private val changedFor = HashMap<Context.UI, HashSet<Area>>()

    /** How far through the regions on screen each map's look at JourneyMap's files has got ([filesToCheck]). */
    private val fileCursor = HashMap<Context.UI, Int>()

    private val shown = HashMap<Pair<Square, Context.UI>, Tint>()

    /** Areas being read; a few at a time ([READERS]), nearest first, so panning gets what is on screen soon. */
    private val reading = HashSet<Area>()

    /** Pictures being made off the client thread. */
    private val building = HashSet<Pair<Square, Context.UI>>()

    private val builder by lazy {
        Executors.newFixedThreadPool(BUILDERS, daemonThreads("SkysMapExposer JourneyMap biome pictures", Thread.NORM_PRIORITY - 1))
    }

    /** Bumped on leaving, so a grid read for the last world is thrown away when it arrives. */
    private var generation = 0

    /** Started the first time a grid is read. */
    private val worker by lazy {
        Executors.newFixedThreadPool(READERS, daemonThreads("SkysMapExposer JourneyMap biomes", Thread.NORM_PRIORITY - 1))
    }

    private val lastActive = HashMap<Context.UI, Long>()
    private val checkedAt = HashMap<Context.UI, Long>()

    /** Why nothing is being tinted on the full-screen map just now, if anything stops it. */
    private var note = ""

    fun tick(api: IClientAPI) {
        publish()
        publishFolders(api)
        wantGuesses(api)
        tickFor(api, Context.UI.Fullscreen)
        tickFor(api, Context.UI.Minimap)
    }

    private var wantedAt = 0L

    /**
     * Every half second while the full-screen map is open on the surface, asks for the biomes of
     * the regions on screen to be guessed ([OverlayBiomes]), nearest the middle first, but not of a
     * region whose biomes are all known already: they fill in where JourneyMap knows none, for the
     * tint and the line under the mouse.
     */
    private fun wantGuesses(api: IClientAPI) {
        val now = System.currentTimeMillis()
        if (now - wantedAt < WANT_MS) return
        wantedAt = now
        val state = api.getUIState(Context.UI.Fullscreen) ?: return
        if (!state.active || layerOf(state) != null) return
        val dimension = JourneyMapDimension.of(state) ?: return
        val session = Session.current ?: return
        val mapId = session.server.mapFor(dimension) ?: return
        if (!OverlayBiomes.guesses(dimension)) return
        val bounds = JourneyMapMenus.areaOf(Context.UI.Fullscreen, state) ?: return
        val onScreen = Squares(bounds, REGION)
        // At any zoom: guesses made before are read from disk, so they show zoomed out too. Only
        // regions JourneyMap has gaps in: read, with gaps in its own biomes and the guesses so far;
        // or, not read (nothing picked to draw), with no file of JourneyMap's when last swept.
        val regions = onScreen.nearestFirst(OverlayBiomes.MAX_ON_SCREEN).filter { (x, z) ->
            val grid = grids[Area(dimension, x, z, null)]
            if (grid != null) !grid.complete else OverlayBiomes.mapHasNoFile(session, mapId, x, z)
        }
        OverlayBiomes.want(session, dimension, mapId, regions)
    }

    /** Where the overlay's guesses for [dimension] are kept, if biomes are guessed there; null otherwise. Client thread. */
    private fun guessFolder(dimension: String): Path? {
        if (!OverlayBiomes.guesses(dimension)) return null
        val session = Session.current ?: return null
        return session.server.mapFor(dimension)?.let { OverlayBiomes.folder(session, it) }
    }

    /** [OverlayBiomes.version] when each map last looked again. */
    private val guessesSeen = HashMap<Context.UI, Int>()

    private fun tickFor(api: IClientAPI, ui: Context.UI) {
        val fullscreen = ui == Context.UI.Fullscreen
        val now = System.currentTimeMillis()
        val state = api.getUIState(ui)
        val wantedHere = BiomePicks.any && (fullscreen || Config.minimapBiomes)
        if (!wantedHere || state == null || !state.active) {
            if (fullscreen) note = if (BiomePicks.any) Ui.text("skysmapexposer.jm.full_screen_map_closed") else ""
            // Kept while the map is closed for a moment; let go once it has stayed closed, or nothing is wanted.
            if (shown.keys.any { it.second == ui } && (!wantedHere || now - (lastActive[ui] ?: 0L) > KEEP_CLOSED_MS)) clear(ui)
            // With nothing picked, the open full-screen map's regions are still read, not drawn: for
            // the biomes in them the game does not know, which the map bar offers ([BiomePicks.noticed]),
            // as Xaero's map finds them whatever is picked.
            if (!fullscreen || state == null || !state.active) return
        }
        lastActive[ui] = now
        val registries = Minecraft.getInstance().level?.registryAccess() ?: return
        val dimension = JourneyMapDimension.of(state) ?: return
        if (!JourneyMapChunkCache.knownFormat) {
            if (fullscreen) note = Ui.text("skysmapexposer.jm.this_journeymap_keeps_its")
            return
        }
        val layer = layerOf(state)
        val bounds = JourneyMapMenus.areaOf(ui, state) ?: return
        val onScreen = Squares(bounds, REGION)
        val look = looks[ui]?.takeIf { it.dimension == dimension && it.layer == layer && it.bounds.contentEquals(bounds) }
            ?: lookAt(ui, onScreen, bounds, dimension, layer)
        val regions = look.regions
        if (fullscreen) note = if (onScreen.count > MAX_GRIDS + MAX_COARSE) Ui.text("skysmapexposer.jm.zoomed_too_far_out") else ""
        // Pictures: a region each close up, more regions each the further out, so there are never more than MAX_SHOWN.
        var group = 1
        fun count(group: Int) = Squares(bounds, REGION * group).count
        while (group < MAX_GROUP && count(group) > MAX_SHOWN) group *= 2
        // A pixel per block close up, where blocks show; half that once more than a few pictures are up.
        val side = if (group == 1 && count(1) <= FINE_SHOWN) REGION else REGION / 2
        val wanted = Squares(bounds, REGION * group).nearestFirst().map { (x, z) -> Square(dimension, x, z, layer, group, side) }
        val wantedSet = wanted.toHashSet()
        // Another zoom's pictures stay until this zoom's over them are up, so zooming never blanks the tint.
        // Up or never to be: a square none of whose regions is read, being too far out, is never made,
        // and waiting for it left the last zoom's pictures up for good, their tint over this one's.
        val screen = this.onScreen[ui].orEmpty()
        val farScreen = farOnScreen[ui].orEmpty()
        val allUp by lazy(LazyThreadSafetyMode.NONE) { wanted.all { shown[it to ui] != null || neverRead(it, screen, farScreen) } }
        shown.keys.filter { (square, onUi) ->
            onUi == ui && square !in wantedSet && (square.group == group || square.dimension != dimension || allUp)
        }.forEach(::remove)

        // The guesses of the regions on screen, at once when new ones have arrived (in memory), and
        // JourneyMap's and shared map files' dates, a few regions a tick, all of them every RECHECK_MS.
        val guessFolder = if (layer == null) guessFolder(dimension) else null
        val guessesNew = guessesSeen[ui] != OverlayBiomes.version
        guessesSeen[ui] = OverlayBiomes.version
        val all = look.all
        val checkFiles = filesToCheck(ui, all, now)
        val cacheFolder = if (checkFiles.isEmpty()) null else JourneyMapFiles.chunkCacheFolder(dimension)
        val importFolder = if (checkFiles.isEmpty() || layer != null) null else JourneyMapImportedBiomes.folder(dimension)
        // The nearest fine, then the rest coarse; a fine grid will do for a far region.
        for ((i, area) in all.withIndex()) {
            if (reading.size >= READERS * 2) break
            if (area in reading) continue
            val coarse = i >= regions.size
            val grid = if (coarse) gridAt(area) else grids[area]
            val due = grid == null ||
                guessesNew && guessFolder != null && OverlayBiomes.madeAt(guessFolder, area.x, area.z).let { it != 0L && it != grid.guessedAt } ||
                cacheFolder != null && area in checkFiles && fileStamp(cacheFolder, importFolder, guessFolder, area) != grid.filePart
            if (due) read(area, registries, coarse)
        }

        if (!wantedHere) return
        // Squares whose regions were read again are made again, each at most every REBUILD_MS while they come in.
        val changed = changedFor.getOrPut(ui) { HashSet() }
        for (area in changed) staleSquares.add(Square(area.dimension, Math.floorDiv(area.x, group), Math.floorDiv(area.z, group), area.layer, group, side) to ui)
        changed.clear()
        var built = 0
        for (square in wanted) {
            if (built >= PER_TICK) break
            val key = square to ui
            if (key in building) continue
            val old = shown[key]
            val picksSame = old != null && old.version == BiomePicks.version
            if (picksSame && key !in staleSquares) continue
            if (picksSame && old.picture != null && now - old.madeAt < REBUILD_MS) continue
            val stamp = gridsStamp(square)
            staleSquares.remove(key)
            if (stamp == 0L) continue
            if (picksSame && old.stamp == stamp) continue
            build(square, ui, stamp)
            built++
        }
        if (staleSquares.size > MAX_STALE) staleSquares.retainAll { it.first in wantedSet }
    }

    /** Works out the regions [ui] shows in [bounds], nearest first: the nearest read fine, the rest coarse, however far out. */
    private fun lookAt(ui: Context.UI, squares: Squares, bounds: DoubleArray, dimension: String, layer: Int?): Look {
        val nearest = squares.nearestFirst(MAX_GRIDS + MAX_COARSE).map { (x, z) -> Area(dimension, x, z, layer) }
        val look = Look(bounds.copyOf(), dimension, layer, nearest.take(MAX_GRIDS), nearest)
        onScreen[ui] = look.regions.toHashSet()
        farOnScreen[ui] = nearest.drop(MAX_GRIDS).toHashSet()
        looks[ui] = look
        return look
    }

    /** Whether none of [square]'s regions is among those read ([screen]): zoomed out too far for them. */
    private fun neverRead(square: Square, screen: Set<Area>, far: Set<Area>): Boolean {
        for (z in 0 until square.group) for (x in 0 until square.group) {
            val area = Area(square.dimension, square.x * square.group + x, square.z * square.group + z, square.layer)
            if (area in screen || area in far) return false
        }
        return true
    }

    /**
     * The regions of [regions] whose files to look at this tick: [FILE_CHECKS] a tick, going round
     * them all every [RECHECK_MS]. Looking at every one at once held the game up zoomed far out.
     */
    private fun filesToCheck(ui: Context.UI, regions: List<Area>, now: Long): Set<Area> {
        var at = fileCursor[ui] ?: 0
        if (at >= regions.size) {
            if (now - (checkedAt[ui] ?: 0L) < RECHECK_MS) return emptySet()
            at = 0
        }
        if (at == 0) checkedAt[ui] = now
        val end = minOf(at + FILE_CHECKS, regions.size)
        fileCursor[ui] = end
        return regions.subList(at, end).toHashSet()
    }

    /** Which grids [square] would be drawn from just now (0 if none is read yet), so its picture is made again only when one changes. */
    private fun gridsStamp(square: Square): Long {
        var stamp = 0L
        var any = false
        for (z in 0 until square.group) for (x in 0 until square.group) {
            val grid = gridAt(Area(square.dimension, square.x * square.group + x, square.z * square.group + z, square.layer))
            stamp = stamp * 1_000_003L + (if (grid == null) 7 else System.identityHashCode(grid).toLong().also { any = true })
        }
        return if (any) stamp or 1L else 0L
    }

    /** The cave map's slice, else null for the top block. */
    private fun layerOf(state: UIState): Int? = if (state.mapType == Context.MapType.Underground) state.chunkY else null

    /**
     * For `BlockInfoBiomeMixin`: the biome to name on JourneyMap's line under the mouse at ([x], [z])
     * on a map of [dimension] you are not in (the dimension toggle), where JourneyMap would name the
     * biome at those coordinates in the world you are in. Empty where it knows none there; null on
     * a map of your own dimension, left to JourneyMap.
     */
    @JvmStatic
    fun otherDimensionName(dimension: ResourceKey<Level>?, x: Int, z: Int): String? {
        val here = world?.second ?: return null
        if (dimension == null || dimension == here) return null
        val state = JourneyMapAdapter.api?.getUIState(Context.UI.Fullscreen) ?: return ""
        if (state.dimension != dimension) return ""
        // A guess marked as one, as in your own dimension and on Xaero's map.
        return biomeAt(state, x, z)?.text ?: ""
    }

    /**
     * The biome at block ([x], [z]) on JourneyMap's full-screen map, by the same rule as the tint,
     * and whether it is the overlay's guess; null where it knows none. Any thread: reads the grids
     * as last [published], and past them the [folders] the client thread worked out; may read one
     * chunk from JourneyMap's cache, and one region's guess file ([OverlayBiomes.named], the last one
     * remembered) to tell a guess. The right-click menu and the line under the mouse on another
     * dimension's map ([otherDimensionName]) call it on the client thread: a small read,
     * as the chunk's already was.
     */
    fun biomeAt(state: UIState?, x: Int, z: Int): OverlayBiomes.Named? {
        val named = mapBiomeAt(state, x, z) ?: return null
        // A download's guess, written into the map as if seen ([DownloadedGuesses]): said to be one.
        if (named.guessed || layerOf(state ?: return named) != null) return named
        val dimension = JourneyMapDimension.of(state) ?: return named
        return if (DownloadedGuesses.isGuess(dimension, x, z)) OverlayBiomes.Named(named.biome, guessed = true) else named
    }

    private fun mapBiomeAt(state: UIState?, x: Int, z: Int): OverlayBiomes.Named? {
        val registries = registries() ?: return null
        if (state == null) return null
        val dimension = JourneyMapDimension.of(state) ?: return null
        val layer = layerOf(state)
        val grids = published
        if (grids.containsKey(Area(dimension, BiomeGrids.regionOf(x), BiomeGrids.regionOf(z), layer))) {
            fun gridOfCell(cellX: Int, cellZ: Int): Grid? = grids[Area(dimension, Math.floorDiv(cellX, CELLS), Math.floorDiv(cellZ, CELLS), layer)]
            // By the game's rule, as the tint is drawn, where the cell it picks has been read; else the block's own cell.
            val picked = pickedCell(BiomeZoom.seed(), x, z, sliceY(layer), ::gridOfCell)
            var cellX = (picked shr 32).toInt()
            var cellZ = picked.toInt()
            var biome = gridOfCell(cellX, cellZ)?.biomes?.at(Math.floorMod(cellX, CELLS), Math.floorMod(cellZ, CELLS))
            if (biome == null) {
                cellX = x shr 2
                cellZ = z shr 2
                biome = BiomeGrids.atWorldBlock(x, z) { regionX, regionZ -> grids[Area(dimension, regionX, regionZ, layer)]?.biomes }
            }
            if (biome != null) return OverlayBiomes.Named(biome, guessedCell(dimension, layer, registries, cellX, cellZ, biome))
        }
        // The folders as the client thread last worked them out; a dimension new to it, from the next tick.
        val known = foldersFor(dimension) ?: return null
        val own = ownBiome(known, registries, dimension, layer, x, z)
        // Where JourneyMap knows none: a shared map file's, on the surface; else the overlay's guess.
        if (layer != null) return own?.let { OverlayBiomes.Named(it, guessed = false) }
        return OverlayBiomes.knownOrGuess(own ?: known.imported?.let { JourneyMapImportedBiomes.biomeIn(it, x, z) }) {
            known.guesses?.let { OverlayBiomes.biomeAt(it, x, z) }
        }
    }

    /** JourneyMap's own biome at block ([x], [z]), read from its chunk cache; null where it has none. */
    private fun ownBiome(known: Folders, registries: RegistryAccess, dimension: String, layer: Int?, x: Int, z: Int): ResourceKey<Biome>? {
        val folder = known.cache ?: return null
        val area = Area(dimension, BiomeGrids.regionOf(x), BiomeGrids.regionOf(z), layer)
        val chunk = Math.floorMod(z shr 4, CHUNKS) * CHUNKS + Math.floorMod(x shr 4, CHUNKS)
        return try {
            JourneyMapChunkCache.readChunk(cacheFile(folder, area), chunk, registries)?.biomeAt(x and 15, z and 15, sliceY(layer))
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Whether [biome], read from the grids at world cell ([cellX], [cellZ]), is the overlay's guess.
     * The grids hold JourneyMap's own biomes, then a shared file's, then the guesses, each only where
     * none is yet ([read], each read at the cell's middle block), so the same decision as everywhere
     * else ([OverlayBiomes.knownOrGuess]) is made at that block: a guess where neither of the others
     * has one. The cave map has no guesses.
     */
    private fun guessedCell(dimension: String, layer: Int?, registries: RegistryAccess, cellX: Int, cellZ: Int, biome: ResourceKey<Biome>): Boolean {
        if (layer != null) return false
        val known = foldersFor(dimension) ?: return false
        val guesses = known.guesses ?: return false
        val x = cellX * 4 + 2
        val z = cellZ * 4 + 2
        // Cheapest first: not the guess there (from memory, else the region's guess file, as the
        // grid took it), so JourneyMap's or a shared file's; then a shared file's (kept in memory),
        // and only then JourneyMap's, which reads a chunk.
        if (OverlayBiomes.named(guesses, x, z) != biome) return false
        val other = known.imported?.let { JourneyMapImportedBiomes.biomeIn(it, x, z) } ?: ownBiome(known, registries, dimension, null, x, z)
        return OverlayBiomes.knownOrGuess(other) { biome }?.guessed == true
    }

    /**
     * When [area]'s files last changed: JourneyMap's cache file, and on the surface the shared map
     * files' biomes ([JourneyMapImportedBiomes]) and the overlay's guesses ([OverlayBiomes]) too.
     */
    private fun fileStamp(cacheFolder: Path, importFolder: Path?, guessFolder: Path?, area: Area): Long {
        if (area.layer != null) return fileTime(cacheFolder, area)
        val imported = if (importFolder != null) JourneyMapImportedBiomes.fileTime(importFolder, area.x, area.z) else 0L
        // The guesses' file too: those made in the background for regions not kept are found this way.
        val guessed = if (guessFolder != null) OverlayBiomes.fileTime(guessFolder, area.x, area.z) else 0L
        return (fileTime(cacheFolder, area) * 31 + imported) * 31 + guessed
    }

    private fun cacheFile(folder: Path, area: Area): Path = JourneyMapChunkCache.file(folder, area.x, area.z)

    /** The height a cave slice is read at: its middle. */
    private fun sliceY(layer: Int?): Int? = layer?.let { it * 16 + 8 }

    /** When JourneyMap last wrote [area]'s cache file, or 0 if it has none. */
    private fun fileTime(folder: Path, area: Area): Long = BiomeGrids.fileTime(cacheFile(folder, area))

    /**
     * The cell (world cells, packed) whose biome block ([x], [z]) shows: by the game's jitter
     * ([BiomeZoom]) with the world's [seed], at the cave [sliceY], else at the surface height kept
     * for the block's own cell in the grid [gridOfCell] gives (by world cell), else [SEA_LEVEL];
     * without a seed, its own cell. The tint and [biomeAt] alike.
     */
    private inline fun pickedCell(seed: Long?, x: Int, z: Int, sliceY: Int?, gridOfCell: (Int, Int) -> Grid?): Long {
        val cellX = x shr 2
        val cellZ = z shr 2
        if (seed == null) return packXZ(cellX, cellZ)
        val y = sliceY ?: gridOfCell(cellX, cellZ)?.height(Math.floorMod(cellX, CELLS), Math.floorMod(cellZ, CELLS)) ?: SEA_LEVEL
        return BiomeZoom.cellOf(seed, x, y, z)
    }

    /** Off the client thread: [area]'s grid, from this mod's copy if JourneyMap has not written since ([saved]), else from JourneyMap's chunk cache. */
    private fun read(area: Area, registries: RegistryAccess, coarse: Boolean = false) {
        val folder = JourneyMapFiles.chunkCacheFolder(area.dimension) ?: return
        val importFolder = if (area.layer == null) JourneyMapImportedBiomes.folder(area.dimension) else null
        val guessFolder = if (area.layer == null) guessFolder(area.dimension) else null
        val savedFile = saved(area)
        reading.add(area)
        val generation = generation
        worker.execute {
            val grid = try {
                // The file's date first: a write while this reads is caught by the next check.
                val filePart = fileStamp(folder, importFolder, guessFolder, area)
                val (guesses, guessedAt) = if (guessFolder != null) OverlayBiomes.read(guessFolder, area.x, area.z) else null to 0L
                val fileTime = if (area.layer != null) filePart else filePart * 31 + guessedAt
                // Nothing at all here (no cache file of JourneyMap's, no shared biomes, no guesses):
                // the one shared empty grid, with no file of this mod's for it (one an older version
                // wrote is taken away).
                // Never fails the read: one that cannot be taken away now (held open) is tried again next time.
                if (fileTime == 0L) runCatching { savedFile?.let(Files::deleteIfExists) }
                (if (fileTime == 0L) NOTHING_HERE else loadSaved(savedFile, fileTime) ?: run {
                    val own = gridOf(JourneyMapChunkCache.readRegion(cacheFile(folder, area), registries), area.layer, fileTime)
                    // JourneyMap's own biomes first, then a shared file's, then the overlay's guesses, each only where none is yet.
                    val withShared = importFolder?.let { JourneyMapImportedBiomes.read(it, area.x, area.z) }?.let { withImported(own, it) } ?: own
                    val grid = guesses?.let { withImported(withShared, it) } ?: withShared
                    savedFile?.let { save(it, grid) }
                    grid
                }).also {
                    // The shared empty grid's are always 0, as here; not set from several threads.
                    if (it !== NOTHING_HERE) {
                        it.filePart = filePart
                        it.guessedAt = guessedAt
                    }
                }.let { if (coarse) it.coarse() else it }
            } catch (e: Exception) {
                Log.warn("Could not read JourneyMap's biomes for region {}, {}: {}", area.x, area.z, e.toString())
                null
            }
            Minecraft.getInstance().execute {
                if (generation != this.generation) return@execute
                reading.remove(area)
                if (grid != null) publishDue = true
                // JourneyMap's own chunk cache drops biomes the game does not know, so on JourneyMap
                // those come only from shared map files' biomes and the overlay's guesses.
                if (grid != null) BiomePicks.noticed(area.dimension, grid.biomes.palette)
                if (grid != null && grid.shift == 0) {
                    grids.remove(area)
                    grids[area] = grid
                    grids.trimTo(MAX_GRIDS, onScreen.values)
                    coarseGrids.remove(area)
                    changedFor.values.forEach { it.add(area) }
                } else if (grid != null) {
                    // An older fine grid would be drawn ([gridAt]) in place of this newer one, and the
                    // region read again and again: let go of unless a map has the region near.
                    if (onScreen.values.none { area in it }) grids.remove(area)
                    coarseGrids.remove(area)
                    coarseGrids[area] = grid
                    coarseGrids.trimTo(MAX_COARSE, farOnScreen.values)
                    changedFor.values.forEach { it.add(area) }
                }
            }
        }
    }

    private fun gridOf(chunks: Array<JourneyMapChunkCache.Chunk?>, layer: Int?, fileTime: Long): Grid {
        val heights = if (layer == null) ShortArray(CELLS * CELLS) { NO_HEIGHT } else null
        val y = sliceY(layer)
        // Each cell read at its middle block, and on the surface that column's height kept beside it.
        val biomes = BiomeGrids.merged(null, overKept = false) { x, z ->
            val chunk = chunks[(z shr 4) * CHUNKS + (x shr 4)] ?: return@merged null
            chunk.biomeAt(x and 15, z and 15, y)?.also {
                chunk.surface?.let { surface -> heights?.set(cellIndex(x shr 2, z shr 2), (surface[(x and 15) + (z and 15) * 16] - 1).toShort()) }
            }
        }
        return Grid(biomes ?: BiomeGrids.blank(), heights, fileTime)
    }

    /** [grid] with a shared map file's (or the overlay's) biomes where JourneyMap knows none. */
    private fun withImported(grid: Grid, imported: BiomeGrids.Grid): Grid =
        if (imported.isEmpty) grid else BiomeGrids.merged(grid.biomes, overKept = false) { x, z -> imported.atBlock(x, z) }?.let { Grid(it, grid.heights, grid.fileTime) } ?: grid

    /** Where [area]'s grid is kept between games, in this mod's folder for the server; null outside one. Client thread. */
    private fun saved(area: Area): Path? = JourneyMapEdits.serverFolder()?.resolve("journeymap-biome-grids")?.resolve(SafeFiles.name(area.dimension))
        ?.resolve(area.layer?.let { "cave$it" } ?: "surface")?.resolve("${area.x},${area.z}.grid")

    /**
     * The grid kept in [file], if it was read from JourneyMap's files as they are now ([fileTime]);
     * else null. "SMEG", format 2, then deflated: the file time, the biomes as [BiomeGrids] keeps them
     * ([BiomeGrids.writeBody]), and on the surface each cell's height. Format 1 files are read again
     * from JourneyMap's.
     */
    private fun loadSaved(file: Path?, fileTime: Long): Grid? {
        if (file == null) return null
        return try {
            BiomeGrids.readFramed(file, SAVED_MAGIC, SAVED_FORMAT) { input ->
                if (input.readLong() != fileTime) return@readFramed null
                val biomes = BiomeGrids.readBody(input) ?: return@readFramed null
                val heights = if (input.readBoolean()) ShortArray(CELLS * CELLS) { input.readShort() } else null
                Grid(biomes, heights, fileTime)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun save(file: Path, grid: Grid) {
        try {
            BiomeGrids.writeFramed(file, SAVED_MAGIC, SAVED_FORMAT) { out ->
                out.writeLong(grid.fileTime)
                BiomeGrids.writeBody(out, grid.biomes)
                out.writeBoolean(grid.heights != null)
                grid.heights?.forEach { out.writeShort(it.toInt()) }
            }
        } catch (e: Exception) {
            Log.warn("Could not keep the biomes of {}: {}", file.fileName, e.toString())
        }
    }

    /**
     * Client thread: [square]'s tint on [ui] made off the client thread ([picture]) from the grids
     * read just now ([stamp]), then put up in place of the old one.
     */
    private fun build(square: Square, ui: Context.UI, stamp: Long) {
        val key = square to ui
        // Its regions' grids and the ring around them, which the game's jitter reaches into at the edges.
        val near = HashMap<Long, Grid>()
        for (z in -1..square.group) for (x in -1..square.group) {
            val regionX = square.x * square.group + x
            val regionZ = square.z * square.group + z
            gridAt(Area(square.dimension, regionX, regionZ, square.layer))?.let { near[packXZ(regionX, regionZ)] = it }
        }
        val colours = HashMap(BiomePicks.all)
        val version = BiomePicks.version
        val seed = BiomeZoom.seed()
        val generation = generation
        building.add(key)
        builder.execute {
            val image = try {
                picture(square, near, colours, seed)
            } catch (e: Exception) {
                Log.warn("Could not make the biome tint of {}: {}", square, e.toString())
                null
            }
            // Put up within the shared per-tick budget, as the terrain pictures are.
            PictureUploads.add {
                building.remove(key)
                // Picks changed or a world left meanwhile: made again from the new ones next tick.
                if (generation != this.generation || version != BiomePicks.version) {
                    image?.close()
                    return@add
                }
                remove(key)
                shown[key] = Tint(stamp, version, image?.let { RegionPicture.show("biomes", square.x * square.span, square.z * square.span, square.span / square.side, it, ui) })
            }
        }
    }

    /**
     * Off the client thread: [square]'s tint, [Square.side] pixels across, each the biome its middle
     * block shows by the game's rule ([BiomeZoom], with the world's [seed]; without one, the cell it
     * is in), coloured by [colours]; null where nothing picked is.
     */
    private fun picture(square: Square, near: Map<Long, Grid>, colours: Map<ResourceKey<Biome>, Int>, seed: Long?): NativeImage? {
        val side = square.side
        val perPixel = square.span / side
        val sliceY = sliceY(square.layer)
        val colourOf = HashMap<Grid, IntArray>()
        // Neighbouring pixels nearly always share a grid: the last one is kept rather than looked up again.
        var lastKey = Long.MIN_VALUE
        var lastGrid: Grid? = null
        fun gridOfCell(cellX: Int, cellZ: Int): Grid? {
            val key = packXZ(Math.floorDiv(cellX, CELLS), Math.floorDiv(cellZ, CELLS))
            if (key != lastKey) {
                lastKey = key
                lastGrid = near[key]
            }
            return lastGrid
        }
        val image = NativeImage(side, side, true)
        var any = false
        for (pz in 0 until side) for (px in 0 until side) {
            val blockX = square.x * square.span + px * perPixel + perPixel / 2
            val blockZ = square.z * square.span + pz * perPixel + perPixel / 2
            val picked = pickedCell(seed, blockX, blockZ, sliceY, ::gridOfCell)
            val cellX = (picked shr 32).toInt()
            val cellZ = picked.toInt()
            val grid = gridOfCell(cellX, cellZ)
            // 0 for none, else 1 + the biome's place in the grid's list: a colour list with none first.
            val cell = grid?.biomes?.index(Math.floorMod(cellX, CELLS), Math.floorMod(cellZ, CELLS)) ?: 0
            val colour = if (grid == null || cell == 0) 0 else colourOf.getOrPut(grid) {
                val palette = grid.biomes.palette
                IntArray(palette.size + 1) { if (it == 0) 0 else colours[palette[it - 1]] ?: 0 }
            }[cell]
            if (colour != 0) any = true
            image.setPixel(px, pz, colour)
        }
        if (!any) {
            image.close()
            return null
        }
        return image
    }

    private fun remove(key: Pair<Square, Context.UI>) {
        val gone = shown.remove(key)?.picture ?: return
        gone.remove()
    }

    private fun clear(ui: Context.UI) {
        shown.keys.filter { it.second == ui }.forEach(::remove)
        onScreen.remove(ui)
        farOnScreen.remove(ui)
        looks.remove(ui)
        staleSquares.removeIf { it.second == ui }
        changedFor.remove(ui)
        fileCursor.remove(ui)
    }

    /** [ui]'s tint of [dimension], for [JourneyMapMinimap] to draw. */
    fun pictures(ui: Context.UI, dimension: String): List<RegionPicture> =
        shown.mapNotNull { (key, tint) -> tint.picture.takeIf { key.second == ui && key.first.dimension == dimension } }

    /** Leaving a world: JourneyMap drops our overlays ([JourneyMapAdapter.leave]); this frees the pictures and grids. */
    fun forget() {
        generation++
        shown.values.forEach { it.picture?.release() }
        shown.clear()
        grids.clear()
        coarseGrids.clear()
        published = emptyMap()
        publishDue = false
        folders = emptyMap()
        foldersWanted.clear()
        foldersStamped = emptyList()
        world = null
        onScreen.clear()
        farOnScreen.clear()
        looks.clear()
        staleSquares.clear()
        changedFor.clear()
        fileCursor.clear()
        reading.clear()
        building.clear()
    }

    /** "tinting 2 biomes in 5 regions" for `/mapexposer`, or nothing while none is picked. */
    fun summary(): String? {
        if (!BiomePicks.any) return null
        fun regionsOn(ui: Context.UI) = shown.entries.filter { it.key.second == ui && it.value.picture != null }.sumOf { it.key.first.group * it.key.first.group }
        val regions = regionsOn(Context.UI.Fullscreen)
        val biomes = BiomePicks.all.size
        return Ui.plural("skysmapexposer.jm.tinting_biomes", biomes, Ui.plural("skysmapexposer.download.regions", regions)) +
            (if (note.isEmpty()) "" else " ($note)") + Ui.text("skysmapexposer.jm.on_the_minimap", regionsOn(Context.UI.Minimap))
    }

    private fun cellIndex(x: Int, z: Int) = z * CELLS + x

    /** Every region with nothing to read (no cache file, shared biomes or guesses): one grid for all, no biome and no height. */
    private val NOTHING_HERE by lazy { Grid(BiomeGrids.blank(), null, 0L) }

    private const val CHUNKS = REGION / 16
    private const val CELLS = REGION / 4

    /**
     * As many regions on screen as the overlay's guesses are kept fine for. 32 KB each for the
     * biomes, and on the surface 32 KB more for the heights; a region with nothing shares [NOTHING_HERE].
     */
    private const val MAX_GRIDS = OverlayBiomes.MAX_ON_SCREEN
    /** Regions kept coarse beyond the nearest [MAX_GRIDS] ([coarseGrids]), as many as the overlay's far guesses: 4 KB each. */
    private const val MAX_COARSE = OverlayBiomes.MAX_FAR
    /** A coarse grid's cell is this many fine ones across, as a shift: 16 blocks. */
    private const val COARSE = BiomeGrids.COARSE
    private const val MAX_SHOWN = 64
    /** At most this many regions on screen get a pixel per block. */
    private const val FINE_SHOWN = 16
    private const val MAX_GROUP = 32
    private val READERS = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(3, 6)
    private const val BUILDERS = 2
    private const val PER_TICK = 8
    /** Regions whose files are looked at each tick ([filesToCheck]). */
    private const val FILE_CHECKS = 48
    /** A square whose regions keep being read again is made again at most this often. */
    private const val REBUILD_MS = 1_500L
    private const val MAX_STALE = 4096
    private const val NO_HEIGHT: Short = Short.MIN_VALUE
    /** The height a block of unknown height is taken at, for the game's jitter. */
    private const val SEA_LEVEL = 63
    private const val SAVED_MAGIC = 0x534D4547
    private const val SAVED_FORMAT = 2
    /** How often, in ticks, [biomeAt]'s folders are worked out again: a setting or the world may have changed. */
    private const val FOLDERS_TICKS = 20

    /** How often the cache files of the regions on screen are looked at for changes. */
    private const val RECHECK_MS = 5_000L
    private const val WANT_MS = 500L
    private const val KEEP_CLOSED_MS = 30_000L
}
