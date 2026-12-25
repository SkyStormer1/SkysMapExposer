package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.Worlds.Reading
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Which of a server's worlds you are in ([Worlds]). */
class WorldsTest {

    private val overworld = "minecraft:overworld"
    private val nether = "minecraft:the_nether"
    private val kept = HashMap<String, String>()

    private fun worlds(mains: Map<String, String>? = emptyMap()) = Worlds(mains) { dimension, id -> kept[dimension] = id }
    private fun settled(vararg ids: Pair<String, String>) = Reading(mapOf(*ids), settled = true, patience = 600)
    private fun waiting(vararg ids: Pair<String, String>, byHand: Boolean = false) = Reading(mapOf(*ids), settled = false, patience = 100, byHand = byHand)

    @Test
    fun `the first world is the main one, whatever it is called`() {
        for (id in listOf("mw\$default", "mw0,1,0", "cm\$1")) {
            val worlds = worlds()
            assertFalse(worlds.take(settled(overworld to id, nether to "mw5,1,5"), overworld))
            assertTrue(worlds.settled)
            assertEquals(emptyMap<String, String>(), worlds.others)
            assertEquals(mapOf(overworld to id), kept, "only of the dimension you are in")
        }
    }

    @Test
    fun `another world is told from the main one, and back`() {
        val worlds = worlds(mapOf(overworld to "mw0,1,0"))
        assertTrue(worlds.take(settled(overworld to "mw7,1,0"), overworld))
        assertEquals(mapOf(overworld to "mw7,1,0"), worlds.others)
        assertFalse(worlds.take(settled(overworld to "mw7,1,0"), overworld), "said once")
        assertTrue(worlds.take(settled(overworld to "mw0,1,0"), overworld))
        assertEquals(emptyMap<String, String>(), worlds.others)
        assertEquals(emptyMap<String, String>(), kept, "the main one stays the main one")
    }

    @Test
    fun `an id that comes late is not another world`() {
        val worlds = worlds()
        repeat(99) { worlds.take(waiting(), overworld) }
        assertFalse(worlds.settled)
        worlds.take(waiting(), overworld)
        assertTrue(worlds.settled, "most servers never send one")
        assertEquals(emptyMap<String, String>(), kept)
        assertFalse(worlds.take(settled(overworld to "a1"), overworld))
        assertEquals(mapOf(overworld to "a1"), kept)
        assertEquals(emptyMap<String, String>(), worlds.others)
    }

    @Test
    fun `what is said before it has settled may be the last world's`() {
        val worlds = worlds(mapOf(overworld to "mw0,1,0"))
        worlds.take(settled(overworld to "mw0,1,0"), overworld)
        worlds.moved()
        assertFalse(worlds.settled)
        assertFalse(worlds.take(waiting(overworld to "mw7,1,0"), overworld))
        assertFalse(worlds.settled)
        assertEquals(emptyMap<String, String>(), worlds.others)
    }

    @Test
    fun `a world picked by hand is waited for, and a map mod with nothing to say is not for ever`() {
        val byHand = worlds()
        repeat(5_000) { byHand.take(waiting(byHand = true), overworld) }
        assertFalse(byHand.settled)
        val silent = worlds()
        repeat(200) { silent.take(null, overworld) }
        assertTrue(silent.settled)
    }

    @Test
    fun `with main worlds that can't be read nothing is told apart, and none is chosen`() {
        val worlds = worlds(null)
        assertFalse(worlds.take(settled(overworld to "mw7,1,0"), overworld))
        assertTrue(worlds.settled)
        assertEquals(emptyMap<String, String>(), worlds.others)
        assertEquals(emptyMap<String, String>(), kept)
    }

    @Test
    fun `the main world is known the next time, and each map mod has its own`(@TempDir folder: Path) {
        val file = folder.resolve("server").resolve("worlds.properties")
        Worlds.open(file, "xaero").take(settled(overworld to "mw\$default"), overworld)
        Worlds.open(file, "journeymap").take(settled(overworld to "a1"), overworld)
        val xaero = Worlds.open(file, "xaero")
        assertTrue(xaero.take(settled(overworld to "a1"), overworld), "JourneyMap's id says nothing of Xaero's")
        assertFalse(Worlds.open(file, "journeymap").take(settled(overworld to "a1"), overworld))

        Files.write(file, "xaero minecraft\\:overworld=\\u12".toByteArray())
        val broken = Worlds.open(file, "xaero")
        assertFalse(broken.take(settled(overworld to "mw7,1,0"), overworld))
        assertTrue("\\u12" in Files.readString(file), "left as it is")
    }
}
