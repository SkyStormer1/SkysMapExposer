package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapNotes
import com.skystormer.skysmapexposer.sharing.SentNotes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Notes kept by map, as a network's worlds have one each, and notes to other players the server may refuse. */
class MapNotesTest {
    @TempDir lateinit var folder: Path

    private val world = "minecraft:overworld"

    @Test
    fun `each world's map has its own notes, and the first takes over those from before`() {
        val notes = folder.resolve("journeymap-lights")
        val before = Files.createDirectories(notes.resolve(SafeFiles.name(world)))
        Files.writeString(before.resolve("0,0.lights"), "lamps")
        val (first, second) = listOf("world_a", "world_b").map { folder.resolve("jm/$it/overworld/day") }
        val ofFirst = JourneyMapNotes.folder(notes, world, first)
        assertEquals("lamps", Files.readString(ofFirst.resolve("0,0.lights")))
        assertFalse(Files.exists(before))
        val ofSecond = JourneyMapNotes.folder(notes, world, second)
        assertNotEquals(ofFirst, ofSecond)
        assertFalse(Files.exists(ofSecond.resolve("0,0.lights")))
        assertEquals(ofFirst, JourneyMapNotes.folder(notes, world, first))
        assertEquals(ofFirst, JourneyMapNotes.folder(notes, world, first.resolve("../day")), "however its path is written")
        assertNotEquals(ofFirst, JourneyMapNotes.folder(notes, "minecraft:the_nether", first))
    }

    @Test
    fun `a guess noted for one world's map says nothing about another's`() {
        val records = ServerRecords(folder.resolve("records"))
        val old = Files.createDirectories(folder.resolve("old/day")).also { Files.write(it.resolve("0,0.png"), byteArrayOf(1)) }
        val (first, second) = listOf("a", "b").map { Files.createDirectories(folder.resolve("$it/day")) }
        for (map in listOf(old, first, second)) records.sinceOf(map)
        DownloadedGuesses.note(records, world, listOf(3 to 4))
        records.writtenIn(first).note(world, 3, 4, Clock.nowMinutes())
        assertFalse(DownloadedGuesses.isAnotherMaps(records, first, world, 3, 4))
        assertTrue(DownloadedGuesses.isAnotherMaps(records, second, world, 3, 4))
        assertFalse(DownloadedGuesses.isAnotherMaps(records, old, world, 3, 4), "one from before this was noted: not known")
    }

    @Test
    fun `a trust note counts once the server had time to refuse it`() {
        val notes = SentNotes(wait = 40, pause = 1000)
        val counted = ArrayList<String>()
        notes.sent("Friend", "trusts", 100) { counted += "Friend" }
        notes.sent("Other", "trusts", 125) { counted += "Other" }
        assertTrue(notes.isOpen("Friend", "trusts"))
        assertFalse(notes.isOpen("Friend", "no longer"))
        notes.tick(140)
        assertEquals(emptyList<String>(), counted)
        notes.tick(141)
        assertEquals(listOf("Friend"), counted)
        // "You are muted."
        notes.refused(150)
        notes.tick(1000)
        assertEquals(listOf("Friend"), counted, "the other goes again")
        assertFalse(notes.mayGo(1149), "but not at once, or the server says so each time")
        assertTrue(notes.mayGo(1150))
        notes.refused(2000)
        notes.forget()
        assertTrue(notes.mayGo(2001), "another server")
    }
}
