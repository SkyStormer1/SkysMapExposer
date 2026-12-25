package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import com.skystormer.skysmapexposer.terrain.FloorColumns
import com.skystormer.skysmapexposer.terrain.HiresSurface
import com.skystormer.skysmapexposer.terrain.HiresTile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

/** The sea floor from BlueMap's 3D tiles: reading it out of a tile, keeping it, and Xaero's water over it. */
class FloorColumnsTest {

    private class Face(
        val x: Int, val z: Int, val y: Float, val texture: Int, val tint: Int = 0xFFFFFF,
        val width: Float = 1f, val sky: Int = 15, val light: Int = 0, val ao: Int = 255,
    )

    /** A 3D tile file of one up-facing block square (two triangles) per face. */
    private fun prbm(faces: List<Face>): ByteArray {
        val triangles = faces.size * 2
        val corners = triangles * 3
        val buffer = ByteBuffer.allocate(128 + corners * 21 + faces.size * 12).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(1).put(6)
        fun u24(v: Int) { buffer.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte()) }
        u24(corners)
        u24(0)
        fun attribute(name: String, type: Int) {
            buffer.put(name.toByteArray()).put(0).put(type.toByte())
            while (buffer.position() % 4 != 0) buffer.put(0)
        }
        attribute("position", 0x21)
        for (f in faces) {
            val square = listOf(0 to 0, 1 to 0, 1 to 1, 0 to 0, 1 to 1, 0 to 1)
            for ((dx, dz) in square) buffer.putFloat(f.x + dx * f.width).putFloat(f.y).putFloat((f.z + dz).toFloat())
        }
        attribute("normal", 0x23)
        repeat(corners) { buffer.put(0).put(127).put(0) }
        attribute("color", 0x23)
        for (f in faces) repeat(6) { buffer.put((f.tint shr 16).toByte()).put((f.tint shr 8).toByte()).put(f.tint.toByte()) }
        attribute("ao", 0x07)
        for (f in faces) repeat(6) { buffer.put(f.ao.toByte()) }
        attribute("sunlight", 0x03)
        for (f in faces) repeat(6) { buffer.put(f.sky.toByte()) }
        attribute("blocklight", 0x03)
        for (f in faces) repeat(6) { buffer.put(f.light.toByte()) }
        while (buffer.position() % 4 != 0) buffer.put(0)
        faces.forEachIndexed { i, f -> buffer.putInt(f.texture).putInt(i * 6).putInt(6) }
        buffer.putInt(-1)
        return buffer.array().copyOf(buffer.position())
    }

    private val textures = listOf(
        FloorColumns.Texture("minecraft:block/sand", 0xFFDBCFA3.toInt()),
        FloorColumns.Texture("minecraft:block/water_still", 0xB4B1B1B1.toInt()),
    )

    @Test
    fun `water over a bed is read out, land and ice are not`() {
        val tile = HiresTile.read(prbm(listOf(
            Face(0, 0, 58f, 0), Face(0, 0, 62.875f, 1, tint = 0x3F76E4), // sea: sand at 57, water up to 62
            Face(1, 0, 64f, 0), // land
            Face(0, 1, 50f, 0), Face(0, 1, 62.875f, 1), Face(0, 1, 63f, 0), // something solid over the water
        )))
        val columns = FloorColumns.of(tile, textures, 2)
        assertTrue(columns.has(0))
        assertEquals(58, columns.bedTop[0].toInt())
        assertEquals(63, columns.waterTop[0].toInt())
        assertEquals(0xDBCFA3, columns.bedColour[0])
        assertEquals(FloorColumns.tinted(0xB4B1B1B1.toInt(), 0x3F76E4), columns.waterColour[0])
        assertFalse(columns.has(1))
        assertFalse(columns.has(2))
        assertEquals(1, columns.count)

        val again = FloorColumns.decode(columns.encode())
        assertEquals(columns.size, again.size)
        for (i in 0 until 4) {
            assertEquals(columns.has(i), again.has(i))
            if (columns.has(i)) {
                assertEquals(columns.bedTop[i], again.bedTop[i])
                assertEquals(columns.waterTop[i], again.waterTop[i])
                assertEquals(columns.bedColour[i], again.bedColour[i])
                assertEquals(columns.waterColour[i], again.waterColour[i])
            }
        }
    }

    @Test
    fun `xaero's water hides the bed more the deeper it is, down to its minimum light`() {
        val water = 0xB42C5287.toInt()
        val bed = 0xDBCFA3
        val shallow = FloorColumns.xaeroWater(water, bed, 1, 60, 60, 60)
        val deep = FloorColumns.xaeroWater(water, bed, 15, 46, 46, 46)
        val deeper = FloorColumns.xaeroWater(water, bed, 30, 31, 31, 31)
        fun red(c: Int) = (c shr 16) and 0xFF
        assertTrue(red(shallow) > red(deep))
        // Past 15 blocks no sky is left, and the depth's own darkening is already at its 0.9 floor.
        assertEquals(deep, deeper)
        // The water layer alone, at its texture's opacity, then the bed at 9/24 light behind it.
        val alpha = 0xB4 / 255f
        val bedLight = TilePixels.xaeroLight(46, 46, 46) * 9f / 24f * (1 - alpha)
        assertEquals((0x2C * alpha + 0xDB * bedLight).toInt(), red(deep))
    }

    @Test
    fun `the floor is only drawn where there is water over a bed`() {
        val size = 2
        val none = FloorColumns.NONE
        val floor = SeaFloor.draw(
            size,
            bedTop = shortArrayOf(58, none, 40, 58),
            bedColour = intArrayOf(0xDBCFA3, 0, 0x7F7F7F, 0xDBCFA3),
            waterTop = shortArrayOf(63, none, 63, none),
            waterColour = intArrayOf(0xB42C5287.toInt(), 0, 0xB42C5287.toInt(), 0),
        )
        assertTrue(floor[0] != 0)
        assertEquals(0, floor[1])
        assertTrue(floor[2] != 0)
        assertEquals(0, floor[3])
        // Deeper water over a darker bed comes out darker.
        assertTrue((floor[2] and 0xFF) < (floor[0] and 0xFF))
    }

    private val surfaceTextures = listOf(
        FloorColumns.Texture("minecraft:block/sand", 0xFFFF0000.toInt()),
        FloorColumns.Texture("minecraft:block/oak_leaves", 0x8000FF00.toInt()),
        FloorColumns.Texture("minecraft:block/blue_wool", 0xFF0000FF.toInt()),
        FloorColumns.Texture("minecraft:block/water_still", 0x800080FF.toInt()),
    )

    @Test
    fun `projection samples narrow faces and blends foliage over the visible ground`() {
        val tile = HiresTile.read(prbm(listOf(
            Face(0, 0, 60f, 0), Face(0, 0, 61f, 1, tint = 0xFF80FF),
            Face(1, 0, 61f, 2, width = 0.5f),
            Face(2, 0, 61f, 2, sky = 0, ao = 127),
            Face(3, 0, 61f, 2, sky = 0, light = 15, ao = 127),
        )))
        val columns = HiresSurface.render(tile, surfaceTextures, 0, 0, 4, 1) { false }
        assertEquals(0xFF7F4000.toInt(), columns.colour[0], "the transmitted tint is blended over the ground")
        assertEquals(0x800000FF.toInt(), columns.colour[1], "two of four samples are on the model")
        assertTrue((columns.colour[2] and 255) < (columns.colour[3] and 255))
        assertTrue((columns.colour[3] and 255) < 255, "ambient occlusion remains with full block light")
        assertEquals(15, columns.light[3].toInt())
    }

    @Test
    fun `water retains measured depth and visible bed colour while opaque objects hide it`() {
        val tile = HiresTile.read(prbm(listOf(
            Face(0, 0, 62.875f, 3), Face(0, 0, 61f, 0),
            Face(1, 0, 62.875f, 3), Face(1, 0, 55f, 0),
            Face(2, 0, 62.875f, 3), Face(2, 0, 64f, 2),
            Face(3, 0, 62.875f, 3),
        )))
        val columns = HiresSurface.render(tile, surfaceTextures, 0, 0, 4, 1) { false }
        assertEquals(listOf(2, 8, 0, -1), columns.depth.map(Short::toInt))
        assertEquals(listOf(62, 62, 63, 62), columns.height.map(Short::toInt))
        assertEquals(0xFFFF0000.toInt(), columns.groundColour[0])
        assertEquals(0xFF0000FF.toInt(), columns.colour[2])
        assertTrue(((columns.colour[0] ushr 16) and 255) > ((columns.colour[1] ushr 16) and 255))
    }

    @Test
    fun `Detailed counts only still and flowing water as water, as before it shared the sea floor's textures`() {
        val wheel = FloorColumns.Texture("create:block/water_wheel", 0xFF8B5A2B.toInt())
        assertTrue(FloorColumns.Texture("minecraft:block/water_still", 0).plainWater)
        assertTrue(FloorColumns.Texture("minecraft:block/water_flow", 0).plainWater)
        assertFalse(wheel.plainWater)
        assertFalse(FloorColumns.Texture("minecraft:block/water_overlay", 0).plainWater)
        // The sea floor's own, wider test is unchanged.
        assertTrue(wheel.water)

        val textures = surfaceTextures + wheel
        val tile = HiresTile.read(prbm(listOf(Face(0, 0, 61f, 0), Face(0, 0, 63f, 4))))
        val columns = HiresSurface.render(tile, textures, 0, 0, 1, 1) { false }
        assertEquals(0, columns.depth[0].toInt(), "a mod's block named after water is land")
        assertEquals(62, columns.height[0].toInt(), "its top, not the sand under it")
    }

    @Test
    fun `models respect selection and unexplored chunks at a translated negative tile boundary`() {
        val lowres = BlueMapPicture.RegionPicture(-1, -1)
        val size = 32
        val flat = 0xFF666666.toInt()
        val lowresTile = BlueMapPicture.Tile(-16, -16, size, IntArray(size * size) { flat }, ShortArray(size * size) { 63 }, ByteArray(size * size))
        lowres.fill(lowresTile, -510, -508, -492, -508)
        val gaps = BitSet().apply { set(0) }
        val requests = ArrayList<Pair<Int, Int>>()
        val layout = BlueMap.HiresLayout(16, 1, 3)
        val model = HiresTile.read(prbm(listOf(Face(0, 1, 64f, 2), Face(1, 1, 64f, 2))))
        val columns = checkNotNull(DetailedBlueMap.project(lowres, gaps, layout, surfaceTextures, { false }) { x, z, render ->
            requests += x to z
            render(model)
        })
        assertEquals(listOf(-32 to -32), requests)
        assertEquals(14, DetailedBlueMap.wantedColumns(lowres, gaps))
        val region = DetailedBlueMap.Region(columns, emptyList())
        val row = 4 * BlueMapPicture.REGION
        assertEquals(0, region.picture(row + 1, lowres), "outside the selection despite the model")
        assertEquals(0xFF0000FF.toInt(), region.picture(row + 2, lowres), "model-local x = 1, z = 1")
        assertEquals(lowres.shaded(3, 4), region.picture(row + 3, lowres), "no face leaves the flat pixel")
        assertFalse(region.hasColumn(row + 18), "outside the unexplored chunk")
        assertEquals(null, DetailedBlueMap.project(lowres, gaps, layout, surfaceTextures, { false }) { _, _, _ -> null })
    }

    @Test
    fun `only tiles over water are read for water alone`() {
        val gaps = BitSet().apply { set(0, 1024) }
        val layout = BlueMap.HiresLayout(16, 0, 0)
        val lowres = BlueMapPicture.RegionPicture(0, 0).apply { colour.fill(0xFF123456.toInt()) }
        val asked = ArrayList<Pair<Int, Int>>()
        // One wet block, in the last row and column of tile (2, 1).
        val water = BitSet().apply { set(31 * BlueMapPicture.REGION + 47) }
        DetailedBlueMap.project(lowres, gaps, layout, surfaceTextures, { false }, water) { x, z, _ -> asked += x to z; null }
        assertEquals(listOf(2 to 1), asked)
    }

    @Test
    fun `the sea floor is at its own depth under a tall plant`() {
        val columns = com.skystormer.skysmapexposer.terrain.HiresSurface.Columns(2)
        for (i in 0..1) { columns.height[i] = 62; columns.depth[i] = 10 } // The floor is at 52.
        columns.plantHeight[0] = 53 // Seagrass
        columns.plantHeight[1] = 58 // Kelp
        assertEquals(listOf(1, 6), listOf(columns.bedBelowPlant(0), columns.bedBelowPlant(1)))
    }
}
