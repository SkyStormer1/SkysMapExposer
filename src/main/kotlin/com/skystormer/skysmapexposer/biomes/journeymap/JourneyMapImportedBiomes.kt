package com.skystormer.skysmapexposer.biomes.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapEdits
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.BiomeGrids.Grid
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.REGION
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import net.minecraft.world.level.biome.Biome
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The biomes of shared map files added to JourneyMap's map ([JourneyMapEdits.addShared]), and the
 * biomes guessed for a download of BlueMap into it, as a download into Xaero's map guesses them.
 *
 * JourneyMap's map is only pictures; the biome under the mouse, its own and this mod's biome
 * highlight ([JourneyMapBiomes]) come from its chunk cache, which only holds chunks JourneyMap
 * mapped itself. A shared file keeps every block's biome, so they are kept here, in this mod's
 * folder for the server ([JourneyMapEdits.serverFolder]), one small file per region of a
 * dimension: a biome every 4 blocks, as the game keeps them. Wherever JourneyMap knows a biome
 * itself, its own is used; these fill in only where it knows none.
 * Each file is a [BiomeGrids] grid.
 */
internal object JourneyMapImportedBiomes {

    /** Lately used regions' grids by file, an empty grid where there is no file. Any thread. */
    private val cache = ConcurrentHashMap<Path, Grid>()

    /** This server's folder of [dimension]'s biomes; null outside a world. Client thread. */
    fun folder(dimension: String): Path? = JourneyMapEdits.serverFolder()?.resolve("journeymap-biomes")?.resolve(SafeFiles.name(dimension))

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
        val grid = BiomeGrids.merged(read(folder, regionX, regionZ), overKept, biomeAt) ?: return
        val path = file(folder, regionX, regionZ)
        BiomeGrids.write(path, grid)
        cache[path] = grid
    }

    /**
     * Keeps [guess]'s biomes ([BiomeGuide], from a download of BlueMap) for region ([regionX],
     * [regionZ]), where [drawn] (block x, z in the region) and no biome is kept yet: a shared map
     * file's real biomes are never written over by a guess. Off the client thread.
     */
    fun addGuess(folder: Path, regionX: Int, regionZ: Int, guess: BiomeGuide.Guess, drawn: (Int, Int) -> Boolean) {
        val keys = HashMap<String, ResourceKey<Biome>?>()
        keep(folder, regionX, regionZ, overKept = false) { x, z ->
            if (!drawn(x, z)) null else guess.at(x, z)?.let { name -> keys.getOrPut(name) { BiomeGrids.keyOf(name) } }
        }
    }

    /** Region ([regionX], [regionZ])'s grid, or null where no shared file left any biomes. Any thread; reads the file the first time. */
    fun read(folder: Path, regionX: Int, regionZ: Int): Grid? {
        val path = file(folder, regionX, regionZ)
        val grid = cache[path] ?: BiomeGrids.read(path).also {
            if (cache.size >= MAX_CACHED) cache.clear()
            cache[path] = it
        }
        return grid.takeIf { it.palette.isNotEmpty() }
    }

    /** The biome a shared file in [folder] (a dimension's, [folder]) gave block ([x], [z]), or null. Any thread. */
    fun biomeIn(folder: Path, x: Int, z: Int): ResourceKey<Biome>? {
        val grid = read(folder, Math.floorDiv(x, REGION), Math.floorDiv(z, REGION)) ?: return null
        return grid.at(Math.floorMod(x, REGION) / 4, Math.floorMod(z, REGION) / 4)
    }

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
        val key = known.imported?.let { biomeIn(it, pos.x, pos.z) }
            ?: known.guesses?.let { OverlayBiomes.named(it, pos.x, pos.z) }?.also { guessedAt.set(pos.immutable()) }
            ?: return null
        return Minecraft.getInstance().level?.registryAccess()?.lookupOrThrow(Registries.BIOME)?.getValue(key)
    }

    /** The block whose biome [biomeFor] last answered with a guess, on the thread JourneyMap works out its line on. */
    private val guessedAt = ThreadLocal<BlockPos?>()

    /**
     * For `BlockInfoBiomeMixin`: [name], the biome JourneyMap is about to name at [pos], marked
     * "(guessed)" where [biomeFor] just gave it from the overlay's guesses, as on Xaero's map.
     */
    @JvmStatic
    fun named(pos: BlockPos, name: String): String {
        val guessed = guessedAt.get() == pos
        guessedAt.remove()
        return if (guessed && name.isNotEmpty()) Ui.text("skysmapexposer.map.guessed_biome", name) else name
    }

    /** Leaving a world: another server's biomes are in another folder. */
    fun forget() = cache.clear()

    private const val MAX_CACHED = 256
}
