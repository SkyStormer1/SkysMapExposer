package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.BiomeColours
import com.skystormer.skysmapexposer.biomes.BiomePicks
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The colour a biome is tinted in ([BiomeColours]), and picks that share one ([BiomePicks]). */
class BiomeColoursTest {

    private fun biome(name: String) = ResourceKey.create(Registries.BIOME, Identifier.parse("test:$name"))

    @AfterEach
    fun clear() = BiomePicks.clear()

    @Test
    fun `water stands for an ocean, fog for the nether and grass for the rest`() {
        val colours = BiomeColours(grass = 0x79C05A, water = 0x3F76E4, fog = 0x330808)
        assertEquals(0x79C05A, colours.standingFor(BiomeColours.Ground.LAND))
        assertEquals(0x3F76E4, colours.standingFor(BiomeColours.Ground.WATER))
        assertEquals(0x330808, colours.standingFor(BiomeColours.Ground.NETHER))
    }

    @Test
    fun `an opaque colour is given without its opacity`() {
        val opaque = 0x79C05A or (0xFF shl 24)
        assertEquals(0x79C05A, BiomeColours(opaque, opaque, opaque).standingFor(BiomeColours.Ground.LAND))
    }

    @Test
    fun `biomes tinted alike are still told apart, and one is taken away without the other`() {
        // More than there are colours for biomes the game does not know: the first and last share one.
        val biomes = (0..5).map { biome("b$it") }
        biomes.forEach(BiomePicks::toggle)
        assertEquals(BiomePicks.colourOf(biomes.first()), BiomePicks.colourOf(biomes.last()))
        val first = BiomePicks.numberOf(biomes.first())!!
        val last = BiomePicks.numberOf(biomes.last())!!
        assertNotEquals(first, last)
        BiomePicks.toggle(biomes.first())
        assertNull(BiomePicks.colourOfNumber(first))
        assertNotNull(BiomePicks.colourOfNumber(last))
        // Picked again, it is the same one still.
        BiomePicks.toggle(biomes.first())
        assertEquals(first, BiomePicks.numberOf(biomes.first()))
    }

    @Test
    fun `picked biomes are see-through`() {
        val biome = biome("alone")
        BiomePicks.toggle(biome)
        assertEquals(0x90, BiomePicks.colourOf(biome)!! ushr 24)
    }
}
