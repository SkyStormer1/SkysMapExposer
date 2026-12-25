package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.journeymap.JourneyMapLetGo
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JourneyMapLetGoTest {
    private val letGo = JourneyMapLetGo<String>()
    private val wait = JourneyMapLetGo.SAVED_WITHIN_MS

    @Test
    fun `a region JourneyMap never held is as it is in the file, one it holds is not`() {
        letGo.look(setOf("0,0"))
        assertTrue(letGo.isSaved("1,0"))
        assertFalse(letGo.isSaved("0,0"))
    }

    @Test
    fun `one it let go of is not saved before its cache was tidied, however long that takes`() {
        letGo.look(setOf("0,0"))
        letGo.look(emptySet())
        assertFalse(letGo.isSaved("0,0"))
        letGo.tidied(1_000_000)
        assertFalse(letGo.isSaved("0,0"))
        letGo.tidied(1_000_000 + wait)
        assertFalse(letGo.isSaved("0,0"))
        letGo.tidied(1_000_001 + wait)
        assertTrue(letGo.isSaved("0,0"))
    }

    @Test
    fun `held again it has to be saved again`() {
        letGo.look(setOf("0,0"))
        letGo.look(emptySet())
        letGo.tidied(1_000)
        letGo.look(setOf("0,0"))
        letGo.tidied(9_000)
        assertFalse(letGo.isSaved("0,0"))
        letGo.look(emptySet())
        assertFalse(letGo.isSaved("0,0"))
    }

    @Test
    fun `a clock put back does not hold a region up`() {
        letGo.look(setOf("0,0"))
        letGo.look(emptySet())
        letGo.tidied(100_000)
        letGo.tidied(50_000)
        assertTrue(letGo.isSaved("0,0"))
    }
}
