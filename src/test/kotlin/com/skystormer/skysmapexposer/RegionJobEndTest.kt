package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.BackupCommands
import com.skystormer.skysmapexposer.backups.UndoHistory
import com.skystormer.skysmapexposer.download.ChunkCount
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** A download, clear or terrain file ends and goes the same way on Xaero's map and JourneyMap: one line, counted the same. */
class RegionJobEndTest {

    private val nothing = "BlueMap had nothing new there: your map already matches it"

    private fun end(changed: ChunkCount, regions: Int, clears: Boolean = false, cancelled: Boolean = false, error: String? = null, skipped: Int = 0) =
        RegionJob.endLine("Download from BlueMap", "4.2s", changed, regions, clears, cancelled, error, nothing, skipped)

    @Test
    fun `a download that changed something counts chunks and regions`() {
        assertEquals(
            "Download from BlueMap: done in 4.2s. 1,234 chunks in 3 regions (200 new, 1034 updated)",
            end(ChunkCount(new = 200, updated = 1034), 3),
        )
        assertEquals("Download from BlueMap: done in 4.2s. 1 chunk in 1 region (1 new, 0 updated)", end(ChunkCount(new = 1), 1))
    }

    @Test
    fun `a clear counts what it took off`() {
        assertEquals("Download from BlueMap: done in 4.2s. 512 chunks cleared in 2 regions", end(ChunkCount(cleared = 512), 2, clears = true))
        // Stopped before it cleared anything: still a clear's count, not a download's.
        assertEquals("Download from BlueMap: stopped after 4.2s. 0 chunks cleared in 0 regions", end(ChunkCount(), 0, clears = true, cancelled = true))
    }

    @Test
    fun `nothing changed says so, unless it was stopped`() {
        assertEquals(nothing, end(ChunkCount(), 0))
        assertEquals("Download from BlueMap: stopped after 4.2s. 0 chunks in 0 regions (0 new, 0 updated)", end(ChunkCount(), 0, cancelled = true))
    }

    @Test
    fun `nothing changed with regions skipped does not say the map already matches`() {
        // The skipped regions are listed under it: they were not matched, only left out.
        assertEquals("Download from BlueMap: done in 4.2s. 0 chunks in 0 regions (0 new, 0 updated)", end(ChunkCount(), 0, skipped = 12))
    }

    @Test
    fun `a job you left the server during is the newest to undo, in that server's backups`(@TempDir root: Path) {
        BackupCommands.changed(".png", "download from BlueMap", "first", root = root)
        BackupCommands.changed(".png", "clear", "second", root = root)
        BackupCommands.changed(".zip", "clear", "xaero", root = root)
        val history = UndoHistory.fromJson(Files.readString(root.resolve("history.json")))
        assertEquals("second", history.toUndo(".png")?.batch)
        assertEquals("xaero", history.toUndo(".zip")?.batch)
    }

    @Test
    fun `each kind of job asks in its own words`() {
        assertEquals(RegionJob.Words.DOWNLOAD, RegionJob.Kind.download().words)
        assertEquals(RegionJob.Words.ADD, RegionJob.Kind.adding("Sky").words)
        fun rule(undo: ClearRules.Undo?) = ClearRules.Rule("the map", { _, _ -> true }, { _, _ -> true }, undo = undo)
        assertEquals(RegionJob.Words.CLEAR, RegionJob.Kind.clearing(rule(null)).words)
        assertEquals(RegionJob.Words.PUT_BACK, RegionJob.Kind.clearing(rule(ClearRules.Undo({ _, _, _ -> }) {})).words)
        assertEquals(listOf("[Clear]", "Clearing", "Not clearing: your map stays as it is"), RegionJob.Words.CLEAR.let { listOf(it.go, it.going, it.stopped) })
    }

    @Test
    fun `Undo only for a batch something was copied into, the same on both maps`(@TempDir root: Path) {
        val batch = Files.createDirectories(root.resolve("2026-12-18_10-00-00-Overworld"))
        Files.writeString(batch.resolve("backup.json"), "{}")
        Files.writeString(batch.resolve("journeymap-cache.txt"), "")
        // JourneyMap makes its batch up front: one that holds no copy changed nothing, and is deleted.
        assertNull(RegionJob.undoable(root, batch.fileName.toString()))
        // Xaero's has no name until its first copy; neither has a job that never started writing.
        assertNull(RegionJob.undoable(root, null))
        assertNull(RegionJob.undoable(root, "gone"))
        Files.writeString(batch.resolve("0,-1.png"), "")
        assertEquals(batch.fileName.toString(), RegionJob.undoable(root, batch.fileName.toString()))
        // A region that had no file is a copy too: putting it back removes what was written.
        val absent = Files.createDirectories(root.resolve("2026-12-18_10-00-01-Nether"))
        Files.writeString(absent.resolve("3_4.zip.absent"), "")
        assertEquals(absent.fileName.toString(), RegionJob.undoable(root, absent.fileName.toString()))
    }

    @Test
    fun `an error says what was written before it`() {
        assertEquals(
            "It broke. Written before it stopped: 10 chunks in 1 region (0 new, 10 updated).",
            end(ChunkCount(updated = 10), 1, cancelled = true, error = "It broke."),
        )
    }

    @Test
    fun `each kind of job has one name and one nothing-line for both maps`() {
        assertEquals("Download from BlueMap", RegionJob.Kind.download().title)
        assertEquals(nothing, RegionJob.Kind.download().nothing)
        assertEquals("Adding Sky's map", RegionJob.Kind.adding("Sky").title)
        assertEquals("Sky's map had nothing new there: your map already matches it", RegionJob.Kind.adding("Sky").nothing)
    }

    @Test
    fun `progress reads the same on both maps`() {
        assertEquals("Download from BlueMap: finding the regions…", RegionJob.progressLine("Download from BlueMap", true, 1, 0, ChunkCount()))
        assertEquals(
            "Download from BlueMap: region 3 of 10 (300 chunks so far)",
            RegionJob.progressLine("Download from BlueMap", false, 3, 10, ChunkCount(new = 100, updated = 200)),
        )
    }

    @Test
    fun `JourneyMap counts chunks as Xaero's map does, new where it had nothing`() {
        val size = JourneyMapFiles.REGION
        val pixels = IntArray(size * size)
        val picture = IntArray(size * size)
        val colour = 0xFF445566.toInt()
        // Chunk (0, 0) had nothing; chunk (1, 0) had one pixel of your own.
        pixels[20] = 0xFF000001.toInt()
        picture[0] = colour
        picture[16] = colour
        picture[17] = colour
        assertEquals(ChunkCount(new = 1, updated = 1), JourneyMapRegionJob.merge(pixels, picture, unexploredOnly = false))
        // Again: nothing more changes.
        assertEquals(ChunkCount(), JourneyMapRegionJob.merge(pixels, picture, unexploredOnly = false))
    }

    @Test
    fun `a terrain file region that cannot be read is named the same on both maps`() {
        val skipped = SkippedRegions()
        skipped.add(2, -1, SkippedRegions.UNREADABLE)
        assertEquals("1 region skipped: 2,-1 at 1024, -512 (could not read it from the file)", skipped.summary())
    }
}
