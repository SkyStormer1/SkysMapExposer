package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.XaeroGapChecks
import com.skystormer.skysmapexposer.overlay.XaeroUnshowableRegions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Files players already have still read after the code that keeps them was put in one place, and are written as before. */
class SharedRecordsTest {

    @TempDir
    lateinit var folder: Path

    @Test
    fun theMinuteOfEachRegionLookedAtReadsAndIsWrittenAsBefore() {
        val file = folder.resolve("gap-checks.json")
        Files.writeString(file, """{"minecraft:overworld|-1_2":500}""")
        val checks = XaeroGapChecks(file, Runnable::run)
        assertFalse(checks.needs("minecraft:overworld", -1, 2, 500))
        assertTrue(checks.needs("minecraft:overworld", -1, 2, 501))
        Files.delete(file)
        checks.done("minecraft:overworld", -1, 2, 500)
        checks.save()
        assertFalse(Files.exists(file), "written though nothing changed")
        checks.done("minecraft:overworld", -1, 2, 501)
        checks.save()
        assertEquals("""{"minecraft:overworld|-1_2":501}""", Files.readString(file))
    }

    @Test
    fun regionsThatCanNotBeShownReadAndAreWrittenAsBefore() {
        val file = folder.resolve("unshowable-regions.json")
        Files.writeString(file, """{"mw_default|1_2":500,"mw_default|3_-4":600}""")
        val regions = XaeroUnshowableRegions(file, Runnable::run)
        val map = Path.of("mw_default")
        assertEquals(2, regions.count)
        assertTrue(regions.covers(map, 1, 2, 500))
        assertTrue(regions.covers(map, 3, -4, 600))
        regions.observe(map, 1, 2, 500, XaeroUnshowableRegions.Seen.SHOWN, 0L)
        regions.save()
        assertEquals("""{"mw_default|3_-4":600}""", Files.readString(file))
    }

    @Test
    fun aFileOfRegionsThatDoesNotReadStartsAfresh() {
        val file = folder.resolve("gap-checks.json")
        Files.writeString(file, "not json {")
        assertTrue(XaeroGapChecks(file, Runnable::run).needs("minecraft:overworld", 0, 0, 5))
    }
}
