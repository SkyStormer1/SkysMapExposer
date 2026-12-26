package com.skystormer.skysmapexposer.biomes.journeymap

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapTerrainAdd
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.BiomeGrids.Grid
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import net.minecraft.world.level.biome.Biome
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The biomes of shared map files added to JourneyMap's map ([JourneyMapTerrainAdd.add]), and the
 * biomes guessed for a download of BlueMap into it, as a download into Xaero's map guesses them.
 *
 * JourneyMap's map is only pictures; the biome under the mouse, its own and this mod's biome
 * highlight ([JourneyMapBiomes]) come from its chunk cache, which only holds chunks JourneyMap
 * mapped itself. A shared file keeps every block's biome, so they are kept here, in this mod's
 * folder for the server ([Session.folderHere]), one small file per region of a
 * dimension: a biome every 4 blocks, as the game keeps them. Wherever JourneyMap knows a biome
 * itself, its own is used; these fill in only where it knows none.
 * Each file is a [BiomeGrids] grid.
 */
internal object JourneyMapImportedBiomes {

    /** Lately used regions' grids by file, an empty grid where there is no file. Any thread. */
    private val cache = ConcurrentHashMap<Path, Grid>()

    /** This server's folder of [dimension]'s biomes; null outside a world. Client thread. */
    fun folder(dimension: String): Path? = Session.folderHere()?.let { folderIn(it, Session.keyHere(dimension)) }

    private fun folderIn(server: Path, key: String): Path = server.resolve("journeymap-biomes").resolve(SafeFiles.name(key))

    /** The files of the main world of [dimension] in [server]'s folder, each with where it goes for the world called [key]. */
    fun filesFor(server: Path, dimension: String, key: String): List<Pair<Path, Path>> {
        val main = folderIn(server, dimension)
        if (!Files.isDirectory(main)) return emptyList()
        val own = folderIn(server, key)
        return Files.list(main).use { files -> files.filter(Files::isRegularFile).map { it to own.resolve(it.fileName.toString()) }.toList() }
    }

    private fun file(folder: Path, regionX: Int, regionZ: Int): Path = folder.resolve("$regionX,$regionZ.biomes")

    /** When region ([regionX], [regionZ])'s file was last written, or 0 if there is none. */
    fun fileTime(folder: Path, regionX: Int, regionZ: Int): Long = BiomeGrids.fileTime(file(folder, regionX, regionZ))

    /**
     * Keeps the biomes of a shared file's [region] at JourneyMap's region ([regionX], [regionZ]),
     * over what an earlier file left there. Off the client thread.
     */
    fun add(folder: Path, regionX: Int, regionZ: Int, region: SharedTerrain.Region) =
        keep(folder, regionX, regionZ, overKept = true) { x, z -> region.chunks[(z shr 4) * 32 + (x shr 4)]?.biome?.get((x and 15) * 16 + (z and 15)) }

    /**
     * Region ([regionX], [regionZ])'s kept biomes with [biomeAt] (block x, z in the region, read at
     * each cell's middle as the biome tint reads JourneyMap's own) put in: over cells already kept
     * only if [overKept]. Saved if anything changed.
     */
    private fun keep(folder: Path, regionX: Int, regionZ: Int, overKept: Boolean, biomeAt: (Int, Int) -> ResourceKey<Biome>?) {
        val path = file(folder, regionX, regionZ)
        val known = gridAt(path)
        val grid = BiomeGrids.merged(known.takeIf { it.palette.isNotEmpty() }, overKept, biomeAt) ?: return
        // Maybe a friend's real biomes: kept aside first. Throws if it cannot be, and the file stays as it is.
        if (known === BiomeGrids.UNREADABLE) Log.warn("Kept the biomes that could not be read in {}", SafeFiles.keepAside(path))
        BiomeGrids.write(path, grid)
        cache[path] = grid
    }

    /**
     * Keeps [guess]'s biomes ([BiomeGuide], from a download of BlueMap) for region ([regionX],
     * [regionZ]), where [drawn] (block x, z in the region) and no biome is kept yet: a shared map
     * file's real biomes are never written over by a guess. Off the client thread.
     */
    fun addGuess(folder: Path, regionX: Int, regionZ: Int, guess: BiomeGuide.Guess, drawn: (Int, Int) -> Boolean) {
        val keyAt = BiomeGrids.keysOf(guess)
        keep(folder, regionX, regionZ, overKept = false) { x, z -> if (drawn(x, z)) keyAt(x, z) else null }
    }

    /** Takes the biomes of [chunks] (x, z) back out, as an undo took the land they came with. Off the client thread. */
    fun remove(folder: Path, chunks: Collection<Pair<Int, Int>>) {
        for ((region, inIt) in chunks.groupBy { (x, z) -> (x shr 5) to (z shr 5) }) {
            val path = file(folder, region.first, region.second)
            val grid = BiomeGrids.without(gridAt(path), inIt.mapTo(HashSet()) { (x, z) -> InRegion.index(x, z) }) ?: continue
            BiomeGrids.write(path, grid)
            cache[path] = grid
        }
    }

    /** Copies the biomes of the regions of [chunks] into [batch], before [remove] takes them out; what is there already is from before too. Off the client thread. */
    fun copyInto(batch: Path, folder: Path, chunks: Collection<Pair<Int, Int>>) {
        for ((x, z) in regionsOf(chunks)) if (Files.notExists(file(batch, x, z))) gridAt(file(folder, x, z)).takeIf { it.palette.isNotEmpty() }?.let { BiomeGrids.write(file(batch, x, z), it) }
    }

    /** Puts the biomes of [chunks] back that [copyInto] left in [batch], as a redo put back the land they came with. Never over others. Off the client thread. */
    fun putBack(batch: Path, folder: Path, chunks: Collection<Pair<Int, Int>>) {
        val wanted = chunks.toHashSet()
        for ((rx, rz) in regionsOf(chunks)) {
            val was = BiomeGrids.read(file(batch, rx, rz)).takeIf { it.palette.isNotEmpty() } ?: continue
            keep(folder, rx, rz, overKept = false) { x, z -> if (rx * 32 + (x shr 4) to rz * 32 + (z shr 4) in wanted) was.atBlock(x, z) else null }
        }
    }

    private fun regionsOf(chunks: Collection<Pair<Int, Int>>) = chunks.mapTo(HashSet()) { (x, z) -> (x shr 5) to (z shr 5) }

    /** Region ([regionX], [regionZ])'s grid, or null where no shared file left any biomes. Any thread; reads the file the first time. */
    fun read(folder: Path, regionX: Int, regionZ: Int): Grid? {
        return gridAt(file(folder, regionX, regionZ)).takeIf { it.palette.isNotEmpty() }
    }

    private fun gridAt(path: Path): Grid = cache[path] ?: BiomeGrids.read(path).also {
        if (cache.size >= MAX_CACHED) cache.clear()
        cache[path] = it
    }

    /** The biome a shared file in [folder] (a dimension's, [folder]) gave block ([x], [z]), or null. Any thread. */
    fun biomeIn(folder: Path, x: Int, z: Int): ResourceKey<Biome>? = BiomeGrids.atWorldBlock(x, z) { regionX, regionZ -> read(folder, regionX, regionZ) }

    /**
     * For JourneyMap's own line under the mouse, where it knows no biome itself
     * ([SnapshotBiomeMixin], [BlockInfoBiomeMixin]): the biome a shared file gave [pos], else the
     * overlay's guess there, or null.
     */
    @JvmStatic
    fun biomeFor(dimension: ResourceKey<Level>, pos: BlockPos): Biome? {
        guessedAt.remove()
        // JourneyMap's own threads ask: the folders as the client thread published them ([JourneyMapBiomes.foldersFor]).
        val known = JourneyMapBiomes.foldersFor(dimension.identifier().toString()) ?: return null
        // Else, where nothing was ever mapped, the overlay's guess ([OverlayBiomes]), marked so the line says so ([named]).
        val named = OverlayBiomes.knownOrGuess(known.imported?.let { biomeIn(it, pos.x, pos.z) }) {
            known.guesses?.let { OverlayBiomes.named(it, pos.x, pos.z) }
        } ?: return null
        if (named.guessed) guessedAt.set(pos.immutable())
        return JourneyMapBiomes.registries()?.lookupOrThrow(Registries.BIOME)?.getValue(named.biome)
    }

    /** The block whose biome [biomeFor] last answered with a guess, on the thread JourneyMap works out its line on. */
    private val guessedAt = ThreadLocal<BlockPos?>()

    /**
     * For `BlockInfoBiomeMixin`: [name], the biome JourneyMap is about to name at [pos] of
     * [dimension], marked "(guessed)" where [biomeFor] just gave it from the overlay's guesses, or
     * where it is a download's guess written into the map ([DownloadedGuesses]), as on Xaero's map.
     */
    @JvmStatic
    fun named(dimension: ResourceKey<Level>, pos: BlockPos, name: String): String {
        val guessed = guessedAt.get() == pos || DownloadedGuesses.isGuess(dimension.identifier().toString(), pos.x, pos.z)
        guessedAt.remove()
        return OverlayBiomes.marked(name, guessed)
    }

    /** Leaving a world: another server's biomes are in another folder. */
    fun forget() = cache.clear()

    private const val MAX_CACHED = 256
}
