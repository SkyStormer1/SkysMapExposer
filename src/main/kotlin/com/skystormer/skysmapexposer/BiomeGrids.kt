package com.skystormer.skysmapexposer

import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * A region's biomes, one every 4 blocks as the game keeps them, and the small file they are kept
 * in: the biomes of shared map files added to JourneyMap's map, and the biomes guessed for the
 * BlueMap overlay ([OverlayBiomes]).
 *
 * Each file: "SMEB", format 1, then deflated: the biomes used, then each 4-block cell's (0 none,
 * else 1 + its place in that list), z by x.
 */
object BiomeGrids {

    /**
     * A region's cells, [CELLS] square, each 0 or 1 + an index into [palette]; or, [shift] above 0,
     * a coarse copy ([coarse]) with a cell per `4 << shift` blocks.
     */
    class Grid(val palette: List<ResourceKey<Biome>>, val cells: ShortArray, val shift: Int = 0) {
        private val across = CELLS shr shift

        /** The biome of cell ([cellX], [cellZ]), each 0 until [CELLS] as for a fine grid. */
        fun at(cellX: Int, cellZ: Int): ResourceKey<Biome>? =
            cells[(cellZ shr shift) * across + (cellX shr shift)].toInt().takeIf { it > 0 }?.let { palette[it - 1] }

        /** The biome of block ([x], [z]) of the region, counted from its north-west corner. */
        fun atBlock(x: Int, z: Int): ResourceKey<Biome>? = at(x shr 2, z shr 2)

        val isEmpty: Boolean get() = palette.isEmpty()

        /** This grid with a cell per 16 blocks, for regions shown only zoomed far out: a sixteenth of the memory. */
        fun coarse(): Grid = if (shift >= COARSE || cells.isEmpty()) this else Grid(palette, coarseCells(cells), COARSE)
    }

    /** How many times coarser a coarse grid's side is, as a shift: a cell per 16 blocks. */
    const val COARSE = 2

    /**
     * A fine region's [cells] ([CELLS] square) a cell per 16 blocks, each the fine cell in its middle:
     * for the guesses kept for regions far out ([OverlayBiomes]) and JourneyMap's coarse regions alike.
     */
    fun coarseCells(cells: ShortArray): ShortArray {
        val side = CELLS shr COARSE
        val middle = (1 shl COARSE) / 2
        return ShortArray(side * side) { cells[((it / side shl COARSE) + middle) * CELLS + (it % side shl COARSE) + middle] }
    }

    /** Cells along a region's side: 512 blocks, 4 to a cell. */
    const val CELLS = BlueMapPicture.REGION / 4

    /** No biomes at all: no file, or one that does not read. */
    val EMPTY = Grid(emptyList(), ShortArray(0))

    /**
     * [old]'s cells with [biomeAt] (block x, z in the region, read at each cell's middle) put in:
     * over cells [old] already has only if [overKept]. Null if nothing changed.
     */
    fun merged(old: Grid?, overKept: Boolean, biomeAt: (Int, Int) -> ResourceKey<Biome>?): Grid? {
        require(old == null || old.shift == 0) { "Merging into a coarse grid" }
        val palette = ArrayList(old?.palette.orEmpty())
        val indexOf = HashMap<ResourceKey<Biome>, Int>().apply { palette.forEachIndexed { i, key -> put(key, i) } }
        val cells = old?.cells?.takeIf { it.isNotEmpty() }?.copyOf() ?: ShortArray(CELLS * CELLS)
        var any = false
        for (cellZ in 0 until CELLS) for (cellX in 0 until CELLS) {
            val index = cellZ * CELLS + cellX
            if (!overKept && cells[index] > 0) continue
            val biome = biomeAt(cellX * 4 + 2, cellZ * 4 + 2) ?: continue
            // Never more biomes than the file may hold: a longer list would be refused whole when read.
            val at = indexOf[biome] ?: if (palette.size >= MAX_BIOMES) continue else palette.size.also { palette.add(biome); indexOf[biome] = it }
            cells[index] = (at + 1).toShort()
            any = true
        }
        return if (any) Grid(palette, cells) else null
    }

    /** A biome's key from its name ("minecraft:plains"), or null if it is not a name. */
    fun keyOf(name: String): ResourceKey<Biome>? = runCatching { ResourceKey.create(Registries.BIOME, Identifier.parse(name)) }.getOrNull()

    fun write(path: Path, grid: Grid) {
        require(grid.shift == 0) { "Writing a coarse grid" }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(FORMAT)
            DataOutputStream(DeflaterOutputStream(out)).use { body ->
                body.writeShort(grid.palette.size)
                for (key in grid.palette) body.writeUTF(key.identifier().toString())
                if (grid.cells.isEmpty()) repeat(CELLS * CELLS) { body.writeShort(0) } else for (cell in grid.cells) body.writeShort(cell.toInt())
            }
        }
        path.parent?.let { Files.createDirectories(it) }
        SafeFiles.write(path, bytes.toByteArray())
    }

    /** The grid in [path]: [EMPTY] if there is no file or it does not read. */
    fun read(path: Path): Grid {
        if (!Files.isRegularFile(path)) return EMPTY
        return try {
            DataInputStream(Files.newInputStream(path).buffered()).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != FORMAT) return EMPTY
                DataInputStream(InflaterInputStream(input)).use { body ->
                    val count = body.readUnsignedShort()
                    if (count > MAX_BIOMES) return EMPTY
                    val palette = List(count) { ResourceKey.create(Registries.BIOME, Identifier.parse(body.readUTF())) }
                    val cells = ShortArray(CELLS * CELLS) { body.readShort() }
                    if (cells.any { it < 0 || it > count }) return EMPTY
                    Grid(palette, cells)
                }
            }
        } catch (e: Exception) {
            Log.warn("Could not read the biomes in {}: {}", path.fileName, e.toString())
            EMPTY
        }
    }

    /** When [path] was last written, or 0 if there is no file. */
    fun fileTime(path: Path): Long = try {
        Files.getLastModifiedTime(path).toMillis()
    } catch (e: Exception) {
        0L
    }

    private const val MAGIC = 0x534D4542 // "SMEB"
    private const val FORMAT = 1
    private const val MAX_BIOMES = 4096
}
