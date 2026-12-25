package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.skystormer.skysmapexposer.backups.RecordsThen
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.InOrder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLights
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapTrouble
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.journeymap.JourneyMapLetGo
import com.skystormer.skysmapexposer.pins.MinimapMarkers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue

/** What JourneyMap's side does as Xaero's does it. */
class JourneyMapAsXaeroTest {

    private val world = "minecraft:overworld"

    @Test
    fun `an error on the writer, out of memory or a class that is gone, never leaves it busy`() {
        val writer = InOrder("test")
        val came = ConcurrentLinkedQueue<String>()
        val pendingThen = ConcurrentLinkedQueue<Int>()
        for (error in listOf(OutOfMemoryError("full"), NoClassDefFoundError("gone"), IOException("locked"))) {
            writer.make(failed = { it.message!! }, done = { came += it; pendingThen += writer.pending }) { throw error }
        }
        writer.make(failed = { "failed" }, done = { came += it }) { "fine" }
        assertTrue(writer.await(10))
        assertEquals(listOf("full", "gone", "locked", "fine"), came.toList())
        assertTrue(pendingThen.all { it > 0 }, "told before it stops counting")
        assertEquals(0, writer.pending)
    }

    @Test
    fun `work aside is not counted, and its error does not end the writer`() {
        val writer = InOrder("test")
        val hold = java.util.concurrent.CountDownLatch(1)
        writer.aside("expected") {
            hold.await()
            throw NoClassDefFoundError("gone")
        }
        assertEquals(0, writer.pending)
        assertFalse(writer.await(0))
        hold.countDown()
        assertTrue(writer.await(10))
    }

    @Test
    fun `a disk error ends nothing, JourneyMap's classes being others does`() {
        val trouble = JourneyMapTrouble("off", "skipped")
        trouble.met("writing", IOException("disk full"))
        trouble.met("writing", java.nio.file.AccessDeniedException("file"))
        trouble.met("writing", OutOfMemoryError())
        assertTrue(trouble.working)
        trouble.met("writing", NoSuchMethodError("gone"))
        assertFalse(trouble.working)
    }

    @Test
    fun `tidying that began before a region was let go of says nothing of that one`() {
        val letGo = JourneyMapLetGo<String>()
        letGo.look(setOf("0,0", "1,0"))
        letGo.look(setOf("1,0"))
        val begun = letGo.waiting()
        letGo.look(emptySet())
        letGo.tidied(1_000, begun)
        letGo.tidied(1_001 + JourneyMapLetGo.SAVED_WITHIN_MS, begun)
        assertTrue(letGo.isSaved("0,0"))
        assertFalse(letGo.isSaved("1,0"))
    }

    @Test
    fun `lamps that can't be read are kept aside before others are written`(@TempDir folder: Path) {
        val file = Files.writeString(folder.resolve("0,0.lights"), "damaged")
        JourneyMapLights.put(folder, 0, 0, mapOf(0 to true), ByteArray(512 * 512) { 7 })
        val aside = Files.list(folder).use { files -> files.toList().filter { ".broken-" in it.fileName.toString() } }
        assertEquals("damaged", Files.readString(aside.single()))
        assertEquals(7, JourneyMapLights.read(folder, 0, 0)!!.light[0].toInt())
        assertTrue(Files.exists(file))
    }

    @Test
    fun `an undo you left during keeps its note until what goes with the land is right`(@TempDir root: Path) {
        val (copy, before, map) = listOf("copy", "before", "map").map { Files.createDirectories(root.resolve(it)) }
        val picture = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION).also { it[0] = 0xFF112233.toInt() }
        for (folder in listOf(copy, before, map)) JourneyMapFiles.write(folder.resolve("0,0.png"), picture)
        val began = System.currentTimeMillis()
        fun note(done: Boolean) = PutBackWatch(root, Backups.Target(world, 0, map), copy, listOf("0,0.png"), began, began + 60_000, before, done)
        fun read() = PutBackWatch.read(root, ".png", MapHome(root, "xaero/world-map") { null })!!
        note(done = false).write()
        assertFalse(read().restDone)
        assertEquals(listOf(0 to 0), read().regions())
        assertFalse(note(done = false).asYouLeave().restDone)
        note(done = true).write()
        assertTrue(read().restDone)
    }

    @Test
    fun `which guessed biomes an undo took off is known afterwards too`(@TempDir root: Path) {
        val map = Files.createDirectories(root.resolve("map"))
        val records = ServerRecords(root.resolve("records"))
        DownloadedGuesses.note(records, world, listOf(1 to 2, 33 to 0))
        val before = mapOf((0 to 0) to RecordsThen.of(records, world, 0, 0, map))
        records.guessedBiomes.forget(world, 1, 2)
        DownloadedGuesses.note(records, world, listOf(5 to 6))
        val guesses = DownloadedGround.guessesSince(records, world, before)
        assertEquals(listOf(1 to 2), guesses.gone)
        assertEquals(listOf(5 to 6), guesses.back)
    }

    @Test
    fun `a marker on the minimap only gets smaller with distance`() {
        assertEquals(MinimapMarkers.NEAREST, MinimapMarkers.scaleAt(0.0, 512.0))
        assertEquals(MinimapMarkers.FARTHEST, MinimapMarkers.scaleAt(512.0, 512.0), 1e-6f)
        assertEquals(MinimapMarkers.FARTHEST, MinimapMarkers.scaleAt(9_000.0, 512.0), 1e-6f)
        val sizes = (0..512 step 64).map { MinimapMarkers.scaleAt(it.toDouble(), 512.0) }
        assertEquals(sizes.sortedDescending(), sizes)
    }
}
