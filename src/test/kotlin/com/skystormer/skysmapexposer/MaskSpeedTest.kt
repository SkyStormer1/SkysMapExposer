package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan
import com.skystormer.skysmapexposer.tiles.TileStore
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.BitSet
import kotlin.random.Random

/** Which blocks of a tile are drawn on Xaero's map, each chunk of the picture looked at once. */
class MaskSpeedTest {
    private val size = 500

    private fun tile(present: BitSet) = TileStore.Tile(TileStore.Key("overworld", 1, -1, 0), 1, size).apply {
        imageSize = size + 1
        this.present = present
    }

    @Test
    fun `the same is drawn as asked block by block, the second time too, and after a new picture`() {
        val random = Random(5)
        val tile = tile(BitSet())
        repeat(30) {
            val present = BitSet().apply { set(0, (size + 1) * (size + 1)) }
            // Holes, some a single block, and BlueMap's edge two blocks wide.
            repeat(random.nextInt(60)) { present.clear(random.nextInt(size) * (size + 1) + random.nextInt(size)) }
            if (it % 2 == 0) for (z in 0 until size) present.clear(z * (size + 1) + 160, z * (size + 1) + 162)
            tile.present = present
            val wanted = BitSet().apply { repeat(3000) { set(random.nextInt(4096)) } }
            val chunkWanted = { x: Int, z: Int -> wanted[Math.floorMod(z, 64) * 64 + Math.floorMod(x, 64)] }
            val slow = XaeroTerrainPlan.rectanglesOf(-size, 0, size, 0, 0, chunkWanted) { x, z -> tile.hasDataAt(x + size, z) }
            fun fast() = XaeroTerrainPlan.rectanglesOf(
                -size, 0, size, 0, 0, chunkWanted, whole = { minX, minZ, maxX, maxZ -> tile.hasWholeChunk(minX + size, minZ, maxX + size, maxZ) },
            ) { x, z -> tile.hasDataAt(x + size, z) }
            assertEquals(slow.count, fast().count)
            assertArrayEquals(slow.rectangles, fast().rectangles)
        }
    }

    @Test
    fun `nothing is there without a picture`() {
        assertEquals(false, TileStore.Tile(TileStore.Key("overworld", 1, 0, 0), 1, size).hasWholeChunk(0, 0, 4, 16))
    }
}
