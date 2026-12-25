package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.BackupLimit
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.PutBackWatch
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** People copy whole game folders. What is undone in the copy changes the copy's map, and never the first one's. */
class CopiedGameFolderTest {

    private val server = "play.example.net"
    private val overworld = "minecraft:overworld"
    private val name = "2026-12-20_10-00-00-Overworld"

    /** A game folder with Xaero's map of one server and this mod's copies of it. */
    private inner class Game(val root: Path) {
        val data: Path = root.resolve("xaero/world-map")
        val dimension: Path = data.resolve("Multiplayer_$server/null")
        val map: Path = dimension.resolve("mw\$default")
        val backups: Path = root.resolve("skysmapexposer/$server/backups")
        val home get() = home(data, dimension)

        fun land() = contents(map)
        fun preview(copy: String = name, home: MapHome = this.home) = Backups.preview(backups, copy, false, server, null, home)
        fun note(copy: String = name): Path = backups.resolve(copy).resolve(Backups.INFO)
    }

    private fun home(data: Path, dimension: Path?) = MapHome(data, "xaero/world-map") { dimension }

    private fun contents(folder: Path): Map<String, String> = Files.walk(folder).use { files ->
        files.toList().filter(Files::isRegularFile).associate { folder.relativize(it).toString() to Files.readString(it) }
    }

    private fun first(at: Path, old: Boolean): Game = Game(at).apply {
        Files.createDirectories(map)
        Files.writeString(map.resolve("0_0.zip"), "downloaded")
        Files.writeString(map.resolve("1_0.zip"), "downloaded into nothing")
        val batch = Files.createDirectories(backups.resolve(name))
        // Older versions wrote only the full path.
        Backups.Origin(overworld, 0, map, server).write(batch, if (old) null else root)
        Files.writeString(batch.resolve("0_0.zip"), "explored")
        Files.writeString(batch.resolve("1_0.zip" + Backups.ABSENT), "")
    }

    private fun copy(from: Game, to: Path): Game {
        Files.walk(from.root).use { files -> files.forEach { Files.copy(it, to.resolve(from.root.relativize(it).toString())) } }
        return Game(to)
    }

    @Test
    fun `undo and redo in a copied game folder change its own map only`(@TempDir at: Path) {
        for (old in listOf(true, false)) {
            val first = first(at.resolve("first $old"), old)
            val second = copy(first, at.resolve("second $old"))
            Files.writeString(first.map.resolve("0_0.zip"), "newer")
            val firstBefore = contents(first.root)
            val secondLand = second.land()

            val undone = Backups.putBack(second.backups, second.preview().first!!, server)
            assertEquals(mapOf("0_0.zip" to "explored"), second.land())
            Backups.putBack(second.backups, second.preview(undone.before).first!!, server)
            assertEquals(secondLand, second.land())
            assertEquals(firstBefore, contents(first.root))
            // The first still undoes its own.
            assertEquals(first.map, first.preview().first!!.target.folder)
        }
    }

    @Test
    fun `the limit deletes in the copied game folder only`(@TempDir at: Path) {
        for (old in listOf(true, false)) {
            val first = first(at.resolve("first $old"), old)
            val second = copy(first, at.resolve("second $old"))
            val before = contents(first.root)
            Files.writeString(second.backups.resolve(BackupLimit.AGREED), "")
            assertEquals(listOf(name), BackupLimit.tidy(second.backups, 1).deleted)
            assertTrue(Files.notExists(second.backups.resolve(name)))
            assertEquals(before, contents(first.root))
            assertEquals(2, second.land().size, "only copies go")
        }
    }

    @Test
    fun `whose land is where is still known in a copied game folder`(@TempDir at: Path) {
        val first = first(at.resolve("first"), old = false)
        val second = Game(at.resolve("second"))
        val key = ServerRecords.mapKey(first.map, first.root)
        assertEquals(key, ServerRecords.mapKey(second.map, second.root))
        assertNotEquals(key, ServerRecords.mapKey(first.map.resolveSibling("other"), first.root))
        assertNotEquals(key, ServerRecords.mapKey(first.map, second.root), "outside the game folder it is by the full path")
        // What was noted under the full path goes on under the new name.
        val records = Files.createDirectories(at.resolve("records"))
        ServerRecords(records).run {
            writtenIn(first.map).note(overworld, 1, 2, 77)
            save()
            close()
        }
        assertEquals(77, ServerRecords(records).writtenIn(first.map, key).lastSeen(overworld, 1, 2))
    }

    @Test
    fun `a moved game folder finds its own map`(@TempDir at: Path) {
        for (old in listOf(true, false)) {
            val first = first(at.resolve("first $old"), old)
            Files.move(first.root, at.resolve("moved $old"))
            val moved = Game(at.resolve("moved $old"))
            Backups.putBack(moved.backups, moved.preview().first!!, server)
            assertEquals("explored", moved.land()["0_0.zip"])
            assertTrue(Files.notExists(first.root))
        }
    }

    @Test
    fun `a copy whose map is not in this game folder is refused, and says so`(@TempDir at: Path) {
        val first = first(at.resolve("first"), old = true)
        val second = copy(first, at.resolve("second"))
        val before = contents(at)
        fun refused(home: MapHome) = second.preview(home = home).let { (preview, why) ->
            assertNull(preview)
            why!!
        }
        val other = second.data.resolve("Multiplayer_other/null")
        assertTrue("another game folder" in refused(home(second.data, other)), "of another server")
        assertTrue("another game folder" in refused(home(second.data, second.dimension.resolveSibling("DIM-1"))), "of another dimension")
        assertTrue("is gone" in refused(home(at.resolve("empty"), null)))
        for (folder in listOf(at.resolve("somewhere/else"), at.resolve("xaero/world-map/../../first"), first.root)) {
            Files.writeString(second.note(), JsonParser.parseString(Files.readString(second.note())).asJsonObject.apply { addProperty("folder", folder.toString()) }.toString())
            assertTrue("another game folder" in refused(second.home))
        }
        assertEquals(before.filterKeys { !it.endsWith(Backups.INFO) }, contents(at).filterKeys { !it.endsWith(Backups.INFO) })
        assertNull(Backups.preview(second.backups, name, false, server, null, null).first, "not known where the map is")
    }

    @Test
    fun `a path in the note that leads out of the game folder is not followed`(@TempDir at: Path) {
        val first = first(at.resolve("first"), old = false)
        val second = copy(first, at.resolve("second"))
        val json = JsonParser.parseString(Files.readString(second.note())).asJsonObject
        json.addProperty("inGame", "../first/xaero/world-map/Multiplayer_$server/null/mw\$default")
        Files.writeString(second.note(), json.toString())
        val origin = Backups.Origin.read(second.backups.resolve(name), second.root)!!
        assertEquals(second.map, second.home.find(overworld, origin.folder, origin.written).folder)
    }

    @Test
    fun `the folder the map mod uses now is the rule, not the game folder`(@TempDir at: Path) {
        // Its save folder is set to one outside, which both game folders share.
        val shared = at.resolve("maps")
        val dimension = shared.resolve("Multiplayer_$server/null")
        val map = Files.createDirectories(dimension.resolve("mw\$default"))
        val home = home(shared, dimension)
        assertEquals(map, home.find(overworld, map).folder)
        // A map left behind in the game folder is not used any more: the same one in the set folder is.
        val game = first(at.resolve("game"), old = true)
        assertEquals(map, home.find(overworld, game.map).folder)
    }

    @Test
    fun `case, slashes and links make no difference`(@TempDir at: Path) {
        val game = first(at.resolve("game"), old = true)
        assertEquals(game.map, game.home.find(overworld, Path.of(at.resolve("not here").toString()), "D:\\Old\\XAERO\\World-Map\\Multiplayer_$server\\null\\mw\$default").folder)
        if (java.io.File.separatorChar == '\\') {
            assertEquals(game.map, game.home.find(overworld, Path.of(game.map.toString().uppercase())).folder)
        }
        val link = at.resolve("link")
        // On Windows a junction, as a link of the other kind needs a right not everyone has.
        if (java.io.File.separatorChar == '\\') ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), game.root.toString()).start().waitFor()
        else Files.createSymbolicLink(link, game.root)
        assertTrue(Files.isDirectory(link.resolve("xaero")))
        assertEquals(game.map, game.home.find(overworld, link.resolve(game.root.relativize(game.map))).folder)
        Files.delete(link)
    }

    @Test
    fun `JourneyMap has a folder for each world of a server`(@TempDir at: Path) {
        val data = at.resolve("second/journeymap/data")
        val here = data.resolve("mp/server_a/overworld")
        val other = Files.createDirectories(data.resolve("mp/server_b/overworld/day"))
        val noted = at.resolve("first/journeymap/data/mp/server_b/overworld/day")
        fun find(otherWorlds: Boolean) = MapHome(data, "journeymap/data", otherWorlds) { here }.find(overworld, noted).folder
        assertEquals(other, find(otherWorlds = true))
        assertNull(find(otherWorlds = false), "in single player that is another world")
        assertNull(MapHome(data, "journeymap/data", true) { data.resolve("mp/server_a/the_nether") }.find(overworld, noted).folder)
    }

    @Test
    fun `an undo not finished in the first folder is finished in the map of the copy`(@TempDir at: Path) {
        for (old in listOf(true, false)) {
            val first = first(at.resolve("first $old"), old)
            val began = 100_000_000L
            val entries = listOf("0_0.zip")
            PutBackWatch(first.backups, Backups.Target(overworld, 0, first.map), first.backups.resolve(name), entries, began, began + 60_000)
                .write(if (old) null else first.root)
            val second = copy(first, at.resolve("second $old"))
            for (game in listOf(first, second)) Files.setLastModifiedTime(game.map.resolve("0_0.zip"), FileTime.fromMillis(began + 1_000))
            val before = contents(first.root)

            val watch = PutBackWatch.read(second.backups, ".zip", second.home, second.root)
            assertNotNull(watch)
            watch!!.pass { Backups.putBackFile(watch.batch, watch.target.folder, it) }
            assertEquals("explored", second.land()["0_0.zip"])
            assertEquals(before, contents(first.root))

            assertNull(PutBackWatch.read(second.backups, ".zip", home(at.resolve("empty"), null), second.root))
            assertEquals(before.keys, contents(second.root).keys, "a note that is not for this map stays")
        }
    }
}
