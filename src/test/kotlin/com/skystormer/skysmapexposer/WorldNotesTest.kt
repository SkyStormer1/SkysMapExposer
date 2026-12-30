package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.VisitedLand
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Each world of a server with notes of its own ([ServerRecords.worlds]), and the main world's files as they always were. */
class WorldNotesTest {

    @TempDir
    lateinit var folder: Path

    private val world = Config.OVERWORLD
    private val other = mapOf(world to "xaero mw7,1,0")

    private fun records(worlds: Map<String, String> = emptyMap()) = ServerRecords(folder, worlds)

    /** Everything written down, as by leaving. */
    private fun ServerRecords.closed() {
        save()
        close()
    }

    private fun files(): Map<String, ByteArray> = Files.walk(folder).use { all ->
        all.filter(Files::isRegularFile).toList().associate { folder.relativize(it).toString().replace('\\', '/') to Files.readAllBytes(it) }
    }

    /** Something in every record there is, told apart by [value]. */
    private fun ServerRecords.fill(value: Int, map: Path = folder.resolve("map")) {
        for (log in logs()) log.note(world, 1, 2, value)
        voxySyncIndex.put(world, 1, 2, value, 3)
        worldMapSyncIndex.put(world, 1, 2, value, 3)
        voxyWorlds.note(world, 1, 2, value)
        dhWorlds.note(world, 1, 2, value)
        writtenIn(map, "map").note(world, 1, 2, value)
        dhGround.gave(world, 1, 2, value, 0)
        for (flat in listOf(flatRecord, bobbyFlat, dhFlat, mapFlat)) flat.start(world, 0, 0, intArrayOf(value), 1L) { false }
    }

    private fun ServerRecords.logs() = listOf(
        visits, guessedBiomes, downloadedGround, neverDrawn, keptGround, servedGround, voxyServed, dhServed, mapServed, mapServedAt, givenLand,
    )

    @Test
    fun `a player with one world has the files there always were`() {
        records().run { fill(50); closed() }
        val names = listOf(
            "visits", "guessed-biomes", "downloaded-ground", "never-drawn", "voxy-sync", "voxy-kept", "voxy-served", "voxy-served-time", "dh-served-time",
            "voxy-world", "dh-world", "map-served-time", "map-served", "given-land", "worldmap-sync", "land-in-map", "voxy-flat", "bobby-flat", "dh-flat", "map-flat", "dh-ground",
        )
        assertEquals(names.map { "$it-minecraft_overworld.bin" }.sorted(), files().keys.sorted())
        assertEquals(world, records().key(world))
    }

    @Test
    fun `another world never touches the main world's files, nor reads them`() {
        records().run { fill(50); closed() }
        val before = files()
        val there = records(other)
        for (log in there.logs()) assertEquals(0, log.lastSeen(world, 1, 2))
        assertEquals(0, there.voxySyncIndex.get(world, 1, 2))
        assertFalse(there.flatRecord.has(world, 0, 0, 32))
        there.fill(77)
        there.closed()
        for ((name, bytes) in before) if (!name.startsWith("land-in-")) assertArrayEquals(bytes, files()[name], name)
        for (log in records().logs()) assertEquals(50, log.lastSeen(world, 1, 2))
        for (log in records(other).logs()) assertEquals(77, log.lastSeen(world, 1, 2))
        // What was written into a map goes by the map, which each world has its own of.
        assertEquals(77, records().writtenIn(folder.resolve("map"), "map").lastSeen(world, 1, 2))
    }

    @Test
    fun `only the dimensions that are in another world are told apart`() {
        records(other).run { visits.note(Config.NETHER, 1, 2, 60); closed() }
        assertEquals(60, records().visits.lastSeen(Config.NETHER, 1, 2))
    }

    @Test
    fun `no two worlds come to the same file`() {
        val ids = listOf("xaero mw7,1,0", "xaero mw7_1_0", "xaero mw7,1,-0", "journeymap mw7,1,0", "xaero cm\$1", "xaero cm_1")
        val names = ids.map { SafeFiles.recordFile(folder, "visits", ServerRecords.keyOf(world, it)).fileName.toString().lowercase() }
        assertEquals(ids.size, names.toSet().size)
        for (dimension in listOf(world, "minecraft:overworld_2")) assertFalse(SafeFiles.recordFile(folder, "visits", dimension).fileName.toString() in names)
    }

    @Test
    fun `land you explored in another world before the update stays yours there`() {
        val map = Files.createDirectories(folder.resolve("other map"))
        records().run {
            // A download into that world's map, which you then walked through.
            writtenIn(map, "other").note(world, 1, 0, 50)
            visits.record(world, 1, 0, 60)
            closed()
        }
        // Without a start of its own it would be nobody's, and an undo could take it off the map.
        assertTrue(VisitedLand.mayTakeOff(records(other), world, 1, 0))
        val there = records(other)
        assertTrue(there.startFromMain(world))
        assertFalse(VisitedLand.mayTakeOff(there, world, 1, 0))
        assertEquals(60, there.visits.lastSeen(world, 1, 0))
    }

    @Test
    fun `it starts with all of the main world's notes, once, and goes its own way from there`() {
        val biomes = Files.createDirectories(folder.resolve("journeymap-biomes").resolve("minecraft_overworld"))
        Files.writeString(biomes.resolve("0,0.biomes"), "grid")
        records().run {
            fill(50)
            closed()
        }
        // The game closed before this was in the whole file.
        records().run {
            visits.note(world, 9, 9, 55)
            saveNew()
            io.submit {}.get()
        }
        val before = files()
        val there = records(other)
        assertTrue(there.startFromMain(world))
        for (log in there.logs()) assertEquals(50, log.lastSeen(world, 1, 2))
        assertEquals(55, there.visits.lastSeen(world, 9, 9))
        assertTrue(there.flatRecord.has(world, 0, 0, 32))
        there.visits.note(world, 1, 2, 90)
        there.closed()
        for ((name, bytes) in before) assertArrayEquals(bytes, files()[name], name)
        assertEquals(2, files().keys.count { it.startsWith("journeymap-biomes/") })

        val again = records(other)
        assertTrue(again.startFromMain(world))
        assertEquals(90, again.visits.lastSeen(world, 1, 2), "not started again")
        assertEquals(50, records().visits.lastSeen(world, 1, 2))
    }

    @Test
    fun `a start that fails leaves nothing half done`() {
        val biomes = Files.createDirectories(folder.resolve("journeymap-biomes").resolve("minecraft_overworld"))
        Files.writeString(biomes.resolve("0,0.biomes"), "grid")
        records().run { fill(50); closed() }
        // Something in the way of the last of them.
        val there = records(other)
        Files.writeString(folder.resolve("journeymap-biomes").resolve(SafeFiles.name(there.key(world))), "in the way")
        val before = files().keys
        assertFalse(there.startFromMain(world))
        assertEquals(before, files().keys)
        assertNotEquals(world, there.key(world))
    }

    @Test
    fun `copies whose world could not be written down go again, but not what was there`() {
        records().run { fill(50); closed() }
        val before = files().keys
        val there = records(other)
        assertTrue(there.startFromMain(world))
        there.dropStart()
        assertEquals(before, files().keys)
        assertTrue(there.startFromMain(world))
        val made = files().keys
        assertTrue(records(other).run { startFromMain(world).also { dropStart() } })
        assertEquals(made, files().keys)
    }

    @Test
    fun `a start the game closed on is made again, whole`() {
        records().run { fill(50); closed() }
        val there = records(other)
        assertTrue(there.startFromMain(world))
        // Meanwhile the main world's went on.
        records().run { visits.note(world, 1, 2, 70); closed() }
        assertTrue(records(other).startFromMain(world))
        assertEquals(50, records(other).visits.lastSeen(world, 1, 2), "its own, as far as can be told")
        // Left of the first try: the main world has it no more.
        val journal = RecordJournal.beside(SafeFiles.recordFile(folder, "visits", ServerRecords.keyOf(world, other[world])))
        Files.writeString(journal, "from the first try")
        assertTrue(Files.notExists(RecordJournal.beside(SafeFiles.recordFile(folder, "visits", world))))
        assertTrue(records(other).startFromMain(world, cutShort = true))
        assertTrue(Files.notExists(journal))
        assertEquals(70, records(other).visits.lastSeen(world, 1, 2))
    }

    @Test
    fun `nothing is copied while the main world's notes are still being saved`() {
        val main = records()
        main.fill(50)
        val held = java.util.concurrent.CountDownLatch(1)
        main.io.execute { held.await() }
        main.save()
        main.close()
        assertFalse(records(other).startFromMain(world))
        held.countDown()
        assertTrue(records(other).startFromMain(world))
        assertEquals(50, records(other).visits.lastSeen(world, 1, 2))
    }

    @Test
    fun `opening the notes again waits for what is still being written of them`(@TempDir folder: Path) {
        val records = ServerRecords(folder)
        val saved = records.expectLate()
        records.close()
        assertFalse(ServerRecords.allSaved(folder, 0L))
        assertTrue(ServerRecords.allSaved(folder.resolve("another"), 0L), "another server's do not wait for it")
        saved()
        assertTrue(ServerRecords.allSaved(folder, 0L))
    }
}
