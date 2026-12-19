package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

/** Terrain files someone else made: checked before they are offered, and a cut-short one keeps what is whole. */
class TerrainFileTest {

    @TempDir
    lateinit var folder: Path

    private val area = ShareFormat.Area(0, 0, 63, 31)
    private val batch = ByteArray(40) { it.toByte() }

    private fun file(
        from: String = "Sky_Stormer", dimension: String = "minecraft:overworld", layer: Int = MapLayers.SURFACE,
        regions: List<Pair<Int, Int>> = listOf(0 to 0, 1 to 0), header: (DataOutputStream) -> Unit = {
            SharedTerrain.startFile(it, from, dimension, layer, area)
        },
    ): Path {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            header(out)
            for ((x, z) in regions) SharedTerrain.writeRegion(out, x, z, 3, batch)
        }
        return Files.write(folder.resolve("test${SharedTerrain.EXTENSION}"), bytes.toByteArray())
    }

    private fun batchAt(path: Path, entry: SharedTerrain.Entry): ByteArray = RandomAccessFile(path.toFile(), "r").use { input ->
        ByteArray(entry.length).also { input.seek(entry.offset); input.readFully(it) }
    }

    @Test
    fun `a whole file opens with each region where it is`() {
        val path = file()
        val opened = SharedTerrain.read(path)
        assertEquals(listOf(0 to 0, 1 to 0), opened.entries.map { it.regionX to it.regionZ })
        assertFalse(opened.cutShort)
        for (entry in opened.entries) assertArrayEquals(batch, batchAt(path, entry))
    }

    @Test
    fun `a file cut short keeps the whole regions before the cut`() {
        val path = file()
        val whole = Files.readAllBytes(path)
        Files.write(path, whole.copyOf(whole.size - 10))
        val opened = SharedTerrain.read(path)
        assertTrue(opened.cutShort)
        assertEquals(listOf(0 to 0), opened.entries.map { it.regionX to it.regionZ })
        assertArrayEquals(batch, batchAt(path, opened.entries.single()))
    }

    @Test
    fun `places are counted as read, so a name written the long way does not move them`() {
        // "A" in two bytes: modified UTF-8 reads it, though writing it again takes one.
        val path = file(header = { out ->
            out.write(SharedTerrain.MAGIC)
            out.writeInt(SharedTerrain.VERSION)
            out.writeShort(2)
            out.write(byteArrayOf(0xC1.toByte(), 0x81.toByte()))
            out.writeUTF("minecraft:overworld")
            out.writeInt(MapLayers.SURFACE)
            ShareFormat.writeArea(out, area)
            out.writeLong(0)
        })
        val opened = SharedTerrain.read(path)
        assertEquals("A", opened.from)
        for (entry in opened.entries) assertArrayEquals(batch, batchAt(path, entry))
    }

    @Test
    fun `who it is from is made plain`() {
        assertEquals("Sky", SharedTerrain.read(file(from = "§cSky\n")).from)
    }

    @Test
    fun `a bad dimension, layer, region or a region twice is refused`() {
        assertThrows(Exception::class.java) { SharedTerrain.read(file(dimension = "not a dimension")) }
        assertThrows(Exception::class.java) { SharedTerrain.read(file(layer = 100_000)) }
        assertThrows(Exception::class.java) { SharedTerrain.read(file(regions = listOf(0 to 0, 0 to 0))) }
        assertThrows(Exception::class.java) { SharedTerrain.read(file(regions = listOf(5 to 5))) }
        SharedTerrain.read(file(layer = -4))
    }

    @Test
    fun `a box past the world border saves as one that opens`() {
        val huge = ShareFormat.Area(-2_500_000, -2_500_000, 2_500_000, 2_500_000)
        val area = SharedTerrain.fileArea(huge, listOf(0 to 0, 2 to 1))!!
        assertEquals(listOf(0, 0, 95, 63), listOf(area.left, area.top, area.right, area.bottom))
        val all = SharedTerrain.fileArea(null, listOf(-60_000 to 0, 60_000 to 0))!!
        assertTrue(all.width <= 3_750_000)
        assertNull(SharedTerrain.fileArea(ShareFormat.Area(0, 0, 10, 10), listOf(5 to 5)))
    }
}
