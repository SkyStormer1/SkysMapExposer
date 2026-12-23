package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.terrain.FarWorlds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** The game closing without a word, and what is still known of your land after it. */
class CrashTest {

    @TempDir
    lateinit var folder: Path

    private val world = Config.OVERWORLD
    private val small get() = Files.list(folder).use { all -> all.toList().filter { it.toString().endsWith(".new") } }

    private fun waitFor(records: ServerRecords) = records.io.submit {}.get()

    @Test
    fun `land you walked through is still yours after a crash`() {
        val before = ServerRecords(folder)
        for (i in 0 until 1024) before.downloadedGround.record(world, i and 31, i shr 5, 50)
        before.voxySyncIndex.put(world, 1, 0, 0x1234, 3)
        before.worldMapSyncIndex.put(world, 1, 0, 0x1234, 3)
        before.save()
        before.sawReal(world, 1, 0, 60, arrived = true)
        before.saveNew()
        waitFor(before)

        // Nothing else was saved.
        val after = ServerRecords(folder)
        assertTrue(VisitedLand.of(after, world, 0, 0, folder).yours[1])
        assertEquals(0, after.downloadedGround.lastSeen(world, 1, 0))
        assertEquals(50, after.downloadedGround.lastSeen(world, 2, 0))
        assertEquals(0, after.worldMapSyncIndex.get(world, 1, 0))
        assertTrue(after.mayHoldSeen(world, 1, 0, after.voxySyncIndex.get(world, 1, 0)), "Voxy's too")
        assertEquals(0, after.voxySyncIndex.count(world))

        after.save()
        waitFor(after)
        assertEquals(emptyList<Path>(), small, "all in the whole files now")
        assertEquals(60, ServerRecords(folder).visits.lastSeen(world, 1, 0))
    }

    @Test
    fun `records of far terrain say nothing about another world of the server`() {
        val records = ServerRecords(folder)
        val (one, two) = FarWorlds.idOf(1234L) to FarWorlds.idOf(5678L)
        val worlds = records.voxyWorlds
        assertTrue(worlds.isAbout(world, 1, 0, one), "from before, and this is the only world so far")
        assertFalse(worlds.isAbout(world, 1, 0, two))
        worlds.note(world, 1, 0, two)
        assertTrue(worlds.isAbout(world, 1, 0, two))
        assertFalse(worlds.isAbout(world, 1, 0, one), "written in the other since")
        assertTrue(worlds.isAbout(world, 2, 0, one))
        assertTrue(records.dhWorlds.isAbout(world, 1, 0, two), "each mod by itself")
        worlds.note(world, 3, 0, FarWorlds.UNKNOWN)
        assertFalse(worlds.isAbout(world, 3, 0, one) || worlds.isAbout(world, 3, 0, FarWorlds.UNKNOWN))
        records.saveNew()
        waitFor(records)
        val after = ServerRecords(folder).voxyWorlds
        assertFalse(after.isAbout(world, 1, 0, one))
        assertTrue(after.isAbout(world, 2, 0, one))
    }

    @Test
    fun `only what is new is written, and one cut short loses only itself`() {
        val log = VisitLog(folder, Runnable::run)
        for (x in 0 until 5000) log.record(world, x, 0, 10)
        log.save()
        fun saveNew() = log.takeNew().forEach { it() }
        saveNew()
        assertEquals(emptyList<Path>(), small, "nothing new")
        log.record(world, 1, 0, 11)
        saveNew()
        val good = Files.size(small.single())
        assertTrue(good < 100)
        log.record(world, 2, 0, 12)
        saveNew()
        val bytes = Files.readAllBytes(small.single())
        Files.write(small.single(), bytes.copyOf(bytes.size - 3))

        val again = VisitLog(folder, Runnable::run)
        assertEquals(listOf(11, 10, 10), (1..3).map { again.lastSeen(world, it, 0) })
        again.record(world, 3, 0, 13)
        again.takeNew().forEach { it() }
        val third = VisitLog(folder, Runnable::run)
        assertEquals(listOf(11, 10, 13), (1..3).map { third.lastSeen(world, it, 0) })
    }

    @Test
    fun `a crash between the two files ends with how things were last`() {
        val log = VisitLog(folder, Runnable::run)
        log.record(world, 1, 0, 11)
        log.takeNew().forEach { it() }
        log.record(world, 1, 0, 12)
        log.record(world, 2, 0, 12)
        log.takeNew().forEach { it() }
        log.forget(world, 2, 0)
        log.takeNew().forEach { it() }
        val left = small.single()
        val bytes = Files.readAllBytes(left)
        log.save()
        assertFalse(Files.exists(left))
        Files.write(left, bytes)
        val again = VisitLog(folder, Runnable::run)
        assertEquals(12, again.lastSeen(world, 1, 0))
        assertEquals(0, again.lastSeen(world, 2, 0))
    }
}
