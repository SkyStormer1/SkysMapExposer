package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.BiomeGrids
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * The biome files kept beside the maps: shared map files' biomes for JourneyMap, and the overlay's
 * guesses. A guess must never take the place of a biome already kept, and a file must read back as
 * it was written.
 */
class BiomeGridsTest {

    private val plains = BiomeGrids.keyOf("minecraft:plains")!!
    private val forest = BiomeGrids.keyOf("minecraft:forest")!!

    @Test
    fun `a grid reads back as it was written`(@TempDir dir: Path) {
        val grid = BiomeGrids.merged(null, overKept = true) { x, _ -> if (x < 256) plains else forest }!!
        val path = dir.resolve("a/0,0.biomes")
        BiomeGrids.write(path, grid)
        val read = BiomeGrids.read(path)
        assertEquals(plains, read.atBlock(10, 300))
        assertEquals(forest, read.atBlock(300, 10))
        assertTrue(read.cells.contentEquals(grid.cells))
    }

    @Test
    fun `a guess fills only where nothing is kept`() {
        val kept = BiomeGrids.merged(null, overKept = true) { x, z -> if (x < 4 && z < 4) forest else null }!!
        val guessed = BiomeGrids.merged(kept, overKept = false) { _, _ -> plains }!!
        assertEquals(forest, guessed.atBlock(1, 1))
        assertEquals(plains, guessed.atBlock(100, 100))
    }

    @Test
    fun `only the chunks an undo took back lose their biomes`() {
        val all = BiomeGrids.merged(null, overKept = true) { _, _ -> plains }!!
        val left = BiomeGrids.without(all, setOf(2 * 32 + 1))!!
        assertNull(left.atBlock(16, 32))
        assertNull(left.atBlock(31, 47))
        assertEquals(plains, left.atBlock(15, 32))
        assertEquals(plains, left.atBlock(32, 47))
        assertNull(BiomeGrids.without(left, setOf(2 * 32 + 1)), "nothing left there")
        assertNull(BiomeGrids.without(BiomeGrids.EMPTY, setOf(1)))
    }

    @Test
    fun `nothing to put in changes nothing`() {
        assertNull(BiomeGrids.merged(null, overKept = true) { _, _ -> null })
    }

    @Test
    fun `a missing or broken file reads as no biomes`(@TempDir dir: Path) {
        assertSame(BiomeGrids.EMPTY, BiomeGrids.read(dir.resolve("none.biomes")))
        val broken = dir.resolve("broken.biomes")
        java.nio.file.Files.write(broken, byteArrayOf(1, 2, 3))
        assertTrue(BiomeGrids.read(broken).let { it.isEmpty && it === BiomeGrids.UNREADABLE }, "not the same as none")
    }

    @Test
    fun `a coarse grid answers by block as the fine one does, a cell per 16 blocks`() {
        // Forest in the north-west quarter, plains elsewhere; one forest cell where a coarse cell reads its middle.
        val fine = BiomeGrids.merged(null, overKept = true) { x, z -> if (x < 256 && z < 256 || x in 8..11 && z in 8..11) forest else plains }!!
        val coarse = fine.coarse()
        assertEquals(BiomeGrids.COARSE, coarse.shift)
        assertEquals((BiomeGrids.CELLS shr BiomeGrids.COARSE) * (BiomeGrids.CELLS shr BiomeGrids.COARSE), coarse.cells.size)
        assertEquals(forest, coarse.atBlock(100, 100))
        assertEquals(plains, coarse.atBlock(400, 100))
        assertEquals(plains, coarse.atBlock(100, 400))
        // Blocks 0 to 15 all take the cell at blocks 8 to 11.
        assertEquals(forest, BiomeGrids.merged(null, overKept = true) { x, z -> if (x in 8..11 && z in 8..11) forest else plains }!!.coarse().atBlock(15, 0))
        assertSame(coarse, coarse.coarse())
        assertSame(BiomeGrids.EMPTY, BiomeGrids.EMPTY.coarse())
    }

    @Test
    fun `JourneyMap's kept grids share the body, the lookups and the merge with the biome files`() {
        // The body alone, inside another file's own header and fields, as JourneyMap's kept grids carry it.
        val grid = BiomeGrids.merged(null, overKept = false) { x, z -> if (z < 4) null else if (x < 256) plains else forest }!!
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            out.writeLong(42L)
            BiomeGrids.writeBody(out, grid)
            out.writeBoolean(true)
        }
        val back = java.io.DataInputStream(bytes.toByteArray().inputStream()).use { input ->
            assertEquals(42L, input.readLong())
            BiomeGrids.readBody(input)!!.also { assertTrue(input.readBoolean()) }
        }
        assertTrue(back.cells.contentEquals(grid.cells))
        // 0 is no biome, else 1 + its place in the list: what the tint's colour lists are built on.
        assertEquals(0, back.index(0, 0))
        assertEquals(plains, back.palette[back.index(0, 1) - 1])
        assertEquals(false, back.complete)
        // A shared file's biomes fill the row JourneyMap had none in, and nothing else.
        val filled = BiomeGrids.merged(back, overKept = false) { _, _ -> forest }!!
        assertEquals(forest, filled.at(0, 0))
        assertEquals(plains, filled.at(0, 1))
        assertTrue(filled.complete)
        assertEquals(false, BiomeGrids.blank().complete)
        assertNull(BiomeGrids.blank().at(5, 5))
    }
}
