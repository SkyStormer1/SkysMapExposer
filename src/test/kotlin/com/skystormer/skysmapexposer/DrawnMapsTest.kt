package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapDrawnMaps
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapDrawnRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Which of JourneyMap's other maps a downloaded chunk is still to be drawn on ([JourneyMapDrawnMaps]). */
class DrawnMapsTest {

    private val night = JourneyMapDrawnMaps.NIGHT
    private val topo = 2
    private val biome = 4
    private val both = topo or biome

    @Test
    fun `a chunk is drawn once on each map`() {
        val none: Byte = 0
        assertEquals(both, JourneyMapDrawnMaps.toDraw(none, both))
        val drawn = JourneyMapDrawnMaps.drawn(none, topo)
        assertTrue(JourneyMapDrawnMaps.isDrawn(drawn, topo))
        assertFalse(JourneyMapDrawnMaps.isDrawn(drawn, biome))
        assertEquals(biome, JourneyMapDrawnMaps.toDraw(drawn, both))
    }

    @Test
    fun `land downloaded again is drawn again, only where it was drawn before`() {
        val again = JourneyMapDrawnMaps.outdated(JourneyMapDrawnMaps.drawn(0, topo))
        // Still this mod's own drawing, so an undo wipes it.
        assertTrue(JourneyMapDrawnMaps.isDrawn(again, topo))
        assertTrue(JourneyMapDrawnMaps.isOutdated(again, topo))
        assertFalse(JourneyMapDrawnMaps.isOutdated(again, biome))
        assertEquals(both, JourneyMapDrawnMaps.toDraw(again, both))
        val redrawn = JourneyMapDrawnMaps.drawn(again, topo)
        assertFalse(JourneyMapDrawnMaps.isOutdated(redrawn, both))
        assertEquals(biome, JourneyMapDrawnMaps.toDraw(redrawn, both))
    }

    @Test
    fun `files kept before land could be out of date read the same`() {
        assertEquals(0, JourneyMapDrawnMaps.toDraw(7, 7))
        assertFalse(JourneyMapDrawnMaps.isOutdated(7, 7))
        assertEquals(JourneyMapDrawnMaps.outdated(7), JourneyMapDrawnMaps.outdated(JourneyMapDrawnMaps.outdated(7)))
    }

    @Test
    fun `land never drawn has nothing out of date`() = assertEquals(0.toByte(), JourneyMapDrawnMaps.outdated(0))

    @Test
    fun `what was drawn reads back, from a file of before lamps too`(@TempDir folder: Path) {
        val file = folder.resolve("0,0.drawn")
        assertTrue(JourneyMapDrawnRecord.read(file).isEmpty())
        val record = JourneyMapDrawnRecord().also {
            it.drawn(3, night, 5)
            it.drawn(1023, topo, 5)
        }
        Files.write(file, record.bytes())
        assertEquals(2048, Files.size(file))
        assertTrue(JourneyMapDrawnRecord.read(file).isSame(record))
        assertEquals(0, record.stamps[1023].toInt(), "only the night has lamps")

        Files.write(file, ByteArray(1024).also { it[3] = (night or topo).toByte(); it[4] = JourneyMapDrawnMaps.outdated(biome.toByte()) })
        val old = JourneyMapDrawnRecord.read(file)
        assertTrue(old.isAny(3) && old.isAny(4), "still this mod's, for an undo to wipe")
        assertEquals(biome, old.toDraw(3, night or both, stamp = 0))
        assertEquals(biome, old.toDraw(4, biome, stamp = 0), "out of date before, and now")
        assertEquals(night, old.toDraw(3, night, stamp = 2), "its lamps were never drawn")
        Files.write(file, ByteArray(7))
        assertTrue(JourneyMapDrawnRecord.read(file).isEmpty())
    }

    @Test
    fun `lamps are not taken for land out of date, nor land out of date for lamps`() {
        for (stamp in 0..15) {
            val record = JourneyMapDrawnRecord().also { r -> for (map in listOf(night, topo, biome)) r.drawn(0, map, stamp) }
            assertFalse(JourneyMapDrawnMaps.isOutdated(record.maps[0], night or both))
            assertEquals(0, record.toDraw(0, night or both, stamp))
            val next = stamp % 15 + 1
            assertEquals(night, record.toDraw(0, night or both, next), "other lamps change the night alone")
            assertEquals(0, record.toDraw(0, both, next))
            record.outdate(0)
            assertEquals(stamp, record.stamps[0].toInt())
            assertEquals(night or both, record.toDraw(0, night or both, stamp))
            record.clear(0)
            assertTrue(record.isSame(JourneyMapDrawnRecord()))
        }
    }

    @Test
    fun `a night drawn again for its lamps alone is kept, and done again if you left before it was saved`() {
        val before = JourneyMapDrawnRecord().also { it.drawn(0, night, 1) }
        val now = before.copy().also { it.drawn(0, night, 2) }
        assertFalse(now.isSame(before))
        now.unsure(0, before)
        assertEquals(night, now.toDraw(0, night, stamp = 2))
        assertEquals(night, now.toDraw(0, night, stamp = 1))
        val same = before.copy().also { it.unsure(0, before) }
        assertTrue(same.isSame(before))
    }
}
