package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Blocks
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.BitSet

/** A map file says for each chunk whether whoever saved it was there. */
class ExploredMarksTest {

    @TempDir
    lateinit var folder: Path

    private val world = Config.OVERWORLD
    private val header = ShareFormat.Header("Sky", world, 1, 0, 1, ShareFormat.Area(0, 0, 31, 31))

    private fun chunk() = SharedTerrain.SharedChunk().apply { for (i in 0 until 256) state[i] = Blocks.STONE.defaultBlockState() }

    /** Nine chunks in a row, the [explored] ones marked. */
    private fun batch(vararg explored: Int): ByteArray {
        val writer = SharedTerrain.Writer()
        for (x in 0 until 9) writer.chunk(x, 0, chunk(), x in explored)
        return writer.pack(header)
    }

    /** The batch with what comes after its header changed by [change]. */
    private fun changed(bytes: ByteArray, change: (ByteArray) -> ByteArray): ByteArray = ShareFormat.open(bytes) { batch ->
        val rest = change(batch.input.readAllBytes())
        ShareFormat.pack(batch.format, batch.header, batch.count) { it.write(rest) }
    }

    private fun bits(vararg chunks: Int) = BitSet().apply { chunks.forEach(::set) }

    @Test
    fun `the marks come back, for the right chunks`() {
        val region = SharedTerrain.regionOf(batch(1, 8), 0, 0)
        assertEquals(bits(1, 8), region.explored)
        assertEquals(BitSet(), SharedTerrain.regionOf(batch(), 0, 0).explored)
        assertEquals(BitSet(), SharedTerrain.regionOf(batch(1), 5, 5).explored)
    }

    @Test
    fun `an older version finds everything it knows before the marks, and its files have none`() {
        // The mark's number, the length and two bytes of marks.
        val old = changed(batch(1, 8)) { it.copyOf(it.size - 4) }
        val region = SharedTerrain.regionOf(old, 0, 0)
        for (x in 0 until 9) assertNotNull(region.chunks[x])
        assertEquals(BitSet(), region.explored)
        // The chunks are the same bytes either way, so only what is after them is new.
        assertArrayEquals(ShareFormat.open(old) { it.input.readAllBytes() }, ShareFormat.open(batch(1, 8)) { it.input.readAllBytes() }.let { it.copyOf(it.size - 4) })
        assertEquals(2, SharedTerrain.VERSION)
    }

    @Test
    fun `marks of a wrong length or cut short are not used, and the land still is`() {
        val whole = batch(1, 8)
        val odd = listOf<(ByteArray) -> ByteArray>(
            { it.also { b -> b[b.size - 3] = 100 } },
            { it.also { b -> b[b.size - 3] = 1 } },
            { it.also { b -> b[b.size - 4] = 9 } },
            { it.copyOf(it.size - 1) },
            { it.copyOf(it.size - 3) },
            { it.copyOf(it.size - 3) + byteArrayOf(-1, -1, -1, -1, -1, -1) },
        )
        for (change in odd) {
            val region = SharedTerrain.regionOf(changed(whole, change), 0, 0)
            assertNotNull(region.chunks[8])
            assertEquals(BitSet(), region.explored)
        }
    }

    @Test
    fun `land a friend explored counts like yours, the rest of it does not`() {
        val records = ServerRecords(folder)
        records.downloadedGround.record(world, 32, 0, 50)
        DownloadedGround.noteFriends(records, world, 1, 0, listOf(32 to 0, 33 to 0), bits(1), folder)
        val land = VisitedLand.of(records, world, 1, 0, folder)
        assertEquals(bits(1), land.yours)
        assertFalse(land.notKnown[0])
        assertEquals(0, records.downloadedGround.lastSeen(world, 32, 0))
        // You go there: it is yours, and no friend's any more.
        records.sawReal(world, 32, 0, 60, arrived = true)
        assertTrue(VisitedLand.of(records, world, 1, 0, folder).yours[0])
        assertEquals(0, records.givenLand.lastSeen(world, 32, 0))
        records.close()
    }

    @Test
    fun `only land you were in, or nobody knows of, goes into a file as explored`() {
        val records = ServerRecords(folder)
        records.visits.record(world, 0, 0, 50)
        records.visits.record(world, 1, 0, 50)
        records.mapServed.note(world, 1, 0, 9000)
        records.downloadedGround.record(world, 2, 0, 50)
        records.givenLand.note(world, 3, 0, 50)
        assertEquals(listOf(true, true, false, false, true), (0..4).map { VisitedLand.exploredForFile(records, world, it, 0) })
        records.close()
    }

    @Test
    fun `land you explored stays explored in a file, whatever was written over it since`() {
        val records = ServerRecords(folder)
        // Explored, then downloaded.
        records.sawReal(world, 0, 0, 50, arrived = true)
        records.downloadedGround.record(world, 0, 0, 60)
        // Downloaded, then explored.
        records.downloadedGround.record(world, 1, 0, 50)
        records.sawReal(world, 1, 0, 60, arrived = true)
        // Only downloaded.
        records.downloadedGround.record(world, 2, 0, 50)
        // Explored, then a friend's map went over it.
        records.sawReal(world, 4, 0, 50, arrived = true)
        DownloadedGround.noteFriends(records, world, 0, 0, listOf(4 to 0), BitSet(), folder)
        assertEquals(listOf(true, true, false, true, true), (0..4).map { VisitedLand.exploredForFile(records, world, it, 0) }, "3 has no record")
        records.close()
    }

    companion object {
        @JvmStatic
        @BeforeAll
        fun game() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }
}
