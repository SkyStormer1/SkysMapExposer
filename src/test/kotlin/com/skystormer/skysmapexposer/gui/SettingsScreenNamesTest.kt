package com.skystormer.skysmapexposer.gui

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

    private val code: String by lazy {
        val root = generateSequence(Paths.get("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("README.md")) && Files.isDirectory(it.resolve("src/main/kotlin")) }
        root.resolve("src/main/kotlin/com/skystormer/skysmapexposer/gui/SettingsScreen.kt").readText().replace("\r\n", "\n")
    }

    /** What each kind of entry edits: a switch a Boolean, a slider or a choice a whole number, a size a Float. */
    private val types = mapOf(
        "toggle" to Boolean::class.javaObjectType, "slider" to Int::class.javaObjectType,
        "choice" to Int::class.javaObjectType, "percent" to Float::class.javaObjectType,
    )

    @Test
    fun `every setting the screen names is one, of the type its entry edits`() {
        val edits = Config.edits()
        val entries = Regex("""\b(toggle|slider|percent|choice|selector)\(\s*"[^"]*",\s*"[^"]*",\s*"(\w+)"""")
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
            "enabled", "staleDays", "preferBlueMapTerrain", "showMarkers", "showOutlines", "markerRefreshSeconds", "filterMinimap", "minimapBiomes",
            "otherDimensionCoords", "otherDimensionArrow", "matchWaypointsToDimension", "seaFloorHires", "worldMapMarkerScale", "minimapMarkerScale",
            "minimapShrinkChunks", "barRows", "barScale", "panelMaxScale",
        ),
        "playersTab" to listOf(
            "showPlayers", "minimapPlayers", "headMotion", "shareMyPosition", "playerHeadScale", "minimapHeadScale",
            "pings", "pingSound", "pingVolume", "pingFlashes", "pingDoublePressNear",
        ),
        "downloadsTab" to listOf("downloadQuality", "detailedLook", "guessBiomes"),
        "farTerrainTab" to listOf("serverData", "farLiveSync", "worldMapLiveSync", "liveSyncPreferBlueMap", "voxySyncRadius", "terrainFillSource"),
        "storageTab" to listOf("tileCacheMb", "textureBudgetMb", "prepareMap", "prepareTilesPerSecond", "tileCheckMinutes", "fullDownloadHours"),
        "chatTab" to listOf("chatPositions", "caveNotice", "progressLines", "progressBossBar", "updateCheck", "setupPrompt"),
    )

    @Test
    fun `every setting is on the screen once, on its own tab, and the tabs are in order`() {
        val built = code.substringAfter("fun build(): Screen {").substringBefore("config.setSavingRunnable")
        assertEquals(tabs.keys.toList(), Regex("""(\w+Tab)\(\)""").findAll(built).map { it.groupValues[1] }.toList())
        val entry = Regex("""\b(?:toggle|slider|percent|choice|selector)\(\s*"[^"]*",\s*"[^"]*",\s*"(\w+)"|startDoubleField\([^\n]*edits\.get<Double>\("(\w+)"\)""")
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
            "SourceLines.text(Sources.now)", "VoxyLiveSync.status()", "VoxyLiveSync.worldMapStatus()", "VoxyLiveSync.copiesStatus()", "TerrainFill.status()",
        )
        for (line in status) assertEquals(1, code.split("StatusEntry({ $line").size - 1, line)
    }

    @Test
    fun `tick boxes go beside the name, or below it on a small screen`() {
        assertEquals(listOf(Place(220, 0), Place(278, 0), Place(336, 0)), TicksEntry.places(110, listOf(50, 50, 104), 440))
        assertEquals(listOf(Place(0, 1), Place(58, 1), Place(116, 1)), TicksEntry.places(110, listOf(50, 50, 104), 240))
        assertEquals(listOf(Place(0, 1), Place(128, 1), Place(0, 2)), TicksEntry.places(110, listOf(120, 110, 180), 240))
    }
}
