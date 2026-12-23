package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Commands
import com.skystormer.skysmapexposer.serverdata.DiskSpace
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.Sources
import com.skystormer.skysmapexposer.serverdata.Sources.From
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The settings' lines about where everything comes from, and about the disk. */
class SourceLinesTest {

    private fun lines(now: Sources.Now) = SourceLines.text(now).split("\n")

    @Test
    fun `it says where everything comes from, and why it is not the server`() {
        val all = Sources.Now(From.SERVER, From.SERVER, From.SERVER, From.SERVER, null)
        assertEquals(listOf("Far terrain: The server", "Map: The server", "Biomes: The server", "Players: The server"), lines(all))
        val off = Sources.Now(From.BLUEMAP, From.BLUEMAP, From.NONE, From.BLUEMAP, "skysmapexposer.serverdata.off", "skysmapexposer.source.you_said_no")
        assertEquals("Why not the server? Switched off.", lines(off).last())
        assertEquals(5, lines(off).size, "one reason is enough")
        val noMap = Sources.Now(From.SERVER, From.BLUEMAP, From.BLUEMAP, From.BLUEMAP, null, "skysmapexposer.source.server_says_no")
        assertEquals("Why is the server not used for your map? It does not want its land on maps.", lines(noMap).last())
        val noPlayers = Sources.Now(From.SERVER, From.SERVER, From.SERVER, From.BLUEMAP, null, noPlayers = true)
        assertEquals("The server doesn't send players, so they come from BlueMap.", lines(noPlayers).last())
        val both = Sources.Now(From.SERVER, From.BLUEMAP, From.BLUEMAP, From.BLUEMAP, null, "skysmapexposer.source.server_says_no", noPlayers = true)
        assertEquals(6, lines(both).size, "the map and the players each have their own reason")
        val asked = Sources.Now(From.SERVER, From.SERVER, From.SERVER, From.BLUEMAP, null)
        assertEquals(4, lines(asked).size, "it may still answer")
        assertEquals(listOf("Not on a server."), lines(Sources.now))
    }

    @Test
    fun `drawing the line many times a frame builds it at most once per 50 ms`() {
        val now = Sources.Now(From.BOTH, From.BOTH, From.BOTH, From.BOTH, null)
        var clock = 0L
        var built = 0
        val cached = CachedText({ built++; SourceLines.text(now) }, clock = { clock })
        // Ten seconds at 100 frames a second, each frame asking twenty times.
        repeat(1000) {
            repeat(20) { cached.get() }
            clock += 10_000_000L
        }
        assertEquals(200, built)
    }

    @Test
    fun `the disk warning names what is saved to, and nothing where nothing is`() {
        assertTrue("saved to Xaero's World Map, which" in ServerData.diskWarning("2 GB", listOf("Xaero's World Map")))
        assertEquals("Your disk is getting full: 2 GB left.", ServerData.diskWarning("2 GB", emptyList()))
    }

    @Test
    fun `switching live sync on for Voxy says which mods it is on for`() {
        assertEquals("Far terrain live sync is now on for Bobby and Voxy (radius: 500 blocks).", Commands.farSyncOn(listOf("Bobby", "Voxy"), 500))
        assertEquals("Voxy is not installed. Far terrain live sync is now on for Bobby (radius: Full BlueMap).", Commands.farSyncOn(listOf("Bobby"), 0))
        assertEquals("Voxy is not installed.", Commands.farSyncOn(emptyList(), 0))
    }

    @Test
    fun `asking for the disk on the settings screen gives no warning and uses none up`() {
        val gb = 1L shl 30
        val disk = DiskSpace()
        assertFalse(disk.low, "not known is not low")
        disk.note(3 * gb)
        assertTrue(disk.low)
        assertFalse(disk.full)
        assertTrue(disk.check(3 * gb), "the warning is still to come")
        disk.note(null)
        assertEquals(3 * gb, disk.free)
    }
}
