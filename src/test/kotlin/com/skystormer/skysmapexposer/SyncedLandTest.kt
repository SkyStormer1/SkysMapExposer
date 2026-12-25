package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.sharing.SyncedLand
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.BitSet

/** Friends' land that Map Sync says it put on your map, or took off it. */
class SyncedLandTest {

    @TempDir
    lateinit var folder: Path

    private val world = Config.OVERWORLD
    private val map by lazy { folder.resolve("map") }
    private val records by lazy { ServerRecords(folder.resolve("records")) }

    /** What Map Sync hands over for region -1, 2. */
    private fun told(there: Boolean, vararg chunks: Int, more: Map<String, Any> = emptyMap()) = SyncedLand.read(
        mapOf("dimension" to world, "map" to map.toString(), "x" to -1, "z" to 2, "chunks" to BitSet().apply { chunks.forEach(::set) }, "there" to there) + more,
    )

    private fun given(x: Int, z: Int) = records.givenLand.lastSeen(world, x, z)

    @Test
    fun `a friend's land does not count as yours, in the right chunks`() {
        SyncedLand.note(records, told(true, 0, 33, 1023, 1024, more = mapOf("later" to "unknown")), map)
        for ((x, z) in listOf(-32 to 64, -31 to 65, -1 to 95)) {
            assertTrue(ServerRecords.isFriends(given(x, z)))
            assertFalse(VisitedLand.exploredForFile(records, world, x, z))
            assertNotEquals(0, records.writtenIn(map).lastSeen(world, x, z))
        }
        assertEquals(0, given(-30, 64))
        assertEquals(0, given(-32, 96), "past the region")
    }

    @Test
    fun `taken off again, only a friend's is forgotten`() {
        records.givenLand.note(world, -31, 64, ServerRecords.LAND_BEFORE)
        records.downloadedGround.note(world, -30, 64, 100)
        SyncedLand.note(records, told(true, 0), map)
        SyncedLand.note(records, told(false, 0, 1, 2), map)
        assertEquals(0, given(-32, 64))
        assertEquals(0, records.writtenIn(map).lastSeen(world, -32, 64))
        assertEquals(ServerRecords.LAND_BEFORE, given(-31, 64))
        assertEquals(100, records.downloadedGround.lastSeen(world, -30, 64))
    }

    @Test
    fun `an undo on one map leaves what is on another`() {
        SyncedLand.note(records, told(true, 0), map)
        SyncedLand.note(records, told(false, 0), folder.resolve("other"))
        assertTrue(ServerRecords.isFriends(given(-32, 64)))
    }

    @Test
    fun `its guessed biomes stay guesses, whichever is noted first`() {
        DownloadedGuesses.note(records, world, listOf(-32 to 64))
        SyncedLand.note(records, told(true, 0), map)
        assertNotEquals(0, records.guessedBiomes.lastSeen(world, -32, 64))
    }

    @Test
    fun `something else than was agreed is not taken for land`() {
        assertThrows(Exception::class.java) { SyncedLand.read(mapOf("dimension" to world)) }
    }
}
