package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.skystormer.skysmapexposer.backups.View
import com.skystormer.skysmapexposer.backups.xaero.XaeroRegionReturn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** What was put back stays put back when you leave during an undo, and land explored after it is never touched. */
class PutBackWatchTest {

    private val began = 100_000_000L
    private val left = began + 30_000

    private fun file(folder: Path, name: String, text: String, date: Long) =
        Files.setLastModifiedTime(Files.writeString(Files.createDirectories(folder).resolve(name), text), FileTime.fromMillis(date))

    private fun watch(root: Path, vararg entries: String) =
        PutBackWatch(root, Backups.Target("minecraft:overworld", 0, root.resolve("map")), root.resolve("copy"), entries.toList(), began, left + 60_000)

    @Test
    fun `a region the map saved over as you left is put back again`(@TempDir root: Path) {
        val map = root.resolve("map")
        val copy = root.resolve("copy")
        file(copy, "0_0.zip", "explored", 5_000)
        file(copy, "1_0.zip.absent", "", 5_000)
        file(map, "0_0.zip", "the download", left + 2_000)
        file(map, "1_0.zip", "the download", left + 2_000)
        val watch = watch(root, "0_0.zip", "1_0.zip.absent")
        assertFalse(watch.pass { Backups.putBackFile(copy, map, it) })
        assertEquals("explored", Files.readString(map.resolve("0_0.zip")))
        assertFalse(Files.exists(map.resolve("1_0.zip")))
        assertEquals(listOf("0_0.zip", "1_0.zip.absent"), watch.toReread())
        assertTrue(watch.pass { error("nothing left to put back") })
    }

    @Test
    fun `land explored after the undo, or a file nobody can tell about, is left alone`(@TempDir root: Path) {
        val map = root.resolve("map")
        for (name in listOf("0_0.zip", "1_0.zip", "2_0.zip", "3_0.zip")) file(root.resolve("copy"), name, "copy", 5_000)
        file(map, "0_0.zip", "explored the next day", left + 86_400_000)
        file(map, "1_0.zip", "from before the undo", began - 60_000)
        // You came back 10 s after leaving, and it was saved 20 s after.
        file(map, "2_0.zip", "explored once back", left + 20_000)
        val watch = watch(root, "0_0.zip", "1_0.zip", "2_0.zip", "3_0.zip")
        watch.cameBack(left + 10_000)
        assertTrue(watch.pass { error("$it is not to be put back") })
        assertEquals("explored the next day", Files.readString(map.resolve("0_0.zip")))
        assertFalse(Files.exists(map.resolve("3_0.zip")))
        assertTrue(watch.toReread().isEmpty())
    }

    @Test
    fun `an undo the game closed on is finished the next time`(@TempDir root: Path) {
        assertNull(PutBackWatch.read(root, ".zip", MapHome(root, "xaero/world-map") { null }))
        val map = root.resolve("map")
        file(root.resolve("copy"), "0_0.zip", "explored", 5_000)
        file(map, "0_0.zip", "the download", left + 2_000)
        watch(root, "0_0.zip").write()
        assertNull(PutBackWatch.read(root, ".png", MapHome(root, "xaero/world-map") { null }), "the other map's")
        val watch = PutBackWatch.read(root, ".zip", MapHome(root, "xaero/world-map") { null })!!
        assertEquals("minecraft:overworld", watch.target.dimensionId)
        watch.cameBack(left + 86_400_000)
        watch.pass { Backups.putBackFile(watch.batch, watch.target.folder, it) }
        assertEquals("explored", Files.readString(map.resolve("0_0.zip")))
    }

    @Test
    fun `each world's unfinished undo keeps a note of its own`(@TempDir root: Path) {
        fun of(world: String) = PutBackWatch(root, Backups.Target("minecraft:overworld", 0, root.resolve(world)), root.resolve("copy of $world"), listOf("0_0.zip"), began, left + 60_000)
        fun read(world: String) = PutBackWatch.read(root, ".zip", MapHome(root, "xaero/world-map") { null }) { it.folder.fileName.toString() == world }
        for (world in listOf("a", "b")) Files.createDirectories(root.resolve(world))
        of("a").write()
        of("b").write()
        assertEquals(setOf("copy of a", "copy of b"), PutBackWatch.batchesIn(root).toSet())
        assertEquals("copy of a", read("a")!!.batch.fileName.toString())
        assertNull(read("c"))
        PutBackWatch.forget(read("b")!!)
        assertNull(read("b"))
        assertEquals("copy of a", read("a")!!.batch.fileName.toString())
        // From before each had its own: another's being done leaves it alone.
        Files.move(Files.newDirectoryStream(root, "unfinished-undo-*").use { it.single() }, root.resolve("unfinished-undo.json"))
        of("b").write()
        PutBackWatch.forget(read("b")!!)
        assertEquals("copy of a", read("a")!!.batch.fileName.toString())
        PutBackWatch.forget(read("a")!!)
        assertTrue(PutBackWatch.batchesIn(root).isEmpty())
    }

    @Test
    fun `only regions with land that came into view since count as explored`() {
        val before = View(16, 16, 10)
        assertTrue(before.regionsBeyond(before).isEmpty())
        // East by 8 chunks: columns 27 to 34 are new.
        assertEquals(setOf(0 to 0, 1 to 0), View(24, 16, 10).regionsBeyond(before))
        assertEquals(setOf(0 to 0), before.regionsBeyond(null))
    }

    @Test
    fun `a region's pictures go from the cache folders alone`(@TempDir root: Path) {
        val caches = listOf("cache", "cache_12").map { Files.createDirectories(root.resolve(it)) }
        Files.createDirectories(root.resolve("caves"))
        Files.writeString(root.resolve("cache_notes.txt"), "")
        Files.writeString(root.resolve("0_0.zip"), "")
        val found = XaeroRegionReturn.cacheFolders(root)
        assertEquals(caches.toSet(), found.toSet())
        for (cache in caches) for (name in listOf("0_0.xwmc", "0_0.xwmc.outdated", "0_1.xwmc")) Files.writeString(cache.resolve(name), "")
        XaeroRegionReturn.forgetPicture(found, "0_0")
        for (cache in caches) assertEquals(listOf("0_1.xwmc"), Files.list(cache).use { files -> files.map { it.fileName.toString() }.toList() })
    }
}
