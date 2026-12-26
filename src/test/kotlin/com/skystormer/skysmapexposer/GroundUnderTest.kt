package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapGroundUnder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapGroundUnder.Top
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The ground JourneyMap's topo map finds under a downloaded chunk's trees and plants ([JourneyMapGroundUnder]). */
class GroundUnderTest {

    @Test
    fun `under a tree is the nearest open ground`() {
        val tops = Array(256) { Top.TREE }
        val height = ShortArray(256) { 75 }
        tops[0] = Top.GROUND
        height[0] = 66
        tops[255] = Top.PLANT
        height[255] = 71
        val under = JourneyMapGroundUnder.heights(tops, height)
        assertEquals(JourneyMapGroundUnder.NONE, under[0], "ground needs nothing under it")
        assertEquals(66, under[1])
        assertEquals(70, under[254], "a plant stands a block above its ground")
        assertEquals(70, under[255])
    }

    @Test
    fun `a tall plant stands as far above its ground as BlueMap has it, for the trees beside it too`() {
        val tops = Array(256) { Top.TREE }
        tops[0] = Top.PLANT
        val under = JourneyMapGroundUnder.heights(tops, ShortArray(256) { if (it == 0) 70 else 80 }) { if (it == 0) 4 else 1 }
        assertEquals(setOf(66), under.toSet())
    }

    @Test
    fun `with no open ground it is a trunk under the lowest treetop`() {
        val height = ShortArray(256) { if (it == 7) 72 else 80 }
        val under = JourneyMapGroundUnder.heights(Array(256) { Top.TREE }, height)
        assertEquals(setOf(67), under.toSet())
    }

    @Test
    fun `never at or above the top itself`() {
        val tops = Array(256) { Top.GROUND }
        val height = ShortArray(256) { 90 }
        tops[17] = Top.TREE
        height[17] = 70
        assertEquals(69, JourneyMapGroundUnder.heights(tops, height)[17])
    }

    @Test
    fun `the nearest column is by distance across the chunk, not by its place in the list`() {
        // Column 17 is x 1, z 1: beside 1 (x 0, z 1), but far from 15 (x 0, z 15).
        assertEquals(1, JourneyMapGroundUnder.nearest(listOf(15, 1, 200), 17))
        assertEquals(null, JourneyMapGroundUnder.nearest(emptyList(), 17))
    }

    @Test
    fun `columns with nothing known stay so`() =
        assertEquals(setOf(JourneyMapGroundUnder.NONE), JourneyMapGroundUnder.heights(Array(256) { Top.NONE }, ShortArray(256)).toSet())
}
