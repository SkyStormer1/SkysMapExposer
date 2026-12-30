package com.skystormer.skysmapexposer

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** The settings file reads and writes back the same, whatever the code behind it looks like. */
class ConfigFileTest {

    /** The settings as they were before each test, put back after it so other tests see them unchanged. */
    private lateinit var before: JsonObject

    @BeforeEach
    fun keepSettings() {
        before = Config.toJson()
    }

    @AfterEach
    fun putSettingsBack() {
        val file = Files.createTempFile("skysmapexposer-before", ".json")
        try {
            Files.writeString(file, before.toString())
            Config.load(file)
            Config.takeLoadProblem()
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /** Every setting the file holds, none of them at its default. */
    private val everything = """
        {
          "enabled": false,
          "preferBlueMapTerrain": true,
          "showMarkers": false,
          "showOutlines": false,
          "showPlayers": false,
          "minimapPlayers": "ALWAYS",
          "matchWaypointsToDimension": false,
          "guessBiomes": false,
          "downloadQuality": "DETAILED",
          "detailedLook": "ORIGINAL",
          "otherDimensionCoords": false,
          "otherDimensionArrow": false,
          "barOpen": false,
          "barLeft": 140,
          "barTop": 33,
          "barLeftShare": 0.25,
          "barTopShare": 0.5,
          "barRows": 11,
          "minimapBiomes": false,
          "pings": false,
          "pingSound": false,
          "pingDoublePressNear": false,
          "pingFlashes": 9,
          "pingVolume": 40,
          "trusted": { "mc.example.com": ["00000000-0000-0000-0000-000000000001"] },
          "pingTo": { "mc.example.com": ["00000000-0000-0000-0000-000000000001"] },
          "farTerrain": ["Bobby", "Voxy"],
          "serverData": false,
          "serverDataDistance": 128,
          "serverMapsOff": ["play.example.com"],
          "setupDeclined": ["play.example.com"],
          "barScale": 1.5,
          "barExtra": 40,
          "barUnder": "skysstructuremap",
          "filterMinimap": false,
          "findOpen": true,
          "findLeft": 9,
          "findTop": 90,
          "findLeftShare": 0.25,
          "findTopShare": 0.5,
          "findRows": 9,
          "findScale": 1.5,
          "findExtra": 12,
          "findUnder": "skysmapexposer:bar",
          "panelMaxScale": 3.0,
          "staleDays": 2.5,
          "worldMapMarkerScale": 1.25,
          "playerHeadScale": 0.75,
          "minimapHeadScale": 1.5,
          "minimapMarkerScale": 2.0,
          "minimapShrinkChunks": 64,
          "tileCheckMinutes": 30,
          "fullDownloadHours": 168,
          "markerRefreshSeconds": 60,
          "textureBudgetMb": 512,
          "tileCacheMb": 4096,
          "backupLimitMb": 5120,
          "backUpBefore": "ALL",
          "prepareMap": false,
          "caveNotice": false,
          "chatPositions": false,
          "setupPrompt": false,
          "progressLines": false,
          "progressBossBar": false,
          "updateCheck": false,
          "seaFloorHires": true,
          "headMotion": "AHEAD",
          "shareMyPosition": false,
          "terrainFillSource": "SURFACE",
          "farLiveSync": true,
          "worldMapLiveSync": true,
          "liveSyncPreferBlueMap": true,
          "voxySyncRadius": 2000,
          "prepareTilesPerSecond": 8,
          "servers": [
            {
              "addresses": ["mc.example.com", "1.2.3.4"],
              "url": "https://map.example.com/",
              "maps": { "minecraft:overworld": "world", "minecraft:the_nether": "nether" },
              "off": ["minecraft:the_nether"],
              "coverBefore": { "minecraft:overworld": 1700000000000 }
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `every setting reads and writes back the same`(@TempDir folder: Path) {
        val file = folder.resolve("skysmapexposer.json")
        Files.writeString(file, everything)
        Config.load(file)
        assertEquals(null, Config.takeLoadProblem())
        assertEquals(JsonParser.parseString(everything), Config.toJson())
    }

    @Test
    fun `legacy range only minimap players migrate to BlueMap mirroring while off stays off`(@TempDir folder: Path) {
        val file = folder.resolve("skysmapexposer.json")
        Files.writeString(file, """{"minimapPlayers":"FAR_ONLY"}""")
        Config.load(file)
        assertEquals(null, Config.takeLoadProblem())
        assertEquals(Config.MinimapPlayers.ALWAYS, Config.minimapPlayers)
        Files.writeString(file, """{"minimapPlayers":"OFF"}""")
        Config.load(file)
        assertEquals(Config.MinimapPlayers.OFF, Config.minimapPlayers)
    }

    private fun carriedOver(file: Path, json: String): Pair<Set<String>, Boolean> {
        Config.farTerrain.clear()
        Config.farLiveSync = false
        Files.writeString(file, json)
        Config.load(file)
        return Config.farTerrain.toSet() to Config.farLiveSync
    }

    @Test
    fun `the old switches of the fill and live sync become one list of mods`(@TempDir folder: Path) {
        val file = folder.resolve("skysmapexposer.json")
        val all = Config.FAR_MODS.toSet()
        assertEquals(all to false, carriedOver(file, """{"fillOff":[],"voxyLiveSync":false}"""))
        assertEquals(setOf("Distant Horizons") to false, carriedOver(file, """{"fillOff":["Bobby","Voxy"],"worldMapLiveSync":true}"""), "the map has its own switch")
        assertEquals(setOf("Voxy", "Distant Horizons") to true, carriedOver(file, """{"fillOff":["Bobby","Voxy"],"voxyLiveSync":true,"bobbyLiveSync":false}"""))
        assertEquals(emptySet<String>() to false, carriedOver(file, """{"fillOff":["Bobby","Voxy","Distant Horizons"]}"""))
        assertEquals(setOf("Bobby") to false, carriedOver(file, """{"farTerrain":["Bobby"],"fillOff":["Bobby"],"farLiveSync":false,"dhLiveSync":true}"""), "the new one counts")
        assertEquals(null, Config.takeLoadProblem())
        carriedOver(file, """{"fillOff":"nonsense"}""")
        assertEquals(all, Config.farTerrain.toSet())
        assertEquals(true, Config.takeLoadProblem() != null)
    }

    @Test
    fun `the old switch for far heads becomes one of three ways`(@TempDir folder: Path) {
        val file = folder.resolve("skysmapexposer.json")
        fun motion(json: String): Config.HeadMotion {
            Config.headMotion = Config.HeadMotion.EXACT
            carriedOver(file, json)
            return Config.headMotion
        }
        assertEquals(Config.HeadMotion.AHEAD, motion("{\"headsAhead\":true}"))
        assertEquals(Config.HeadMotion.EXACT, motion("{\"headsAhead\":false}"))
        assertEquals(Config.HeadMotion.NONE, motion("{\"headsAhead\":true,\"headMotion\":\"NONE\"}"))
        assertEquals(Config.HeadMotion.EXACT, motion("{}"))
    }

    @Test
    fun `your maps can be kept free of the land of one server, by any way to write its address`() {
        Config.setServerDataOnMaps("Play.Example.com:25565", false)
        assertEquals(false, Config.serverDataOnMaps("play.example.com"))
        assertEquals(true, Config.serverDataOnMaps("other.example.com"))
        assertEquals(true, Config.serverDataOnMaps(null))
        Config.setServerDataOnMaps("play.example.com.", true)
        assertEquals(true, Config.serverDataOnMaps("Play.Example.com:25565"))
    }

    @Test
    fun `edits change nothing until applied, then only what they changed`() {
        Config.pings = true
        Config.barRows = 6
        val edits = Config.edits()
        edits["pings"] = false
        assertEquals(true, Config.pings)
        assertEquals(false, edits.get<Boolean>("pings"))
        // Changed elsewhere meanwhile (the map bar, say): not put back by the screen's Done.
        Config.barRows = 12
        edits.apply()
        assertEquals(false, Config.pings)
        assertEquals(12, Config.barRows)
        assertEquals(7.0, edits.default<Double>("staleDays"))
    }

    @Test
    fun `values out of range are brought in, and the minimap's heads start from the world map's`(@TempDir folder: Path) {
        val file = folder.resolve("skysmapexposer.json")
        Files.writeString(file, """
            { "barRows": 99, "playerHeadScale": 9.0, "minimapShrinkChunks": 1, "fullDownloadHours": 1,
              "textureBudgetMb": 1, "markerRefreshSeconds": 0, "pingFlashes": 99, "pingVolume": 150, "servers": [] }
        """.trimIndent())
        Config.load(file)
        assertEquals(40, Config.barRows)
        assertEquals(Config.MAX_SCALE, Config.playerHeadScale)
        assertEquals(Config.MAX_SCALE, Config.minimapHeadScale)
        assertEquals(Config.MIN_SHRINK_CHUNKS, Config.minimapShrinkChunks)
        assertEquals(4, Config.fullDownloadHours)
        assertEquals(32, Config.textureBudgetMb)
        assertEquals(5, Config.markerRefreshSeconds)
        assertEquals(20, Config.pingFlashes)
        assertEquals(100, Config.pingVolume)
    }

    @Test
    fun `zero or less is off, and a choice nobody knows leaves the setting as it was`(@TempDir folder: Path) {
        val file = folder.resolve("skysmapexposer.json")
        Files.writeString(file, """{ "voxySyncRadius": -5, "fullDownloadHours": 0, "servers": [] }""")
        Config.load(file)
        assertEquals(0, Config.voxySyncRadius)
        assertEquals(0, Config.fullDownloadHours)
        Files.writeString(file, """{ "voxySyncRadius": 1, "servers": [] }""")
        Config.load(file)
        assertEquals(Config.MIN_VOXY_SYNC_RADIUS, Config.voxySyncRadius)
        assertEquals(null, Config.takeLoadProblem())
        Config.backUpBefore = Config.BackUp.ALL
        Files.writeString(file, """{ "backUpBefore": "SOME", "servers": [] }""")
        Config.load(file)
        assertEquals(Config.BackUp.ALL, Config.backUpBefore)
        assertEquals(true, Config.takeLoadProblem() != null)
    }

    @Test
    fun `servers and declined offers stay as they were when they can't be saved`(@TempDir folder: Path) {
        // Can't be read, and its name is too long for a copy beside it: nothing is saved then.
        val file = folder.resolve("a".repeat(240) + ".json")
        Files.writeString(file, "{ not settings")
        Config.load(file)
        assertEquals(false, Config.trySave())

        val servers = Config.servers
        val new = Config.Server(listOf("play.example.com"), "http://map.example.com/", emptyMap(), emptySet())
        assertEquals(false, Config.saveServers(servers + new))
        assertEquals(servers, Config.servers)

        val declined = Config.setupDeclined.toSet()
        assertEquals(false, Config.saveDeclined("play.example.com"))
        assertEquals(declined, Config.setupDeclined.toSet())

        // One declined before stays declined.
        Config.setupDeclined.add("old.example.com")
        assertEquals(false, Config.saveDeclined("old.example.com"))
        assertEquals(true, "old.example.com" in Config.setupDeclined)
        Config.setupDeclined.remove("old.example.com")
    }
}
