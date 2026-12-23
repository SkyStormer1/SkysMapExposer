package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapGuessMap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Guesses on JourneyMap's biome map only where it has nothing ([JourneyMapGuessMap]), and how long biomes stay guesses ([DownloadedGuesses]). */
class GuessesOnMapTest {

    private val opaque = 0xFF shl 24

    @Test
    fun `guesses show only where the map has nothing`() {
        // JourneyMap has drawn the region's north-west chunk.
        val drawn = JourneyMapGuessMap.blocksOf { x, z -> if (x < 16 && z < 16) opaque else 0 }
        assertEquals(256, drawn.cardinality())
        val covered = mapOf(packXZ(0, 0) to drawn)
        assertFalse(JourneyMapGuessMap.isGap(covered, 0, 0))
        assertFalse(JourneyMapGuessMap.isGap(covered, 15, 15))
        assertTrue(JourneyMapGuessMap.isGap(covered, 16, 0))
        assertTrue(JourneyMapGuessMap.isGap(covered, 511, 511))
    }

    @Test
    fun `west and north of the middle too`() {
        val drawn = JourneyMapGuessMap.blocksOf { x, z -> if (x >= 496 && z >= 496) opaque else 0 }
        val covered = mapOf(packXZ(-1, -1) to drawn)
        assertFalse(JourneyMapGuessMap.isGap(covered, -1, -1))
        assertFalse(JourneyMapGuessMap.isGap(covered, -16, -16))
        assertTrue(JourneyMapGuessMap.isGap(covered, -17, -1))
    }

    @Test
    fun `land that ends partway through a chunk is filled up to its last block`() {
        val covered = mapOf(packXZ(0, 0) to JourneyMapGuessMap.blocksOf { x, _ -> if (x <= 160) opaque else 0 })
        assertFalse(JourneyMapGuessMap.isGap(covered, 160, 7))
        assertTrue(JourneyMapGuessMap.isGap(covered, 161, 7))
    }

    @Test
    fun `a region not looked at yet shows no guesses`() = assertFalse(JourneyMapGuessMap.isGap(emptyMap(), 0, 0))

    @Test
    fun `biomes a download or a file wrote wait until the chunk is loaded after it`() {
        assertFalse(DownloadedGuesses.unconfirmed(written = 0, seen = 0), "never written")
        assertTrue(DownloadedGuesses.unconfirmed(written = 100, seen = 0), "never seen")
        assertTrue(DownloadedGuesses.unconfirmed(written = 100, seen = 90), "seen only before")
        assertFalse(DownloadedGuesses.unconfirmed(written = 100, seen = 101), "seen since")
    }
}
