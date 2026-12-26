package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.Worlds.Reading
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Which of a server's worlds you are in ([Worlds]), and that no chunk you see is forgotten while that is not known. */
class WorldsTest {

    private val overworld = "minecraft:overworld"
    private val nether = "minecraft:the_nether"
    private val none = emptyMap<String, String>()

    private class Kept(override val mains: Map<String, String>?, override val begun: Set<Pair<String, String>>, val works: Boolean) : Worlds.Saved {
        val main = HashMap<String, String>()
        val stored = HashMap<String, String>()
        override fun store(name: String, world: String) {
            stored[name] = world
        }
        val began = ArrayList<Pair<String, String>>()
        override fun main(dimension: String, id: String) {
            main[dimension] = id
        }

        override fun begin(dimension: String, id: String) = works.also { if (it) began += dimension to id }
    }

    private fun kept(mains: Map<String, String>? = none, begun: Set<Pair<String, String>> = emptySet(), works: Boolean = true) = Kept(mains, begun, works)
    private fun settled(vararg ids: Pair<String, String>) = Reading(mapOf(*ids), settled = true, patience = 600)
    private fun waiting(vararg ids: Pair<String, String>, byHand: Boolean = false) = Reading(mapOf(*ids), settled = false, patience = 100, byHand = byHand)

    private fun Worlds.unnoted() = ArrayList<List<Any>>().also { all -> takeUnnoted { d, x, z, m -> all += listOf(d, x, z, m) } }.toSet()
    private fun Worlds.unsure() = ArrayList<List<Any>>().also { all -> takeUnsure { d, x, z, m -> all += listOf(d, x, z, m) } }.toSet()

    @Test
    fun `the first world is the main one, whatever it is called`() {
        for (id in listOf("mw\$default", "mw0,1,0", "cm\$1")) {
            val kept = kept()
            val worlds = Worlds("xaero", kept)
            worlds.take(settled(overworld to id, nether to "mw5,1,5"), overworld)
            assertTrue(worlds.settled)
            assertEquals(none, worlds.others)
            assertFalse(worlds.several)
            assertEquals(mapOf(overworld to id), kept.main, "only of the dimension you are in")
        }
    }

    @Test
    fun `another world is told from the main one, and back`() {
        val kept = kept(mapOf(overworld to "mw0,1,0"))
        val worlds = Worlds("xaero", kept)
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(mapOf(overworld to "xaero mw7,1,0"), worlds.forRecords)
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        assertEquals(none, worlds.forRecords)
        assertEquals(none, kept.main, "the main one stays the main one")
    }

    @Test
    fun `an id that comes late is not another world`() {
        val kept = kept()
        val worlds = Worlds("journeymap", kept)
        repeat(99) { worlds.take(waiting(), overworld) }
        assertFalse(worlds.settled)
        worlds.take(waiting(), overworld)
        assertTrue(worlds.settled, "most servers never send one")
        assertFalse(worlds.told)
        assertEquals(none, kept.main)
        worlds.take(settled(overworld to "a1"), overworld)
        assertEquals(mapOf(overworld to "a1"), kept.main)
        assertEquals(none, worlds.others)
    }

    @Test
    fun `what is said before it has settled may be the last world's`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0")))
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        worlds.moved()
        assertFalse(worlds.settled)
        worlds.take(waiting(overworld to "mw7,1,0"), overworld)
        assertFalse(worlds.settled)
        assertEquals(none, worlds.others)
    }

    @Test
    fun `a world picked by hand is waited for, and a map mod with nothing to say is not for ever`() {
        val byHand = Worlds("xaero", kept())
        repeat(5_000) { byHand.take(waiting(byHand = true), overworld) }
        assertFalse(byHand.settled)
        val silent = Worlds("xaero", kept())
        repeat(200) { silent.take(null, overworld) }
        assertTrue(silent.settled)
    }

    /** Settings with [set] for the server's other worlds, of which [same] are on the main world's map. */
    private fun settings(vararg set: String, same: Set<String> = emptySet()) = object : Worlds.Known {
        override fun isSet(world: String) = world in set || world in same
        override fun isMains(world: String, dimension: String) = world in same
    }

    @Test
    fun `looking at another map does not put you in its world`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "cm\$1"), setOf(overworld to "cm\$2")))
        worlds.take(settled(overworld to "cm\$1"), overworld)
        worlds.take(waiting(overworld to "cm\$2"), overworld)
        assertEquals(none, worlds.others)
        assertTrue(worlds.isWaiting, "nothing goes into the map on screen, nor into its notes")
        assertFalse(worlds.saw(overworld, 1, 2, 60))
        worlds.take(settled(overworld to "cm\$1"), overworld)
        assertFalse(worlds.isWaiting)
        assertEquals(setOf(listOf(overworld, 1, 2, 60)), worlds.unnoted(), "seen in the world you are in")
        worlds.take(waiting(overworld to "cm\$2"), overworld)
        worlds.take(settled(overworld to "cm\$2"), overworld)
        assertEquals(mapOf(overworld to "cm\$2"), worlds.others, "picked for good")
    }

    @Test
    fun `an unsure map mod that still says the same world changes nothing`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0")))
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        worlds.take(waiting(overworld to "mw0,1,0"), overworld)
        assertFalse(worlds.isWaiting)
    }

    @Test
    fun `what was said of the server before a proxy moved you is not believed at once`() {
        fun old(id: String) = Reading(mapOf(overworld to id), settled = true, patience = 5, mayBeOld = true)
        val kept = kept()
        val worlds = Worlds("journeymap", kept, before = "a")
        worlds.take(old("a"), overworld)
        assertFalse(worlds.told)
        assertEquals(none, kept.main)
        worlds.take(old("b"), overworld)
        assertEquals(mapOf(overworld to "b"), kept.main)
        val same = Worlds("journeymap", kept(), before = "a")
        repeat(6) { same.take(old("a"), overworld) }
        assertTrue(same.told, "it is the same one after all")
    }

    @Test
    fun `a world with settings of its own is not the main one, though it is seen first`() {
        val kept = kept()
        val worlds = Worlds("xaero", kept, settings("xaero mw7,1,0"))
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(none, kept.main)
        assertEquals(mapOf(overworld to "mw7,1,0"), worlds.others)
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        assertEquals(mapOf(overworld to "mw0,1,0"), kept.main)
        assertEquals(none, worlds.others)
    }

    @Test
    fun `a world known from the settings alone has its own BlueMap, and its own notes`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "a")), settings("xaero b"))
        worlds.take(settled(nether to "b"), nether)
        assertEquals(mapOf(nether to "xaero b"), worlds.forBlueMap)
        assertTrue(worlds.isNotesOf(nether, "b"))
        assertFalse(worlds.isNotesOf(nether, "a"), "though the main one's is not known")
    }

    @Test
    fun `undo knows whose a dimension is that you were not in since you joined`() {
        fun joined(id: String) = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0", nether to "mw0,1,0"), setOf(overworld to "mw7,1,0", nether to "mw7,1,0", overworld to "mw8,1,0")))
            .also { it.take(settled(overworld to id), overworld) }
        assertTrue(joined("mw0,1,0").isNotesOf(nether, "mw0,1,0"))
        assertFalse(joined("mw0,1,0").isNotesOf(nether, "mw7,1,0"))
        assertTrue(joined("mw7,1,0").isNotesOf(nether, "mw7,1,0"))
        assertFalse(joined("mw7,1,0").isNotesOf(nether, "mw0,1,0"))
        assertFalse(joined("mw8,1,0").isNotesOf(nether, "mw0,1,0"), "its own Nether was never seen")
    }

    @Test
    fun `a portal does not make the other dimensions unknown`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "cm\$1", nether to "cm\$5"), setOf(overworld to "cm\$2")))
        worlds.take(settled(overworld to "cm\$2"), overworld)
        worlds.moved()
        worlds.take(settled(nether to "cm\$5"), nether)
        assertEquals(mapOf(overworld to "cm\$2"), worlds.others)
    }

    @Test
    fun `the main world under a new name keeps its place in the far terrain mods, once you say so`() {
        val kept = kept(mapOf(overworld to "mw0,1,0"))
        fun after(known: Worlds.Known?) = Worlds("xaero", kept, known).also {
            it.take(settled(overworld to "mw0,1,0"), overworld)
            it.claim("bobby", overworld, "a")
            it.take(settled(overworld to "mw7,1,0"), overworld)
            it.claim("bobby", overworld, "a")
        }
        assertFalse(after(null).mayFill("bobby", overworld, "a"))
        assertTrue(after(null).isShared("bobby", overworld, "a"))
        assertTrue(after(settings(same = setOf("xaero mw7,1,0"))).mayFill("bobby", overworld, "a"))
        assertFalse(after(settings(same = setOf("xaero mw7,1,0"))).isShared("bobby", overworld, "a"))
    }

    @Test
    fun `a world you said is the main one keeps a store of its own, should you change your mind`() {
        val kept = kept(mapOf(overworld to "mw0,1,0"))
        fun there(known: Worlds.Known?) = Worlds("xaero", kept, known).also { it.take(settled(overworld to "mw7,1,0"), overworld) }
        val same = there(settings(same = setOf("xaero mw7,1,0")))
        same.claim("bobby", overworld, "its own")
        assertTrue(same.mayFill("bobby", overworld, "its own"))
        assertEquals("mw7,1,0", kept.stored["bobby $overworld its own"])
    }

    @Test
    fun `one world that can't be begun leaves the copies of the one before it alone`(@TempDir folder: Path) {
        ServerRecords(folder).run {
            visits.note(overworld, 1, 2, 50)
            save()
            close()
        }
        val saved = object : Worlds.Saved {
            override val mains = mapOf(overworld to "a", nether to "a")
            override val begun = emptySet<Pair<String, String>>()
            override fun main(dimension: String, id: String) {}
            override fun begin(dimension: String, id: String) = dimension == overworld
        }
        val worlds = Worlds("journeymap", saved)
        worlds.take(settled(overworld to "b", nether to "b"), overworld)
        assertFalse(worlds.begin(ServerRecords(folder, worlds.forRecords)) { it == nether })
        assertEquals(50, ServerRecords(folder, mapOf(overworld to "journeymap b")).visits.lastSeen(overworld, 1, 2))
    }

    @Test
    fun `what could not be written down is tried again`(@TempDir folder: Path) {
        val file = folder.resolve("worlds.properties")
        Files.createDirectories(file)
        val worlds = Worlds.open(file, "xaero")
        // It can't be read either, so no world is told apart at all.
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(none, worlds.others)
        Files.delete(file)
        val later = Worlds.open(file, "xaero")
        Files.createDirectories(file)
        Files.writeString(file.resolve("in the way"), "")
        later.take(settled(overworld to "mw0,1,0"), overworld)
        Files.delete(file.resolve("in the way"))
        Files.delete(file)
        later.claim("bobby", overworld, "a")
        val read = Worlds.open(file, "xaero")
        read.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(mapOf(overworld to "mw7,1,0"), read.others, "the first one stays the main one")
    }

    @Test
    fun `where you pick the world, nothing is written until you have, on the first visit too`() {
        val worlds = Worlds("xaero", kept())
        worlds.take(waiting(overworld to "mw\$default", byHand = true), overworld)
        assertTrue(worlds.isWaiting)
        assertFalse(worlds.saw(overworld, 1, 2, 60))
        worlds.take(Reading(mapOf(overworld to "cm\$1"), settled = true, patience = 100, byHand = true), overworld)
        assertFalse(worlds.isWaiting)
        assertEquals(setOf(listOf(overworld, 1, 2, 60)), worlds.unnoted())
        assertEquals(none, worlds.others, "the one you picked is the main one, not the one shown before")
    }

    @Test
    fun `with main worlds that can't be read nothing is told apart, and none is chosen`() {
        val kept = kept(mains = null)
        val worlds = Worlds("xaero", kept)
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertTrue(worlds.settled)
        assertEquals(none, worlds.forRecords)
        assertEquals(none, kept.main)
        assertTrue(worlds.saw(overworld, 1, 2, 60))
    }

    @Test
    fun `on a server with one world nothing waits, and chunks are noted as they come`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0")))
        assertFalse(worlds.isWaiting)
        assertTrue(worlds.saw(overworld, 1, 2, 60))
        assertEquals(emptySet<Any>(), worlds.unnoted())
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        assertFalse(worlds.rightNotes())
        assertEquals(emptySet<Any>(), worlds.unsure(), "it is the main one, where they are noted already")
        assertTrue(worlds.saw(overworld, 3, 4, 61))
        assertEquals(emptySet<Any>(), worlds.unsure())
    }

    @Test
    fun `it turns out to be another world for the first time, and what came before is noted there too`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0")))
        assertTrue(worlds.saw(overworld, -1, 2, 60))
        assertTrue(worlds.saw(overworld, 5, -6, 60))
        assertTrue(worlds.saw(overworld, 5, -6, 61))
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(setOf(listOf(overworld, -1, 2, 60), listOf(overworld, 5, -6, 61)), worlds.unsure())
        assertEquals(emptySet<Any>(), worlds.unsure(), "once")
    }

    @Test
    fun `an answer after the wait was over still gets every chunk since`() {
        val worlds = Worlds("journeymap", kept(mapOf(overworld to "a1")))
        repeat(100) { worlds.take(waiting(), overworld) }
        assertTrue(worlds.settled)
        assertTrue(worlds.saw(overworld, 1, 1, 60))
        assertFalse(worlds.rightNotes())
        worlds.take(settled(overworld to "b2"), overworld)
        assertEquals(setOf(listOf(overworld, 1, 1, 60)), worlds.unsure())
    }

    @Test
    fun `on a server with several worlds chunks wait until it is known which one it is`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0"), setOf(overworld to "mw7,1,0")))
        assertTrue(worlds.isWaiting)
        assertFalse(worlds.saw(overworld, 1, 2, 60))
        worlds.take(waiting(), overworld)
        assertFalse(worlds.saw(nether, 3, 4, 61))
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        assertFalse(worlds.isWaiting)
        assertTrue(worlds.rightNotes())
        assertEquals(setOf(listOf(overworld, 1, 2, 60), listOf(nether, 3, 4, 61)), worlds.unnoted())
        assertFalse(worlds.rightNotes())
        assertEquals(emptySet<Any>(), worlds.unsure())

        // In another level it waits again.
        worlds.moved()
        assertFalse(worlds.saw(nether, 5, 6, 62))
        assertEquals(setOf(listOf(nether, 5, 6, 62)), worlds.unnoted(), "you left before it was known: they go to the last one")
    }

    @Test
    fun `the wait over with no answer, they are noted, and kept in case one comes`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0"), setOf(overworld to "mw7,1,0")))
        assertFalse(worlds.saw(overworld, 1, 2, 60))
        repeat(200) { worlds.take(null, overworld) }
        assertTrue(worlds.rightNotes())
        val chunk = setOf(listOf<Any>(overworld, 1, 2, 60))
        assertEquals(chunk, worlds.unnoted())
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(chunk, worlds.unsure())
    }

    @Test
    fun `a world that was there before starts with a copy, a new one with nothing`(@TempDir folder: Path) {
        ServerRecords(folder).run { visits.note(overworld, 1, 2, 50); save(); close() }
        for ((isNew, expected) in listOf(false to 50, true to 0)) {
            val kept = kept(mapOf(overworld to "mw0,1,0"))
            val worlds = Worlds("xaero", kept)
            val id = "mw7,1,$isNew"
            worlds.take(settled(overworld to id), overworld)
            val records = ServerRecords(folder, worlds.forRecords)
            assertTrue(worlds.begin(records) { isNew })
            assertEquals(expected, records.visits.lastSeen(overworld, 1, 2))
            assertEquals(listOf(overworld to id), kept.began)
            // Only the first time.
            assertTrue(worlds.begin(records) { error("asked again") })
        }
    }

    @Test
    fun `a world whose notes can't be begun counts as the main one for now`(@TempDir folder: Path) {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0"), works = false))
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertFalse(worlds.begin(ServerRecords(folder, worlds.forRecords)) { false })
        assertEquals(none, worlds.forRecords)
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(none, worlds.forRecords, "not tried over and over")
    }

    @Test
    fun `only a world with an empty map starts without the main world's notes`(@TempDir folder: Path) {
        assertFalse(Worlds.isNew(null))
        assertTrue(Worlds.isNew(folder.resolve("none")))
        assertTrue(Worlds.isNew(folder))
        Files.writeString(Files.createDirectories(folder.resolve("caves").resolve("3")).resolve("0_0.zip"), "")
        assertFalse(Worlds.isNew(folder), "a cave layer has land")
    }

    @Test
    fun `where a far terrain mod mixes worlds, only the main one's land goes in`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0")))
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        worlds.claim("bobby", overworld, "all")
        assertFalse(worlds.isShared("bobby", overworld, "all"))
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        worlds.claim("bobby", overworld, "all")
        assertTrue(worlds.isShared("bobby", overworld, "all"))
        assertFalse(worlds.mayFill("bobby", overworld, "all"))
        assertFalse(worlds.mayFill("bobby", overworld, null), "it can't be told where it goes")
        assertTrue(worlds.mayFill("bobby", overworld, "its own", apart = false), "the main world's is known, and is another one")
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        assertTrue(worlds.mayFill("bobby", overworld, "all"))
        assertTrue(worlds.mayFill("bobby", overworld, null))
    }

    @Test
    fun `where nobody's land is known to be, it depends on whether the mods can tell worlds apart`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0")))
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertTrue(worlds.mayFill("bobby", overworld, "a", apart = true))
        assertFalse(worlds.mayFill("bobby", overworld, "a", apart = false), "it may well be the main world's")
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        worlds.claim("voxy", overworld, "main")
        worlds.claim("bobby", nether, "main")
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertFalse(worlds.mayFill("bobby", overworld, "a", apart = false), "that was another mod, and another dimension")
    }

    @Test
    fun `two other worlds with one seed don't mix, and the main world gets its own back`(@TempDir folder: Path) {
        val file = folder.resolve("worlds.properties")
        val worlds = Worlds.open(file, "xaero")
        fun into(id: String) = worlds.take(settled(overworld to id), overworld)
        into("mw0,1,0")
        worlds.claim("voxy", overworld, "1")
        into("mw7,1,0")
        worlds.claim("voxy", overworld, "2")
        into("mw8,1,0")
        worlds.claim("voxy", overworld, "2")
        assertFalse(worlds.mayFill("voxy", overworld, "2"))
        val later = Worlds.open(file, "xaero")
        later.take(settled(overworld to "mw7,1,0"), overworld)
        assertTrue(later.mayFill("voxy", overworld, "2"))
        assertTrue(later.isShared("voxy", overworld, "2"))
        assertFalse(later.isShared("voxy", overworld, "1"))
        assertFalse(later.mayFill("voxy", overworld, "1"))
        later.take(settled(overworld to "mw0,1,0"), overworld)
        later.claim("voxy", overworld, "2")
        later.take(settled(overworld to "mw7,1,0"), overworld)
        assertFalse(later.mayFill("voxy", overworld, "2"))
    }

    @Test
    fun `nothing is put down as a world's before the map mod has said which it is`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0")))
        worlds.claim("bobby", overworld, "a")
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertTrue(worlds.mayFill("bobby", overworld, "a", apart = true), "it was not taken for the main world's")
    }

    @Test
    fun `the worlds are known the next time, and each map mod has its own`(@TempDir folder: Path) {
        val file = folder.resolve("server").resolve("worlds.properties")
        Worlds.open(file, "xaero").take(settled(overworld to "mw\$default"), overworld)
        Worlds.open(file, "journeymap").take(settled(overworld to "a1"), overworld)
        val xaero = Worlds.open(file, "xaero")
        xaero.take(settled(overworld to "cm\$my world"), overworld)
        assertEquals(mapOf(overworld to "xaero cm\$my world"), xaero.forRecords)
        assertTrue(xaero.begin(ServerRecords(folder, xaero.forRecords)) { true })
        assertTrue(Worlds.open(file, "xaero").several)
        assertTrue(Worlds.open(file, "xaero").begin(ServerRecords(folder, xaero.forRecords)) { error("begun already") })
        val journeyMap = Worlds.open(file, "journeymap")
        assertFalse(journeyMap.several)
        journeyMap.take(settled(overworld to "a1"), overworld)
        assertEquals(none, journeyMap.others)

        Files.write(file, "main xaero minecraft\\:overworld=\\u12".toByteArray())
        val broken = Worlds.open(file, "xaero")
        broken.take(settled(overworld to "mw7,1,0"), overworld)
        assertEquals(none, broken.others)
        assertTrue("\\u12" in Files.readString(file), "left as it is")
    }

    @Test
    fun `a copy goes back only into the map of the world whose notes are in use`() {
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0"), setOf(overworld to "mw7,1,0")))
        fun ofMap(vararg path: String) = worlds.isNotesOf(overworld, Worlds.xaeroIdOf(Path.of("world-map", "server", "null", *path)))
        assertTrue(ofMap("mw0,1,0") && ofMap("mw0,1,0", "caves", "3"))
        assertFalse(ofMap("mw7,1,0") || ofMap("mw7,1,0", "caves", "3"))
        worlds.take(settled(overworld to "mw7,1,0"), overworld)
        assertFalse(ofMap("mw0,1,0") || ofMap("mw0,1,0", "caves", "3"))
        assertTrue(ofMap("mw7,1,0") && ofMap("mw7,1,0", "caves", "3"))
        assertFalse(worlds.isNotesOf(nether, "mw9,1,9"), "nobody knows whose that is, and it is not this world's")
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        assertTrue(worlds.isNotesOf(nether, "mw9,1,9"), "you were never in that dimension: as before worlds were told apart")
    }

    @Test
    fun `where a world's dimensions have one id, the Overworld says which has the server's BlueMap`() {
        // Your first Nether since the update was the other world's.
        val worlds = Worlds("xaero", kept(mapOf(overworld to "mw0,1,0", nether to "mw7,1,0"), setOf(overworld to "mw7,1,0")))
        worlds.take(settled(overworld to "mw7,1,0", nether to "mw7,1,0"), nether)
        assertEquals(mapOf(overworld to "xaero mw7,1,0", nether to "xaero mw7,1,0"), worlds.forBlueMap)
        worlds.take(settled(overworld to "mw0,1,0", nether to "mw0,1,0"), nether)
        assertEquals(none, worlds.forBlueMap, "it is another one than the first there, but the main world all the same")
        assertEquals(setOf(nether), worlds.others.keys)
    }

    @Test
    fun `a dimension of another world you were never in does not get the main world's BlueMap`() {
        val worlds = Worlds("journeymap", kept(mapOf(overworld to "a")))
        worlds.take(settled(overworld to "b", nether to "b"), overworld)
        assertEquals(mapOf(overworld to "journeymap b", nether to "journeymap b"), worlds.forBlueMap)
    }

    @Test
    fun `one world has the server's BlueMap, whatever its dimensions are called`() {
        val worlds = Worlds("xaero", kept())
        worlds.take(settled(overworld to "mw0,1,0", nether to "cm\$1"), overworld)
        worlds.take(settled(overworld to "mw0,1,0", nether to "cm\$1"), nether)
        assertEquals(none, worlds.forBlueMap)
    }
}
