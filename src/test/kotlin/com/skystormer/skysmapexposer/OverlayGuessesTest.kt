package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Biome guesses made once, again only to fill in where BlueMap had nothing, and found for a whole map from its tiles ([OverlayBiomes]). */
class OverlayGuessesTest {

    private val made = 1_000_000L

    @Test
    fun `a guess stays however its tiles' pictures change`() {
        val from = mapOf("0_0" to "aaa", "1_0" to "")
        assertFalse(OverlayBiomes.isStale(from, made) { x, _ -> if (x == 0) "aaa" else "" })
        // Building changes BlueMap's picture, not the biomes under it.
        assertFalse(OverlayBiomes.isStale(from, made) { x, _ -> if (x == 0) "bbb" else "" })
    }

    @Test
    fun `a tile empty though BlueMap's index had it waits for a real picture`() {
        val from = mapOf("0_0" to "aaa", "1_0" to "missed")
        assertFalse(OverlayBiomes.isStale(from, made) { x, _ -> if (x == 0) "aaa" else null })
        assertTrue(OverlayBiomes.isStale(from, made) { x, _ -> if (x == 0) "aaa" else "ccc" })
    }

    @Test
    fun `a guess is made again once BlueMap has a picture where it had nothing`() {
        val from = mapOf("0_0" to "aaa", "1_0" to "")
        assertTrue(OverlayBiomes.isStale(from, made) { x, _ -> if (x == 0) "aaa" else "ccc" })
    }

    @Test
    fun `a tile the cache does not hold says nothing`() {
        assertFalse(OverlayBiomes.isStale(mapOf("0_0" to "aaa", "1_0" to ""), made) { _, _ -> null })
    }

    @Test
    fun `no guess yet is always wanted, and one with no note of its tiles is kept`() {
        assertTrue(OverlayBiomes.isStale(null, 0L) { _, _ -> null })
        assertFalse(OverlayBiomes.isStale(null, made) { _, _ -> "aaa" })
    }

    @Test
    fun `regions and tiles over each other, both ways`() {
        // 500-block tiles against 512-block regions.
        assertEquals(listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1), BlueMapPicture.tilesInRegion(0, 0, 500))
        assertEquals(listOf(-2 to -2, -2 to -1, -1 to -2, -1 to -1), BlueMapPicture.tilesInRegion(-1, -1, 500))
        assertEquals(listOf(0 to 0), BlueMapPicture.regionsInTile(0, 0, 500))
        assertEquals(listOf(0 to 0, 1 to 0), BlueMapPicture.regionsInTile(1, 0, 500))
        assertEquals(listOf(-1 to -1), BlueMapPicture.regionsInTile(-1, -1, 500))
        // Every region a tile lies over lists that tile back.
        for (tx in -3..3) for (tz in -3..3) for ((rx, rz) in BlueMapPicture.regionsInTile(tx, tz, 500)) {
            assertTrue((tx to tz) in BlueMapPicture.tilesInRegion(rx, rz, 500))
        }
    }

    @Test
    fun `only the tiles a guess had nothing from are noted, and only those make it again`() {
        // Land, from the picture guessed from or the cache's as the guess began: not noted.
        assertEquals(null, OverlayBiomes.noteFor(guessedFromPicture = true, cachedPicture = false, discovered = false))
        assertEquals(null, OverlayBiomes.noteFor(guessedFromPicture = false, cachedPicture = true, discovered = true))
        // Nothing: plainly empty, or missed where BlueMap's index has something.
        assertEquals("", OverlayBiomes.noteFor(guessedFromPicture = false, cachedPicture = false, discovered = false))
        assertEquals(OverlayBiomes.MISSED, OverlayBiomes.noteFor(guessedFromPicture = false, cachedPicture = false, discovered = true))
        // Notes with no land noted at all still say what they did: a picture in a hole makes the guess again.
        val from = mapOf("1_0" to "", "2_0" to OverlayBiomes.MISSED)
        assertFalse(OverlayBiomes.isStale(from, made) { _, _ -> null })
        assertTrue(OverlayBiomes.isStale(from, made) { x, _ -> if (x == 1) "aaa" else null })
        assertTrue(OverlayBiomes.isStale(from, made) { x, _ -> if (x == 2) "aaa" else null })
    }

    @Test
    fun `a picture arriving in a hole has the guesses made again, first arrival or not`() {
        val holes = setOf(packXZ(1, 0))
        assertTrue(OverlayBiomes.fillsHole(made, holes, packXZ(1, 0)))
        assertFalse(OverlayBiomes.fillsHole(made, holes, packXZ(0, 0)))
        // Not guessed yet: it will be anyway.
        assertFalse(OverlayBiomes.fillsHole(0L, holes, packXZ(1, 0)))
    }

    @Test
    fun `a tile whose biomes keep failing is given up on, and counted afresh`() {
        val tries = OverlayBiomes.Tries<String>(5)
        // Four failures in a row are tried again; the fifth is given up on.
        repeat(4) { assertTrue(tries.failed("a")) }
        assertFalse(tries.failed("a"))
        // Rendered again later: five tries again, not given up at once.
        repeat(4) { assertTrue(tries.failed("a")) }
        assertFalse(tries.failed("a"))
        // A success in between starts the count over; each tile counts on its own.
        repeat(4) { assertTrue(tries.failed("b")) }
        tries.succeeded("b")
        repeat(4) { assertTrue(tries.failed("b")) }
        assertTrue(tries.failed("c"))
        // Leaving the world forgets them all.
        tries.clear()
        repeat(4) { assertTrue(tries.failed("b")) }
    }
}
