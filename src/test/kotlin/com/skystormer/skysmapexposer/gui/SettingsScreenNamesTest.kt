package com.skystormer.skysmapexposer.gui

import com.google.gson.JsonParser
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.gui.TicksEntry.Place
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.readText

/**
 * The settings screen names the settings it edits (`"pings"` rather than `Config::pings`, which
 * compiles to a class of its own each time), so a name it gets wrong would only show when the screen
 * opens. This checks every name it uses is a setting, of the type its entry edits.
 */
class SettingsScreenNamesTest {

    private val root by lazy {
        generateSequence(Paths.get("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("README.md")) && Files.isDirectory(it.resolve("src/main/kotlin")) }
    }

    private val code: String by lazy {
        root.resolve("src/main/kotlin/com/skystormer/skysmapexposer/gui/SettingsScreen.kt").readText().replace("\r\n", "\n")
    }

    /** What each kind of entry edits: a switch a Boolean, a slider or a choice a whole number, a size a Float. */
    private val types = mapOf(
        "toggle" to Boolean::class.javaObjectType, "slider" to Int::class.javaObjectType,
        "choice" to Int::class.javaObjectType, "steps" to Int::class.javaObjectType, "percent" to Float::class.javaObjectType,
    )

    @Test
    fun `every setting the screen names is one, of the type its entry edits`() {
        val edits = Config.edits()
        val entries = Regex("""\b(toggle|slider|percent|choice|steps|selector)\(\s*"[^"]*",\s*"[^"]*",\s*"(\w+)"""")
            .findAll(code).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val direct = Regex("""edits(?:\.(?:get|default)<\w+>\(|\[)\s*"(\w+)"""").findAll(code).map { "edits" to it.groupValues[1] }.toList()
        assertTrue(entries.size >= 30, "found the screen's entries (${entries.size})")
        for ((kind, name) in entries + direct) {
            val default = runCatching { edits.default<Any>(name) }.getOrElse { throw AssertionError("$kind(\"$name\"): there is no such setting") }
            val type = types[kind] ?: continue
            assertTrue(type.isInstance(default), "$kind(\"$name\") edits a ${type.simpleName}, but the setting holds a ${default::class.simpleName}")
        }
    }

    /** Which settings each tab has. A setting moved to another tab, or a new one, is moved or added here too. */
    private val tabs = mapOf(
        "serversTab" to emptyList(),
        "mapTab" to listOf(
            "enabled", "staleDays", "preferBlueMapTerrain", "seaFloorHires", "showMarkers", "showOutlines", "markerRefreshSeconds", "filterMinimap", "minimapBiomes",
            "otherDimensionCoords", "otherDimensionArrow", "matchWaypointsToDimension", "worldMapMarkerScale", "minimapMarkerScale",
            "minimapShrinkChunks", "barRows", "barScale", "panelMaxScale",
        ),
        "playersTab" to listOf(
            "showPlayers", "minimapPlayers", "headMotion", "shareMyPosition", "playerHeadScale", "minimapHeadScale",
            "pings", "pingSound", "pingVolume", "pingFlashes", "pingDoublePressNear",
        ),
        "downloadsTab" to listOf("downloadQuality", "detailedLook", "guessBiomes"),
        "farTerrainTab" to listOf("serverData", "serverDataDistance", "farLiveSync", "worldMapLiveSync", "liveSyncPreferBlueMap", "voxySyncRadius", "terrainFillSource"),
        "storageTab" to listOf("tileCacheMb", "backUpBefore", "backupLimitMb", "textureBudgetMb", "prepareMap", "prepareTilesPerSecond", "tileCheckMinutes", "fullDownloadHours"),
        "chatTab" to listOf("chatPositions", "caveNotice", "progressLines", "progressBossBar", "updateCheck", "setupPrompt"),
    )

    @Test
    fun `every setting is on the screen once, on its own tab, and the tabs are in order`() {
        val built = code.substringAfter("fun build(): Screen {").substringBefore("config.setSavingRunnable")
        assertEquals(tabs.keys.toList(), Regex("""(\w+Tab)\(\)""").findAll(built).map { it.groupValues[1] }.toList())
        val entry = Regex("""\b(?:toggle|slider|percent|choice|steps|selector)\(\s*"[^"]*",\s*"[^"]*",\s*"(\w+)"|startDoubleField\([^\n]*edits\.get<Double>\("(\w+)"\)""")
        fun settings(text: String) = entry.findAll(text).map { it.groupValues[1] + it.groupValues[2] }.toList()
        for ((tab, expected) in tabs) assertEquals(expected, settings(code.substringAfter("private fun $tab()").substringBefore("\n        }\n")), tab)
        assertEquals(tabs.values.flatten().sorted(), settings(code).sorted(), "no setting twice, or outside its tab")
    }

    @Test
    fun `the buttons, status lines and other entries are all still there`() {
        val once = listOf(
            "server_address", "bluemap_address", "map_of", "terrain_of", "cover_map_before", "new_season", "maps_on_bluemap", "server_data_on_maps", "remove_server", "server_data_distance",
            "right_click_menu", "player_list", "download_into_map", "save_far_terrain_to", "around_you", "rebuild_around_you",
            "tile_cache", "prepare_whole_map", "turned_down", "marker_sizes", "map_bar",
        )
        for (key in once) assertEquals(1, code.split("\"skysmapexposer.settings.$key\"").size - 1, key)
        val status = listOf(
            "serversNote", "downloadNote", "declinedNote", "cacheLine", "prepareLine()", "warning", "ServerData.status()", "ServerData.diskStatus()", "ServerData.limitStatus()",
            "SourceLines.text(Sources.now)", "LiveSync.status()", "LiveSync.worldMapStatus()", "LiveSync.copiesStatus()", "TerrainFill.status()",
        )
        for (line in status) assertEquals(1, code.split("StatusEntry({ $line").size - 1, line)
    }

    /** How wide [text] is in the game's own font. */
    private fun width(text: String): Int = text.sumOf { c ->
        when (c) {
            '!', '\'', ',', '.', ':', ';', 'i', '|' -> 2
            '`', 'l' -> 3
            ' ', 'I', '[', ']', 't' -> 4
            '"', '(', ')', '*', '<', '>', 'f', 'k', '{', '}' -> 5
            '@', '~' -> 7
            else -> 6
        }
    }

    @Test
    fun `the longest text of every slider fits on it, in every language`() {
        val longest = mapOf(
            "chunks" to "512", "chunks.other" to "512", "rows.other" to "40", "percent" to "400", "seconds" to "10.5", "tiles_a_second.other" to "50",
            "blocks" to "5000", "full_bluemap" to "", "server_data_furthest" to "", "no_limit" to "",
        )
        fun texts(language: String) = JsonParser.parseString(root.resolve("src/main/resources/assets/skysmapexposer/lang/$language.json").readText()).asJsonObject
        val english = texts("en_us")
        // Cloth Config's Reset button is beside it, as wide as its text in that language.
        for ((language, reset) in listOf("en_us" to "Reset", "de_de" to "Zur\u00fccksetzen")) {
            val room = SettingsColumn.FULL - (width(reset) + 6) - 2 - 4
            for ((name, value) in longest) {
                val key = "skysmapexposer.settings.$name"
                val text = (texts(language).get(key) ?: english.get(key)).asString.replace("%s", value).replace("%%", "%")
                assertTrue(width(text) <= room, "$language: \"$text\" is ${width(text)} wide, and there is room for $room")
            }
        }
    }

    @Test
    fun `tick boxes go beside the name, or below it on a small screen`() {
        assertEquals(listOf(Place(220, 0), Place(278, 0), Place(336, 0)), TicksEntry.places(110, listOf(50, 50, 104), 440))
        assertEquals(listOf(Place(0, 1), Place(58, 1), Place(116, 1)), TicksEntry.places(110, listOf(50, 50, 104), 240))
        assertEquals(listOf(Place(0, 1), Place(128, 1), Place(0, 2)), TicksEntry.places(110, listOf(120, 110, 180), 240))
    }

    @Test
    fun `slider control hover check works for LTR and RTL`() {
        assertTrue(SettingsTooltip.isOverControlColumn(mouseX = 350, rowX = 100, rowWidth = 300, controlColumn = 150, rtl = false))
        assertTrue(SettingsTooltip.isOverControlColumn(mouseX = 250, rowX = 100, rowWidth = 300, controlColumn = 150, rtl = false))
        assertTrue(!SettingsTooltip.isOverControlColumn(mouseX = 249, rowX = 100, rowWidth = 300, controlColumn = 150, rtl = false))
        assertTrue(SettingsTooltip.isOverControlColumn(mouseX = 120, rowX = 100, rowWidth = 300, controlColumn = 150, rtl = true))
        assertTrue(!SettingsTooltip.isOverControlColumn(mouseX = 260, rowX = 100, rowWidth = 300, controlColumn = 150, rtl = true))
    }

    @Test
    fun `tooltip anchors below hovered row and flips above near screen bottom`() {
        val row = SettingsTooltip.RowBounds(x = 80, y = 100, width = 260, height = 24, controlColumn = 150, rtl = false)
        val (bx, by) = SettingsTooltip.anchorPoint(row, boxWidth = 200, boxHeight = 40, screenWidth = 640, screenHeight = 360)
        // Vanilla renders at (anchorX + 12, anchorY - 12): boxTop = 100 + 24 + 4 = 128.
        assertEquals(128, by - 12)
        assertTrue(bx + 12 >= 4)

        val bottomRow = SettingsTooltip.RowBounds(x = 80, y = 320, width = 260, height = 24, controlColumn = 150, rtl = false)
        val (_, ay) = SettingsTooltip.anchorPoint(bottomRow, boxWidth = 200, boxHeight = 40, screenWidth = 640, screenHeight = 360)
        // Flips above bottomRow: boxTop = 320 - 4 - 40 = 276.
        assertEquals(276, ay - 12)
    }

    @Test
    fun `shared terrain sizes use decimal point regardless of default locale`() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("1.5 MB", com.skystormer.skysmapexposer.sharing.SharedTerrain.size((1.5 * 1024 * 1024).toLong()))
            assertEquals("2.5 GB", com.skystormer.skysmapexposer.sharing.SharedTerrain.size((2.5 * 1024 * 1024 * 1024).toLong()))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun `protocol welcome version mismatch keeps unknown flags`() {
        val buf = net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer())
        buf.writeVarInt(999)
        val decoded = com.skystormer.skysmapexposer.serverdata.Protocol.Welcome.CODEC.decode(buf)
        assertEquals(999, decoded.version)
        assertEquals(-1, decoded.flags)
    }

    @Test
    fun `bobby copies truncates damaged trailing bytes so later records stay readable`() {
        val temp = java.nio.file.Files.createTempDirectory("sme-bobby-tail")
        try {
            val file = temp.resolve(com.skystormer.skysmapexposer.backups.BobbyCopies.FILE)
            val payload = byteArrayOf(1, 2, 3, 4)
            val out = java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(out).use { d ->
                d.writeInt(3)
                d.writeInt(4)
                d.writeInt(payload.size)
                d.writeInt(com.skystormer.skysmapexposer.crc(payload))
                d.write(payload)
                // Damaged partial trailer simulating crash mid-write.
                d.writeInt(5)
                d.writeInt(6)
                d.writeInt(100)
            }
            java.nio.file.Files.write(file, out.toByteArray())
            com.skystormer.skysmapexposer.backups.BobbyCopies.truncateCorruptTail(file)
            // Valid record (16-byte header + 4-byte payload = 20 bytes) remains intact.
            assertEquals(20L, java.nio.file.Files.size(file))
            val records = com.skystormer.skysmapexposer.backups.BobbyCopies.read(temp)
            assertEquals(setOf(3 to 4), records.keys)
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
