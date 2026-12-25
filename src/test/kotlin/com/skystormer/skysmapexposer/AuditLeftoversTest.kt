package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.TileEvent
import com.skystormer.skysmapexposer.bluemap.TileEventStream
import com.skystormer.skysmapexposer.overlay.CoverDates
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.tiles.TileIndex
import com.skystormer.skysmapexposer.tiles.TileStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.net.URI
import java.nio.ByteBuffer

/** The 1.11 audit's leftovers: tile index rounding, live events beyond the cap, and code both maps now share. */
class AuditLeftoversTest {

    @Test
    fun `every coarse pixel under a fine tile is searched, whatever the tile size`() {
        // BlueMap's default: 500-block tiles, 25 finest tiles across a coarsest one, 20 pixels each.
        assertEquals(0 until 20, TileIndex.pixelsUnder(0, 500, 25))
        assertEquals(480 until 500, TileIndex.pixelsUnder(24, 500, 25))
        // 512 is not a multiple of 25: each fine tile covers 20.48 pixels, and both part pixels count.
        for (size in listOf(512, 100, 7, 1000)) {
            val covered = BooleanArray(size)
            for (local in 0 until 25) {
                val pixels = TileIndex.pixelsUnder(local, size, 25)
                assertTrue(!pixels.isEmpty(), "fine tile $local of $size has pixels")
                // Every pixel any part of this fine tile lies over is in.
                val from = local * size / 25.0
                val to = (local + 1) * size / 25.0
                for (p in pixels) covered[p] = true
                assertTrue(pixels.first <= Math.floor(from).toInt() && pixels.last >= Math.ceil(to).toInt() - 1, "$local of $size: $pixels for $from..$to")
                assertTrue(pixels.last < size)
            }
            assertTrue(covered.all { it }, "all of $size covered")
        }
    }

    @Test
    fun `events beyond the cap in a second are not lost without trace`() {
        val taken = ArrayList<TileEvent>()
        val stream = TileEventStream(URI("http://127.0.0.1/maps/world/live/sse"), 3) { taken += it }
        val text = buildString { repeat(1500) { append("event: tile\ndata: {\"x\":$it,\"y\":0,\"lod\":1}\n\n") } }
        assertFalse(stream.overflowed)
        stream.onNext(listOf(ByteBuffer.wrap(text.toByteArray())))
        assertEquals(1024, taken.size)
        // Told to the client thread, which then checks again what is on screen ([BlueMapLiveTiles.missed]).
        assertTrue(stream.overflowed)
        stream.close()
    }

    @Test
    fun `when BlueMap covers your map is one rule for both maps`() {
        val dates = CoverDates(coverBefore = 1000, staleMinutes = 60, now = 5000)
        assertTrue(dates.covers(date = 999, blueMapMinute = 0), "before the cover date")
        assertFalse(dates.covers(date = 0, blueMapMinute = 0), "no date at all counts as current, even with a cover date")
        assertTrue(dates.covers(date = 2000, blueMapMinute = 2001), "out of date and BlueMap newer")
        assertFalse(dates.covers(date = 2000, blueMapMinute = 2000), "BlueMap no newer")
        assertFalse(dates.covers(date = 4950, blueMapMinute = 4999), "seen within the hour")
        val noDate = CoverDates(coverBefore = 0, staleMinutes = 60, now = 5000)
        assertFalse(noDate.covers(date = 0, blueMapMinute = 4999), "no date and no cover date counts as current")
        // Never seen since the mod was installed: dated by the map's region file, as a clear dates it.
        assertEquals(1200, CoverDates.chunkDate(seen = 1200, regionMinute = 900), "a visit first")
        assertEquals(900, CoverDates.chunkDate(seen = 0, regionMinute = 900), "else the region file")
        assertTrue(dates.covers(CoverDates.chunkDate(seen = 0, regionMinute = 900), blueMapMinute = 0), "a region file from before the cover date")
        assertFalse(dates.covers(CoverDates.chunkDate(seen = 0, regionMinute = 4990), blueMapMinute = 4999), "a region file from this season")
    }

    @Test
    fun `a region's first copy is made once, by whichever map writes first`(@TempDir folder: Path) {
        val map = Files.createDirectories(folder.resolve("map"))
        val copies = folder.resolve("copies")
        Files.writeString(map.resolve("0_0.zip"), "before")
        LiveCopies.copyOnce(map, copies, "0_0.zip")
        Files.writeString(map.resolve("0_0.zip"), "after")
        LiveCopies.copyOnce(map, copies, "0_0.zip")
        assertEquals("before", Files.readString(copies.resolve("0_0.zip")))
        // No file yet: noted as absent, and that note counts as the first copy.
        LiveCopies.copyOnce(map, copies, "1_0.zip")
        assertTrue(Backups.hasFirstCopy(copies, "1_0.zip"))
        Files.writeString(map.resolve("1_0.zip"), "new")
        LiveCopies.copyOnce(map, copies, "1_0.zip")
        assertFalse(Files.exists(copies.resolve("1_0.zip")))
    }

    @Test
    fun `a region's copy keeps its date and leaves nothing half done behind`(@TempDir folder: Path) {
        val map = Files.createDirectories(folder.resolve("map"))
        val copies = folder.resolve("copies")
        val file = map.resolve("2_3.zip")
        Files.write(file, ByteArray(5000) { it.toByte() })
        val date = java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L)
        Files.setLastModifiedTime(file, date)
        Backups.copyAside(map, copies, "2_3.zip")
        assertEquals(date, Files.getLastModifiedTime(copies.resolve("2_3.zip")))
        assertEquals(5000L, Files.size(copies.resolve("2_3.zip")))
        Files.list(copies).use { files -> assertTrue(files.noneMatch { it.fileName.toString().endsWith(".tmp") }) }
    }

    @Test
    fun `region files are read alike everywhere, skipping names too long to be one`(@TempDir folder: Path) {
        for (name in listOf("0_-2.zip", "3,4.png", "99999999999_0.zip", "c.1.2.jmc", "notes.txt")) Files.writeString(folder.resolve(name), "")
        assertEquals(setOf(0 to -2, 3 to 4), Backups.regionFilesIn(folder).map { it.first }.toSet())
        assertEquals(setOf(0 to -2), Backups.regionFilesIn(folder, com.skystormer.skysmapexposer.backups.xaero.XaeroBackups.REGION_FILE).map { it.first }.toSet())
        assertEquals(setOf(1 to 2), SharedTerrain.regionFiles(folder, Regex("""c\.(-?\d+)\.(-?\d+)\.jmc""")))
        assertTrue(Backups.regionFilesIn(folder.resolve("missing")).isEmpty())
    }

    @Test
    fun `tile sums`() {
        val layout = BlueMap.MapLayout(tileSize = 500, lodFactor = 5, lodCount = 3)
        assertEquals(25, layout.coarsestRatio)
        assertEquals(-1..1, layout.tilesUnder(-0.5, 999.9))
        assertEquals(TileStore.Key("world", 3, -1, 0), TileIndex.coarsestKey(layout, "world", -1, 24))
        assertEquals(TileStore.Key("world", 3, 1, -1), TileIndex.coarsestKey(layout, "world", 25, -25))
    }
}
