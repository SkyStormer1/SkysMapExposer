package com.skystormer.skysmapexposer.biomes.journeymap

import com.skystormer.skysmapexposer.refresh
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.FrameBudget
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.biomes.BiomeColours
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.BiomeZoom
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.REGION
import com.skystormer.skysmapexposer.journeymap.JourneyMapMapMenus
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.overlay.RegionAges
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapRegionPicture
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapSquarePictures
import com.skystormer.skysmapexposer.packXZ
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.client.util.UIState
import journeymap.api.v2.common.Context
import journeymap.client.model.map.MapType
import journeymap.client.model.region.RegionImageSet
import net.minecraft.client.Minecraft
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.Executors

/**
 * The overlay's guessed biomes ([OverlayBiomes]) on JourneyMap's biome map, on the full screen and
 * the minimap, in the colours it paints them ([BiomeColours]): only where its own biome map has
 * nothing, so whatever you explored, downloaded or added shows as it is, and a guess goes once the
 * land under it is drawn. Pictures over the map ([JourneyMapSquarePictures]), under the biome tint; nothing is
 * written into JourneyMap's files. Off with the guesses themselves ([com.skystormer.skysmapexposer.Config.guessBiomes]).
 *
 * What its biome map has is read from the pictures it holds in memory, and from their files for
 * regions it does not hold: until a region's file is read, no guess is drawn over it.
 */
internal object JourneyMapGuessMap {

    private val pictures = JourneyMapSquarePictures("guesses", "guessed biomes", 1)

    private data class Region(val dimension: String, val x: Int, val z: Int)

    /** The [blocks] (z by x) JourneyMap's biome map has something in, of one region, from its picture of [stamp] as read at [at]. */
    private class Drawn(val blocks: BitSet, val stamp: Long, val at: Long) {
        val full = blocks.cardinality() == REGION * REGION
    }

    private val drawn = HashMap<Region, Drawn>()

    /** Regions whose picture is being read from its file. */
    private val reading = HashSet<Region>()

    private val reader = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer JourneyMap biome map", Thread.NORM_PRIORITY - 1))

    /** When JourneyMap last wrote each region of its biome map, listed off the client thread. */
    private var ages = RegionAges(reader, JourneyMapFiles.REGION_NAMES)

    /** Bumped on leaving, so a file read for the last world is thrown away when it arrives. */
    private var generation = 0

    /** The colours guesses are drawn in, opaque, looked up once a second, and a number for them as they are now. */
    private val colours = HashMap<ResourceKey<Biome>, Int>()
    private var coloursVersion = 0
    private var ticks = 0

    /** How far through its squares each map's look has got, of those it had when it began at [since]. */
    private class Look(val squares: List<JourneyMapSquarePictures.Square>, val since: Long) {
        var next = 0
    }

    private val looks = HashMap<Context.UI, Look>()
    private val lastActive = HashMap<Context.UI, Long>()

    /** Whether [state]'s map, open now, shows guesses. Client thread. */
    fun showing(state: UIState?): Boolean =
        state != null && state.active && state.mapType == Context.MapType.Biome && JourneyMapDimension.of(state)?.let(OverlayBiomes::guesses) == true

    /** Whether JourneyMap's biome map is known to have gaps in region ([x], [z]) of [dimension], for guesses to be read for. Client thread. */
    fun hasGaps(dimension: String, x: Int, z: Int): Boolean = drawn[Region(dimension, x, z)]?.full == false

    /** The regions of [dimension] among [squares] that JourneyMap's biome map has gaps in ([hasGaps]), nearest their middle first. Client thread. */
    fun gapsAmong(dimension: String, squares: Squares): List<Pair<Int, Int>> =
        drawn.entries.filter { (region, has) -> !has.full && region.dimension == dimension && squares.contains(region.x, region.z) }
            .map { (region, _) -> region.x to region.z }.sortedBy { (x, z) -> squares.distance(x, z) }

    fun tick(api: IClientAPI) {
        if (++ticks % 20 == 0) refreshColours()
        tickFor(api, Context.UI.Fullscreen, FrameBudget.WORLD_MAP_SLICE_NS)
        tickFor(api, Context.UI.Minimap, FrameBudget.MINIMAP_SLICE_NS)
    }

    /** JourneyMap's colours can be changed while you play. */
    private fun refreshColours() {
        if (colours.refresh(::opaque)) coloursVersion++
    }

    private fun opaque(biome: ResourceKey<Biome>): Int = BiomeColours.of(biome)?.let { it or OPAQUE } ?: 0

    private fun tickFor(api: IClientAPI, ui: Context.UI, slice: Long) {
        val now = System.currentTimeMillis()
        val state = api.getUIState(ui)
        if (!showing(state) || state == null) {
            // Kept while the map is closed for a moment; let go at once on another kind of map or with guesses off.
            val closedOnly = state != null && !state.active && now - (lastActive[ui] ?: 0L) <= KEEP_CLOSED_MS
            if (!closedOnly && pictures.anyOn(ui)) pictures.clear(ui)
            looks.remove(ui)
            return
        }
        lastActive[ui] = now
        val dimension = JourneyMapDimension.of(state) ?: return
        val session = Session.current
        val guesses = session?.server?.mapFor(dimension)?.let { OverlayBiomes.folder(session, it) } ?: return pictures.clear(ui)
        val bounds = JourneyMapMapMenus.areaOf(ui, state) ?: return
        val folder = JourneyMapFiles.dimensionFolder(dimension) ?: return
        val wanted = pictures.squares(dimension, null, bounds)
        pictures.retire(ui, wanted)

        // Each square looked at in turn, within a slice of each tick; round again every [LOOK_MS], or
        // at once when others are on screen.
        var look = looks[ui]
        if (look == null || look.squares != wanted || look.next >= wanted.size && now - look.since >= LOOK_MS) {
            look = Look(wanted, now).also { looks[ui] = it }
        }
        if (look.next >= wanted.size) return
        val map = BiomeMap(
            guesses, folder.resolve("biome"), JourneyMapFiles.heldRegions(folder), MapType.biome(levelKey(dimension)), now, look.since, System.nanoTime() + slice,
        )
        while (look.next < wanted.size && System.nanoTime() < map.until && decide(wanted[look.next], ui, map)) look.next++
        if (drawn.size > MAX_REMEMBERED) drawn.values.removeIf { now - it.at > FORGET_MS }
    }

    /**
     * What squares are decided against this tick: the folders of the guesses and of JourneyMap's biome
     * map, and the regions of it in memory; and the look they are part of, begun at [since], with time
     * for it [until] then (nanoseconds).
     */
    private class BiomeMap(
        val guesses: Path, val folder: Path, val held: Map<Long, RegionImageSet>, val type: MapType, val now: Long, val since: Long, val until: Long,
    ) {
        /** Pictures in memory gone through this tick: always one, so a look always gets on. */
        var scanned = 0
    }

    /**
     * Has [square]'s picture made again if its guesses, or what JourneyMap's map has there, changed since
     * it was. False if the tick's time ran out first: zoomed out, a square is of many regions, and it is
     * gone on with next tick.
     */
    private fun decide(square: JourneyMapSquarePictures.Square, ui: Context.UI, map: BiomeMap): Boolean {
        if (pictures.isBuilding(square, ui)) return true
        square.forEachRegion { x, z ->
            val region = Region(square.dimension, x, z)
            if (toScan(region, map) == null) return@forEachRegion
            if (map.scanned > 0 && System.nanoTime() > map.until) return false
            scan(region, map)
        }
        // Its regions' guesses and the ring around them, which the game's jitter reaches into at the edges.
        val near = HashMap<Long, BiomeGrids.Grid>()
        var stamp = 0L
        for (dz in -1..square.group) for (dx in -1..square.group) {
            val x = square.x * square.group + dx
            val z = square.z * square.group + dz
            val grid = OverlayBiomes.grid(map.guesses, x, z)
            stamp = stamp * PRIME + System.identityHashCode(grid)
            if (grid != null) near[packXZ(x, z)] = grid
        }
        var any = false
        val covered = HashMap<Long, BitSet>()
        square.forEachRegion { x, z ->
            val has = drawnIn(Region(square.dimension, x, z), map)
            if (has == null || has.full || packXZ(x, z) !in near) {
                stamp = stamp * PRIME + 7
            } else {
                any = true
                covered[packXZ(x, z)] = has.blocks
                stamp = stamp * PRIME + System.identityHashCode(has.blocks)
            }
        }
        val old = pictures[square, ui]
        if (old != null && old.stamp == stamp && old.version == coloursVersion) return true
        if (!any) {
            pictures.putNothing(square, ui, stamp, coloursVersion)
            return true
        }

        for (grid in near.values) for (biome in grid.palette) colours.getOrPut(biome) { opaque(biome) }
        val version = coloursVersion
        val inColours = HashMap(colours)
        val seed = BiomeZoom.seed()
        pictures.build(square, ui, stamp, version, { version == coloursVersion }) {
            JourneyMapBiomes.picture(square, near.mapValues { (_, grid) -> JourneyMapBiomeGrids.Grid(grid, null, 0L) }, inColours, seed) { x, z -> isGap(covered, x, z) }
        }
        return true
    }

    /** JourneyMap's picture of [region] in memory and its stamp, if it is to be gone through (again). */
    private fun toScan(region: Region, map: BiomeMap): Pair<com.mojang.blaze3d.platform.NativeImage, Long>? {
        val holder = map.held[packXZ(region.x, region.z)]?.getExistingHolder(map.type) ?: return null
        val image = holder.image ?: return null
        val stamp = holder.imageTimestamp * 31 + System.identityHashCode(image)
        val known = drawn[region]
        // Looked at again now and then too: around you it is drawn into as you go. Once in a look, however
        // often it changes meanwhile and however long that takes, for the look to come to its end.
        val fresh = known != null && (known.at >= map.since || known.stamp == stamp && map.now - known.at < HELD_MS)
        return if (fresh) null else image to stamp
    }

    private fun scan(region: Region, map: BiomeMap) {
        val (image, stamp) = toScan(region, map) ?: return
        map.scanned++
        val width = image.width
        val height = image.height
        keep(region, drawn[region], stamp, map.now, blocksOf { x, z -> image.getPixel(x * width / REGION, z * height / REGION) })
    }

    /** Whether block ([x], [z]) is in a region of [covered] (what JourneyMap's map has, by region), where it has nothing. */
    fun isGap(covered: Map<Long, BitSet>, x: Int, z: Int): Boolean {
        val blocks = covered[packXZ(BiomeGrids.regionOf(x), BiomeGrids.regionOf(z))] ?: return false
        return !blocks[Math.floorMod(z, REGION) * REGION + Math.floorMod(x, REGION)]
    }

    /** What JourneyMap's biome map has in [region]; null until that is known. */
    private fun drawnIn(region: Region, map: BiomeMap): Drawn? {
        val known = drawn[region]
        // Gone through already ([decide]).
        if (map.held[packXZ(region.x, region.z)]?.getExistingHolder(map.type)?.image != null) return known
        if (!ages.isKnown(map.folder)) return known
        val minute = ages.minuteOf(map.folder, region.x, region.z)
        if (minute == 0) {
            // No file, or one written since they were listed: what was last seen in memory holds until the next listing.
            if (known != null && !known.blocks.isEmpty && map.now - known.at < LISTED_MS) return known
            return if (known?.stamp == 0L) known else keep(region, known, 0L, map.now, NOTHING)
        }
        // A file written this very minute may be written again within it: read again a little later.
        val stamp = -minute.toLong()
        val settled = known != null && known.stamp == stamp && (Clock.minutesOf(known.at) > minute || map.now - known.at < UNSETTLED_MS)
        if (!settled && reading.size < MAX_READING && reading.add(region)) {
            val generation = generation
            reader.execute {
                val pixels = JourneyMapFiles.read(JourneyMapFiles.regionFile(map.folder, region.x, region.z))
                // One that does not read is left alone: nothing is drawn over it.
                val blocks = if (pixels == null) EVERYTHING else blocksOf { x, z -> pixels[z * REGION + x] }
                Minecraft.getInstance().execute {
                    if (generation != this.generation) return@execute
                    reading.remove(region)
                    keep(region, drawn[region], stamp, System.currentTimeMillis(), blocks)
                }
            }
        }
        return known
    }

    /** The same blocks as before are kept as the same set, so a square's stamp stands. */
    private fun keep(region: Region, known: Drawn?, stamp: Long, at: Long, blocks: BitSet): Drawn =
        Drawn(if (known?.blocks == blocks) known.blocks else if (blocks.isEmpty) NOTHING else blocks, stamp, at).also { drawn[region] = it }

    /**
     * The blocks of a region with something, by the pixel [at] a block (x, z) of it. Exact, as BlueMap's
     * land can end partway through a chunk, but looked at in cells of 4 blocks: one with something in
     * every corner is taken as full, in none as empty, and only the others are gone through.
     */
    fun blocksOf(at: (Int, Int) -> Int): BitSet {
        val blocks = BitSet(REGION * REGION)
        fun has(x: Int, z: Int) = at(x, z) ushr 24 != 0
        for (z in 0 until REGION step 4) for (x in 0 until REGION step 4) {
            val corners = (0..3).count { has(x + (it and 1) * 3, z + (it shr 1) * 3) }
            if (corners == 0) continue
            for (row in z until z + 4) {
                if (corners == 4) blocks.set(row * REGION + x, row * REGION + x + 4)
                else for (column in x until x + 4) if (has(column, row)) blocks.set(row * REGION + column)
            }
        }
        return blocks
    }

    /** [ui]'s guesses on [dimension]'s biome map, for [com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapPictures] to draw. */
    fun pictures(ui: Context.UI, dimension: String): List<JourneyMapRegionPicture> = pictures.on(ui, dimension)

    /** Leaving a world. */
    fun forget() {
        generation++
        pictures.forget()
        drawn.clear()
        reading.clear()
        looks.clear()
        colours.clear()
        ages = RegionAges(reader, JourneyMapFiles.REGION_NAMES)
    }

    private const val OPAQUE = 0xFF shl 24
    private const val PRIME = 1_000_003L

    /** Shared, never changed. */
    private val NOTHING = BitSet(0)
    private val EVERYTHING = BitSet(REGION * REGION).apply { set(0, REGION * REGION) }

    private const val LOOK_MS = 500L
    private const val HELD_MS = 2_000L
    /** Longer than the files' listing is kept ([RegionAges]). */
    private const val LISTED_MS = 90_000L
    private const val UNSETTLED_MS = 10_000L
    private const val MAX_READING = 16
    private const val KEEP_CLOSED_MS = 30_000L
    private const val MAX_REMEMBERED = 20_000
    private const val FORGET_MS = 10 * 60_000L
}
