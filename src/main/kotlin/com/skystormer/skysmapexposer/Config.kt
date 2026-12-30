package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.bluemap.SetupPrompt
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.overlay.CaveNotice
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.sharing.ChatCoords
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import net.fabricmc.loader.api.FabricLoader
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * `config/skysmapexposer.json`: which servers have a BlueMap, where, and when your own map counts as
 * out of date. Edited in game through the settings screen ([gui.SettingsScreen]).
 *
 * The screen is built with Cloth Config, but the file is read and written here by hand with Gson,
 * one setting at a time, so a typo in it costs only that setting rather than the whole file.
 */
object Config {

    private val GSON = GsonBuilder().setPrettyPrinting().create()

    private val file: Path
        get() = FabricLoader.getInstance().configDir.resolve("skysmapexposer.json")

    /** The settings declared with [bool], [int] and the rest, which [load] and [save] go through; first, so it is there when they are made. */
    private val settings = ArrayList<Setting<*>>()

    /**
     * One setting in the file, under its property's name: its default, how it is read (a value
     * outside its range brought in) and how it is written.
     */
    class Setting<T> internal constructor(
        val key: String, val default: T, private val read: (JsonElement) -> T, private val write: (T) -> JsonElement,
    ) : ReadWriteProperty<Any?, T> {
        var value: T = default
        override fun getValue(thisRef: Any?, property: KProperty<*>): T = value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) { this.value = value }
        internal fun load(element: JsonElement) { value = read(element) }
        internal fun json(): JsonElement = write(value)
        @Suppress("UNCHECKED_CAST")
        internal fun take(any: Any?) { value = any as T }
    }

    private fun <T> setting(default: T, read: (JsonElement) -> T, write: (T) -> JsonElement) =
        PropertyDelegateProvider<Any?, Setting<T>> { _, property -> Setting(property.name, default, read, write).also { settings += it } }
    private fun bool(default: Boolean) = setting(default, { it.asBoolean }, ::JsonPrimitive)
    private fun int(default: Int, min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE) = setting(default, { it.asInt.coerceIn(min, max) }, ::JsonPrimitive)
    private fun float(default: Float, min: Float, max: Float) = setting(default, { finite(it.asDouble).toFloat().coerceIn(min, max) }, ::JsonPrimitive)
    private fun double(default: Double, max: Double = Double.MAX_VALUE) = setting(default, { finite(it.asDouble).coerceAtMost(max) }, ::JsonPrimitive)

    /** Gson reads `NaN` and `Infinity`, which no setting can use: unreadable, like any typo. */
    private fun finite(value: Double): Double = value.also { require(it.isFinite()) { "not a number: $it" } }
    private fun string(default: String) = setting(default, { it.asString }, ::JsonPrimitive)

    /** 0 (or anything below), or a number from [min] to [max]. */
    private fun zeroOr(default: Int, min: Int, max: Int) = setting(default, { it.asInt.let { n -> if (n <= 0) 0 else n.coerceIn(min, max) } }, ::JsonPrimitive)

    /** One of an enum's, kept by its name; [read] finds it by that. */
    private inline fun <reified T : Enum<T>> choice(default: T, noinline read: (String) -> T = { enumValueOf<T>(it) }) =
        setting(default, { read(it.asString) }, { JsonPrimitive(it.name) })

    /** One of the things a setting can be, as the settings screen lists them. */
    interface Choice {
        /** Its name in the language file. */
        val key: String

        /** Looked up each time it is shown, as the enums are made before the game's language is loaded. */
        val label: String get() = Ui.text(key)
    }

    private fun settingOf(name: String): Setting<*> = settings.firstOrNull { it.key == name } ?: error("No setting called $name")

    /**
     * A copy of the settings to change at leisure, as the settings screen does, by name
     * (`edits["pings"] = false`). [apply] puts into effect only what was changed here, so a
     * setting changed elsewhere meanwhile is not put back.
     */
    class Edits internal constructor() {
        private val before: Map<Setting<*>, Any?> = settings.associateWith { it.value }
        private val values = HashMap(before)

        @Suppress("UNCHECKED_CAST")
        operator fun <T> get(name: String): T = values[settingOf(name)] as T
        operator fun <T> set(name: String, value: T) { values[settingOf(name)] = value }
        @Suppress("UNCHECKED_CAST")
        fun <T> default(name: String): T = settingOf(name).default as T
        fun apply() = values.forEach { (setting, value) -> if (value != before[setting]) setting.take(value) }
    }

    fun edits() = Edits()

    /** Whether BlueMap's terrain is drawn at all. Chunk visits are recorded either way. */
    var enabled by bool(true)

    /** Draw the BlueMap overlay even where your own map was recently explored. */
    var preferBlueMapTerrain by bool(false)

    /** Whether BlueMap's markers (shops, banners, spawn…) are shown on the world map and minimap. */
    var showMarkers by bool(true)

    /** Whether BlueMap's outlines (world border, zones) are drawn on the world map and minimap. */
    var showOutlines by bool(true)

    /**
     * Whether the players BlueMap reports are shown at all: on the world map, on the minimap, and
     * as a head over the ones you have locked on to.
     */
    var showPlayers by bool(true)

    /**
     * Whether to switch on Xaero's own "only display current map waypoints" the first time a world
     * is joined, so that changing the world map's dimension changes which waypoints it shows.
     *
     * Xaero's option defaults to off and is only reachable from a small toggle in the world map's
     * waypoint menu. Set this to false to leave it alone; it is never switched back off.
     */
    var matchWaypointsToDimension by bool(true)

    /**
     * Whether the biome of blocks you have never mapped is guessed from BlueMap's colours
     * ([BiomeGuide]): by a download, rather than writing a placeholder, and for the BlueMap overlay's
     * biome highlight and line under the mouse ([OverlayBiomes]). Overworld only for now.
     */
    var guessBiomes by bool(true)

    /** Which BlueMap data is used for permanent downloads into a map mod's own files. */
    var downloadQuality by choice(DownloadQuality.STANDARD)

    /** How a download looks on JourneyMap, which keeps finished pictures; Xaero's map draws its own. */
    var detailedLook by choice(DetailedLook.EXPLORED)

    enum class DetailedLook(override val key: String) : Choice {
        EXPLORED("skysmapexposer.settings.detailed_look_explored"),
        NATURAL("skysmapexposer.settings.detailed_look_natural"),
        ORIGINAL("skysmapexposer.settings.detailed_look_original"),
    }

    enum class DownloadQuality(override val key: String) : Choice {
        STANDARD("skysmapexposer.settings.download_quality_standard"),
        /** The 3D tiles for water alone; land is Standard's. */
        WATER("skysmapexposer.settings.download_quality_water"),
        DETAILED("skysmapexposer.settings.download_quality_detailed"),
    }

    /**
     * Whether the world map shows, under Xaero's readout of the block under the mouse, that
     * block's coordinates in the other dimension (Overworld from the Nether, Nether from the Overworld).
     */
    var otherDimensionCoords by bool(true)

    /**
     * Whether your arrow shows on the full-screen map of the Nether while you are in the Overworld,
     * and the other way round, where you are in that dimension's terms (an eighth, or eight times, as
     * far out). Never on the End's map, or from it, where nothing lines up.
     */
    var otherDimensionArrow by bool(true)

    /** Which of BlueMap's players ([showPlayers]) the minimap shows too. */
    var minimapPlayers by choice(MinimapPlayers.ALWAYS) { if (it == "FAR_ONLY") MinimapPlayers.ALWAYS else MinimapPlayers.valueOf(it) }

    /** Whether the minimap mirrors BlueMap's players. */
    enum class MinimapPlayers(override val key: String) : Choice {
        OFF("skysmapexposer.settings.minimap_players_off"),
        ALWAYS("skysmapexposer.settings.minimap_players_all"),
    }

    /**
     * How long after you last had a chunk loaded before the server's BlueMap may replace it on your
     * map. BlueMap is only used even then if it has changed since you were last there.
     */
    var staleDays by double(7.0)

    /**
     * How far away (in chunks) BlueMap markers are shown on the minimap. Within it they shrink with
     * distance; beyond it they are hidden from the minimap (the world map still shows them).
     */
    var minimapShrinkChunks by int(32, MIN_SHRINK_CHUNKS, MAX_SHRINK_CHUNKS)

    /** Size of BlueMap's markers on the world map, as a multiple of the normal size. */
    var worldMapMarkerScale by float(1f, MIN_SCALE, MAX_SCALE)

    /** Size of other players' heads on the world map and over a locked player in the world. */
    var playerHeadScale by float(1f, MIN_SCALE, MAX_SCALE)

    /** Size of other players' heads on the minimap. */
    var minimapHeadScale by float(1f, MIN_SCALE, MAX_SCALE)

    /** Size of BlueMap's markers on the minimap, on top of their shrinking with distance. */
    var minimapMarkerScale by float(1f, MIN_SCALE, MAX_SCALE)

    /** Whether the bar on the world map is open, or folded down to its header. */
    var barOpen by bool(true)

    /**
     * Where the bar sits on the world map, from the screen's top-left corner, in GUI units. It
     * starts beside the column of buttons down the left edge (Xaero's settings, Sky's Map Shapes).
     */
    var barLeft by int(52)
    var barTop by int(2)

    /**
     * The same place as a share of the room the screen leaves for the bar (0 at the left or top
     * edge, 1 at the right edge or bottom), so it stays where it was whatever the GUI scale; below
     * 0 until the bar is first moved, when [barLeft] and [barTop] are used as they are.
     */
    var barLeftShare by double(-1.0, max = 1.0)
    var barTopShare by double(-1.0, max = 1.0)

    /** How many biomes the bar lists at once. */
    var barRows by int(6, 1, 40)

    /** The bar's size (1 = the game's own), the width added by dragging its right edge, and the panel it is docked under ("" for none). */
    var barScale by float(1f, 0.5f, 4f)
    var barExtra by int(0, 0, 1000)
    var barUnder by string("")

    /** Whether the marker filter ([com.skystormer.skysmapexposer.pins.MarkerFilter]) goes for the minimap too, or only for the full-screen map. */
    var filterMinimap by bool(true)

    /** The Find markers panel, kept as the bar is; it starts folded, under the bar and whatever is docked there ([FIND_UNPLACED]). */
    var findOpen by bool(false)
    var findLeft by int(52)
    var findTop by int(13)
    var findLeftShare by double(-1.0, max = 1.0)
    var findTopShare by double(-1.0, max = 1.0)
    var findRows by int(6, 1, 40)
    var findScale by float(1f, 0.5f, 4f)
    var findExtra by int(0, 0, 1000)
    var findUnder by string(FIND_UNPLACED)

    /** [findUnder] until the panel has first been shown and found its place. */
    const val FIND_UNPLACED = "?"

    /** The biggest the map panels may be made, before the letters look too blocky. */
    var panelMaxScale by float(2f, 1f, 4f)

    /** The mods far terrain can be saved to, by the names [farTerrain] uses. */
    val FAR_MODS = listOf("Bobby", "Voxy", "Distant Horizons")

    /** Which of [FAR_MODS] far terrain is saved to, whether it comes from the server, a BlueMap fill or live sync. */
    val farTerrain: MutableSet<String> = LinkedHashSet(FAR_MODS)

    /** Which BlueMap source fills far-terrain mods (Bobby, Voxy, Distant Horizons). */
    enum class TerrainFillSource(override val key: String) : Choice {
        HYBRID("skysmapexposer.settings.fill_source_hybrid"),
        SURFACE("skysmapexposer.settings.fill_source_surface"),
        DETAILED_3D("skysmapexposer.settings.fill_source_3d"),
    }

    var terrainFillSource by choice(TerrainFillSource.HYBRID)

    /** Whether the far terrain in the mods ticked in [farTerrain] is kept up to date from BlueMap (`LiveSync`). */
    var farLiveSync by bool(false)

    /** Client-only Worldmap live sync (Xaero & JourneyMap) powered by BlueMap (`LiveSync`). */
    var worldMapLiveSync by bool(false)

    /** Whether land is taken from servers that send it (`ServerData`). */
    var serverData by bool(true)

    /** How many chunks around you to ask the server for, or 0 for as far as it sends. */
    var serverDataDistance by int(0, 0, MAX_SERVER_DISTANCE)

    /** The servers, by address as [normalise] writes it, whose land you don't want on your maps. */
    val serverMapsOff: MutableSet<String> = HashSet()

    /** "Use server data on my maps", for the server at [address]. The server itself can say no as well (`ServerData.onMaps`). */
    fun serverDataOnMaps(address: String?): Boolean = address == null || normalise(address) !in serverMapsOff

    fun setServerDataOnMaps(address: String, on: Boolean) {
        if (on) serverMapsOff.remove(normalise(address)) else serverMapsOff.add(normalise(address))
    }

    val anyLiveSync: Boolean get() = farLiveSync || worldMapLiveSync

    /**
     * Whether [worldMapLiveSync] also writes BlueMap over ground you explored. Apart from
     * [preferBlueMapTerrain], which only draws over your map and never changes it.
     */
    var liveSyncPreferBlueMap by bool(false)

    /** Radius in blocks around the player for every live sync (`0` = Full BlueMap). */
    var voxySyncRadius by zeroOr(4000, MIN_VOXY_SYNC_RADIUS, MAX_VOXY_SYNC_RADIUS)

    /** Servers, by address as [normalise] writes it, whose "not set up" line ([SetupPrompt]) you turned off. */
    val setupDeclined: MutableSet<String> = HashSet()

    /**
     * The world map's sea floor from BlueMap's 3D tiles close up ([SeaFloor]), rather
     * than from its flat pictures alone, which have none. Downloads far more.
     */
    var seaFloorHires by bool(false)

    /** How far players' heads move on the maps between the positions that come in. */
    var headMotion by choice(HeadMotion.EXACT)

    enum class HeadMotion(override val key: String) : Choice {
        /** Along the path they really took, a couple of seconds behind. */
        EXACT("skysmapexposer.settings.far_heads_exact"),

        /** Where they most likely are now, which can run on a little past a stop or a turn. */
        AHEAD("skysmapexposer.settings.far_heads_ahead"),

        /** Each position exactly as it comes in. */
        NONE("skysmapexposer.settings.far_heads_none"),
    }

    /**
     * Whether a server that sends its players may show you to others that way. On at first, as BlueMap shows
     * players too. This also shows you on servers that only show players who say yes, so the tooltip says so.
     */
    var shareMyPosition by bool(true)

    /** Whether picked biomes are tinted on Xaero's minimap too, when it is installed. */
    var minimapBiomes by bool(true)

    /** Whether pings from trusted players are shown ([PlayerPings]). */
    var pings by bool(true)

    /** Whether a ping arriving plays a bell. */
    var pingSound by bool(true)

    /**
     * Whether the ping key needs pressing twice while something you could pick is within reach: a
     * block, a creature, or Litematica's schematic block. Bound to the middle mouse button, as pick
     * block often is, one press then only swaps blocks close up, a double press pings there too, and
     * anything out of reach is pinged at once.
     */
    var pingDoublePressNear by bool(true)

    /** How many times a ping's beam flashes before it goes, each flash [PlayerPings.FLASH_MILLIS] long. */
    var pingFlashes by int(5, 1, 20)

    /** How loud a ping's bell is, in percent. */
    var pingVolume by int(100, 0, 100)

    /** The players whose pings you take and who get yours, by server address as [normalise] writes it. */
    val trusted: MutableMap<String, MutableSet<UUID>> = HashMap()

    /** Of those, the players who get your pings, by server address as [trusted]. */
    val pingTo: MutableMap<String, MutableSet<UUID>> = HashMap()

    /** The players who told you they trust you for pings: only they are sent yours. By server, as [trusted]. */
    val trustsMe: MutableMap<String, MutableSet<UUID>> = HashMap()

    /** The players told you trust them, so a change of [trusted] is told once. By server, as [trusted]. */
    val toldTrust: MutableMap<String, MutableSet<UUID>> = HashMap()

    /**
     * How often a tile on screen is asked about on the server ("has it changed?", which costs
     * nothing when the server can say "not modified"), and how often it is downloaded whole anyway
     * (in hours, 4 to a week, or 0 for never; each tile a little later than that, so they spread out).
     */
    var tileCheckMinutes by int(15, 1, 24 * 60)
    var fullDownloadHours by zeroOr(72, 4, 24 * 7)

    /** What the settings offer for [fullDownloadHours]; 0 is off. */
    val FULL_DOWNLOAD_CHOICES = listOf(4, 8, 12, 24, 48, 72, 120, 168, 0)

    /** How often BlueMap's markers are read again. */
    var markerRefreshSeconds by int(30, min = 5)

    /** Video memory the BlueMap tiles may hold, in MB; tiles on screen are drawn coarser rather than dropped when over it. */
    var textureBudgetMb by int(256, 32, 8192)

    /** Disk space one server's tile cache may use, in MB; past it, the tiles changed longest ago go when you join (0: no limit). */
    var tileCacheMb by int(2048, 0)

    /** How many MB of copies of your map are kept for each server; 0 for no limit ([com.skystormer.skysmapexposer.backups.BackupLimit]). */
    var backupLimitMb by int(1024, 0)

    /** What is copied before a download, clear or friend's file changes your map ([com.skystormer.skysmapexposer.backups.BackUpChoice]). */
    var backUpBefore by choice(BackUp.EXPLORED)

    enum class BackUp(override val key: String) : Choice {
        /** Regions with land you were in, or that a friend explored. */
        EXPLORED("skysmapexposer.settings.back_up_explored"),

        /** Every region that is changed and has anything in it. */
        ALL("skysmapexposer.settings.back_up_all"),
        NONE("skysmapexposer.settings.back_up_none"),
        ;

        /** In commands. */
        val word: String get() = name.lowercase()
    }

    /** Whether every tile BlueMap has is downloaded and made ready in the background after joining ([MapPrep]), and how many a second at most. */
    var prepareMap by bool(true)
    var prepareTilesPerSecond by int(4, 1, 50)

    /** Whether chat says, once a visit, why BlueMap's terrain is missing while the full-screen map shows caves ([CaveNotice]). */
    var caveNotice by bool(true)

    /** Whether positions written in chat can be clicked to see them on Xaero's map, or saved ([ChatCoords]). */
    var chatPositions by bool(true)

    /** Whether joining a server not set up yet says so in chat, with a button to set it up ([SetupPrompt]). */
    var setupPrompt by bool(true)

    /** Whether downloads and clears say how they are going on the action bar while no screen is open ([RegionJob.tick]). */
    var progressLines by bool(true)

    /** Whether downloads, fills and map preparing show a bar at the top of the screen ([ProgressBossBar]). */
    var progressBossBar by bool(true)

    /** Whether Map Exposer asks GitHub, once a game launch, if there is a newer release ([UpdateChecker]). */
    var updateCheck by bool(true)

    /** None until you add one in the settings screen. */
    var servers: List<Server> = emptyList()

    /**
     * One server with a BlueMap.
     *
     * @property addresses every name the server is reached by, as typed into the server list; the
     *   default port may be left off.
     * @property url the BlueMap web address, the page you would open in a browser.
     * @property maps Minecraft dimension id to BlueMap map id.
     * @property off dimensions whose BlueMap map is known but not used.
     * @property coverBefore per dimension, a time (epoch milliseconds): anything you mapped before it
     *   is covered by BlueMap regardless of age — for a map left over from a previous season.
     * @property worlds what is set for the other worlds behind these addresses, by the name [Worlds.forBlueMap] has
     *   for each: another BlueMap, or other maps of the same one. The rest is about the main world.
     */
    class Server(
        val addresses: List<String>,
        val url: String,
        val maps: Map<String, String>,
        val off: Set<String> = emptySet(),
        val coverBefore: Map<String, Long> = emptyMap(),
        val worlds: Map<String, Server> = emptyMap(),
    ) {
        /** The same, with [set] for world [name]; for the main one if that is null. */
        fun with(name: String?, set: Server): Server =
            if (name == null) Server(addresses, set.url, set.maps, set.off, set.coverBefore, worlds) else Server(addresses, url, maps, off, coverBefore, worlds + (name to set))

        /** The same, set for its world [name] only: the BlueMap was found from there, and its main world has none yet. */
        fun onlyFor(name: String): Server = Server(addresses, url, emptyMap(), off, worlds = mapOf(name to Server(emptyList(), url, maps, off, coverBefore)))

        /**
         * What goes for you in dimension [here], with [others] the dimensions whose world is not the main one, and its name. One with
         * nothing set has no map: the main world's would show land that is not there. As only one BlueMap is asked at a time,
         * that is the one for [here], and a dimension with another has no map meanwhile.
         */
        fun inWorlds(others: Map<String, String>, here: String?): Server {
            if (others.isEmpty()) return this
            val url = (others[here]?.let(worlds::get) ?: this).url
            val all = listOf(this) + others.values.mapNotNull(worlds::get)
            fun <T> each(dimensions: (Server) -> Iterable<String>, of: (Server, String) -> T?): Map<String, T> = LinkedHashMap<String, T>().also { found ->
                for (dimension in all.flatMapTo(LinkedHashSet(), dimensions)) {
                    val set = if (dimension in others) worlds[others[dimension]] else this
                    if (set != null && set.url == url) of(set, dimension)?.let { found[dimension] = it }
                }
            }
            return Server(
                addresses, url, each({ it.maps.keys }) { set, dimension -> set.maps[dimension] },
                each({ it.off }) { set, dimension -> dimension.takeIf { it in set.off } }.keys, each({ it.coverBefore.keys }) { set, dimension -> set.coverBefore[dimension] },
            )
        }

        /** Whether [address] is one of this server's ([normalise]d, so the port and case may differ). */
        fun answers(address: String?): Boolean {
            val wanted = address?.let(::normalise) ?: return false
            return addresses.any { normalise(it) == wanted }
        }

        companion object {
            /**
             * A new server's dimensions whose terrain starts off, however it is set up: the Nether,
             * as many servers draw its BlueMap from above the roof.
             */
            val OFF_AT_FIRST: Set<String> = setOf(NETHER)
        }

        /** The BlueMap map whose terrain fills in [dimension], or null if none or switched off. */
        fun mapFor(dimension: String): String? =
            maps[dimension]?.takeIf { it.isNotBlank() && dimension !in off }

        /**
         * The BlueMap map for [dimension]'s markers, outlines and players, which are shown even
         * where its terrain is switched off: they sit on top of your own map and replace nothing.
         */
        fun markersFor(dimension: String): String? = maps[dimension]?.takeIf { it.isNotBlank() }
    }

    val staleMinutes: Int
        get() = (staleDays * 24 * 60).toInt().coerceAtLeast(0)

    fun serverFor(address: String?): Server? {
        if (address == null) return null
        return servers.firstOrNull { it.answers(address) }
    }

    /** `Play.Example.com:25565` and `play.example.com` are the same server. */
    fun normalise(address: String): String =
        address.trim().lowercase().removeSuffix(":25565").removeSuffix(".")

    /**
     * What [load] could not read, said once in chat on the next join ([takeLoadProblem]); null when
     * everything was read.
     */
    private var loadProblem: String? = null

    /**
     * Set when part of the file could not be read and it could not be copied aside either: saving
     * would then lose what was not read, so nothing is saved this game.
     */
    private var saveBlocked = false

    /**
     * Reads the file one setting at a time, and each server on its own, so that a typo costs only
     * the setting or server it is in (logged) and never the rest. If anything could not be read,
     * the file is copied aside as `skysmapexposer.json.broken-<time>` before anything can save over
     * it, and the player is told on joining a world.
     */
    fun load() = load(file)

    internal fun load(path: Path) {
        // Read afresh (`/mapexposer reload` after fixing the file): saving is allowed again unless this read fails too.
        saveBlocked = false
        if (Files.notExists(path)) {
            save()
            return
        }
        val json = try {
            JsonParser.parseString(Files.readString(path)).asJsonObject
        } catch (e: Exception) {
            Log.error("Could not read $path", e)
            null
        }
        val skipped = ArrayList<String>()
        if (json != null) {
            fun read(key: String, apply: (JsonElement) -> Unit) {
                val value = json.get(key) ?: return
                try {
                    apply(value)
                } catch (e: Exception) {
                    Log.warn("Could not read \"{}\" in {} ({}); it is left as it was", key, path, e.toString())
                    skipped.add(key)
                }
            }
            for (setting in settings) read(setting.key, setting::load)
            // Before it had its own setting, the minimap used the world map's.
            if (!json.has("minimapHeadScale")) read("playerHeadScale", settingOf("minimapHeadScale")::load)
            // It used to be a switch between two ways.
            if (!json.has("headMotion")) read("headsAhead") { if (it.asBoolean) headMotion = HeadMotion.AHEAD }
            read("trusted") { readPlayers(it, trusted) }
            read("pingTo") { readPlayers(it, pingTo) }
            read("trustsMe") { readPlayers(it, trustsMe) }
            read("toldTrust") { readPlayers(it, toldTrust) }
            if (json.has("farTerrain")) {
                read("farTerrain") { readNames(it, farTerrain) }
            } else if (json.has("fillOff") || OLD_LIVE_SYNC.keys.any(json::has)) {
                // Before one list of mods, the fill and live sync had a switch each: a mod is ticked if either was on.
                val off = HashSet<String>()
                val synced = HashSet<String>()
                read("fillOff") { readNames(it, off) }
                for ((key, mod) in OLD_LIVE_SYNC) read(key) { if (it.asBoolean) synced += mod }
                farTerrain.clear()
                farTerrain += FAR_MODS.filter { it !in off || it in synced }
                if (!json.has("farLiveSync")) farLiveSync = synced.isNotEmpty()
            }
            read("serverMapsOff") { readNames(it, serverMapsOff) }
            read("setupDeclined") { readNames(it, setupDeclined) }
            // The old "tileRefreshSeconds" and "tileHardRefreshHours" are ignored: they asked and
            // downloaded far too often ([tileCheckMinutes] and [fullDownloadHours] took over).
            read("servers") { element ->
                val list = ArrayList<Server>()
                element.asJsonArray.forEachIndexed { index, entry ->
                    try {
                        list.add(server(entry.asJsonObject))
                    } catch (e: Exception) {
                        Log.warn("Could not read server {} in {} ({}); it is left out: {}", index + 1, path, e.toString(), entry)
                        skipped.add(Ui.text("skysmapexposer.config.server", index + 1))
                    }
                }
                servers = list
            }
        }
        if (json == null) keepAside(path, Ui.text("skysmapexposer.config.its_settings"))
        else if (skipped.isNotEmpty()) keepAside(path, Ui.text("skysmapexposer.config.part_its_settings", skipped.joinToString()))
    }

    private fun server(entry: JsonObject): Server = Server(
        addresses = entry.get("addresses")?.let(::names)
            ?: listOfNotNull(entry.get("address")?.asString),
        url = entry.get("url").asString,
        maps = entry.getAsJsonObject("maps")?.entrySet()
            ?.associate { (dimension, map) -> dimension to map.asString }
            ?: emptyMap(),
        off = entry.get("off")?.let(::names)?.toSet() ?: emptySet(),
        coverBefore = entry.getAsJsonObject("coverBefore")?.entrySet()
            ?.associate { (dimension, time) -> dimension to time.asLong }
            ?: emptyMap(),
        worlds = entry.getAsJsonObject("worlds")?.entrySet()
            ?.associate { (name, world) -> name to server(world.asJsonObject) }
            ?: emptyMap(),
    )

    /** A list of names, as [farTerrain] and [setupDeclined] are saved. */
    private fun names(element: JsonElement): List<String> = element.asJsonArray.map { it.asString }

    private fun namesJson(names: Iterable<String>) = JsonArray().also { list -> names.forEach(list::add) }

    /** Reads [names] in place of what is in [into], unless they can't be read. */
    private fun readNames(element: JsonElement, into: MutableSet<String>) {
        val names = names(element)
        into.clear()
        into.addAll(names)
    }

    /** Player lists by server, as [trusted] and [pingTo] are saved. */
    private fun readPlayers(element: JsonElement, into: MutableMap<String, MutableSet<UUID>>) {
        val read = element.asJsonObject.entrySet().associate { (server, players) ->
            server to players.asJsonArray.mapTo(LinkedHashSet()) { UUID.fromString(it.asString) }
        }
        into.clear()
        into.putAll(read)
    }

    private fun playersJson(lists: Map<String, Set<UUID>>) = JsonObject().also { servers ->
        lists.forEach { (server, players) ->
            servers.add(server, namesJson(players.map { it.toString() }))
        }
    }

    /** Copies a file that could not be fully read beside itself, before anything saves over it. */
    private fun keepAside(path: Path, what: String) {
        loadProblem = try {
            val copy = SafeFiles.keepAside(path)
            Log.warn("Kept the settings file as it was in {}", copy)
            Ui.text("skysmapexposer.config.could_not_read_kept", what, copy.fileName)
        } catch (e: Exception) {
            Log.error("Could not copy $path aside; settings will not be saved this game", e)
            saveBlocked = true
            Ui.text("skysmapexposer.config.could_not_read_or_copy", what)
        }
    }

    /** The message about a settings file that could not be fully read, once; null after that or if there was none. */
    fun takeLoadProblem(): String? = loadProblem.also { loadProblem = null }

    /**
     * Saves the settings; if they cannot be, says so in chat (at most once a minute, as toggles
     * save often), so a change is never taken for saved when it is gone on the next launch. Where
     * the answer itself should say it, use [trySave].
     */
    fun save() {
        if (trySave()) return
        val now = System.currentTimeMillis()
        if (now - toldNotSaved < TELL_NOT_SAVED_MS) return
        toldNotSaved = now
        Ui.tell(Ui.text("skysmapexposer.chat.settings_save_failed"))
    }

    private var toldNotSaved = 0L
    private const val TELL_NOT_SAVED_MS = 60_000L

    internal fun trySave(): Boolean {
        if (saveBlocked) return false
        return try {
            SafeFiles.writeString(file, GSON.toJson(toJson()))
            true
        } catch (e: Exception) {
            Log.error("Could not write $file", e)
            false
        }
    }

    /** Uses [now] as the servers from here on, if that can be saved; else they stay as they were. Whether it was saved. */
    internal fun saveServers(now: List<Server>): Boolean {
        val previous = servers
        servers = now
        return trySave().also { if (!it) servers = previous }
    }

    /** No more offers to set up [key], a server or one of its worlds, if that can be saved. Whether it was. */
    internal fun saveDeclined(key: String): Boolean {
        val added = setupDeclined.add(key)
        return trySave().also { if (!it && added) setupDeclined.remove(key) }
    }

    /** Everything [save] writes. */
    internal fun toJson(): JsonObject {
        val json = JsonObject()
        for (setting in settings) json.add(setting.key, setting.json())
        json.add("trusted", playersJson(trusted))
        json.add("pingTo", playersJson(pingTo))
        // Left out while empty, so a settings file only grows them once pings have been used.
        if (trustsMe.isNotEmpty()) json.add("trustsMe", playersJson(trustsMe))
        if (toldTrust.isNotEmpty()) json.add("toldTrust", playersJson(toldTrust))
        json.add("farTerrain", namesJson(farTerrain.sorted()))
        json.add("serverMapsOff", namesJson(serverMapsOff.sorted()))
        json.add("setupDeclined", namesJson(setupDeclined.sorted()))
        val array = JsonArray()
        servers.forEach { array.add(serverJson(it)) }
        json.add("servers", array)
        return json
    }

    private fun serverJson(server: Server): JsonObject {
        val entry = JsonObject()
        if (server.addresses.isNotEmpty()) entry.add("addresses", namesJson(server.addresses))
        entry.addProperty("url", server.url)
        val maps = JsonObject()
        server.maps.forEach { (dimension, map) -> maps.addProperty(dimension, map) }
        entry.add("maps", maps)
        entry.add("off", namesJson(server.off))
        val cover = JsonObject()
        server.coverBefore.forEach { (dimension, time) -> cover.addProperty(dimension, time) }
        entry.add("coverBefore", cover)
        // Left out while there are none, as on nearly every server.
        if (server.worlds.isNotEmpty()) entry.add("worlds", JsonObject().also { worlds -> server.worlds.forEach { (name, world) -> worlds.add(name, serverJson(world)) } })
        return entry
    }

    /** What each mod's own live sync switch was called before [farLiveSync]. */
    private val OLD_LIVE_SYNC = mapOf("voxyLiveSync" to "Voxy", "bobbyLiveSync" to "Bobby", "dhLiveSync" to "Distant Horizons")

    const val MIN_SCALE = 0.25f
    const val MAX_SCALE = 3f

    const val MIN_SHRINK_CHUNKS = 4
    const val MAX_SHRINK_CHUNKS = 256

    /** The furthest a server is asked for land, in chunks. */
    const val MAX_SERVER_DISTANCE = 512

    /** The places on the slider for [serverDataDistance]. */
    val SERVER_DISTANCES = (8..MAX_SERVER_DISTANCE step 8) + 0

    const val MIN_VOXY_SYNC_RADIUS = 250
    const val MAX_VOXY_SYNC_RADIUS = 10_000
    val VOXY_SYNC_RADII = listOf(500, 1000, 2000, 3000, 4000, 5000, 0)

    const val OVERWORLD = "minecraft:overworld"
    const val NETHER = "minecraft:the_nether"
    const val END = "minecraft:the_end"

    /** The three dimensions every server has, in the order they are listed and cycled through. */
    val DIMENSIONS = listOf(OVERWORLD, NETHER, END)

    /** The dimension after [dimension] in [DIMENSIONS], back to the Overworld after the End (or from any other). */
    fun nextDimension(dimension: String?): String = DIMENSIONS[(DIMENSIONS.indexOf(dimension) + 1) % DIMENSIONS.size]

    /** Overworld blocks to one Nether block. */
    const val NETHER_SCALE = 8
}
