package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What the settings screen works out from what is typed ([ServerFields]). */
class ServerFieldsTest {

    @Test
    fun `addresses are split on commas, trimmed, and empty ones dropped`() {
        assertEquals(listOf("play.example.com", "1.2.3.4:25570"), ServerFields.splitAddresses(" play.example.com ,, 1.2.3.4:25570 , "))
        assertEquals(emptyList<String>(), ServerFields.splitAddresses("  "))
    }

    @Test
    fun `a bare port goes on the server's first address, without its own port`() {
        assertEquals("http://play.example.com:8100/", ServerFields.withPort("8100", "play.example.com:25565, other.example.com"))
        assertEquals("http://play.example.com:8100/", ServerFields.withPort(" :8100 ", "play.example.com"))
        assertEquals("http://[2001:db8::1]:8100/", ServerFields.withPort("8100", "[2001:db8::1]:25570"))
    }

    @Test
    fun `anything but a usable bare port is left as typed`() {
        assertEquals("https://map.example.com/", ServerFields.withPort("https://map.example.com/", "play.example.com"))
        assertEquals("99999", ServerFields.withPort("99999", "play.example.com"))
        assertEquals("0", ServerFields.withPort("0", "play.example.com"))
        assertEquals("8100", ServerFields.withPort("8100", ""))
    }

    @Test
    fun `maps are matched to dimensions by their names`() {
        val maps = listOf("the_end" to "The End", "world" to "Overworld", "nether" to "Nether", "creative" to "Creative")
        assertEquals("world", ServerFields.guessMap(Config.OVERWORLD, maps))
        assertEquals("nether", ServerFields.guessMap(Config.NETHER, maps))
        assertEquals("the_end", ServerFields.guessMap(Config.END, maps))
    }

    @Test
    fun `standard dimension ids take precedence over additional maps of the same dimension`() {
        val maps = listOf("nether_roof" to "Nether roof", "world_nether" to "Nether", "end_city" to "End city", "world_DIM1" to "Outer Isles")
        assertEquals("world_nether", ServerFields.guessMap(Config.NETHER, maps))
        assertEquals("world_DIM1", ServerFields.guessMap(Config.END, maps))
    }

    @Test
    fun `the overworld falls back to the first map that is neither of the others, and a missing one is null`() {
        val maps = listOf("nether-roof" to "Nether", "survival" to "Survival", "end" to "End")
        assertEquals("survival", ServerFields.guessMap(Config.OVERWORLD, maps))
        // "Endless" is not the End: only "end" as a word counts.
        assertNull(ServerFields.guessMap(Config.END, listOf("endless" to "Endless plains")))
    }

    @Test
    fun `whole days show without a decimal point`() {
        assertEquals("7", ServerFields.formatDays(7.0))
        assertEquals("0.5", ServerFields.formatDays(0.5))
    }
}
