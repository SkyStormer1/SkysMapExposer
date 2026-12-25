package com.skystormer.skysmapexposer.biomes

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import net.minecraft.client.Minecraft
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

        /** Cell ([cellX], [cellZ]) as kept: 0 for none, else 1 + its biome's place in [palette]. Each 0 until [CELLS] as for a fine grid. */
        fun index(cellX: Int, cellZ: Int): Int = cells[(cellZ shr shift) * across + (cellX shr shift)].toInt()

        /** The biome of cell ([cellX], [cellZ]), each 0 until [CELLS] as for a fine grid. */
        fun at(cellX: Int, cellZ: Int): ResourceKey<Biome>? = index(cellX, cellZ).takeIf { it > 0 }?.let { palette[it - 1] }

        /** Whether every cell has a biome. */
        val complete: Boolean get() = cells.isNotEmpty() && cells.none { it.toInt() == 0 }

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

    /** A fine grid with no biome in any cell yet, to look cells up in. */
    fun blank() = Grid(emptyList(), ShortArray(CELLS * CELLS))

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

    /** [old] with nothing in [chunks] (`z * 32 + x` in the region) any more. Null if it had nothing there. */
    fun without(old: Grid, chunks: Set<Int>): Grid? {
        if (old.cells.isEmpty()) return null
        val cells = old.cells.copyOf()
        var any = false
        for (i in cells.indices) {
            if (cells[i] == 0.toShort() || (i / CELLS shr 2) * 32 + (i % CELLS shr 2) !in chunks) continue
            cells[i] = 0
            any = true
        }
        return if (any) Grid(old.palette, cells) else null
    }

    /** A biome's key from its name ("minecraft:plains"), or null if it is not a name. */
    fun keyOf(name: String): ResourceKey<Biome>? = runCatching { ResourceKey.create(Registries.BIOME, Identifier.parse(name)) }.getOrNull()

    /**
     * A test of whether the game you are playing knows a biome ("minecraft:plains"): the guide
     * ([BiomeGuide]) serves every version, and a biome only a newer one has must never be guessed.
     * Taken from the world now, so it holds for a whole guess even if the world goes meanwhile; null
     * outside a world, where none can be told, and then nothing is guessed (a guess with no biome
     * allowed would come out empty and be kept). Any thread.
     */
    fun inThisGame(): ((String) -> Boolean)? {
        val biomes = Minecraft.getInstance().level?.registryAccess()?.lookupOrThrow(Registries.BIOME) ?: return null
        return { name -> keyOf(name)?.let { biomes.get(it).isPresent } ?: false }
    }

    /**
     * [guess]'s biome at each block (x, z in the region) as a key, for [merged]: each name made a key
     * once, as the same few names repeat in every cell. One thread at a time.
     */
    fun keysOf(guess: BiomeGuide.Guess): (Int, Int) -> ResourceKey<Biome>? {
        val keys = HashMap<String, ResourceKey<Biome>?>()
        return { x, z -> guess.at(x, z)?.let { name -> keys.getOrPut(name) { keyOf(name) } } }
    }

    /** The region block [block] (x or z) lies in. */
    fun regionOf(block: Int): Int = Math.floorDiv(block, BlueMapPicture.REGION)

    /** The biome at world block ([x], [z]) in the grid [gridOf] gives for its region (x, z), or null: how every map looks a block up. */
    inline fun atWorldBlock(x: Int, z: Int, gridOf: (Int, Int) -> Grid?): ResourceKey<Biome>? =
        gridOf(regionOf(x), regionOf(z))?.atBlock(Math.floorMod(x, BlueMapPicture.REGION), Math.floorMod(z, BlueMapPicture.REGION))

    fun write(path: Path, grid: Grid) {
        require(grid.shift == 0) { "Writing a coarse grid" }
        writeFramed(path, MAGIC, FORMAT) { body -> writeBody(body, grid) }
    }

    /**
     * Writes [path] the safe way ([SafeFiles.write]) as this mod's biome files are framed: [magic],
     * [format], then whatever [body] writes, deflated. The guesses' and shared files' grids, and
     * JourneyMap's kept grids.
     */
    fun writeFramed(path: Path, magic: Int, format: Int, body: (DataOutputStream) -> Unit) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(magic)
            out.writeInt(format)
            DataOutputStream(DeflaterOutputStream(out)).use(body)
        }
        SafeFiles.write(path, bytes.toByteArray())
    }

    /**
     * What [body] reads from [path] as [writeFramed] wrote it; null where there is no file, or it is
     * not of [magic] and [format]. Throws where it does not read.
     */
    fun <T> readFramed(path: Path, magic: Int, format: Int, body: (DataInputStream) -> T?): T? {
        if (!Files.isRegularFile(path)) return null
        return DataInputStream(Files.newInputStream(path).buffered()).use { input ->
            if (input.readInt() != magic || input.readInt() != format) null else DataInputStream(InflaterInputStream(input).buffered()).use(body)
        }
    }

    /** [grid]'s biomes used, then each cell: this file's body, and part of JourneyMap's kept grids'. */
    fun writeBody(body: DataOutputStream, grid: Grid) {
        require(grid.shift == 0) { "Writing a coarse grid" }
        body.writeShort(grid.palette.size)
        for (key in grid.palette) body.writeUTF(key.identifier().toString())
        if (grid.cells.isEmpty()) repeat(CELLS * CELLS) { body.writeShort(0) } else for (cell in grid.cells) body.writeShort(cell.toInt())
    }

    /** A grid as [writeBody] wrote it; null if it does not read as one. */
    fun readBody(body: DataInputStream): Grid? {
        val count = body.readUnsignedShort()
        if (count > MAX_BIOMES) return null
        val palette = List(count) { ResourceKey.create(Registries.BIOME, Identifier.parse(body.readUTF())) }
        val cells = ShortArray(CELLS * CELLS) { body.readShort() }
        if (cells.any { it < 0 || it > count }) return null
        return Grid(palette, cells)
    }

    /** The grid in [path]: [EMPTY] if there is no file, [UNREADABLE] if there is one that does not read. */
    fun read(path: Path): Grid {
        return try {
            SafeFiles.whenFree { readFramed(path, MAGIC, FORMAT, ::readBody) } ?: if (Files.notExists(path)) EMPTY else UNREADABLE
        } catch (e: Exception) {
            Log.warn("Could not read the biomes in {}: {}", path.fileName, e.toString())
            UNREADABLE
        }
    }

    /** Empty to look at, as [EMPTY], but for a file that has something this could not read: not to be written over without a copy. */
    val UNREADABLE = Grid(emptyList(), ShortArray(0))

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
