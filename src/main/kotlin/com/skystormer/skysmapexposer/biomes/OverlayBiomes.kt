package com.skystormer.skysmapexposer.biomes

import com.skystormer.skysmapexposer.AskAgain
import com.skystormer.skysmapexposer.zOf
import com.skystormer.skysmapexposer.xOf
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.download.MapBorder
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.TileStore
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/**
 * Biomes guessed for the BlueMap overlay where your map knows none, so that the biome highlight
 * and the biome under the mouse work there too: guessed as a download guesses them ([BiomeGuide],
 * from BlueMap's finest tiles), a region at a time, on a thread of its own. Only where BlueMap has
 * something and your map has nothing: Xaero and JourneyMap show their own biomes at every zoom.
 *
 * - The regions on screen come first, nearest the middle first, at any zoom ([want]): those guessed
 *   before are read from disk at once, the rest guessed. The maps ask only for regions they have
 *   gaps in.
 * - Then every region BlueMap has anything in that your map has no file for, inside the world
 *   border ([sweep], after joining, as [MapPrep] finds them), so it is all guessed once, nearest
 *   BlueMap's start first, while the game is not busy. A region you have mapped part of is guessed
 *   when it comes on screen, where its gaps can be seen.
 * - A guess is made once. It is made again only to fill in what BlueMap had nothing for when it
 *   was made: each guess notes the finest tiles it was made from ([FROM]), "" for those BlueMap had
 *   nothing in, and is made again once the tile cache holds a picture for one of those, whether
 *   seen arriving ([tileChanged]), or BlueMap says it rendered it ([rendered], off screen too). A changed picture of land already
 *   guessed changes nothing: building does not change biomes.
 *
 * Kept apart from your map: in this mod's folder for the server, one small file per region of a
 * BlueMap map ([BiomeGrids]), never in Xaero's or JourneyMap's files. Nothing that reads your map
 * (Map Sync, shared map files, backups) sees a guess, and wherever your map has a biome, explored
 * or already guessed by a download, it is used and the guess is not.
 */
object OverlayBiomes {

    /** One BlueMap map of a server to guess from, and where its guesses go. */
    private class Source(
        val folder: Path, val blueMap: BlueMap, val tiles: TileStore, val mapId: String, val dimensionId: String, val tileSize: Int,
    )

    /**
     * [regions] (packed x, z) of [source], nearest first: those on screen, or a whole map ([sweep]);
     * and [far], regions on screen beyond those, only read, coarse.
     */
    private class Wanted(val source: Source, val regions: List<Long>, val far: List<Long> = emptyList())

    /**
     * A region's guesses read or made, or [MISSING] where there are none yet, with when they were
     * made, and whether BlueMap's picture under them has changed since ([stale]): shown until made again.
     */
    private class Kept(val grid: BiomeGrids.Grid?, val madeAt: Long, val stale: Boolean = false, val holes: Set<Long> = emptySet())

    private val kept = ConcurrentHashMap<Path, Kept>()

    /**
     * Coarse copies ([BiomeGrids.Grid.coarse]) of the guesses of regions on screen beyond the
     * nearest [MAX_ON_SCREEN], zoomed far out, read from their files and never guessed here ([sweep]
     * guesses them): [BiomeGrids.EMPTY] where there are none. At most [MAX_FAR].
     */
    private val far = ConcurrentHashMap<Path, BiomeGrids.Grid>()

    /** The far regions last asked about ([want]): kept when room is made. */
    @Volatile private var askedFar: Set<Path> = emptySet()
    private val failed = AskAgain<Path> { RETRY_MS }

    private val wanted = AtomicReference<Wanted?>()
    @Volatile private var sweeping: Wanted? = null

    /**
     * The regions BlueMap has anything in, by map folder, as its [sweep] found them, and those the
     * tile cache has since held a picture under ([mayGuess]): regions on screen outside them are not
     * guessed, as there is nothing to guess from, only empty answers to ask for. A map not swept
     * (map preparation off): every region on screen is.
     */
    private val withTiles = ConcurrentHashMap<Path, MutableSet<Long>>()

    /** Regions on screen found to have nothing under them ([mayGuess]), and when: not asked about again for [RETRY_MS]. */
    private val empty = AskAgain<Path> { RETRY_MS }
    private val running = AtomicBoolean()
    private val worker = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer overlay biomes"))

    /** Loads a region's tiles at once for the worker ([LowresSource.loadAhead]); BlueMap's own limit on requests still holds. */
    private val tileLoaders = Executors.newFixedThreadPool(TILE_LOADERS, daemonThreads("SkysMapExposer overlay biome tiles"))

    /** The tiles of the map last guessed from, kept for the next region; worker thread only. */
    private var source: Pair<Path, LowresSource>? = null

    /** Set when a tile changes: [source] is let go of before the next guess. */
    @Volatile private var tilesChanged = false

    /**
     * Whether each tile [source] loaded had a picture: false where BlueMap had nothing, so one of those
     * arriving lets the held tiles go ([pictureArrived]). Written by the worker and its [tileLoaders], read on any.
     */
    private val loadedPictures = ConcurrentHashMap<Long, Boolean>()

    /** Bumped whenever a region's guesses arrive, so pictures made without them are made again. */
    @Volatile var version = 0
        private set

    /** Whether biomes can be guessed in [dimensionId]: switched on, and a guide for it ([BiomeGuide], the overworld so far). */
    fun guesses(dimensionId: String): Boolean = Config.guessBiomes && BiomeGuide.has(dimensionId)

    /** Where [mapId]'s guesses are kept for [session]'s server. */
    fun folder(session: Session, mapId: String): Path = session.blueMapFolder.resolve("biome-guesses").resolve(SafeFiles.name(mapId))

    private fun file(folder: Path, regionX: Int, regionZ: Int): Path = folder.resolve("$regionX,$regionZ.biomes")

    /** Beside a region's guesses: the finest tiles they were made from, by `x_z`, and the SHA-1 of each ("" for none). */
    private fun fromFile(path: Path): Path = path.resolveSibling(path.fileName.toString().removeSuffix(".biomes") + FROM)

    /**
     * Region ([regionX], [regionZ])'s guesses, or null if none are made or read yet (or none could
     * be): coarse ([BiomeGrids.Grid.shift]) for a region asked for only as far ([want]). Any thread,
     * and never reads a file: [want] has them read or made on this object's thread.
     */
    fun grid(folder: Path, regionX: Int, regionZ: Int): BiomeGrids.Grid? {
        val path = file(folder, regionX, regionZ)
        return kept[path]?.grid?.takeUnless { it.isEmpty } ?: far[path]?.takeUnless { it.isEmpty }
    }

    /**
     * Region ([regionX], [regionZ])'s guesses and when they were made, those kept in memory or else
     * read from its file without keeping them: for a map drawing more regions than are kept
     * ([MAX_KEPT]), zoomed far out. (null, 0) where there are none. Any thread but the client's.
     */
    fun read(folder: Path, regionX: Int, regionZ: Int): Pair<BiomeGrids.Grid?, Long> {
        val path = file(folder, regionX, regionZ)
        kept[path]?.let { if (it.madeAt != 0L) return it.grid?.takeUnless { grid -> grid.isEmpty } to it.madeAt }
        val time = BiomeGrids.fileTime(path)
        if (time == 0L) return null to 0L
        return BiomeGrids.read(path).takeUnless { it.isEmpty } to time
    }

    /** When region ([regionX], [regionZ])'s guesses file was last written, or 0 if there is none. Reads the disk. */
    fun fileTime(folder: Path, regionX: Int, regionZ: Int): Long = BiomeGrids.fileTime(file(folder, regionX, regionZ))

    /** When region ([regionX], [regionZ])'s guesses were made, or 0 if there are none read or made yet. Any thread. */
    fun madeAt(folder: Path, regionX: Int, regionZ: Int): Long = kept[file(folder, regionX, regionZ)]?.madeAt ?: 0L

    /** The region last read for [named], with its guesses: moving the mouse about one region reads it once. */
    @Volatile private var lastNamed: Pair<Path, BiomeGrids.Grid?>? = null

    /**
     * The biome guessed for block ([x], [z]), for the line under the mouse: from memory, or else
     * read from its region's file, as zoomed far out the map shows more regions than are kept.
     * Any thread, but it may read a file: best off the client thread (JourneyMap's biome under the
     * mouse, [com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapBiomes.biomeAt], says where it is not).
     */
    fun named(folder: Path, x: Int, z: Int): ResourceKey<Biome>? = biomeAt(folder, x, z) ?: BiomeGrids.atWorldBlock(x, z) { regionX, regionZ ->
        val path = file(folder, regionX, regionZ)
        // Remembered with no guesses too, or a region with none would be read again at every move of the mouse.
        val last = lastNamed
        if (last != null && last.first == path) last.second else read(folder, regionX, regionZ).first.also { lastNamed = path to it }
    }

    /** The biome guessed for block ([x], [z]), or null. Any thread. */
    fun biomeAt(folder: Path, x: Int, z: Int): ResourceKey<Biome>? = BiomeGrids.atWorldBlock(x, z) { regionX, regionZ -> grid(folder, regionX, regionZ) }

    /** A biome to name under the mouse, and whether it is the overlay's guess. */
    class Named(val biome: ResourceKey<Biome>, val guessed: Boolean) {
        /** Its name, marked as a guess where it is one ([marked]). */
        val text: String get() = marked(BiomePicks.nameOf(biome), guessed)
    }

    /**
     * What both maps name under the mouse: [known], the map's own biome or a shared file's, where
     * there is one; else the overlay's [guess], as a guess. Null where there is neither.
     */
    inline fun knownOrGuess(known: ResourceKey<Biome>?, guess: () -> ResourceKey<Biome>?): Named? =
        known?.let { Named(it, guessed = false) } ?: guess()?.let { Named(it, guessed = true) }

    /** [name] marked "(guessed)" if [guessed], as both maps word a guess; no name stays none. */
    fun marked(name: String, guessed: Boolean): String =
        if (guessed && name.isNotEmpty()) Ui.text("skysmapexposer.map.guessed_biome", name) else name

    /**
     * Whether guesses made at [madeAt] from tiles [from] (`x_z` to [noteFor]'s note, "" or [MISSED]
     * where BlueMap had nothing; files from before 1.11 also have a SHA-1 where it had something,
     * which counts as land; null for guesses made before any was noted) should be made again: none
     * made yet, or [stored], the tile cache's SHA-1 for a tile ("" for nothing, null if it holds
     * none), has a picture where BlueMap had nothing, so there is more to guess. A tile whose
     * picture changed is no reason: the land under it was guessed already.
     */
    fun isStale(from: Map<String, String>?, madeAt: Long, stored: (Int, Int) -> String?): Boolean {
        if (madeAt == 0L) return true
        for (tile in holesIn(from)) if (!stored(xOf(tile), zOf(tile)).isNullOrEmpty()) return true
        return false
    }

    /** The tiles of [from] BlueMap had nothing in when the guesses were made, packed. */
    private fun holesIn(from: Map<String, String>?): Set<Long> {
        if (from == null) return emptySet()
        val holes = HashSet<Long>()
        for ((name, hash) in from) {
            if (hash.isNotEmpty() && hash != MISSED) continue
            val x = name.substringBefore('_').toIntOrNull() ?: continue
            val z = name.substringAfter('_').toIntOrNull() ?: continue
            holes.add(packXZ(x, z))
        }
        return holes
    }

    private fun readFrom(path: Path): Map<String, String>? {
        val file = fromFile(path)
        if (!Files.exists(file)) return null
        return try {
            val properties = SafeFiles.readProperties(file)
            properties.stringPropertyNames().associateWith { properties.getProperty(it) }
        } catch (e: Exception) {
            null
        }
    }

    /** Stale: a tile it had nothing in that BlueMap has something in now, as the tile cache holds it or BlueMap's index says ([discovered]). */
    private fun stale(source: Source, from: Map<String, String>?, madeAt: Long): Boolean =
        isStale(from, madeAt) { x, z ->
            val stored = source.tiles.storedHash(TileStore.Key(source.mapId, 1, x, z))
            // Only a tile noted plainly empty: one BlueMap's index already had ([MISSED]) waits for a picture in the cache.
            if (stored.isNullOrEmpty() && from?.get("${x}_$z") == "" && isDiscovered(source.folder, packXZ(x, z))) DISCOVERED else stored
        }

    private fun stale(source: Source, path: Path, madeAt: Long): Boolean = stale(source, if (madeAt == 0L) null else readFrom(path), madeAt)

    /** What is kept for [path], read from the file the first time. This object's thread only. */
    private fun keptOf(source: Source, path: Path): Kept = kept[path] ?: run {
        val time = BiomeGrids.fileTime(path)
        val from = if (time == 0L) null else readFrom(path)
        val grid = if (time == 0L) null else BiomeGrids.read(path)
        // One that does not read is guessed again.
        val read = if (grid == null || grid === BiomeGrids.UNREADABLE) MISSING else Kept(grid, time, stale(source, from, time), holesIn(from))
        if (kept.size >= MAX_KEPT) letGo()
        kept[path] = read
        if (read.grid != null) arrived()
        read
    }

    /** When [version] was last bumped, and whether guesses read since wait for the next. Worker thread only. */
    private var bumpedAt = 0L
    private var unannounced = false

    /**
     * Guesses were read: [version] is bumped at most every [ANNOUNCE_MS] while many are read at
     * once, as each bump has JourneyMap look over its files for every region on screen. [announce]
     * bumps it for those read since.
     */
    private fun arrived() {
        unannounced = true
        if (System.currentTimeMillis() - bumpedAt >= ANNOUNCE_MS) announce()
    }

    private fun announce() {
        if (!unannounced) return
        unannounced = false
        bumpedAt = System.currentTimeMillis()
        version++
    }

    /** The regions last asked about ([want]), on screen just then: kept when room is made. */
    @Volatile private var asked: Set<Path> = emptySet()

    /**
     * Makes room: lets go of regions with no guesses first, then of any not last asked about, down
     * to three quarters full. Letting go of all of them at once took the guessed tint off every
     * region on screen until it was zoomed in on again, and had JourneyMap's tint read every region again.
     */
    private fun letGo() {
        val keep = asked
        // None made yet, or made with none (BlueMap had nothing there): only a file read to get back.
        kept.entries.removeIf { it.value.grid?.isEmpty != false && it.key !in keep }
        val paths = kept.keys.iterator()
        while (kept.size > MAX_KEPT * 3 / 4 && paths.hasNext()) if (paths.next() !in keep) paths.remove()
    }

    private fun sourceOf(session: Session, dimensionId: String, mapId: String, tileSize: Int) =
        Source(folder(session, mapId), session.blueMap, session.tiles, mapId, dimensionId, tileSize)

    private fun needsGuess(known: Kept, path: Path, now: Long): Boolean =
        (known.madeAt == 0L || known.stale) && failed.due(path, now)

    private var lookedAt = 0L

    /** Whether to look at what is on screen again, for [wantOnScreen]: every [LOOK_MS]. Client thread. */
    fun mayLook(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lookedAt < LOOK_MS) return false
        lookedAt = now
        return true
    }

    /**
     * Asks for guesses ([want]) for what a map has [onScreen], the regions nearest its middle first: for
     * the nearest [MAX_ON_SCREEN] those the map [hasGaps] in, and of the rest the [far] ones, asked
     * only when there are more than that.
     *
     * At any zoom: guesses made before are read from disk, so they show zoomed out too.
     */
    internal fun wantOnScreen(
        session: Session, dimensionId: String, mapId: String, onScreen: Squares, far: () -> List<Pair<Int, Int>>, hasGaps: (x: Int, z: Int) -> Boolean,
    ) {
        val nearest = onScreen.nearestFirst(MAX_ON_SCREEN)
        val near = nearest.filter { (x, z) -> hasGaps(x, z) }
        val beyond = if (onScreen.count <= MAX_ON_SCREEN) emptyList() else nearest.toHashSet().let { seen -> far().filter { it !in seen } }
        want(session, dimensionId, mapId, near, beyond)
    }

    /**
     * Has [regions] ((x, z) pairs, nearest first) of [dimensionId] read, or guessed from
     * [session]'s BlueMap map [mapId] where they are not yet, before anything else and in place of
     * whatever was asked for before. At most [MAX_ON_SCREEN] of them. Then [farRegions], those on
     * screen beyond them zoomed far out, read coarse (at most [MAX_FAR]), so the whole screen has
     * its guesses ([grid]). Client thread.
     */
    fun want(session: Session, dimensionId: String, mapId: String, regions: List<Pair<Int, Int>>, farRegions: List<Pair<Int, Int>> = emptyList()) {
        if (!guesses(dimensionId)) return
        val layout = session.layout(mapId) ?: return
        val folder = folder(session, mapId)
        val now = System.currentTimeMillis()
        val near = regions.asSequence().take(MAX_ON_SCREEN)
        asked = near.mapTo(HashSet()) { (x, z) -> file(folder, x, z) }
        // Those not read yet go too: their files are read on this object's thread, not the game's.
        val left = near.filter { (x, z) ->
            val path = file(folder, x, z)
            val known = kept[path]
            known == null || (needsGuess(known, path, now) && empty.due(path, now))
        }.map { (x, z) -> packXZ(x, z) }.toList()
        val farAsked = farRegions.asSequence().take(MAX_FAR)
        askedFar = farAsked.mapTo(HashSet()) { (x, z) -> file(folder, x, z) }
        val farLeft = farAsked.filter { (x, z) -> file(folder, x, z).let { !far.containsKey(it) && kept[it]?.grid == null } }.map { (x, z) -> packXZ(x, z) }.toList()
        val nothing = left.isEmpty() && farLeft.isEmpty()
        wanted.set(if (nothing) null else Wanted(sourceOf(session, dimensionId, mapId, layout.tileSize), left, farLeft))
        // A sweep paused outside a world ([sweepOne]) goes on too.
        if (!nothing || sweeping != null) start()
    }

    /** Reads far region [path]'s guesses coarse, unless they are in memory already. This object's thread only. */
    private fun readFar(path: Path) {
        if (far.containsKey(path) || kept[path]?.grid != null) return
        if (far.size >= MAX_FAR) {
            val keep = askedFar
            far.keys.removeIf { it !in keep }
            if (far.size >= MAX_FAR) return
        }
        val grid = if (BiomeGrids.fileTime(path) == 0L) BiomeGrids.EMPTY else BiomeGrids.read(path).coarse()
        far[path] = grid
        if (!grid.isEmpty) arrived()
    }

    /**
     * Has every region over [finest] (BlueMap's finest tiles with anything in them, [tileSize]
     * blocks a side) of [session]'s map [mapId] guessed where it is not yet or BlueMap has changed
     * since, nearest block ([centreX], [centreZ]) first, after what is on screen. In place of the
     * map swept before. True if it is set going, or the dimension has no biomes to guess; false if refused for now
     * (which regions your map has could not be told, or you left). Any thread.
     */
    fun sweep(session: Session, dimensionId: String, mapId: String, tileSize: Int, finest: Collection<Pair<Int, Int>>, centreX: Int, centreZ: Int): Boolean {
        if (!guesses(dimensionId)) return true
        val regions = HashSet<Long>()
        for ((x, z) in finest) for ((rx, rz) in BlueMapPicture.regionsInTile(x, z, tileSize)) regions.add(packXZ(rx, rz))
        val limits = limitsFor(dimensionId) ?: return false
        if (limits.mapped == null) {
            // Every region would be guessed, those your map has too: left to the regions on screen.
            Log.info("Not guessing the biomes of BlueMap map '{}' in the background: which regions your map has could not be told ({})", mapId, limits.notMappedBecause)
            return false
        }
        val inside = regions.filterTo(HashSet(), limits::inside)
        val unmapped = inside.filter { it !in limits.mapped }
        val ordered = unmapped.sortedBy {
            Squares.distance(xOf(it), zOf(it), BlueMapPicture.REGION, centreX.toDouble(), centreZ.toDouble())
        }
        val index = LongOpenHashSet(finest.size).apply { for ((x, z) in finest) add(packXZ(x, z)) }
        // The edge of BlueMap's map, where it may have been part way through rendering, or render more:
        // tiles with a side neighbour it has nothing in, watched from the start ([rendered]).
        val edges = LongOpenHashSet().apply {
            for ((x, z) in finest) {
                if (packXZ(x + 1, z) !in index || packXZ(x - 1, z) !in index || packXZ(x, z + 1) !in index || packXZ(x, z - 1) !in index) add(packXZ(x, z))
            }
        }
        // Checked and put in place under the lock [forget] takes: leaving (the session ended first,
        // then [forget]) can't come between them, so a server you left is never swept.
        synchronized(sweepLock) {
            if (Session.current !== session) return false
            val source = sourceOf(session, dimensionId, mapId, tileSize)
            borders[source.folder] = limits
            withTiles[source.folder] = ConcurrentHashMap.newKeySet<Long>().apply { addAll(inside) }
            sources[source.folder] = source
            discovered[source.folder] = index
            partial[source.folder] = edges
            sweeping = Wanted(source, ordered)
        }
        Log.info(
            "Looking over the biome guesses of {} regions of BlueMap map '{}' in the background: of its {}, {} past the world border ({}), {} that your map has",
            ordered.size, mapId, regions.size, regions.size - inside.size, limits.border?.from ?: "none known", inside.size - unmapped.size,
        )
        start()
        return true
    }

    /**
     * BlueMap's finest tile [key] of [session], already in the tile cache, changed or went empty: the
     * tiles held for guessing may be the old picture, and the land may be new ([rendered]). A hole it
     * fills is marked when its picture arrives ([pictureArrived]). Any thread.
     */
    fun tileChanged(session: Session, key: TileStore.Key) {
        tilesChanged = true
        rendered(session, key)
    }

    /**
     * Kept regions under finest tile ([tileX], [tileZ]) of [folder], [tileSize] blocks a side, whose
     * guesses were made where that tile had nothing: marked to be guessed again, as it has a picture
     * now. Any thread.
     */
    private fun holeFilled(folder: Path, tileX: Int, tileZ: Int, tileSize: Int) {
        val tile = packXZ(tileX, tileZ)
        for ((x, z) in BlueMapPicture.regionsInTile(tileX, tileZ, tileSize)) {
            kept.computeIfPresent(file(folder, x, z)) { _, known ->
                if (fillsHole(known.madeAt, known.holes, tile)) Kept(known.grid, known.madeAt, true, known.holes) else known
            }
        }
    }

    /** Whether a picture of finest tile [tile] (packed) makes guesses made at [madeAt] with [holes] (tiles BlueMap had nothing in) worth making again. */
    fun fillsHole(madeAt: Long, holes: Set<Long>, tile: Long): Boolean = madeAt != 0L && tile in holes

    /**
     * The maps swept this session ([sweep]), by folder: what [rendered] guesses with. Only these:
     * a map not swept (preparing off, another dimension shown) has no index of what BlueMap has.
     */
    private val sources = ConcurrentHashMap<Path, Source>()

    /**
     * BlueMap's index, by folder: the finest tiles it has anything in (packed), as its coarsest
     * tiles showed them at [sweep], and each it rendered since ([rendered]). As big as BlueMap's map,
     * whatever lies beyond it: what has nothing is never kept, so a world with no border costs no more.
     * Guarded by itself.
     */
    private val discovered = ConcurrentHashMap<Path, LongOpenHashSet>()

    private fun isDiscovered(folder: Path, tile: Long): Boolean = discovered[folder]?.let { synchronized(it) { tile in it } } == true

    /**
     * Tiles BlueMap is rendering that are worth guessing under once it is done ([rendered]), by
     * folder and tile (packed), with when it last saved them. Usually a handful, new land being
     * rendered; at most [MAX_SETTLING], as a whole new area rendered at once is thousands.
     */
    private val settling = ConcurrentHashMap<Pair<Path, Long>, Long>()

    /** Tries that failed in a row for each settled tile: given up on at [MAX_RENDER_FAILURES]. */
    private val renderFailures = Tries<Pair<Path, Long>>(MAX_RENDER_FAILURES)

    /** Tries that failed in a row, by key: given up on at [max] in a row, and counted afresh if it comes up again. Any thread. */
    internal class Tries<K : Any>(private val max: Int) {
        private val failures = ConcurrentHashMap<K, Int>()

        /** Notes a failed try of [key]: true to try again, false when it is given up on. */
        fun failed(key: K): Boolean {
            if (failures.merge(key, 1, Int::plus)!! < max) return true
            failures.remove(key)
            return false
        }

        fun succeeded(key: K) {
            failures.remove(key)
        }

        fun clear() = failures.clear()
    }

    /**
     * Tiles whose regions still had cells with nothing under them when last guessed, by folder: the
     * edge of BlueMap's map, where more may be rendered. Watched like new ones ([rendered]). As many
     * as the edge of BlueMap's map is long. Guarded by itself.
     */
    private val partial = ConcurrentHashMap<Path, LongOpenHashSet>()

    private val wake = Executors.newSingleThreadScheduledExecutor(daemonThreads("SkysMapExposer overlay biomes wake"))
    private val wakeSet = AtomicBoolean(false)

    /** Starts the worker once the soonest settling tile has been quiet for [SETTLE_MS]. */
    private fun wakeLater() {
        if (wakeSet.compareAndSet(false, true)) wake.schedule({
            wakeSet.set(false)
            if (settling.isNotEmpty()) start()
        }, SETTLE_MS + 500, TimeUnit.MILLISECONDS)
    }

    /**
     * BlueMap saved its finest tile [key] of [session] (said live by BlueMap, on screen or not, or
     * seen by the tile cache: [pictureArrived]). A tile new to BlueMap's index ([discovered]), or at
     * the edge of what is guessed ([partial]), is watched until BlueMap stops saving it, as it saves
     * a tile many times while rendering the land in it; then the regions under it, inside the border
     * and with nothing of your map's, are guessed again ([renderedOne]). Any other tile is rebuilt
     * land, whose biomes are guessed already. Any thread; reads no file.
     */
    fun rendered(session: Session, key: TileStore.Key) {
        if (key.lod != 1) return
        val folder = folder(session, key.map)
        val source = sources[folder] ?: return
        if (!guesses(source.dimensionId)) return
        val limits = borders[folder] ?: return
        val index = discovered[folder] ?: return
        val tile = packXZ(key.x, key.z)
        val watched = Pair(folder, tile)
        if (!settling.containsKey(watched)) {
            val known = synchronized(index) { tile in index }
            val edge = partial[folder]?.let { synchronized(it) { tile in it } } == true
            if (known && !edge) return
            val any = BlueMapPicture.regionsInTile(key.x, key.z, source.tileSize).any { (x, z) -> packXZ(x, z).let { limits.inside(it) && limits.mapped?.contains(it) == false } }
            if (!any) {
                synchronized(index) { index.add(tile) }
                return
            }
            if (settling.size >= MAX_SETTLING) return
        }
        settling[watched] = System.currentTimeMillis()
        wakeLater()
    }

    /**
     * A new picture of BlueMap's tile [key] of [session] reached the tile cache ([TileStore.pictureArrived]),
     * already read ([source]), live updates or not: a finest tile with something in it is a tile BlueMap has ([rendered]); a
     * coarsest one says which finest tiles under it have anything, and those new to BlueMap's index
     * are too. So the index grows with BlueMap's map zoomed in or out. Any thread.
     */
    fun pictureArrived(session: Session, key: TileStore.Key, source: IntArray) {
        val folder = folder(session, key.map)
        val layout = session.layout(key.map)
        // A finest tile's first picture too, not only a change: a region guessed while BlueMap had
        // nothing here, then zoomed in on once it has, is guessed again without rejoining.
        if (key.lod == 1 && layout != null) holeFilled(folder, key.x, key.z, layout.tileSize)
        // And the tiles held for guessing let go of if they hold this one as empty (a hole the tile
        // cache never had on disk, so [tileChanged] is not called): a guess made again from them
        // would take the hole for land and never be made again. Any other arriving tile leaves them be.
        if (key.lod == 1 && loadedPictures[packXZ(key.x, key.z)] == false) tilesChanged = true
        val index = discovered[folder] ?: return
        if (key.lod == 1) {
            rendered(session, key)
            return
        }
        layout ?: return
        if (key.lod != layout.lodCount) return
        val under = HashSet<Pair<Int, Int>>()
        try {
            BlueMapPicture.finestTilesIn(BlueMapPicture.decode(key.x, key.z, layout.tileSize, source), layout.blocksPerPixel(key.lod), layout.tileSize, under)
        } catch (e: Exception) {
            // Read at another tile size (the map's settings changed meanwhile): nothing to tell from it.
            return
        }
        val fresh = synchronized(index) { under.filter { (x, z) -> packXZ(x, z) !in index } }
        for ((x, z) in fresh) rendered(session, TileStore.Key(key.map, 1, x, z))
    }

    /**
     * Guesses again the regions under a tile BlueMap has stopped saving ([rendered]), checking the
     * tile with BlueMap rather than any cache in between. Only then is it in BlueMap's index; one that
     * could not be guessed waits for another try. False once no tile is ready. Worker thread only.
     */
    private fun renderedOne(): Boolean {
        val now = System.currentTimeMillis()
        val ready = settling.entries.firstOrNull { now - it.value >= SETTLE_MS } ?: run {
            if (settling.isNotEmpty()) wakeLater()
            return false
        }
        val (folder, tile) = ready.key
        val source = sources[folder]
        if (source == null || !guesses(source.dimensionId)) {
            // Its map no longer swept, or guessing turned off meanwhile.
            settling.remove(ready.key)
            return true
        }
        // A busy game, and tiles you are looking at, come first.
        while (MapPrep.gameBusyNow || source.tiles.busy.get() > 0) {
            if (wanted.get() != null || sources[folder] !== source) return true
            Thread.sleep(200)
        }
        // Saved again meanwhile: waits until it is quiet.
        if (!settling.remove(ready.key, ready.value)) return true
        val limits = borders[folder] ?: return true
        val tileX = xOf(tile)
        val tileZ = zOf(tile)
        var ok = true
        var edge = false
        // The held tiles let go of once for the new picture, not once per region under it, which
        // would fetch every tile of each of them again.
        tilesChanged = true
        for ((x, z) in BlueMapPicture.regionsInTile(tileX, tileZ, source.tileSize)) {
            val region = packXZ(x, z)
            if (!limits.inside(region) || limits.mapped?.contains(region) != false) continue
            withTiles[folder]?.add(region)
            val path = file(folder, x, z)
            empty.forget(path)
            failed.forget(path)
            revalidate = tile
            val grid = try {
                if (guess(source, x, z, keep = false)) lastGuessed else null
            } finally {
                revalidate = null
            }
            if (grid == null) {
                ok = false
                continue
            }
            Log.info("Guessed the biomes of region {}, {} of BlueMap map '{}': BlueMap rendered land there", x, z, source.mapId)
            if (hasNothingUnder(grid, x, z, tileX, tileZ, source.tileSize, limits.border)) edge = true
        }
        if (!ok) {
            // BlueMap out of reach most likely: tried again a while later, but not for ever (a tile
            // BlueMap serves broken would be tried every minute all session).
            // Counted afresh if BlueMap renders the tile again later.
            if (renderFailures.failed(ready.key)) settling.putIfAbsent(ready.key, System.currentTimeMillis() + RETRY_MS - SETTLE_MS)
            else Log.warn("Gave up guessing the biomes under tile {}, {} of BlueMap map '{}' after {} tries", tileX, tileZ, source.mapId, MAX_RENDER_FAILURES)
            return true
        }
        renderFailures.succeeded(ready.key)
        discovered[folder]?.let { synchronized(it) { it.add(tile) } }
        val edges = partial.computeIfAbsent(folder) { LongOpenHashSet() }
        synchronized(edges) { if (edge) edges.add(tile) else edges.remove(tile) }
        return true
    }

    /** Watches ([partial]) the tiles over region ([regionX], [regionZ]) that [grid] still has cells with nothing under: BlueMap may render more there. */
    private fun watchGaps(source: Source, regionX: Int, regionZ: Int, grid: BiomeGrids.Grid) {
        val edges = partial[source.folder] ?: return
        val border = borders[source.folder]?.border
        for ((tx, tz) in BlueMapPicture.tilesInRegion(regionX, regionZ, source.tileSize)) {
            if (hasNothingUnder(grid, regionX, regionZ, tx, tz, source.tileSize, border)) synchronized(edges) { edges.add(packXZ(tx, tz)) }
        }
    }

    /** Whether [grid] of region ([regionX], [regionZ]) has cells with no biome under finest tile ([tileX], [tileZ]), [tileSize] blocks a side. */
    private fun hasNothingUnder(grid: BiomeGrids.Grid, regionX: Int, regionZ: Int, tileX: Int, tileZ: Int, tileSize: Int, border: MapBorder.Shape?): Boolean {
        if (grid.isEmpty) return true
        val left = regionX * BlueMapPicture.REGION
        val top = regionZ * BlueMapPicture.REGION
        val fromX = maxOf(tileX * tileSize, left) - left
        val toX = minOf(tileX * tileSize + tileSize, left + BlueMapPicture.REGION) - left
        val fromZ = maxOf(tileZ * tileSize, top) - top
        val toZ = minOf(tileZ * tileSize + tileSize, top + BlueMapPicture.REGION) - top
        var z = fromZ
        while (z < toZ) {
            var x = fromX
            while (x < toX) {
                // Past the world border nothing is ever rendered: not a gap to fill.
                if (grid.atBlock(x, z) == null) {
                    val bx = (left + x).toDouble()
                    val bz = (top + z).toDouble()
                    if (border?.beyond?.invoke(bx, bz, bx + 4, bz + 4) != true) return true
                }
                x += 4
            }
            z += 4
        }
        return false
    }

    /** The finest tile [renderedOne] is guessing under, fetched past any cache: BlueMap just saved it. Worker thread only. */
    @Volatile private var revalidate: Long? = null

    /** The grid [guess] last made. Worker thread only. */
    private var lastGuessed: BiomeGrids.Grid? = null

    /**
     * What the background [sweep] of [dimensionId] leaves alone: the regions your map has a file
     * for ([mapped], packed; null if it could not be told), guessed when they come on screen where
     * their gaps can be seen, and those past the world [border] ([MapBorder]: BlueMap's drawn
     * border, else the game's; null if none is known). Where [mapped] is null, [notMappedBecause]
     * says why, for the log.
     */
    class Limits(val mapped: Set<Long>?, val border: MapBorder.Shape?, val notMappedBecause: String = "") {
        /** Whether region (packed) lies at least partly inside the border. */
        fun inside(region: Long): Boolean {
            val x = (region shr 32).toDouble() * BlueMapPicture.REGION
            val z = region.toInt().toDouble() * BlueMapPicture.REGION
            return border?.beyond?.invoke(x, z, x + BlueMapPicture.REGION, z + BlueMapPicture.REGION) != true
        }
    }

    /**
     * [Limits] for [dimensionId] as your map and the game have them now; null if stopped while
     * asking. Not on the game's thread: asks it, and lists your map's folder.
     */
    fun limitsFor(dimensionId: String): Limits? {
        val (folder, border) = try {
            Minecraft.getInstance().submit(Supplier { MapMods.adapter?.mappedFolder(dimensionId) to MapBorder.border(null, dimensionId, dimensionId).first })
                .get(10, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (e: TimeoutException) {
            return Limits(null, null, "the game did not answer within 10 seconds")
        } catch (e: Exception) {
            return Limits(null, null, "asking the game failed: $e")
        }
        // A map tells its folder only for the dimension it shows, and JourneyMap only once it has one.
        folder ?: return Limits(null, border, "your map shows another dimension, or has no folder for this one yet")
        val mapped = try {
            if (!Files.isDirectory(folder)) {
                emptySet()
            } else {
                Files.list(folder).use { files ->
                    files.iterator().asSequence().mapNotNull { Backups.regionOf(it.fileName.toString()) }.mapTo(HashSet()) { (x, z) -> packXZ(x, z) }
                }
            }
        } catch (e: Exception) {
            return Limits(null, border, "its folder could not be listed: $e")
        }
        return Limits(mapped, border)
    }

    /**
     * The [Limits] of each map folder, as its [sweep] found them: nothing past the border is guessed
     * on screen either, and [mapHasNoFile] answers from them.
     */
    private val borders = ConcurrentHashMap<Path, Limits>()

    /**
     * Whether your map had no file for region ([regionX], [regionZ]) of [session]'s map [mapId] when
     * it was last swept: false if it had, or it is not known. Any thread; never reads a file.
     */
    fun mapHasNoFile(session: Session, mapId: String, regionX: Int, regionZ: Int): Boolean =
        borders[folder(session, mapId)]?.mapped?.contains(packXZ(regionX, regionZ)) == false

    private fun start() {
        if (running.compareAndSet(false, true)) worker.execute(::work)
    }

    /** Regions on screen guessed since the worker started, for the log. Worker thread only. */
    private var madeOnScreen = 0

    private fun work() {
        madeOnScreen = 0
        val started = System.nanoTime()
        try {
            // Each does one piece of work and says whether it found any.
            while (onScreen() || renderedOne() || sweepOne()) continue
        } finally {
            announce()
            // Nothing left to do: the tiles held for guessing (a few MB each) are let go of.
            source = null
            loadedPictures.clear()
            running.set(false)
        }
        // A wake that came while this was stopping found it still running: tiles waiting get one of their own.
        if (settling.isNotEmpty()) {
            wakeSet.set(false)
            wakeLater()
        }
        if (madeOnScreen > 0) Log.info("Guessed the biomes of {} regions on screen for the overlay in {} ms", madeOnScreen, (System.nanoTime() - started) / 1_000_000)
        // Asked for more just as this stopped: go on. A sweep paused outside a world waits for [want].
        if (wanted.get() != null || sweeping != null && BiomeGrids.inThisGame() != null) start()
    }

    /** Reads the regions on screen, then guesses one that needs it. False once none is left to guess. */
    private fun onScreen(): Boolean {
        val job = wanted.get() ?: return false
        // Guessing turned off meanwhile ([guesses]): what was asked for is dropped.
        if (!guesses(job.source.dimensionId)) return false.also { wanted.compareAndSet(job, null) }
        for (region in job.regions) {
            if (wanted.get() !== job) return true
            keptOf(job.source, file(job.source.folder, xOf(region), zOf(region)))
        }
        for (region in job.far) {
            if (wanted.get() !== job) return true
            readFar(file(job.source.folder, xOf(region), zOf(region)))
        }
        announce()
        val now = System.currentTimeMillis()
        val next = job.regions.firstOrNull {
            val path = file(job.source.folder, xOf(it), zOf(it))
            needsGuess(keptOf(job.source, path), path, now) && mayGuess(job.source, it, path, now)
        }
        if (next == null) {
            wanted.compareAndSet(job, null)
            return false
        }
        if (guess(job.source, xOf(next), zOf(next), keep = true)) madeOnScreen++
        return true
    }

    /**
     * Whether region [region] (packed) of [source] has anything to guess from: BlueMap has tiles there
     * as swept, or the tile cache holds a picture under it (land rendered since). Remembered either
     * way. Land rendered since joining that has only been looked at zoomed far out (its finest
     * tiles never fetched) is not guessed on screen until the next join's sweep finds it.
     * Worker thread only: reads the tile cache's files.
     */
    private fun mayGuess(source: Source, region: Long, path: Path, now: Long): Boolean {
        val tiled = withTiles[source.folder] ?: return true
        if (region in tiled) return true
        if (!empty.due(path, now)) return false
        val held = BlueMapPicture.tilesInRegion(xOf(region), zOf(region), source.tileSize).any { (tx, tz) ->
            !source.tiles.storedHash(TileStore.Key(source.mapId, 1, tx, tz)).isNullOrEmpty()
        }
        val allowed = held && borders[source.folder]?.inside(region) != false
        if (allowed) {
            tiled.add(region)
        } else {
            // Nothing to guess from, or past the world border. Grows as the map is panned: the expired let go of now and then.
            if (empty.size >= MAX_EMPTY) empty.forgetDue(now)
            empty.note(path, now)
        }
        return allowed
    }

    /** Where [sweep] has got to, in its regions. Worker thread only. */
    private var swept = 0
    private var sweptOf: Wanted? = null
    private var sweepFailures = 0
    private var sweepMade = 0

    /** Guesses the next region of the map being swept that needs it. False once there is none, or the sweep stopped or paused. */
    private fun sweepOne(): Boolean {
        val job = sweeping ?: return false
        // Guessing turned off meanwhile: the sweep stops, and starts again on the next join if it is on.
        if (!guesses(job.source.dimensionId)) return false.also { if (sweeping === job) sweeping = null }
        // Outside a world (between servers on a network) nothing can be guessed: the sweep pauses, kept
        // and with nothing counted as failed, and goes on at the next [want] once there is a world.
        if (BiomeGrids.inThisGame() == null) return false
        if (sweptOf !== job) {
            sweptOf = job
            swept = 0
            sweepFailures = 0
            sweepMade = 0
        }
        val now = System.currentTimeMillis()
        while (swept < job.regions.size) {
            if (wanted.get() != null || sweeping !== job) return true
            val region = job.regions[swept]
            val x = xOf(region)
            val z = zOf(region)
            val path = file(job.source.folder, x, z)
            val known = kept[path]
            val needed = if (known != null) needsGuess(known, path, now) else stale(job.source, path, BiomeGrids.fileTime(path))
            if (!needed) {
                swept++
                continue
            }
            // A busy game, and tiles you are looking at, come first.
            while (MapPrep.gameBusyNow || job.source.tiles.busy.get() > 0) {
                if (sweeping !== job || wanted.get() != null) return true
                Thread.sleep(200)
            }
            swept++
            if (guess(job.source, x, z, keep = false)) {
                sweepFailures = 0
                sweepMade++
                lastGuessed?.let { watchGaps(job.source, x, z, it) }
            } else if (++sweepFailures >= MAX_SWEEP_FAILURES) {
                Log.warn("Stopped guessing biomes in the background: {} regions in a row could not be guessed", MAX_SWEEP_FAILURES)
                break
            }
            return true
        }
        if (sweeping === job) {
            sweeping = null
            if (swept >= job.regions.size) Log.info("Biome guesses of BlueMap map '{}' up to date: {} regions guessed in the background", job.source.mapId, sweepMade)
        }
        return false
    }

    /** Guesses region ([regionX], [regionZ]) and saves it, kept in memory if [keep] or already kept. */
    private fun guess(job: Source, regionX: Int, regionZ: Int, keep: Boolean): Boolean {
        val path = file(job.folder, regionX, regionZ)
        return try {
            // No guide (it could not be read): never asked again, as [guesses] says no from now on,
            // and this region waits like one that failed, so nothing asks for it over and over.
            val guide = BiomeGuide.forDimension(job.dimensionId) ?: run {
                failed.note(path)
                return false
            }
            // Outside a world (between servers on a network) nothing can be told: tried again later, nothing written.
            val inThisGame = BiomeGrids.inThisGame() ?: run {
                failed.note(path)
                return false
            }
            // The tile cache's pictures as the guess starts, to tell a change during it; before the
            // look at [tilesChanged], which a change sets before its picture is written, so a change
            // either lets go of the held tiles here or shows as another picture after.
            val cachedBefore = HashMap<Long, Boolean>()
            for ((tx, tz) in BlueMapPicture.tilesInRegion(regionX, regionZ, job.tileSize)) cachedBefore[packXZ(tx, tz)] = hasPicture(job, tx, tz)
            if (tilesChanged) {
                tilesChanged = false
                source = null
                loadedPictures.clear()
            }
            val tiles = source?.takeIf { it.first == job.folder }?.second
                ?: LowresSource(job.tileSize, hasSea = job.dimensionId == Config.OVERWORLD) { tx, tz ->
                    val bytes = job.tiles.finestPicture(job.mapId, tx, tz, revalidate = revalidate == packXZ(tx, tz))
                    loadedPictures[packXZ(tx, tz)] = bytes != null
                    bytes?.let { BlueMapPicture.decode(tx, tz, job.tileSize, it) }
                }.also {
                    source = job.folder to it
                    loadedPictures.clear()
                }
            // Only for the regions you are looking at: the sweep and land rendered since are not
            // waited on, and keep to one request at a time, leaving BlueMap's to the map.
            val originX = regionX * BlueMapPicture.REGION
            val originZ = regionZ * BlueMapPicture.REGION
            if (keep) tiles.loadAhead(
                originX - BiomeGuide.REACH, originZ - BiomeGuide.REACH,
                originX + BlueMapPicture.REGION - 1 + BiomeGuide.REACH, originZ + BlueMapPicture.REGION - 1 + BiomeGuide.REACH,
                tileLoaders,
            )
            val guess = guide.guess(tiles, regionX, regionZ, inThisGame)
            val grid = BiomeGrids.merged(null, overKept = true, BiomeGrids.keysOf(guess)) ?: BiomeGrids.EMPTY
            // Only the tiles the guess had nothing from are noted ([noteFor]): a picture arriving in
            // one later has the region guessed again (as it happens and on the next join). One the
            // cache got a picture for meanwhile has it guessed once more now; one the cache is merely
            // behind on does not, or it would be guessed again and again until the cache caught up.
            val from = Properties()
            val noted = HashMap<String, String>()
            var arrivedMeanwhile = false
            for ((tx, tz) in BlueMapPicture.tilesInRegion(regionX, regionZ, job.tileSize)) {
                val key = packXZ(tx, tz)
                val note = noteFor(loadedPictures[key] ?: cachedBefore[key] ?: false, cachedBefore[key] ?: false, isDiscovered(job.folder, key)) ?: continue
                if (hasPicture(job, tx, tz)) arrivedMeanwhile = true
                from.setProperty("${tx}_$tz", note)
                noted["${tx}_$tz"] = note
            }
            BiomeGrids.write(path, grid)
            SafeFiles.writeProperties(fromFile(path), from)
            lastGuessed = grid
            if (lastNamed?.first == path) lastNamed = null
            if (far.computeIfPresent(path) { _, _ -> grid.coarse() } != null) arrived()
            if (keep || kept.containsKey(path)) {
                if (kept.size >= MAX_KEPT) letGo()
                kept[path] = Kept(grid, BiomeGrids.fileTime(path).takeIf { it != 0L } ?: System.currentTimeMillis(), arrivedMeanwhile, holesIn(noted))
                version++
            }
            failed.forget(path)
            true
        } catch (e: Exception) {
            // BlueMap out of reach, most likely: asked again a while later.
            failed.note(path)
            source = null
            loadedPictures.clear()
            // Left while regions were still in line, or BlueMap does not answer: each would be a warning of its own.
            if (e !is BlueMap.Closed && e !is com.skystormer.skysmapexposer.tiles.TileStore.NotAnswering) Log.warn("Could not guess the biomes of region {}, {} for the overlay: {}", regionX, regionZ, e.toString())
            false
        }
    }

    /** Whether the tile cache holds a picture of finest tile ([tileX], [tileZ]) of [job]'s map. */
    private fun hasPicture(job: Source, tileX: Int, tileZ: Int): Boolean = !job.tiles.storedHash(TileStore.Key(job.mapId, 1, tileX, tileZ)).isNullOrEmpty()

    /**
     * What a region's `.from` file notes of a tile its guesses were made from: nothing (null) where
     * there was land, from the picture guessed from ([guessedFromPicture]) or the tile cache's as the
     * guess began ([cachedPicture]), which holds over its being behind; else "" (BlueMap had nothing),
     * or [MISSED] where BlueMap's index has something there ([discovered]), so the tile is not taken
     * for new land again and again until the cache has its picture.
     */
    fun noteFor(guessedFromPicture: Boolean, cachedPicture: Boolean, discovered: Boolean): String? = when {
        guessedFromPicture || cachedPicture -> null
        discovered -> MISSED
        else -> ""
    }

    /** Leaving a server: its guesses are in its own folder, and nothing more is guessed from its BlueMap. */
    fun forget() {
        synchronized(sweepLock) { clearAll() }
    }

    private fun clearAll() {
        lastNamed = null
        wanted.set(null)
        sweeping = null
        withTiles.clear()
        borders.clear()
        sources.clear()
        discovered.clear()
        settling.clear()
        renderFailures.clear()
        partial.clear()
        empty.clear()
        kept.clear()
        far.clear()
        askedFar = emptySet()
        failed.clear()
        version++
    }

    /** Held while a sweep is put in place and while [forget] clears, so the one never lands after the other. */
    private val sweepLock = Any()

    private val MISSING = Kept(null, 0L)
    private const val FROM = ".from"
    /** How long BlueMap must not have saved a new tile before the land under it is guessed: it saves one many times while rendering it. */
    private const val SETTLE_MS = 60_000L
    /** Stands for a tile's picture where BlueMap's index says it has one but the tile cache has none: anything not empty. */
    private const val DISCOVERED = "discovered"
    /** Noted for a tile empty when guessed though BlueMap's index had something there: made again only once the tile cache holds a picture. */
    const val MISSED = "missed"
    private const val ANNOUNCE_MS = 500L
    /** Kept in memory: enough for every region on screen ([MAX_ON_SCREEN]) and some. */
    private const val MAX_KEPT = 1280
    /** The most regions on screen read or guessed first, the nearest the middle. */
    const val MAX_ON_SCREEN = 1024
    private const val LOOK_MS = 500L
    /** The most regions on screen beyond those kept coarse ([far]): 2 KB each. */
    const val MAX_FAR = 8192
    private const val RETRY_MS = 60_000L

    /** BlueMap tiles loaded at once for a region ([tileLoaders]); a region reads up to 9. */
    private const val TILE_LOADERS = 4

    /** Past this many regions found empty ([empty]), those expired are let go of. */
    private const val MAX_EMPTY = 8192

    /** The most tiles watched while BlueMap renders them ([settling]); past it, new ones wait for the next join's sweep. */
    private const val MAX_SETTLING = 8192
    private const val MAX_SWEEP_FAILURES = 5
    private const val MAX_RENDER_FAILURES = 5
}
