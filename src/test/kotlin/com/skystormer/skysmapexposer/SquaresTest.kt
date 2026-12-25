package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapSquarePictures
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

class SquaresTest {
    @Test
    fun `the nearest few are the first of all of them, in the same order`() {
        val random = Random(7)
        repeat(400) {
            val span = if (random.nextBoolean()) 512 else 1024
            val x = random.nextDouble(-60_000.0, 60_000.0)
            val z = random.nextDouble(-60_000.0, 60_000.0)
            // Also long and narrow, where the circle round the middle runs past the edges.
            val squares = Squares(x, z, x + random.nextDouble(1.0, 40_000.0), z + random.nextDouble(1.0, if (it % 3 == 0) 1_500.0 else 40_000.0), span)
            val limit = random.nextInt(1, 1_500)
            assertEquals(squares.nearestFirst().take(limit), squares.nearestFirst(limit), "$squares, $limit")
        }
    }

    @Test
    @Timeout(10)
    fun `a view of a billion squares is not listed`() {
        val near = Squares(-10_000_000.0, -10_000_000.0, 10_000_000.0, 10_000_000.0, 512).nearestFirst(9_216)
        assertEquals(9_216, near.toHashSet().size)
    }

    @Test
    fun `biome pictures stay up until sharper or coarser ones are over them`() {
        val pictures = JourneyMapSquarePictures("test", "test", 1)
        val sharp = JourneyMapSquarePictures.Square("minecraft:overworld", 0, 0, null, 1, 512)
        assertFalse(pictures.goesAtOnce(sharp, sharp.copy(x = 3, side = 256)), "past 16 regions on screen")
        assertFalse(pictures.goesAtOnce(sharp, sharp.copy(group = 2, side = 256)), "another zoom")
        assertTrue(pictures.goesAtOnce(sharp, sharp.copy(x = 3)), "moved off the screen")
        assertTrue(pictures.goesAtOnce(sharp, sharp.copy(dimension = "minecraft:the_nether", side = 256)))
    }
}
