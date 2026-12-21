package com.skystormer.skysmapexposer.biomes

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Session
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Where a download of BlueMap wrote a guessed biome ([BiomeGuide]) into your map, so both maps can
 * say "(guessed)" there ([OverlayBiomes.marked]).
 *
 * A download has to write a biome into each block it adds: Xaero and JourneyMap shade grass,
 * leaves and water by it. Once written, the map names that biome as its own, with nothing to tell
 * a guess from one you saw. So each download notes here, for this server, which blocks got a
 * guess: a [BiomeGrids] grid per region, a biome every 4 blocks, in this mod's folder for the
 * server. A guess stops being one when the game gives you the real biome there: you load that
 * chunk later than the guess was written ([Session.visits]), or a shared map file writes its own
 * biomes over it ([clear]).
 */
object DownloadedGuesses {

    /** A region's guesses and the minute they were last written ([Clock]). */
    private class Noted(val grid: BiomeGrids.Grid, val minute: Int)

    /** Lately used regions' guesses by file; an empty grid where there is no file. Any thread. */
    private val cache = ConcurrentHashMap<Path, Noted>()

    private fun folder(serverFolder: Path, dimension: String): Path =
        serverFolder.resolve("downloaded-guesses").resolve(SafeFiles.name(dimension))

    private fun file(serverFolder: Path, dimension: String, regionX: Int, regionZ: Int): Path =
        folder(serverFolder, dimension).resolve("$regionX,$regionZ.biomes")

    /**
     * Notes [guess]'s biomes for region ([regionX], [regionZ]) of [dimension] where [written] (block
     * x, z in the region): the blocks the download gave a guessed biome. A newer guess replaces an
     * older one. Blocking (writes a small file): off the client thread.
     */
    fun add(dimension: String, regionX: Int, regionZ: Int, guess: BiomeGuide.Guess, written: (Int, Int) -> Boolean) {
        val serverFolder = Session.folderHere() ?: return
        val keyAt = BiomeGrids.keysOf(guess)
        val path = file(serverFolder, dimension, regionX, regionZ)
        val grid = BiomeGrids.merged(read(path).grid.takeIf { it.palette.isNotEmpty() }, overKept = true) { x, z -> if (written(x, z)) keyAt(x, z) else null } ?: return
        save(path, grid)
    }

    /**
     * Takes the guesses off region ([regionX], [regionZ]) of [dimension] where [real] (block x, z in
     * the region): a shared map file wrote its real biomes there. Blocking: off the client thread.
     */
    fun clear(dimension: String, regionX: Int, regionZ: Int, real: (Int, Int) -> Boolean) {
        val serverFolder = Session.folderHere() ?: return
        val path = file(serverFolder, dimension, regionX, regionZ)
        val old = read(path).grid
        if (old.palette.isEmpty()) return
        val cells = old.cells.copyOf()
        var changed = false
        for (cellZ in 0 until BiomeGrids.CELLS) for (cellX in 0 until BiomeGrids.CELLS) {
            val index = cellZ * BiomeGrids.CELLS + cellX
            if (cells[index] > 0 && real(cellX * 4 + 2, cellZ * 4 + 2)) {
                cells[index] = 0
                changed = true
            }
        }
        if (changed) save(path, BiomeGrids.Grid(old.palette, cells))
    }

    /**
     * Whether the biome your map has at block ([x], [z]) of [dimension] is a download's guess: one
     * was noted there and you have not loaded that chunk since. Any thread; may read a small file.
     */
    fun isGuess(dimension: String, x: Int, z: Int): Boolean {
        val serverFolder = Session.folderHere() ?: return false
        val noted = read(file(serverFolder, dimension, BiomeGrids.regionOf(x), BiomeGrids.regionOf(z)))
        if (noted.grid.palette.isEmpty()) return false
        if (noted.grid.atBlock(Math.floorMod(x, REGION), Math.floorMod(z, REGION)) == null) return false
        val seen = Session.current?.visits?.lastSeen(dimension, x shr 4, z shr 4) ?: 0
        return seen <= noted.minute
    }

    private fun read(path: Path): Noted = cache[path] ?: Noted(BiomeGrids.read(path), Clock.minutesOf(BiomeGrids.fileTime(path))).also {
        if (cache.size >= MAX_CACHED) cache.clear()
        cache[path] = it
    }

    private fun save(path: Path, grid: BiomeGrids.Grid) {
        BiomeGrids.write(path, grid)
        cache[path] = Noted(grid, Clock.nowMinutes())
    }

    /** Leaving a world: another server's guesses are in another folder. */
    fun forget() = cache.clear()

    private const val REGION = BiomeGrids.CELLS * 4
    private const val MAX_CACHED = 256
}
