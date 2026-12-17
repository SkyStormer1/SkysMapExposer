package com.skystormer.skysmapexposer

import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Biomes guessed for the BlueMap overlay where your map knows none, so that the biome highlight
 * and the biome under the mouse work there too: guessed as a download guesses them ([BiomeGuide],
 * from BlueMap's finest tiles), a region at a time, nearest the middle of the map first, on a
 * thread of its own, as the map is looked at.
 *
 * Kept apart from your map: in this mod's folder for the server, one small file per region of a
 * BlueMap map ([BiomeGrids]), never in Xaero's or JourneyMap's files. Nothing that reads your map
 * (Map Sync, shared map files, backups) sees a guess, and wherever your map has a biome, explored
 * or already guessed by a download, it is used and the guess is not. A guess older than [MAX_AGE_MS]
 * is made again when next wanted, as BlueMap's picture may have changed since.
 */
object OverlayBiomes {

    /** What to guess: [regions] (packed x, z) of one BlueMap map, nearest first; the last [want] wins. */
    private class Wanted(
        val folder: Path, val blueMap: BlueMap, val mapId: String, val dimensionId: String, val tileSize: Int, val regions: List<Long>,
    )

    /** A region's guesses read or made, or [MISSING] where there are none yet, with when they were made. */
    private class Kept(val grid: BiomeGrids.Grid?, val madeAt: Long)

    private val kept = ConcurrentHashMap<Path, Kept>()
    private val failedAt = ConcurrentHashMap<Path, Long>()

    @Volatile private var wanted: Wanted? = null
    private val running = AtomicBoolean()
    private val worker = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer overlay biomes"))

    /** The tiles of the map last guessed from, kept for the next region; worker thread only. */
    private var source: Pair<Path, LowresSource>? = null

    /** Bumped whenever a region's guesses arrive, so pictures made without them are made again. */
    @Volatile var version = 0
        private set

    /** Whether biomes can be guessed in [dimensionId]: switched on, and a guide for it ([BiomeGuide], the overworld so far). */
    fun guesses(dimensionId: String): Boolean = Config.guessBiomes && BiomeGuide.has(dimensionId)

    /** Where [mapId]'s guesses are kept for [session]'s server. */
    fun folder(session: Session, mapId: String): Path = session.folder.resolve("biome-guesses").resolve(SafeFiles.name(mapId))

    private fun file(folder: Path, regionX: Int, regionZ: Int): Path = folder.resolve("$regionX,$regionZ.biomes")

    /**
     * Region ([regionX], [regionZ])'s guesses, or null if none are made or read yet (or none could
     * be). Any thread, and never reads a file: [want] has them read or made on this object's thread.
     */
    fun grid(folder: Path, regionX: Int, regionZ: Int): BiomeGrids.Grid? = kept[file(folder, regionX, regionZ)]?.grid?.takeUnless { it.isEmpty }

    /** When region ([regionX], [regionZ])'s guesses were made, or 0 if there are none read or made yet. Any thread. */
    fun madeAt(folder: Path, regionX: Int, regionZ: Int): Long = kept[file(folder, regionX, regionZ)]?.madeAt ?: 0L

    /** The biome guessed for block ([x], [z]), or null. Any thread. */
    fun biomeAt(folder: Path, x: Int, z: Int) =
        grid(folder, Math.floorDiv(x, BlueMapPicture.REGION), Math.floorDiv(z, BlueMapPicture.REGION))
            ?.atBlock(Math.floorMod(x, BlueMapPicture.REGION), Math.floorMod(z, BlueMapPicture.REGION))

    /** What is kept for [path], read from the file the first time. This object's thread only. */
    private fun keptOf(path: Path): Kept = kept[path] ?: run {
        val time = BiomeGrids.fileTime(path)
        val read = if (time == 0L) MISSING else Kept(BiomeGrids.read(path), time)
        if (kept.size >= MAX_KEPT) letGo()
        kept[path] = read
        if (read.grid != null) version++
        read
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

    /**
     * Has [regions] ((x, z) pairs, nearest first) of [dimensionId] guessed from [session]'s BlueMap
     * map [mapId] where they are not yet, in place of whatever was asked for before. Client thread.
     */
    fun want(session: Session, dimensionId: String, mapId: String, regions: List<Pair<Int, Int>>) {
        if (!guesses(dimensionId)) return
        val layout = session.layout(mapId) ?: return
        val folder = folder(session, mapId)
        val now = System.currentTimeMillis()
        asked = regions.asSequence().take(MAX_WANTED).mapTo(HashSet()) { (x, z) -> file(folder, x, z) }
        // Those not read yet go too: their files are read on this object's thread, not the game's.
        val left = regions.asSequence().take(MAX_WANTED).filter { (x, z) ->
            val known = kept[file(folder, x, z)]
            known == null || needs(folder, x, z, now, known)
        }.map { (x, z) -> packXZ(x, z) }.toList()
        wanted = if (left.isEmpty()) null else Wanted(folder, session.blueMap, mapId, dimensionId, layout.tileSize, left)
        if (left.isNotEmpty()) start()
    }

    private fun needs(folder: Path, regionX: Int, regionZ: Int, now: Long, known: Kept? = null): Boolean {
        val path = file(folder, regionX, regionZ)
        if (now - (failedAt[path] ?: 0L) < RETRY_MS) return false
        val made = (known ?: keptOf(path)).madeAt
        return made == 0L || now - made > MAX_AGE_MS
    }

    private fun start() {
        if (running.compareAndSet(false, true)) worker.execute(::work)
    }

    private fun work() {
        var made = 0
        val started = System.nanoTime()
        try {
            while (true) {
                val job = wanted ?: break
                val now = System.currentTimeMillis()
                val next = job.regions.firstOrNull { needs(job.folder, (it shr 32).toInt(), it.toInt(), now) } ?: break
                if (guess(job, (next shr 32).toInt(), next.toInt())) made++
            }
        } finally {
            running.set(false)
        }
        if (made > 0) Log.info("Guessed the biomes of {} regions for the overlay in {} ms", made, (System.nanoTime() - started) / 1_000_000)
        // Asked for more just as this stopped: go on.
        val job = wanted ?: return
        val now = System.currentTimeMillis()
        if (job.regions.any { needs(job.folder, (it shr 32).toInt(), it.toInt(), now) }) start()
    }

    private fun guess(job: Wanted, regionX: Int, regionZ: Int): Boolean {
        val path = file(job.folder, regionX, regionZ)
        return try {
            val guide = BiomeGuide.forDimension(job.dimensionId) ?: return false
            val tiles = source?.takeIf { it.first == job.folder }?.second
                ?: LowresSource(job.tileSize, hasSea = job.dimensionId == Config.OVERWORLD) { tx, tz ->
                    job.blueMap.tile(job.mapId, 1, tx, tz)?.let { BlueMapPicture.decode(tx, tz, job.tileSize, it) }
                }.also { source = job.folder to it }
            val guess = guide.guess(tiles, regionX, regionZ)
            val keys = HashMap<String, ResourceKey<Biome>?>()
            val grid = BiomeGrids.merged(null, overKept = true) { x, z -> guess.at(x, z)?.let { name -> keys.getOrPut(name) { BiomeGrids.keyOf(name) } } }
                ?: BiomeGrids.EMPTY
            BiomeGrids.write(path, grid)
            if (kept.size >= MAX_KEPT) letGo()
            kept[path] = Kept(grid, System.currentTimeMillis())
            version++
            true
        } catch (e: Exception) {
            // BlueMap out of reach, most likely: asked again a while later.
            failedAt[path] = System.currentTimeMillis()
            source = null
            Log.warn("Could not guess the biomes of region {}, {} for the overlay: {}", regionX, regionZ, e.toString())
            false
        }
    }

    /** Leaving a server: its guesses are in its own folder, and nothing more is guessed from its BlueMap. */
    fun forget() {
        wanted = null
        kept.clear()
        failedAt.clear()
        version++
    }

    private val MISSING = Kept(null, 0L)
    private const val MAX_KEPT = 512
    private const val MAX_WANTED = 64
    private const val RETRY_MS = 60_000L
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
}
