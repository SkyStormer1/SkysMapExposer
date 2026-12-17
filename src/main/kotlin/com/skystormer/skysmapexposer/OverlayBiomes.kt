package com.skystormer.skysmapexposer

import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Biomes guessed for the BlueMap overlay where your map knows none, so that the biome highlight
 * and the biome under the mouse work there too: guessed as a download guesses them ([BiomeGuide],
 * from BlueMap's finest tiles), a region at a time, on a thread of its own.
 *
 * - The regions on screen come first, nearest the middle first, at any zoom ([want]): those guessed
 *   before are read from disk at once, the rest guessed.
 * - Then every region BlueMap has anything in ([sweep], after joining, as [MapPrep] finds them), so
 *   the whole map is guessed once, nearest BlueMap's start first, while the game is not busy.
 * - A guess is kept until BlueMap's picture under it changes: each guess notes the finest tiles it
 *   was made from ([FROM]), and is made again once the tile cache holds a different picture for any
 *   of them, whether seen changing ([tileChanged]) or found changed on the next join.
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
    private class Kept(val grid: BiomeGrids.Grid?, val madeAt: Long, val stale: Boolean = false)

    private val kept = ConcurrentHashMap<Path, Kept>()

    /**
     * Coarse copies ([BiomeGrids.Grid.coarse]) of the guesses of regions on screen beyond the
     * nearest [MAX_ON_SCREEN], zoomed far out, read from their files and never guessed here ([sweep]
     * guesses them): [BiomeGrids.EMPTY] where there are none. At most [MAX_FAR].
     */
    private val far = ConcurrentHashMap<Path, BiomeGrids.Grid>()

    /** The far regions last asked about ([want]): kept when room is made. */
    @Volatile private var askedFar: Set<Path> = emptySet()
    private val failedAt = ConcurrentHashMap<Path, Long>()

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
    private val emptyAt = ConcurrentHashMap<Path, Long>()
    private val running = AtomicBoolean()
    private val worker = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer overlay biomes"))

    /** The tiles of the map last guessed from, kept for the next region; worker thread only. */
    private var source: Pair<Path, LowresSource>? = null

    /** Set when a tile changes: [source] is let go of before the next guess. */
    @Volatile private var tilesChanged = false

    /** The SHA-1 of each tile [source] loaded, "" where BlueMap had nothing; worker thread only. */
    private val loadedHashes = HashMap<Long, String>()

    /** Bumped whenever a region's guesses arrive, so pictures made without them are made again. */
    @Volatile var version = 0
        private set

    /** Whether biomes can be guessed in [dimensionId]: switched on, and a guide for it ([BiomeGuide], the overworld so far). */
    fun guesses(dimensionId: String): Boolean = Config.guessBiomes && BiomeGuide.has(dimensionId)

    /** Where [mapId]'s guesses are kept for [session]'s server. */
    fun folder(session: Session, mapId: String): Path = session.folder.resolve("biome-guesses").resolve(SafeFiles.name(mapId))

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
     * Off the client thread: may read a file.
     */
    fun named(folder: Path, x: Int, z: Int): ResourceKey<Biome>? {
        biomeAt(folder, x, z)?.let { return it }
        val regionX = Math.floorDiv(x, BlueMapPicture.REGION)
        val regionZ = Math.floorDiv(z, BlueMapPicture.REGION)
        val path = file(folder, regionX, regionZ)
        // Remembered with no guesses too, or a region with none would be read again at every move of the mouse.
        val last = lastNamed
        val grid = if (last != null && last.first == path) last.second else read(folder, regionX, regionZ).first.also { lastNamed = path to it }
        return grid?.atBlock(Math.floorMod(x, BlueMapPicture.REGION), Math.floorMod(z, BlueMapPicture.REGION))
    }

    /** The biome guessed for block ([x], [z]), or null. Any thread. */
    fun biomeAt(folder: Path, x: Int, z: Int) =
        grid(folder, Math.floorDiv(x, BlueMapPicture.REGION), Math.floorDiv(z, BlueMapPicture.REGION))
            ?.atBlock(Math.floorMod(x, BlueMapPicture.REGION), Math.floorMod(z, BlueMapPicture.REGION))

    /** The finest tiles ([tileSize] blocks a side) region ([regionX], [regionZ]) lies over. */
    fun tilesOver(regionX: Int, regionZ: Int, tileSize: Int): List<Pair<Int, Int>> =
        spans(regionX, BlueMapPicture.REGION, tileSize).flatMap { x -> spans(regionZ, BlueMapPicture.REGION, tileSize).map { z -> x to z } }

    /** The regions finest tile ([tileX], [tileZ]), [tileSize] blocks a side, lies over. */
    fun regionsUnder(tileX: Int, tileZ: Int, tileSize: Int): List<Pair<Int, Int>> =
        spans(tileX, tileSize, BlueMapPicture.REGION).flatMap { x -> spans(tileZ, tileSize, BlueMapPicture.REGION).map { z -> x to z } }

    /** The squares [into] blocks a side that square [index], [from] blocks a side, lies over along one axis. */
    private fun spans(index: Int, from: Int, into: Int): IntRange =
        Math.floorDiv(index * from, into)..Math.floorDiv(index * from + from - 1, into)

    /**
     * Whether guesses made at [madeAt] from tiles [from] (`x_z` to SHA-1, null for guesses made
     * before those were noted) should be made again: none made yet, or [stored], the tile cache's
     * SHA-1 for a tile (null if it holds none), says one of them has changed since. Guesses with no
     * note of their tiles are made again after [OLD_AGE_MS], as they were before.
     */
    fun isStale(from: Map<String, String>?, madeAt: Long, now: Long, stored: (Int, Int) -> String?): Boolean {
        if (madeAt == 0L) return true
        if (from == null) return now - madeAt > OLD_AGE_MS
        for ((name, hash) in from) {
            val x = name.substringBefore('_').toIntOrNull() ?: continue
            val z = name.substringAfter('_').toIntOrNull() ?: continue
            val held = stored(x, z) ?: continue
            if (held != hash) return true
        }
        return false
    }

    private fun readFrom(path: Path): Map<String, String>? {
        val file = fromFile(path)
        if (!Files.exists(file)) return null
        return try {
            val properties = Properties()
            Files.newInputStream(file).use(properties::load)
            properties.stringPropertyNames().associateWith { properties.getProperty(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun stale(source: Source, path: Path, madeAt: Long, now: Long): Boolean =
        isStale(if (madeAt == 0L) null else readFrom(path), madeAt, now) { x, z -> source.tiles.storedHash(TileStore.Key(source.mapId, 1, x, z)) }

    /** What is kept for [path], read from the file the first time. This object's thread only. */
    private fun keptOf(source: Source, path: Path): Kept = kept[path] ?: run {
        val time = BiomeGrids.fileTime(path)
        val read = if (time == 0L) MISSING else Kept(BiomeGrids.read(path), time, stale(source, path, time, System.currentTimeMillis()))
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
        kept.entries.removeIf { it.value === MISSING && it.key !in keep }
        val paths = kept.keys.iterator()
        while (kept.size > MAX_KEPT * 3 / 4 && paths.hasNext()) if (paths.next() !in keep) paths.remove()
    }

    private fun sourceOf(session: Session, dimensionId: String, mapId: String, tileSize: Int) =
        Source(folder(session, mapId), session.blueMap, session.tiles, mapId, dimensionId, tileSize)

    private fun needsGuess(known: Kept, path: Path, now: Long): Boolean =
        (known.madeAt == 0L || known.stale) && now - (failedAt[path] ?: 0L) >= RETRY_MS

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
            known == null || (needsGuess(known, path, now) && now - (emptyAt[path] ?: 0L) >= RETRY_MS)
        }.map { (x, z) -> packXZ(x, z) }.toList()
        val farAsked = farRegions.asSequence().take(MAX_FAR)
        askedFar = farAsked.mapTo(HashSet()) { (x, z) -> file(folder, x, z) }
        val farLeft = farAsked.filter { (x, z) -> file(folder, x, z).let { !far.containsKey(it) && kept[it]?.grid == null } }.map { (x, z) -> packXZ(x, z) }.toList()
        val nothing = left.isEmpty() && farLeft.isEmpty()
        wanted.set(if (nothing) null else Wanted(sourceOf(session, dimensionId, mapId, layout.tileSize), left, farLeft))
        if (!nothing) start()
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
     * map swept before. Any thread.
     */
    fun sweep(session: Session, dimensionId: String, mapId: String, tileSize: Int, finest: Collection<Pair<Int, Int>>, centreX: Int, centreZ: Int) {
        if (!guesses(dimensionId)) return
        val regions = HashSet<Long>()
        for ((x, z) in finest) for ((rx, rz) in regionsUnder(x, z, tileSize)) regions.add(packXZ(rx, rz))
        val cx = centreX.toDouble() / BlueMapPicture.REGION - 0.5
        val cz = centreZ.toDouble() / BlueMapPicture.REGION - 0.5
        val ordered = regions.sortedBy { val x = (it shr 32).toInt() - cx; val z = it.toInt() - cz; x * x + z * z }
        // Left already: not swept for a server no longer on.
        if (Session.current !== session) return
        val source = sourceOf(session, dimensionId, mapId, tileSize)
        withTiles[source.folder] = ConcurrentHashMap.newKeySet<Long>().apply { addAll(regions) }
        sweeping = Wanted(source, ordered)
        Log.info("Looking over the biome guesses of the {} regions of BlueMap map '{}' in the background", ordered.size, mapId)
        start()
    }

    /**
     * BlueMap's finest tile [key] of [session], [tileSize] blocks a side, changed: the guesses over
     * it on screen are made again (those off screen are found on the next join). Any thread.
     */
    fun tileChanged(session: Session, key: TileStore.Key, tileSize: Int) {
        // The tiles held for guessing may be the old picture: read again for the next guess.
        tilesChanged = true
        val folder = folder(session, key.map)
        for ((x, z) in regionsUnder(key.x, key.z, tileSize)) {
            kept.computeIfPresent(file(folder, x, z)) { _, known -> if (known.madeAt == 0L) known else Kept(known.grid, known.madeAt, stale = true) }
        }
    }

    private fun start() {
        if (running.compareAndSet(false, true)) worker.execute(::work)
    }

    /** Regions on screen guessed since the worker started, for the log. Worker thread only. */
    private var madeOnScreen = 0

    private fun work() {
        madeOnScreen = 0
        val started = System.nanoTime()
        try {
            while (onScreen() || sweepOne()) Unit
        } finally {
            announce()
            // Nothing left to do: the tiles held for guessing (a few MB each) are let go of.
            source = null
            loadedHashes.clear()
            running.set(false)
        }
        if (madeOnScreen > 0) Log.info("Guessed the biomes of {} regions on screen for the overlay in {} ms", madeOnScreen, (System.nanoTime() - started) / 1_000_000)
        // Asked for more just as this stopped: go on.
        if (wanted.get() != null || sweeping != null) start()
    }

    /** Reads the regions on screen, then guesses one that needs it. False once none is left to guess. */
    private fun onScreen(): Boolean {
        val job = wanted.get() ?: return false
        for (region in job.regions) {
            if (wanted.get() !== job) return true
            keptOf(job.source, file(job.source.folder, (region shr 32).toInt(), region.toInt()))
        }
        for (region in job.far) {
            if (wanted.get() !== job) return true
            readFar(file(job.source.folder, (region shr 32).toInt(), region.toInt()))
        }
        announce()
        val now = System.currentTimeMillis()
        val next = job.regions.firstOrNull {
            val path = file(job.source.folder, (it shr 32).toInt(), it.toInt())
            needsGuess(keptOf(job.source, path), path, now) && mayGuess(job.source, it, path, now)
        }
        if (next == null) {
            wanted.compareAndSet(job, null)
            return false
        }
        if (guess(job.source, (next shr 32).toInt(), next.toInt(), keep = true)) madeOnScreen++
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
        if (now - (emptyAt[path] ?: 0L) < RETRY_MS) return false
        val held = tilesOver((region shr 32).toInt(), region.toInt(), source.tileSize).any { (tx, tz) ->
            !source.tiles.storedHash(TileStore.Key(source.mapId, 1, tx, tz)).isNullOrEmpty()
        }
        if (held) {
            tiled.add(region)
        } else {
            // Grows as the map is panned: the expired let go of now and then.
            if (emptyAt.size >= MAX_EMPTY) emptyAt.values.removeIf { now - it >= RETRY_MS }
            emptyAt[path] = now
        }
        return held
    }

    /** Where [sweep] has got to, in its regions. Worker thread only. */
    private var swept = 0
    private var sweptOf: Wanted? = null
    private var sweepFailures = 0
    private var sweepMade = 0

    /** Guesses the next region of the map being swept that needs it. False once there is none, or the sweep stopped. */
    private fun sweepOne(): Boolean {
        val job = sweeping ?: return false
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
            val x = (region shr 32).toInt()
            val z = region.toInt()
            val path = file(job.source.folder, x, z)
            val known = kept[path]
            val needed = if (known != null) needsGuess(known, path, now) else stale(job.source, path, BiomeGrids.fileTime(path), now)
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
            val guide = BiomeGuide.forDimension(job.dimensionId) ?: return false
            // The tile cache's pictures as the guess starts, to tell a change during it; before the
            // look at [tilesChanged], which a change sets before its picture is written, so a change
            // either lets go of the held tiles here or shows as another picture after.
            val storedBefore = HashMap<Long, String?>()
            for ((tx, tz) in tilesOver(regionX, regionZ, job.tileSize)) storedBefore[packXZ(tx, tz)] = job.tiles.storedHash(TileStore.Key(job.mapId, 1, tx, tz))
            if (tilesChanged) {
                tilesChanged = false
                source = null
            }
            val tiles = source?.takeIf { it.first == job.folder }?.second
                ?: LowresSource(job.tileSize, hasSea = job.dimensionId == Config.OVERWORLD) { tx, tz ->
                    val bytes = job.tiles.finestPicture(job.mapId, tx, tz)
                    loadedHashes[packXZ(tx, tz)] = bytes?.let(::sha1) ?: ""
                    bytes?.let { BlueMapPicture.decode(tx, tz, job.tileSize, it) }
                }.also {
                    source = job.folder to it
                    loadedHashes.clear()
                }
            val guess = guide.guess(tiles, regionX, regionZ)
            val keys = HashMap<String, ResourceKey<Biome>?>()
            val grid = BiomeGrids.merged(null, overKept = true) { x, z -> guess.at(x, z)?.let { name -> keys.getOrPut(name) { BiomeGrids.keyOf(name) } } }
                ?: BiomeGrids.EMPTY
            // Each tile as the tile cache has it, which is what a change is seen against (as it happens
            // and on the next join); as loaded here where the cache has none. A tile the cache changed
            // while this was guessed has it guessed again; one the cache is merely behind on does not,
            // or it would be guessed again and again until the cache caught up.
            val from = Properties()
            var changedMeanwhile = false
            for ((tx, tz) in tilesOver(regionX, regionZ, job.tileSize)) {
                val key = packXZ(tx, tz)
                val stored = job.tiles.storedHash(TileStore.Key(job.mapId, 1, tx, tz))
                if (storedBefore.containsKey(key) && storedBefore[key] != stored) changedMeanwhile = true
                val hash = stored ?: loadedHashes[key] ?: continue
                from.setProperty("${tx}_$tz", hash)
            }
            BiomeGrids.write(path, grid)
            SafeFiles.writeProperties(fromFile(path), from)
            if (lastNamed?.first == path) lastNamed = null
            if (far.computeIfPresent(path) { _, _ -> grid.coarse() } != null) arrived()
            if (keep || kept.containsKey(path)) {
                if (kept.size >= MAX_KEPT) letGo()
                kept[path] = Kept(grid, BiomeGrids.fileTime(path).takeIf { it != 0L } ?: System.currentTimeMillis(), stale = changedMeanwhile)
                version++
            }
            failedAt.remove(path)
            true
        } catch (e: Exception) {
            // BlueMap out of reach, most likely: asked again a while later.
            failedAt[path] = System.currentTimeMillis()
            source = null
            Log.warn("Could not guess the biomes of region {}, {} for the overlay: {}", regionX, regionZ, e.toString())
            false
        }
    }

    private fun sha1(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes))

    /** Leaving a server: its guesses are in its own folder, and nothing more is guessed from its BlueMap. */
    fun forget() {
        lastNamed = null
        wanted.set(null)
        sweeping = null
        withTiles.clear()
        emptyAt.clear()
        kept.clear()
        far.clear()
        askedFar = emptySet()
        failedAt.clear()
        version++
    }

    private val MISSING = Kept(null, 0L)
    private const val FROM = ".from"
    private const val ANNOUNCE_MS = 500L
    /** Kept in memory: enough for every region on screen ([MAX_ON_SCREEN]) and some. */
    private const val MAX_KEPT = 1280
    /** The most regions on screen read or guessed first, the nearest the middle. */
    const val MAX_ON_SCREEN = 1024
    /** The most regions on screen beyond those kept coarse ([far]): 2 KB each. */
    const val MAX_FAR = 8192
    private const val RETRY_MS = 60_000L

    /** Past this many regions found empty ([emptyAt]), those expired are let go of. */
    private const val MAX_EMPTY = 8192
    private const val MAX_SWEEP_FAILURES = 5
    /** Guesses made before their tiles were noted (1.11.0) are made again after a week, as they were then. */
    private const val OLD_AGE_MS = 7L * 24 * 60 * 60 * 1000
}
