package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Biome guesses kept until BlueMap changes under them, and found for a whole map from its tiles ([OverlayBiomes]). */
class OverlayGuessesTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 100 * day

    @Test
    fun `a guess stays however old while its tiles are unchanged`() {
        val from = mapOf("0_0" to "aaa", "1_0" to "")
        assertFalse(OverlayBiomes.isStale(from, now - 60 * day, now) { x, _ -> if (x == 0) "aaa" else "" })
    }

    @Test
    fun `a guess is made again once a tile under it changed, or gained a picture`() {
        val from = mapOf("0_0" to "aaa", "1_0" to "")
        assertTrue(OverlayBiomes.isStale(from, now - 60_000, now) { x, _ -> if (x == 0) "bbb" else "" })
        assertTrue(OverlayBiomes.isStale(from, now - 60_000, now) { x, _ -> if (x == 0) "aaa" else "ccc" })
    }

    @Test
    fun `a tile the cache does not hold says nothing`() {
        assertFalse(OverlayBiomes.isStale(mapOf("0_0" to "aaa"), now - 60 * day, now) { _, _ -> null })
    }

    @Test
    fun `no guess yet is always wanted, and old guesses with no note of their tiles after a week`() {
        assertTrue(OverlayBiomes.isStale(null, 0L, now) { _, _ -> null })
        assertFalse(OverlayBiomes.isStale(null, now - 6 * day, now) { _, _ -> null })
        assertTrue(OverlayBiomes.isStale(null, now - 8 * day, now) { _, _ -> null })
    }

    @Test
    fun `regions and tiles over each other, both ways`() {
        // 500-block tiles against 512-block regions.
        assertEquals(listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1), OverlayBiomes.tilesOver(0, 0, 500))
        assertEquals(listOf(-2 to -2, -2 to -1, -1 to -2, -1 to -1), OverlayBiomes.tilesOver(-1, -1, 500))
        assertEquals(listOf(0 to 0), OverlayBiomes.regionsUnder(0, 0, 500))
        assertEquals(listOf(0 to 0, 1 to 0), OverlayBiomes.regionsUnder(1, 0, 500))
        assertEquals(listOf(-1 to -1), OverlayBiomes.regionsUnder(-1, -1, 500))
        // Every region a tile lies over lists that tile back.
        for (tx in -3..3) for (tz in -3..3) for ((rx, rz) in OverlayBiomes.regionsUnder(tx, tz, 500)) {
            assertTrue((tx to tz) in OverlayBiomes.tilesOver(rx, rz, 500))
        }
    }
}
