package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.sharing.ChatCoords
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Positions read from chat keep their coordinates exactly as written, whichever map wrote them. */
class ChatCoordsTest {

    @Test
    fun journeyMapForm() {
        val position = ChatCoords.read("[name:\"Far\", x:2400, y:70, z:-1800, dim:minecraft:overworld]")!!
        assertEquals("Far", position.name)
        assertEquals(2400, position.x)
        assertEquals(70, position.y)
        assertEquals(-1800, position.z)
        assertEquals(Config.OVERWORLD, position.dimension)
    }

    @Test
    fun xaeroLineWrittenHereReadsBack() {
        val waypoint = ShareFormat.SharedWaypoint("Base: north", "B", 2400, 64, -1800, true, 3)
        val position = ChatCoords.read(ChatCoords.xaeroLine(Config.NETHER, waypoint))!!
        assertEquals("Base: north", position.name)
        assertEquals(2400, position.x)
        assertEquals(64, position.y)
        assertEquals(-1800, position.z)
        assertEquals(Config.NETHER, position.dimension)
    }

    /** Diorama's own check of a line, `WaypointShare.SHARED` in it: one that differs gets no link there. */
    private val dioramaReads = Regex("xaero-waypoint:([^:]{1,160}):([^:]{0,20}):(-?\\d{1,9}):(~|-?\\d{1,5}):(-?\\d{1,9}):(\\d{1,2}):(?:true|false):-?\\d{1,5}:Internal-(\\S{1,200})-waypoints")

    @Test
    fun xaeroLineIsAsXaeroWritesItSoDioramaReadsItToo() {
        fun line(name: String, dimension: String, colour: Int = 3) = ChatCoords.xaeroLine(dimension, ShareFormat.SharedWaypoint(name, "IF", 1, 64, 2, true, colour))
        assertEquals("xaero-waypoint:Iron\u2010Farm:IF:1:64:2:3:false:0:Internal-overworld-waypoints", line("Iron-Farm", Config.OVERWORLD))
        assertEquals("the-nether", dioramaReads.matchEntire(line("A", Config.NETHER))!!.groupValues[7])
        assertEquals("the-end", dioramaReads.matchEntire(line("A", Config.END))!!.groupValues[7])
        assertEquals("dim%my_mod\$deep/dark".replace('/', '%'), dioramaReads.matchEntire(line("A", "my_mod:deep/dark"))!!.groupValues[7])
        // Diorama knows only the first 16 colours: the later ones go as the nearest of those.
        for (colour in WaypointRules.RGB.indices) assertTrue(dioramaReads.matchEntire(line("A", Config.OVERWORLD, colour))!!.groupValues[6].toInt() < 16)
    }

    @Test
    fun namesAndDimensionsComeBackFromXaerosLineAsTheyWere() {
        for (dimension in listOf(Config.OVERWORLD, Config.NETHER, Config.END, "my_mod:deep/dark", "my-mod:sky")) for (name in listOf("Iron-Farm", "my_base", "a:b-c_d", "Höhle")) {
            val back = ChatCoords.read(ChatCoords.xaeroLine(dimension, ShareFormat.SharedWaypoint(name, "X", -5, 70, 9, true, 1)))!!
            assertEquals(name, back.name)
            assertEquals(dimension, back.dimension)
        }
    }

    @Test
    fun aNameFullOfColonsIsCutToWhatDioramaReads() {
        val line = ChatCoords.xaeroLine(Config.OVERWORLD, ShareFormat.SharedWaypoint(":".repeat(33), "A", 1, 64, 2, true, 1))
        assertEquals(160, dioramaReads.matchEntire(line)!!.groupValues[1].length)
    }

    @Test
    fun aDimensionFromAnOlderVersionsLineKeepsItsHyphen() {
        assertEquals("my-mod:sky", ChatCoords.read("xaero-waypoint:Farm:F:1:64:2:3:false:0:Internal-my-mod\$sky")!!.dimension)
        assertEquals(Config.NETHER, ChatCoords.read("xaero-waypoint:Farm:F:1:64:2:3:false:0:Internal-the_nether")!!.dimension)
    }

    @Test
    fun aLineTooLongForChatIsWrittenShorter() {
        val dimension = "m:" + "-".repeat(40)
        val line = ChatCoords.xaeroLine(dimension, ShareFormat.SharedWaypoint("A", "A", 1, 64, 2, true, 3))
        assertTrue(line.length <= 235)
        assertEquals(dimension, ChatCoords.read(line)!!.dimension)
    }

    @Test
    fun aNameInQuotesIsReadAsItIs() {
        assertEquals("\u27E6Base\u27E7", ChatCoords.read("[name:\"\u27E6Base\u27E7\", x:1, y:64, z:2, dim:minecraft:overworld]")!!.name)
    }

    @Test
    fun dioramasBracketedLineIsReadWithItsNameAndColour() {
        val position = ChatCoords.read("[name:Shop\uFE50 \u27E6big\u27E7\uFE55 1, x:120, y:64, z:-340, dim:minecraft:the_nether, color:#ff0000]")!!
        assertEquals("Shop, [big]: 1", position.name)
        assertEquals(Config.NETHER, position.dimension)
        assertEquals(12, position.colour)
    }

    @Test
    fun xaeroLineFromXaeroWithUnknownHeightAndOtherDimension() {
        val position = ChatCoords.read("<Sky> xaero-waypoint:Farm:F:-368:~:544:2:false:0:Internal-myserver\$creative")!!
        assertEquals(-368, position.x)
        assertNull(position.y)
        assertEquals(544, position.z)
        assertEquals("myserver:creative", position.dimension)
    }

    @Test
    fun journeyMapFormWithoutAHeightHasNone() {
        assertNull(ChatCoords.read("[x:1, z:2, dim:minecraft:overworld]")!!.y)
    }

    @Test
    fun aHeightNotKnownIsWrittenAsThePlaceholder() {
        assertEquals("[x:20000, y:64, z:20000, dim:minecraft:overworld]", ChatCoords.format(null, 20000, null, 20000, Config.OVERWORLD))
        assertEquals("[name:\"Base\", x:1, y:70, z:2, dim:minecraft:overworld]", ChatCoords.format("Base", 1, 70, 2, Config.OVERWORLD))
    }

    @Test
    fun nothingToRead() {
        assertNull(ChatCoords.read("just chatting about x and z"))
    }
}
