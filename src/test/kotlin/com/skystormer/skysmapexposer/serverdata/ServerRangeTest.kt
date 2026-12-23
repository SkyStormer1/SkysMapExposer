package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.BitSet

class ServerRangeTest {
    private val world = Config.OVERWORLD
    private val nether = "minecraft:the_nether"
    private fun range(distance: Int = 20, x: Int = 100, z: Int = -50, mods: Set<String> = setOf("Voxy")) = ServerRange.of(null, world, x, z, distance, mods)

    @Test
    fun `BlueMap starts a few chunks before the server's land ends`() {
        val range = range()!!
        assertEquals(20 - ServerRange.OVERLAP, range.reach)
        assertTrue(range.covers("Voxy", world, 116, -34))
        assertFalse(range.covers("Voxy", world, 117, -50))
        assertFalse(range.covers("Voxy", world, 100, -67))
        assertFalse(range.covers("Bobby", world, 100, -50), "a mod the server's land does not go into")
        assertFalse(range.covers("Voxy", nether, 100, -50))
        assertFalse(range.covers("Voxy", world, Int.MIN_VALUE, Int.MAX_VALUE))
    }

    @Test
    fun `whole tiles are in it, partly, or not at all`() {
        val range = range(x = 0, z = 0)!!
        assertTrue(range.coversAll("Voxy", world, -16, -16, 16, 16))
        assertFalse(range.coversAll("Voxy", world, -16, -16, 17, 16))
        assertTrue(range.coversSome("Voxy", world, 16, -40, 40, 40))
        assertTrue(range.coversSome("Voxy", world, -100, -100, 100, 100), "a tile bigger than the range")
        assertFalse(range.coversSome("Voxy", world, 17, 0, 40, 0))
    }

    @Test
    fun `there is none if the server sends too little, or to no mod`() {
        assertNull(range(distance = 0))
        assertNull(range(distance = ServerRange.OVERLAP - 1))
        assertEquals(0, range(distance = ServerRange.OVERLAP)!!.reach)
        assertNull(range(mods = emptySet()))
    }

    @Test
    fun `it is the same one until something changes, and walking on is not stopping`() {
        val first = range()!!
        assertSame(first, ServerRange.of(first, world, 100, -50, 20, setOf("Voxy")))
        val walked = ServerRange.of(first, world, 101, -50, 20, setOf("Voxy"))
        assertNotSame(first, walked)
        assertFalse(ServerRange.shrank(first, walked))
        assertFalse(ServerRange.shrank(null, first))
        assertFalse(ServerRange.shrank(first, range(mods = setOf("Voxy", "Bobby"))))
        assertFalse(ServerRange.shrank(first, ServerRange.of(null, nether, 0, 0, 10, setOf("Voxy"))), "another dimension is looked at afresh anyway")
        assertTrue(ServerRange.shrank(first, null))
        assertTrue(ServerRange.shrank(first, range(distance = 10)))
        assertTrue(ServerRange.shrank(first, range(mods = setOf("Bobby"))))
    }

    @Test
    fun `a server that no longer answers is noticed, and comes back`() {
        val quiet = Quiet()
        assertFalse(quiet.isQuiet(Long.MAX_VALUE), "it was not asked anything")
        quiet.asked(1000)
        quiet.asked(50_000)
        assertFalse(quiet.isQuiet(1000 + Quiet.QUIET_MS - 1))
        assertTrue(quiet.isQuiet(1000 + Quiet.QUIET_MS), "since the first question that got no answer")
        quiet.heard()
        assertFalse(quiet.isQuiet(90_000))
        quiet.asked(90_000)
        assertFalse(quiet.isQuiet(100_000))
    }

    @Test
    fun `BlueMap is only newer if it drew the old picture until well after the server's copy`() {
        val tenMinutes = 600_000L
        assertTrue(Rules.blueMapIsNewer(5000, 5_000_000 + tenMinutes))
        assertFalse(Rules.blueMapIsNewer(5000, 5_000_000 + tenMinutes - 1), "BlueMap can be behind")
        assertFalse(Rules.blueMapIsNewer(5000, 0), "never seen before")
        assertFalse(Rules.blueMapIsNewer(0, Long.MAX_VALUE), "no date")
        assertFalse(Rules.blueMapIsNewer(1, Long.MAX_VALUE), "may not have been taken in")
    }

    @Test
    fun `what is in use is told in one word`() {
        assertEquals(Sources.From.BOTH, Sources.from(server = true, blueMap = true))
        assertEquals(Sources.From.SERVER, Sources.from(server = true, blueMap = false))
        assertEquals(Sources.From.BLUEMAP, Sources.from(server = false, blueMap = true))
        assertEquals(Sources.From.NONE, Sources.from(server = false, blueMap = false))
    }

    @Test
    fun `joined patches keep which copies of the server's they may write over`() {
        fun patch(chunk: Int, server: Int?) = WorldMapLivePatch(
            null, world, 0, 0, BlueMapPicture.RegionPicture(0, 0), BitSet(), BitSet().apply { set(chunk) }, IntArray(1024),
            overServer = if (server == null) HashMap() else hashMapOf(chunk to server),
        )
        val patch = patch(1, 5000)
        patch.mergeFrom(patch(2, 6000))
        assertEquals(mapOf(1 to 5000, 2 to 6000), patch.overServer.toMap())
        patch.mergeFrom(patch(1, null))
        assertEquals(mapOf(2 to 6000), patch.overServer.toMap())
    }
}
