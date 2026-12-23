package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.DrawnMaps
import com.skystormer.skysmapexposer.download.journeymap.DrawnRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Which of JourneyMap's other maps a downloaded chunk is still to be drawn on ([DrawnMaps]). */
class DrawnMapsTest {

    private val night = DrawnMaps.NIGHT
    private val topo = 2
    private val biome = 4
    private val both = topo or biome

    @Test
    fun `a chunk is drawn once on each map`() {
        val none: Byte = 0
        assertEquals(both, DrawnMaps.toDraw(none, both))
        val drawn = DrawnMaps.drawn(none, topo)
        assertTrue(DrawnMaps.isDrawn(drawn, topo))
        assertFalse(DrawnMaps.isDrawn(drawn, biome))
        assertEquals(biome, DrawnMaps.toDraw(drawn, both))
    }

    @Test
    fun `land downloaded again is drawn again, only where it was drawn before`() {
        val again = DrawnMaps.outdated(DrawnMaps.drawn(0, topo))
        // Still this mod's own drawing, so an undo wipes it.
        assertTrue(DrawnMaps.isDrawn(again, topo))
        assertTrue(DrawnMaps.isOutdated(again, topo))
        assertFalse(DrawnMaps.isOutdated(again, biome))
        assertEquals(both, DrawnMaps.toDraw(again, both))
        val redrawn = DrawnMaps.drawn(again, topo)
        assertFalse(DrawnMaps.isOutdated(redrawn, both))
        assertEquals(biome, DrawnMaps.toDraw(redrawn, both))
    }

    @Test
    fun `files kept before land could be out of date read the same`() {
        assertEquals(0, DrawnMaps.toDraw(7, 7))
        assertFalse(DrawnMaps.isOutdated(7, 7))
        assertEquals(DrawnMaps.outdated(7), DrawnMaps.outdated(DrawnMaps.outdated(7)))
    }

    @Test
    fun `land never drawn has nothing out of date`() = assertEquals(0.toByte(), DrawnMaps.outdated(0))

    @Test
    fun `what was drawn reads back, from a file of before lamps too`(@TempDir folder: Path) {
        val file = folder.resolve("0,0.drawn")
        assertTrue(DrawnRecord.read(file).isEmpty())
        val record = DrawnRecord().also {
            it.drawn(3, night, 5)
            it.drawn(1023, topo, 5)
        }
        Files.write(file, record.bytes())
        assertEquals(2048, Files.size(file))
        assertTrue(DrawnRecord.read(file).isSame(record))
        assertEquals(0, record.stamps[1023].toInt(), "only the night has lamps")

        Files.write(file, ByteArray(1024).also { it[3] = (night or topo).toByte(); it[4] = DrawnMaps.outdated(biome.toByte()) })
        val old = DrawnRecord.read(file)
        assertTrue(old.isAny(3) && old.isAny(4), "still this mod's, for an undo to wipe")
        assertEquals(biome, old.toDraw(3, night or both, stamp = 0))
        assertEquals(biome, old.toDraw(4, biome, stamp = 0), "out of date before, and now")
        assertEquals(night, old.toDraw(3, night, stamp = 2), "its lamps were never drawn")
        Files.write(file, ByteArray(7))
        assertTrue(DrawnRecord.read(file).isEmpty())
    }

    @Test
    fun `lamps are not taken for land out of date, nor land out of date for lamps`() {
        for (stamp in 0..15) {
            val record = DrawnRecord().also { r -> for (map in listOf(night, topo, biome)) r.drawn(0, map, stamp) }
            assertFalse(DrawnMaps.isOutdated(record.maps[0], night or both))
            assertEquals(0, record.toDraw(0, night or both, stamp))
            val next = stamp % 15 + 1
            assertEquals(night, record.toDraw(0, night or both, next), "other lamps change the night alone")
            assertEquals(0, record.toDraw(0, both, next))
            record.outdate(0)
            assertEquals(stamp, record.stamps[0].toInt())
            assertEquals(night or both, record.toDraw(0, night or both, stamp))
            record.clear(0)
            assertTrue(record.isSame(DrawnRecord()))
        }
    }

    @Test
    fun `a night drawn again for its lamps alone is kept, and done again if you left before it was saved`() {
        val before = DrawnRecord().also { it.drawn(0, night, 1) }
        val now = before.copy().also { it.drawn(0, night, 2) }
        assertFalse(now.isSame(before))
        now.unsure(0, before)
        assertEquals(night, now.toDraw(0, night, stamp = 2))
        assertEquals(night, now.toDraw(0, night, stamp = 1))
        val same = before.copy().also { it.unsure(0, before) }
        assertTrue(same.isSame(before))
    }
}
