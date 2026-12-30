package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.WorldPrompt
import com.skystormer.skysmapexposer.tiles.TileCache
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Each world behind one address has the BlueMap set for it, and none until one is. */
class WorldBlueMapTest {

    private val over = Config.OVERWORLD
    private val nether = Config.NETHER
    private val b = "xaero mw7,1,0"

    private fun server(url: String, maps: Map<String, String>, off: Set<String> = emptySet(), cover: Map<String, Long> = emptyMap(), worlds: Map<String, Config.Server> = emptyMap()) =
        Config.Server(listOf("play.example.net"), url, maps, off, cover, worlds)

    private val main = server("http://a/", mapOf(over to "world", nether to "nether"), setOf(nether), mapOf(over to 5L))

    @Test
    fun `a BlueMap set up from another world is not the main one's`() {
        val typed = Config.Server(listOf("play.example.com"), "http://example.com/", mapOf(Config.OVERWORLD to "survival"), coverBefore = mapOf(Config.OVERWORLD to 5L))
        val saved = typed.onlyFor("xaero mw7,1,0")
        assertEquals(null, saved.mapFor(Config.OVERWORLD))
        assertEquals("survival", saved.inWorlds(mapOf(Config.OVERWORLD to "xaero mw7,1,0"), Config.OVERWORLD).mapFor(Config.OVERWORLD))
        assertEquals(5L, saved.worlds.getValue("xaero mw7,1,0").coverBefore[Config.OVERWORLD])
        assertEquals(typed.addresses, saved.addresses)
    }

    @Test
    fun `with one world nothing changes`() = assertSame(main, main.inWorlds(emptyMap(), over))

    @Test
    fun `a world with nothing set has no map, the main one's dimensions keep theirs`() {
        val there = main.inWorlds(mapOf(over to b), over)
        assertNull(there.markersFor(over))
        assertNull(there.coverBefore[over])
        assertEquals("nether", there.markersFor(nether))
        assertNull(there.mapFor(nether), "still switched off")
        assertTrue(main.inWorlds(mapOf(over to b, nether to b), over).maps.isEmpty())
    }

    @Test
    fun `another map of the same BlueMap`() {
        val set = main.with(b, server("http://a/", mapOf(over to "creative"), cover = mapOf(over to 9L)))
        val there = set.inWorlds(mapOf(over to b), over)
        assertEquals("http://a/" to "creative", there.url to there.mapFor(over))
        assertEquals(9L, there.coverBefore[over])
        assertEquals("nether", there.markersFor(nether))
        assertEquals("world", set.mapFor(over), "the main world's stays")
    }

    @Test
    fun `another BlueMap is asked only for its own dimensions`() {
        val set = main.with(b, server("http://b/", mapOf(over to "world")))
        val there = set.inWorlds(mapOf(over to b), over)
        assertEquals("http://b/" to "world", there.url to there.mapFor(over))
        assertNull(there.markersFor(nether), "that is the other BlueMap's")
        // In the main world's Nether, while the map mod still says b of the Overworld.
        val back = set.inWorlds(mapOf(over to b), nether)
        assertEquals("http://a/", back.url)
        assertNull(back.markersFor(over))
        assertEquals("nether", back.markersFor(nether))
    }

    @Test
    fun `two BlueMaps with maps of one name keep their tiles apart`(@TempDir folder: Path) {
        assertEquals(folder, Session.blueMapFolder(folder, "http://a/", "http://a/"))
        assertEquals(folder, Session.blueMapFolder(folder, "http://a/", null))
        val other = Session.blueMapFolder(folder, "http://b/", "http://a/")
        assertTrue(other.startsWith(folder) && other != folder)
        assertNotEquals(other, Session.blueMapFolder(folder, "http://c/", "http://a/"))
    }

    @Test
    fun `the cache of all servers counts every BlueMap's tiles`(@TempDir root: Path) {
        for (place in listOf("tiles", "bluemaps/0123456789abcdef/tiles")) {
            val tiles = Files.createDirectories(root.resolve("play.example.net").resolve(place).resolve("world/1"))
            Files.write(tiles.resolve("0_0.smet"), ByteArray(1000))
        }
        assertEquals(2, TileCache.measureAll(root).tiles)
        // Trimmed together, and nothing but tiles.
        val server = root.resolve("play.example.net")
        val notes = Files.write(server.resolve("visits.bin"), ByteArray(5000))
        Files.walk(server).use { all -> all.filter(Files::isRegularFile).forEach { Files.setLastModifiedTime(it, java.nio.file.attribute.FileTime.fromMillis(1000)) } }
        assertEquals(2, TileCache.cap(TileCache.foldersOf(server), 500))
        assertTrue(Files.exists(notes))
        assertEquals(0, TileCache.measureAll(root).tiles)
    }

    @Test
    fun `saving a world's BlueMap is a change to the server, and starts the session of that world only`() {
        val set = main.with(b, main)
        assertNotEquals(SettingsCheck.serverKey(main), SettingsCheck.serverKey(set))
        assertEquals(SettingsCheck.sessionKey(main), SettingsCheck.sessionKey(set))
        assertNotEquals(SettingsCheck.sessionKey(main.inWorlds(mapOf(over to b), over)), SettingsCheck.sessionKey(set.inWorlds(mapOf(over to b), over)))
    }

    @Test
    fun `a main world's change keeps the others`() {
        val set = main.with(b, server("http://b/", mapOf(over to "x")))
        assertEquals("http://b/", set.with(null, server("http://c/", emptyMap())).worlds.getValue(b).url)
    }

    @Test
    fun `the settings file has them, and one with none looks as before`(@TempDir folder: Path) {
        val file = folder.resolve("skysmapexposer.json")
        val before = Config.toJson()
        try {
            Config.servers = listOf(main.with(b, Config.Server(emptyList(), "http://b/", mapOf(over to "creative"), setOf(nether), mapOf(over to 9L))))
            Files.writeString(file, Config.toJson().toString())
            Config.servers = emptyList()
            Config.load(file)
            assertNull(Config.takeLoadProblem())
            val read = Config.servers.single().worlds.getValue(b)
            assertEquals(listOf("http://b/", mapOf(over to "creative"), setOf(nether), mapOf(over to 9L)), listOf(read.url, read.maps, read.off, read.coverBefore))
            Config.servers = listOf(main)
            assertFalse("worlds" in Config.toJson().getAsJsonArray("servers").single().asJsonObject.keySet())
        } finally {
            Files.writeString(file, before.toString())
            Config.load(file)
            Config.takeLoadProblem()
        }
    }

    @Test
    fun `you are asked where nothing is set, not where no map was picked on purpose`() {
        assertFalse(WorldPrompt.isUnset(main, null))
        assertTrue(WorldPrompt.isUnset(main, b))
        assertFalse(WorldPrompt.isUnset(main.with(b, server("http://a/", emptyMap())), b))
        // The BlueMap was found from the other world: the main one has none yet.
        assertTrue(WorldPrompt.isUnset(server("http://b/", emptyMap(), worlds = mapOf(b to main)), null))
    }

    @Test
    fun `there is a BlueMap to share only where the main world has a map`() {
        assertTrue(WorldPrompt.hasMaps(main))
        assertFalse(WorldPrompt.hasMaps(main.onlyFor(b)), "it was found from another world")
        assertFalse(WorldPrompt.hasMaps(server("http://a/", mapOf(over to " "))))
    }
}
