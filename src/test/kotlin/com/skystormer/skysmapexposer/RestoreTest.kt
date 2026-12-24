package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.BackupCommands
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.UndoHistory
import com.skystormer.skysmapexposer.backups.UnfinishedUndo
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.LocalDateTime

/** Restoring goes back exactly where a copy came from, only when confirmed, and can be undone. */
class RestoreTest {

    private val server = "play.example.net"
    private val overworld = "minecraft:overworld"
    private val nether = "minecraft:the_nether"

    private class World(root: Path) {
        val backups: Path = Files.createDirectories(root.resolve("backups"))
        val overworld: Path = Files.createDirectories(root.resolve("map/overworld"))
        val nether: Path = Files.createDirectories(root.resolve("map/nether/caves/80"))
        val home = MapHome(root.resolve("map"), "xaero/world-map") { null }
    }

    private fun file(folder: Path, name: String, text: String, date: Long? = null): Path =
        Files.writeString(folder.resolve(name), text).also { if (date != null) Files.setLastModifiedTime(it, FileTime.fromMillis(date)) }

    private fun batch(world: World, name: String, origin: Backups.Origin?, vararg regions: Pair<String, String?>): Path {
        val batch = Files.createDirectories(world.backups.resolve(name))
        origin?.write(batch)
        for ((region, text) in regions) {
            if (text == null) Files.writeString(batch.resolve("$region.absent"), "") else file(batch, region, text)
        }
        return batch
    }

    private fun contents(folder: Path): Map<String, String> = Files.list(folder).use { files ->
        files.toList().filter(Files::isRegularFile).associate { it.fileName.toString() to Files.readString(it) }
    }

    @Test
    fun `new land with no file yet is part of the map, blank ones not and none twice`() {
        val folder = Files.createTempDirectory("regions")
        file(folder, "0_0.zip", "explored")
        file(folder, "1_0.zip", "explored")
        val held = listOf(0 to 0, 2 to 0, 3 to 0)
        assertEquals(setOf(0 to 0, 1 to 0, 2 to 0), Backups.regionsAnd(folder, held) { it != 3 to 0 }.toSet())
        assertEquals(3, Backups.regionsAnd(folder, held) { it != 3 to 0 }.size)
        assertEquals(listOf(2 to 0), Backups.regionsAnd(folder.resolve("none yet"), listOf(2 to 0)) { true })
    }

    @Test
    fun `a batch of only regions that had no file still has something to put back`(@TempDir root: Path) {
        val batch = root.resolve("batch")
        Files.createDirectories(batch)
        Files.writeString(batch.resolve(Backups.INFO), "{}")
        assertFalse(Backups.hasCopies(batch))
        // JourneyMap's download into new ground: the region had no file, so undoing it removes the new one.
        Files.writeString(batch.resolve("4,4.png" + Backups.ABSENT), "")
        assertTrue(Backups.hasCopies(batch))
        assertTrue(Backups.regionsIn(batch).isEmpty())
        assertFalse(Backups.hasCopies(root.resolve("gone")))
    }

    @Test
    fun `an Overworld copy restored while viewing the Nether goes into the Overworld`(@TempDir root: Path) {
        val world = World(root)
        file(world.overworld, "0_0.zip", "downloaded")
        file(world.nether, "0_0.zip", "nether")
        batch(world, "2026-10-20_14-03-11-Overworld", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, server), "0_0.zip" to "explored")
        val shown = Backups.Target(nether, 80, world.nether)

        val (preview, why) = Backups.preview(world.backups, "2026-10-20_14-03-11-Overworld", false, server, shown, world.home)
        assertNull(why)
        assertEquals(overworld, preview!!.target.dimensionId)
        Backups.putBack(world.backups, preview, server)

        assertEquals("explored", Files.readString(world.overworld.resolve("0_0.zip")))
        assertEquals(mapOf("0_0.zip" to "nether"), contents(world.nether))
    }

    @Test
    fun `a restore copies what it changes aside first, and undoing it puts that back`(@TempDir root: Path) {
        val world = World(root)
        file(world.overworld, "0_0.zip", "downloaded")
        file(world.overworld, "1_0.zip", "written where there was nothing")
        batch(
            world, "2026-10-20_14-03-11-Overworld", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, server),
            "0_0.zip" to "explored", "1_0.zip" to null,
        )
        val before = contents(world.overworld)

        val preview = Backups.preview(world.backups, "2026-10-20_14-03-11-Overworld", false, server, null, world.home).first!!
        val restored = Backups.putBack(world.backups, preview, server, LocalDateTime.of(2026, 10, 20, 15, 0, 0))
        assertEquals("2026-10-20_15-00-00-before-restore-Overworld", restored.before)
        assertEquals(mapOf("0_0.zip" to "explored"), contents(world.overworld))
        assertNotNull(Backups.Origin.read(world.backups.resolve(restored.before)))

        val undo = Backups.preview(world.backups, restored.before, false, server, null, world.home).first!!
        val again = Backups.putBack(world.backups, undo, server, LocalDateTime.of(2026, 10, 20, 15, 1, 0))
        assertEquals(before, contents(world.overworld))
        assertEquals("2026-10-20_15-01-00-before-restore-Overworld", again.before) // not before-restore twice
    }

    @Test
    fun `a copy says which map it is of, by its region files`(@TempDir root: Path) {
        Files.createDirectories(root.resolve("2026-11-28_10-00-00-Overworld")).also { Files.writeString(it.resolve("3_1.zip"), "x") }
        Files.createDirectories(root.resolve("2026-11-28_11-00-00-Overworld")).also { Files.writeString(it.resolve("3,1.png.absent"), "") }
        Files.createDirectories(root.resolve("2026-11-28_12-00-00-Overworld")).also { Files.writeString(it.resolve(Backups.INFO), "{}") }
        assertEquals(".zip", Backups.extensionOf(root, "2026-11-28_10-00-00-Overworld"))
        assertEquals(".png", Backups.extensionOf(root, "2026-11-28_11-00-00-Overworld"))
        assertNull(Backups.extensionOf(root, "2026-11-28_12-00-00-Overworld"))
    }

    @Test
    fun `a copy that cannot be made says why in a few words, not with a whole path`() {
        val blocked = java.nio.file.FileAlreadyExistsException("E:/long/path/backups/2026-11-28_23-56-31-Overworld")
        assertEquals("a file is in the way of the copies folder", SkippedRegions.whyNotCopied(blocked))
        assertEquals("not allowed to write in the copies folder", SkippedRegions.whyNotCopied(java.nio.file.AccessDeniedException("x")))
        assertEquals("the drive refused (is it full?)", SkippedRegions.whyNotCopied(java.nio.file.FileSystemException("x")))
    }

    @Test
    fun `looking at a restore changes nothing`(@TempDir root: Path) {
        val world = World(root)
        file(world.overworld, "0_0.zip", "downloaded")
        batch(world, "2026-10-20_14-03-11-Overworld", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, server), "0_0.zip" to "explored")
        val (preview, _) = Backups.preview(world.backups, Backups.names(world.backups).first(), true, server, null, world.home)
        assertNotNull(preview)
        assertEquals(mapOf("0_0.zip" to "downloaded"), contents(world.overworld))
        assertEquals(listOf("2026-10-20_14-03-11-Overworld"), Backups.names(world.backups))
    }

    @Test
    fun `a copy from before 1_9_2 is only restored by name, into the map on screen`(@TempDir root: Path) {
        val world = World(root)
        file(world.nether, "0_0.zip", "nether now")
        batch(world, "2026-10-01_10-00-00-Nether", null, "0_0.zip" to "old nether")
        val shown = Backups.Target(nether, 80, world.nether)

        val (plain, why) = Backups.preview(world.backups, "2026-10-01_10-00-00-Nether", true, server, shown, world.home)
        assertNull(plain)
        assertTrue("before Sky's Map Exposer 1.9.2" in why!!, why)

        val named = Backups.preview(world.backups, "2026-10-01_10-00-00-Nether", false, server, shown, world.home).first!!
        assertNull(named.origin)
        assertEquals(world.nether, named.target.folder)
        assertEquals("2026-10-01 10:00", named.created)
    }

    @Test
    fun `a copy of another server, or of a folder that is gone, is refused`(@TempDir root: Path) {
        val world = World(root)
        batch(world, "a", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, "other.server"), "0_0.zip" to "x")
        batch(world, "b", Backups.Origin(overworld, XaeroWriter.SURFACE, root.resolve("map/gone"), server), "0_0.zip" to "x")
        assertTrue("another server" in Backups.preview(world.backups, "a", false, server, null, world.home).second!!)
        assertTrue("is gone" in Backups.preview(world.backups, "b", false, server, null, world.home).second!!)
        assertNull(Backups.preview(world.backups, "../map", false, server, null, world.home).first)
    }

    @Test
    fun `restored regions keep their file dates`(@TempDir root: Path) {
        val world = World(root)
        val date = 1_700_000_000_000L
        file(world.overworld, "0_0.zip", "downloaded")
        val batch = batch(world, "2026-10-20_14-03-11-Overworld", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, server))
        file(batch, "0_0.zip", "explored", date)
        Backups.putBack(world.backups, Backups.preview(world.backups, batch.fileName.toString(), false, server, null, world.home).first!!, server)
        assertEquals(date, Files.getLastModifiedTime(world.overworld.resolve("0_0.zip")).toMillis())
    }

    @Test
    fun `where a copy came from reads back as written`(@TempDir root: Path) {
        val origin = Backups.Origin(nether, 80, root.resolve("caves/80"), server, 1234L, setOf("1_2.zip"))
        origin.write(root)
        val read = Backups.Origin.read(root)!!
        assertEquals(listOf(nether, 80, root.resolve("caves/80").toAbsolutePath(), server, 1234L, setOf("1_2.zip")),
            listOf(read.dimensionId, read.layer, read.folder, read.server, read.created, read.unsaved))
        Files.writeString(root.resolve(Backups.INFO), "{ broken")
        assertNull(Backups.Origin.read(root))
    }

    @Test
    fun `a clear previewed for the Overworld and clicked while viewing the Nether is refused`() {
        val names = mapOf(overworld to "Overworld", nether to "Nether")
        val why = ClearRules.mismatch(overworld, XaeroWriter.SURFACE, nether, 80) { names.getValue(it) }
        assertEquals("This clear is for the Overworld; switch the map there and click again.", why)
        assertTrue("cave layer 80" in ClearRules.mismatch(nether, 80, nether, 40) { names.getValue(it) }!!)
        assertNull(ClearRules.mismatch(overworld, XaeroWriter.SURFACE, overworld, XaeroWriter.SURFACE) { names.getValue(it) })
    }

    @Test
    fun `an error inside a write tick stops the job instead of escaping`() {
        val said = ArrayList<String>()
        TickGuard.run("Download from BlueMap", { said.add(it) }) { error("Xaero changed") }
        assertEquals(1, said.size)
        assertTrue("Xaero changed" in said.single() && "What was written before is kept" in said.single(), said.single())
        // Even a stop that fails is not thrown on.
        TickGuard.run("Download from BlueMap", { error("again") }) { error("first") }
    }

    @Test
    fun `a region that could not be backed up is named with its reason`() {
        val skipped = SkippedRegions()
        skipped.add(0, 1, SkippedRegions.notBackedUp("disk full"))
        assertEquals("1 region skipped: 0,1 at 0, 512 (could not back it up: disk full)", skipped.summary())
    }

    @Test
    fun `a region Xaero never loads is named once`() {
        val skipped = SkippedRegions()
        skipped.add(-3, 5, SkippedRegions.NOT_LOADED)
        skipped.add(-3, 5, SkippedRegions.NOT_LOADED)
        assertEquals(1, skipped.size)
        assertTrue(skipped.summary().startsWith("1 region skipped: -3,5 at -1536, 2560 (Xaero did not load it)"))
        assertTrue(skipped.summary().endsWith(SkippedRegions.ADVICE))
    }

    @Test
    fun `twelve skipped regions name five and say how many more`() {
        val skipped = SkippedRegions()
        for (i in 0 until 12) skipped.add(i, 0, SkippedRegions.notBackedUp("no space"))
        val summary = skipped.summary()
        assertTrue(summary.startsWith("12 regions skipped: 0,0 at 0, 0"), summary)
        assertTrue("4,0 at 2048, 0" in summary)
        assertFalse("5,0 at" in summary)
        assertTrue(summary.endsWith(" and 7 more"), summary)
        assertEquals(12, skipped.all().size)
    }

    @Test
    fun `a save that failed is not taken for one that worked`(@TempDir root: Path) {
        val asked = 10_000_000L
        val old = file(root, "0_0.zip", "explored", date = 5_000_000L)
        assertFalse(Backups.wasSaved(old, asked, 5_000_000L, hadLand = true), "the file is as it was")
        file(root, "0_0.zip", "newer", date = asked + 500)
        assertTrue(Backups.wasSaved(old, asked, 5_000_000L, hadLand = true))
        file(root, "0_0.zip", "newer", date = asked - 1_900)
        assertTrue(Backups.wasSaved(old, asked, 5_000_000L, hadLand = true), "a drive that keeps dates to two seconds")
        file(root, "0_0.zip", "newer", date = asked - 60_000)
        assertTrue(Backups.wasSaved(old, asked, 5_000_000L, hadLand = true), "a drive whose clock is a minute behind")
        // No file: right for a region cleared of everything, wrong for one with land in it.
        val none = root.resolve("1_0.zip")
        assertFalse(Backups.wasSaved(none, asked, null, hadLand = true))
        assertTrue(Backups.wasSaved(none, asked, null, hadLand = false))
    }

    @Test
    fun `a region saved over while it was put back is seen`(@TempDir root: Path) {
        val world = World(root)
        val batch = batch(world, "copy", null, "0_0.zip" to "explored", "1_0.zip" to null)
        file(world.overworld, "0_0.zip", "download", date = 2_000_000L)
        file(world.overworld, "1_0.zip", "download")
        val entries = listOf("0_0.zip", "1_0.zip" + Backups.ABSENT)
        for (entry in entries) {
            assertFalse(Backups.isPutBack(batch, world.overworld, entry), entry)
            Backups.putBackFile(batch, world.overworld, entry)
            assertTrue(Backups.isPutBack(batch, world.overworld, entry), entry)
        }
        val put = world.overworld.resolve("0_0.zip")
        Files.setLastModifiedTime(put, FileTime.fromMillis(Files.getLastModifiedTime(put).toMillis() / 2_000 * 2_000))
        assertTrue(Backups.isPutBack(batch, world.overworld, "0_0.zip"), "a drive that keeps dates to two seconds")
        file(world.overworld, "0_0.zip", "explored", date = 1_000_000L)
        file(world.overworld, "1_0.zip", "download")
        for (entry in entries) assertFalse(Backups.isPutBack(batch, world.overworld, entry), entry)
    }

    @Test
    fun `a restore is noted for undo from its first region on, not only at its end`(@TempDir root: Path) {
        val world = World(root)
        batch(world, "2026-12-18_10-00-00-Overworld", Backups.Origin(overworld, Int.MAX_VALUE, world.overworld, server), "0_0.zip" to "old", "1_0.zip" to "old")
        val preview = Backups.preview(world.backups, "2026-12-18_10-00-00-Overworld", false, server, null, world.home).first!!
        val noted = ArrayList<String>()
        preview.started = { noted += it }
        var put = 0
        val restored = Backups.putBack(world.backups, preview, server) { batch, target, entry ->
            assertEquals(if (put++ == 0) 0 else 1, noted.size)
            Backups.putBackFile(batch, target, entry)
        }
        assertEquals(listOf(restored.before), noted)
        // One that changed nothing is no change to undo.
        noted.clear()
        assertThrows(java.io.IOException::class.java) { Backups.putBack(world.backups, preview, server) { _, _, _ -> throw java.io.IOException("in use") } }
        assertTrue(noted.isEmpty())
    }

    @Test
    fun `an undo you left before it was done is known the next time, once`(@TempDir root: Path) {
        assertNull(UnfinishedUndo.read(root))
        UnfinishedUndo(".zip", "download from BlueMap at 10:00", redo = false).write(root)
        val left = UnfinishedUndo.read(root)!!
        assertEquals(listOf(".zip", "download from BlueMap at 10:00", false, false), listOf(left.map, left.what, left.redo, left.restore))
        UnfinishedUndo.forget(root)
        assertNull(UnfinishedUndo.read(root))
        UnfinishedUndo(".png", "a copy", redo = false, restore = true).write(root)
        assertTrue(UnfinishedUndo.read(root)!!.restore)
        Files.writeString(root.resolve("undo-begun.json"), "??")
        assertNull(UnfinishedUndo.read(root))
    }

    @Test
    fun `an undo the game closes on can be undone itself`(@TempDir root: Path) {
        val world = World(root)
        val name = "2026-12-18_10-00-00-Overworld"
        batch(world, name, Backups.Origin(overworld, Int.MAX_VALUE, world.overworld, server), "0_0.zip" to "before", "1_0.zip" to "before")
        for (region in listOf("0_0.zip", "1_0.zip")) file(world.overworld, region, "after")
        BackupCommands.changed(".zip", "a download", name, root = world.backups)
        val undoing = Backups.preview(world.backups, name, false, server, null, world.home).first!!
        undoing.started = BackupCommands.beginning(world.backups, ".zip", "a download", redo = false)
        assertThrows(Error::class.java) {
            Backups.putBack(world.backups, undoing, server) { from, into, entry ->
                if (entry.startsWith("1")) throw Error("the game closes")
                Backups.putBackFile(from, into, entry)
            }
        }
        val newest = UndoHistory.fromJson(Files.readString(world.backups.resolve("history.json"))).toUndo(".zip")!!.batch
        assertNotEquals(name, newest)
        assertEquals("after", Files.readString(world.backups.resolve(newest).resolve("0_0.zip")))
    }

    @Test
    fun `a restore that fails part way says how far it got, and its copy of before can undo that`(@TempDir root: Path) {
        val world = World(root)
        file(world.overworld, "0_0.zip", "a now")
        file(world.overworld, "1_0.zip", "b now")
        file(world.overworld, "2_0.zip", "c now")
        batch(
            world, "2026-12-18_10-00-00-Overworld", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, server),
            "0_0.zip" to "a then", "1_0.zip" to "b then", "2_0.zip" to "c then",
        )
        val before = contents(world.overworld)
        val preview = Backups.preview(world.backups, "2026-12-18_10-00-00-Overworld", false, server, null, world.home).first!!
        val restored = Backups.putBack(world.backups, preview, server, LocalDateTime.of(2026, 12, 18, 11, 0, 0)) { batch, target, entry ->
            if (entry == "1_0.zip") throw java.io.IOException("in use")
            Backups.putBackFile(batch, target, entry)
        }
        assertEquals("in use", restored.failed)
        assertEquals(listOf(0 to 0), restored.regions)
        assertEquals(3, restored.of)
        assertEquals("a then", Files.readString(world.overworld.resolve("0_0.zip")))
        assertEquals("b now", Files.readString(world.overworld.resolve("1_0.zip")))

        val undo = Backups.preview(world.backups, restored.before, false, server, null, world.home).first!!
        Backups.putBack(world.backups, undo, server, LocalDateTime.of(2026, 12, 18, 11, 1, 0))
        assertEquals(before, contents(world.overworld))
    }

    @Test
    fun `a restore that fails on its first region changes nothing and leaves no copy of before`(@TempDir root: Path) {
        val world = World(root)
        file(world.overworld, "0_0.zip", "now")
        batch(world, "2026-12-18_10-00-00-Overworld", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, server), "0_0.zip" to "then")
        val preview = Backups.preview(world.backups, "2026-12-18_10-00-00-Overworld", false, server, null, world.home).first!!
        assertThrows(java.io.IOException::class.java) {
            Backups.putBack(world.backups, preview, server, LocalDateTime.of(2026, 12, 18, 11, 0, 0)) { _, _, _ -> throw java.io.IOException("in use") }
        }
        assertEquals("now", Files.readString(world.overworld.resolve("0_0.zip")))
        assertFalse(Files.exists(world.backups.resolve("2026-12-18_11-00-00-before-restore-Overworld")))
    }

    @Test
    fun `a restore with no room for its copy of before changes nothing`(@TempDir root: Path) {
        val world = World(root)
        file(world.overworld, "0_0.zip", "now")
        batch(world, "2026-12-18_10-00-00-Overworld", Backups.Origin(overworld, XaeroWriter.SURFACE, world.overworld, server), "0_0.zip" to "then")
        val preview = Backups.preview(world.backups, "2026-12-18_10-00-00-Overworld", false, server, null, world.home).first!!
        com.skystormer.skysmapexposer.download.DownloadCheck.pretendFree = 0L
        try {
            assertThrows(java.io.IOException::class.java) { Backups.putBack(world.backups, preview, server, LocalDateTime.of(2026, 12, 18, 11, 0, 0)) }
        } finally {
            com.skystormer.skysmapexposer.download.DownloadCheck.pretendFree = null
        }
        assertEquals("now", Files.readString(world.overworld.resolve("0_0.zip")))
        assertFalse(Files.exists(world.backups.resolve("2026-12-18_11-00-00-before-restore-Overworld")))
    }
}
