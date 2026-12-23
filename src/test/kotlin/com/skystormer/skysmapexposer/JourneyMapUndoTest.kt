package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** An undo on JourneyMap's map holds though JourneyMap saves over it, and stays in the world it is of. */
class JourneyMapUndoTest {

    private val yours = 0xFF112233.toInt()
    private val download = 0xFF445566.toInt()
    private val explored = 0xFF778899.toInt()

    private fun picture(vararg pixels: Pair<Int, Int>) = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION).also { for ((i, colour) in pixels) it[i] = colour }

    @Test
    fun `the download JourneyMap saved over the file put back does not stay`(@TempDir root: Path) {
        val (copy, before, map) = listOf("copy", "before", "map").map { Files.createDirectories(root.resolve(it)) }
        JourneyMapFiles.write(copy.resolve("0,0.png"), picture(0 to yours))
        Files.setLastModifiedTime(copy.resolve("0,0.png"), FileTime.fromMillis(5_000_000))
        JourneyMapFiles.write(before.resolve("0,0.png"), picture(0 to yours, 1 to download))
        Backups.putBackFile(copy, map, "0,0.png")
        assertTrue(JourneyMapRegionReturn.rightOnDisk(copy, before, map, "0,0.png"))

        JourneyMapFiles.write(map.resolve("0,0.png"), picture(0 to yours, 1 to download))
        assertFalse(JourneyMapRegionReturn.rightOnDisk(copy, before, map, "0,0.png"))
        assertArrayEquals(picture(0 to yours), JourneyMapFiles.read(map.resolve("0,0.png")))
        assertTrue(JourneyMapRegionReturn.rightOnDisk(copy, before, map, "0,0.png"))
    }

    @Test
    fun `what you explored since the undo stays`(@TempDir root: Path) {
        val (copy, before, map) = listOf("copy", "before", "map").map { Files.createDirectories(root.resolve(it)) }
        JourneyMapFiles.write(copy.resolve("0,0.png"), picture(0 to yours))
        JourneyMapFiles.write(before.resolve("0,0.png"), picture(0 to yours, 1 to download, 2 to download))
        JourneyMapFiles.write(map.resolve("0,0.png"), picture(0 to yours, 1 to download, 2 to explored, 3 to explored))
        assertFalse(JourneyMapRegionReturn.rightOnDisk(copy, before, map, "0,0.png"))
        assertArrayEquals(picture(0 to yours, 2 to explored, 3 to explored), JourneyMapFiles.read(map.resolve("0,0.png")))
    }

    @Test
    fun `a region that had no file has none again`(@TempDir root: Path) {
        val (copy, before, map) = listOf("copy", "before", "map").map { Files.createDirectories(root.resolve(it)) }
        Files.writeString(copy.resolve("0,0.png" + Backups.ABSENT), "")
        JourneyMapFiles.write(before.resolve("0,0.png"), picture(1 to download))
        JourneyMapFiles.write(map.resolve("0,0.png"), picture(1 to download))
        assertFalse(JourneyMapRegionReturn.rightOnDisk(copy, before, map, "0,0.png" + Backups.ABSENT))
        assertFalse(Files.exists(map.resolve("0,0.png")))
    }

    @Test
    fun `another world of the same network is not the one the copy is of`(@TempDir root: Path) {
        val survival = root.resolve("survival/overworld/day")
        assertTrue(JourneyMapFiles.sameFolder(root.resolve("survival/./overworld/day"), survival))
        assertFalse(JourneyMapFiles.sameFolder(root.resolve("creative/overworld/day"), survival))
        assertFalse(JourneyMapFiles.sameFolder(null, survival))
    }
}
