package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.terrain.FillEstimate
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.SetupPrompt
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.backups.BackupLimit
import com.skystormer.skysmapexposer.download.DownloadOffer
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.MenuLayout
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.Seasons
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.SettingsCheck
import com.skystormer.skysmapexposer.tiles.TileCache
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.Sources
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.LiveSync
import me.shedaniel.clothconfig2.api.AbstractConfigListEntry
import me.shedaniel.clothconfig2.gui.AbstractConfigScreen
import me.shedaniel.clothconfig2.gui.entries.BooleanListEntry
import me.shedaniel.clothconfig2.gui.entries.IntegerSliderEntry
import me.shedaniel.clothconfig2.gui.entries.SelectionListEntry
import me.shedaniel.clothconfig2.gui.entries.StringListEntry
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import java.lang.ref.WeakReference
import java.util.Optional
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What the settings' Download button does when pressed: it stops only a download from BlueMap
 * ([STOP]); a clear, an import, a restore or a whole-map copy holding the map is not stopped from
 * there, but said ([SAY_WHAT_HOLDS_THE_MAP]); with nothing running, a download is offered ([OFFER]).
 */
internal enum class DownloadPress {
    STOP,
    SAY_WHAT_HOLDS_THE_MAP,
    OFFER,
    ;

    companion object {
        /** For a map mod [downloading] from BlueMap or not, and its [status] (null with nothing running). */
        fun of(downloading: Boolean, status: String?): DownloadPress = when {
            downloading -> STOP
            status != null -> SAY_WHAT_HOLDS_THE_MAP
            else -> OFFER
        }
    }
}

/**
 * The settings screen: everything in `config/skysmapexposer.json`, built with Cloth Config, on seven
 * tabs. **Servers**: where each server's BlueMap is, which of its maps shows each dimension, and
 * whether the server's own land goes on your maps. **Map**: what the maps show, how big, and the map
 * bar. **Players**: other players, their heads, and pings. **Downloads**: BlueMap written into your
 * map. **Far terrain**: what is saved to Bobby, Voxy and Distant Horizons, and live sync.
 * **Storage**: the memory and disk the mod may use, and preparing the map. **Chat**: the lines the
 * mod adds to chat.
 *
 * A change waits for **Save**, which puts into effect only what was changed here, so a setting
 * changed elsewhere meanwhile is not put back. The exceptions are written back whole: the list of
 * servers, the far terrain mods' ticks and the fill distance, none of which anything else
 * changes while the screen is open. A box with something wrong in it turns red and holds Save back
 * until it is fixed. The buttons (Find maps, Prepare now, Clear tile cache, Fill from
 * BlueMap) act at once. On a server not set up yet, Servers has a new entry for it.
 */
object SettingsScreen {

    fun create(parent: Screen?): Screen = Builder(parent).build().also { shown = WeakReference(it) }

    /** The screen made last, to tell it from other mods' Cloth Config screens. */
    private var shown = WeakReference<Screen>(null)

    /** Whether this mod's settings screen is the one up. */
    fun isShown(): Boolean = Minecraft.getInstance().gui.screen().let { it != null && it === shown.get() }

    private class Builder(private val parent: Screen?) : SettingsEntries(parent) {

        /** The screen once built, which the buttons come back to and save through. */
        private lateinit var screen: Screen

        private val connectedAddress: String? = MapExposerClient.addressOf(minecraft)

        /** The connected server's settings on opening: the session starts again only if they change. */
        private val serverBefore = connectedAddress?.let(Config::serverFor)?.let(SettingsCheck::serverKey)
        private val prepareWasOn = Config.prepareMap

        /** On a server with no entry yet: the Servers tab opens with one started for it. Never single player, which has no BlueMap. */
        private val notSetUp = connectedAddress != null && connectedAddress != MapExposerClient.SINGLE_PLAYER && Config.serverFor(connectedAddress) == null

        fun build(): Screen {
            serversTab()
            mapTab()
            playersTab()
            downloadsTab()
            farTerrainTab()
            storageTab()
            chatTab()
            config.setSavingRunnable { save() }
            screen = config.build()
            return screen
        }

        // ---- Servers ----

        /** What the Servers tab says above its servers: this one not set up yet, or what is loaded. */
        private var serversNote: String = Session.current?.let { MapExposerClient.textureMemory(it) + ". " }.orEmpty() + (MapMods.adapter?.summary() ?: "")

        private val rows = ArrayList<ServerRows>()

        /** The servers you are not on that said last time that their land stays off maps. */
        private var saidNo: Set<Config.Server> = emptySet()

        /** Looks up [saidNo] on another thread, as it is a file for each server. */
        private fun lookWhoSaidNo() {
            val folders = Config.servers.filter { it.addresses.isNotEmpty() }.associateWith(Session::folderOf)
            background("SkysMapExposer server notes") {
                val no = folders.filterValues(ServerData::saidNoMaps).keys
                minecraft.execute { saidNo = no }
            }
        }

        private fun serversTab() {
            val here = connectedAddress
            lookWhoSaidNo()
            for (server in Config.servers) {
                val connected = server.answers(here)
                // Open: the server you are on, or your only server when you are on none.
                rows += ServerRows(server, "", connected, connected || (here == null && Config.servers.size == 1))
            }
            // A new entry: for the server you are on when it is not set up, else an empty one to fill in.
            if (notSetUp) serversNote = Ui.text(if (Worlds.here() == null) "skysmapexposer.settings.not_set_up_yet" else "skysmapexposer.settings.world_not_set_up_yet", connectedAddress)
            rows += ServerRows(null, if (notSetUp) connectedAddress.orEmpty() else "", notSetUp, notSetUp || rows.isEmpty())
            tab("skysmapexposer.settings.servers") {
                +hint("skysmapexposer.settings.servers_intro")
                +StatusEntry({ serversNote })
                rows.forEach { row ->
                    +row.group()
                    row.worlds.forEach { +it.group() }
                }
            }
        }

        /**
         * One server's entries, in a group of its own: its addresses, its BlueMap's address, which
         * BlueMap map shows each dimension and whether its terrain is used, the date before which your
         * own overworld map is covered regardless, Find maps, and removing it. [server] is null for a
         * new entry, saved only once something is typed in it.
         *
         * Another world behind the same addresses ([Config.Server.worlds]) has a group too, under its server's ([main]), with
         * the same but for the addresses. It is [world]; its [server] is null while nothing is set for it.
         */
        private inner class ServerRows(
            private val server: Config.Server?, private val newAddress: String, val connected: Boolean, private val open: Boolean,
            private val main: ServerRows? = null, private val world: String? = null,
        ) {

            /** What Find maps found, or what is wrong with the BlueMap address. */
            private var note = ""

            private val otherCover: Map<String, Long> = server?.coverBefore.orEmpty() - Config.OVERWORLD

            private val addresses: StringListEntry = entries.startStrField(Component.translatable("skysmapexposer.settings.server_address"), server?.addresses?.joinToString(", ") ?: newAddress)
                .setTooltip(*tip("skysmapexposer.settings.every_name_you_join"))
                .setErrorSupplier { problem(SettingsCheck.Field.ADDRESS) }
                .build()

            private val urlAtFirst: String = server?.url ?: main?.url?.value ?: ""

            private val url: StringListEntry = entries.startStrField(Component.translatable("skysmapexposer.settings.bluemap_address"), urlAtFirst)
                .setTooltip(*tip("skysmapexposer.settings.web_address_servers_bluemap"))
                .setErrorSupplier { problem(SettingsCheck.Field.URL) }
                .build()

            /** Each dimension's BlueMap map, and whether its terrain is used (a new entry: blank until Find maps fills it, the Nether's off). */
            private val maps: Map<String, Pair<StringListEntry, BooleanListEntry>> = Config.DIMENSIONS.associateWith { dimension ->
                val name = Ui.nameOf(dimension)
                val map = server?.maps?.get(dimension) ?: ""
                val off = server?.off?.contains(dimension) ?: (dimension in Config.Server.OFF_AT_FIRST)
                entries.startStrField(Component.translatable("skysmapexposer.settings.map_of", name), map)
                    .setTooltip(*tip("skysmapexposer.settings.which_bluemap_map_shows", name))
                    .build() to
                    entries.startBooleanToggle(Component.translatable("skysmapexposer.settings.terrain_of", name), !off)
                        .setDefaultValue(true)
                        .setTooltip(*tip("skysmapexposer.settings.fill_in_with_this", name))
                        .build()
            }

            private val cover: StringListEntry = entries.startStrField(
                Component.translatable("skysmapexposer.settings.cover_map_before"),
                server?.coverBefore?.get(Config.OVERWORLD)?.let(Seasons::formatAt) ?: "",
            )
                .setDefaultValue("")
                .setTooltip(*tip("skysmapexposer.settings.your_overworld_map_from"))
                .setErrorSupplier { problem(SettingsCheck.Field.COVER) }
                .build()

            /** Goes for every address of the server. If the server itself says no, a line below it says so. */
            private val onMaps: BooleanListEntry = entries.startBooleanToggle(
                Component.translatable("skysmapexposer.settings.server_data_on_maps"),
                (server?.addresses ?: listOf(newAddress)).filter { it.isNotBlank() }.all(Config::serverDataOnMaps),
            )
                .setDefaultValue(true)
                .setTooltip(*tip("skysmapexposer.settings.server_data_on_maps_tip"))
                .build()

            private val serverSaidNo = Ui.text("skysmapexposer.settings.server_said_no_maps")

            private val saysNo: Boolean get() = if (connected) ServerData.noMaps else server in saidNo

            private val remove: BooleanListEntry? = server?.let {
                entries.startBooleanToggle(Component.translatable(if (main == null) "skysmapexposer.settings.remove_server" else "skysmapexposer.settings.remove_world"), false)
                    .setTooltip(*tip(if (main == null) "skysmapexposer.settings.remove_server_tip" else "skysmapexposer.settings.remove_world_tip"))
                    .build()
            }

            /** The groups of its other worlds: those with something set, and the one you are in. */
            val worlds: List<ServerRows> = if (server == null || main != null) emptyList() else {
                val here = if (connected) Worlds.here() else null
                (server.worlds.keys + listOfNotNull(here)).map { ServerRows(server.worlds[it], "", it == here, it == here, this, it) }
            }

            init {
                // Each box shows where its text starts, as a browser's address bar does, not where it ends.
                (listOf(addresses, url, cover) + maps.values.map { it.first }).forEach { it.box()?.moveCursorToStart(false) }
            }

            val removed: Boolean get() = remove?.value == true || main?.removed == true

            /** The box with the server's addresses: its main world's. */
            private val named: StringListEntry get() = main?.addresses ?: addresses

            private val typedAddresses: List<String> get() = ServerFields.splitAddresses(named.value)

            /** The BlueMap address as it is saved: a bare port given the server's name, then cleaned ([SettingsCheck.blueMapAddress]). */
            private val cleanUrl: SettingsCheck.Address get() = SettingsCheck.blueMapAddress(ServerFields.withPort(url.value, named.value))

            /**
             * Neither address typed, or a new entry still holding only the address it was started with
             * for the server you are on: not saved, and no reason to hold Save back, so the rest of the
             * settings can be saved on a server with no BlueMap. Another world with no map, and the address it was
             * started with or its server's, has nothing set either.
             */
            val empty: Boolean get() =
                if (main != null) url.value.isBlank() || (server == null && maps.values.all { it.first.value.isBlank() } && (url.value == urlAtFirst || cleanUrl.url == main.cleanUrl.url))
                else url.value.isBlank() && (typedAddresses.isEmpty() || (server == null && addresses.value.trim() == newAddress.trim()))

            private fun problem(field: SettingsCheck.Field): Optional<Component> {
                if (removed || empty) return Optional.empty()
                // Else it would be saved for the main world, whichever this turns out to be.
                if (field == SettingsCheck.Field.URL && server == null && main == null && connected && Worlds.waiting) return Optional.of(Component.translatable("skysmapexposer.common.which_world"))
                // An address an entry above has too: the first entry is the one used, so this one never would be.
                if (field == SettingsCheck.Field.ADDRESS) {
                    val mine = typedAddresses.map(Config::normalise).toSet()
                    val shared = rows.takeWhile { it !== this }.filter { !it.removed && !it.empty }
                        .flatMap { it.typedAddresses }.firstOrNull { Config.normalise(it) in mine }
                    if (shared != null) return Optional.of(Component.literal(Ui.text("skysmapexposer.check.address_twice", shared)))
                }
                val entry = SettingsCheck.Entry(typedAddresses, ServerFields.withPort(url.value, named.value), cover.value)
                val (where, said) = SettingsCheck.problemIn(entry) { Seasons.parse(it) } ?: return Optional.empty()
                return if (where == field) Optional.of(Component.literal(said)) else Optional.empty()
            }

            fun group(): AbstractConfigListEntry<*> {
                val title = when {
                    main != null -> Ui.text(if (connected) "skysmapexposer.settings.world_here" else "skysmapexposer.settings.world_other", main.server?.addresses?.firstOrNull().orEmpty(), world.orEmpty().substringAfter(' '))
                    server != null -> server.addresses.firstOrNull() ?: Ui.text("skysmapexposer.settings.new_server")
                    connected && addresses.value.isNotBlank() -> Ui.text("skysmapexposer.settings.server_not_set_up", addresses.value)
                    else -> Ui.text("skysmapexposer.settings.add_server")
                }
                return group(Component.literal(title), open) {
                    if (main == null) +addresses else +hint("skysmapexposer.settings.world_intro")
                    +url
                    +button("skysmapexposer.settings.maps_on_bluemap", "skysmapexposer.settings.find_maps", "skysmapexposer.settings.find_maps_tip") { findMaps() }
                    +StatusEntry({ note.ifEmpty { cleanUrl.fixed?.let { Ui.text("skysmapexposer.settings.fixed_bluemap_address", it) } ?: "" } })
                    maps.values.forEach { (map, terrain) ->
                        +map
                        +terrain
                    }
                    +cover
                    +button("skysmapexposer.settings.new_season", "skysmapexposer.settings.cover_until_now", "skysmapexposer.settings.cover_until_now_tip") {
                        cover.box()?.setValue(Seasons.formatAt(System.currentTimeMillis()))
                    }
                    if (main == null) {
                        +onMaps
                        +StatusEntry({ if (saysNo) serverSaidNo else "" })
                    }
                    remove?.let { +it }
                }
            }

            /** Puts "Use server data on my maps" into effect, also for a server without a BlueMap, which has no entry of its own. */
            fun applyOnMaps() {
                if (!removed) typedAddresses.forEach { Config.setServerDataOnMaps(it, onMaps.value) }
            }

            /** As saved: null when it is removed, or left empty. */
            fun toServer(): Config.Server? {
                if (removed || empty) return null
                val coverBefore = LinkedHashMap(otherCover)
                // Shown to the minute: left as shown, the time kept is the one saved, to the millisecond
                // (`season set now`), or saving would change it and start the session over.
                val kept = server?.coverBefore?.get(Config.OVERWORLD)
                if (kept != null && cover.value.trim() == Seasons.formatAt(kept)) coverBefore[Config.OVERWORLD] = kept
                else Seasons.parse(cover.value)?.let { coverBefore[Config.OVERWORLD] = it }
                // Dimensions with no row here (other mods'), kept as they were.
                val mapIds = LinkedHashMap(server?.maps.orEmpty() - Config.DIMENSIONS.toSet())
                maps.forEach { (dimension, entry) -> entry.first.value.trim().takeIf { it.isNotEmpty() }?.let { mapIds[dimension] = it } }
                val off = server?.off.orEmpty() - Config.DIMENSIONS.toSet() + maps.filter { (_, entry) -> !entry.second.value }.keys
                val others = worlds.mapNotNull { row -> row.toServer()?.let { row.world!! to it } }.toMap()
                // On the server's own BlueMap, it goes along when that gets another address.
                val follows = main != null && server != null && server.url == main.server?.url && cleanUrl.url == server.url && main.hasSameMaps
                val saved = Config.Server(if (main == null) typedAddresses else emptyList(), if (follows) main.cleanUrl.url else cleanUrl.url, mapIds, off, coverBefore, others)
                // Typed in as you are in another of its worlds than the main one: it is that one's.
                val here = if (server == null && main == null && connected) Worlds.here() else null
                return if (here == null) saved else saved.onlyFor(here)
            }

            /** Whether its maps are still those it had, so another address typed for it is of the same BlueMap, moved. */
            private val hasSameMaps: Boolean get() = server != null && server.maps.isNotEmpty() &&
                maps.all { (dimension, entry) -> entry.first.value.trim() == server.maps[dimension].orEmpty() }

            /** Asks the BlueMap at the typed address which maps it has, and fills in each dimension left blank. */
            private fun findMaps() {
                val address = cleanUrl
                if (address.url.isEmpty()) {
                    note = Ui.text("skysmapexposer.settings.type_bluemap_address_first")
                    return
                }
                address.problem?.let {
                    note = Ui.text("skysmapexposer.settings.bluemap_address_is", it)
                    return
                }
                val asked = address.url
                if (asked != url.value) url.box()?.setValue(asked)
                note = Ui.text("skysmapexposer.settings.asking", address.fixed?.let { Ui.text("skysmapexposer.settings.fixed_address", it) } ?: "", asked)
                background("SkysMapExposer find maps", Thread.NORM_PRIORITY) {
                    // A path after the address can be where BlueMap lives (behind a web server at /map/), or
                    // left over from a browser; with no BlueMap there, the address's root is tried as well.
                    val root = SettingsCheck.rootOf(asked)
                    var found = asked
                    val result = runCatching { BlueMap(asked).use { it.maps() } }.recoverCatching { first ->
                        if (root == null) throw first
                        runCatching { BlueMap(root).use { it.maps() } }.getOrElse { throw first }.also { found = root }
                    }
                    minecraft.execute {
                        // Typed over or closed meanwhile: this answer is for an address no longer asked about.
                        if (minecraft.gui.screen() !== screen || url.box()?.value != asked) return@execute
                        if (found != asked) url.box()?.setValue(found)
                        result.onSuccess { list ->
                            // The maps of the main world and of the others are not this one's, on the same BlueMap.
                            val server = main ?: this@ServerRows
                            val taken = (listOf(server) + server.worlds).filter { it !== this@ServerRows && !it.removed && it.cleanUrl.url == found }
                                .flatMapTo(HashSet()) { row -> row.maps.values.map { it.first.value.trim() } }
                            val free = list.filter { (id, _) -> id !in taken }
                            for ((dimension, entry) in maps) {
                                if (entry.first.value.isBlank()) ServerFields.guessMap(dimension, free)?.let { entry.first.box()?.setValue(it) }
                            }
                            val moved = if (found != asked) Ui.text("skysmapexposer.settings.no_bluemap_at_so", asked) else ""
                            note = Ui.text("skysmapexposer.settings.maps_here", moved, list.joinToString(", ") { (id, name) -> "$id ($name)" })
                        }
                        result.onFailure { note = Ui.text("skysmapexposer.settings.could_not_reach_bluemap", asked, it.said) }
                    }
                }
            }
        }

        // ---- Map ----

        private fun mapTab() = tab("skysmapexposer.settings.map") {
            +hint("skysmapexposer.settings.map_intro")
            lateinit var terrain: BooleanListEntry
            lateinit var markers: BooleanListEntry
            +group("skysmapexposer.settings.map_overlay_group", true) {
                terrain = +toggle("skysmapexposer.settings.terrain", "skysmapexposer.settings.fill_in_your_map", "enabled")
                +entries.startDoubleField(Component.translatable("skysmapexposer.settings.replace_after_days"), edits.get<Double>("staleDays"))
                    .setMin(0.0)
                    // "NaN" and "Infinity" read as numbers, but the settings file cannot hold them: every save would fail.
                    .setErrorSupplier { if (it.isFinite()) Optional.empty() else Optional.of(Component.translatable("skysmapexposer.check.replace_after_days")) }
                    .setDefaultValue(edits.default<Double>("staleDays"))
                    .finish(tip("skysmapexposer.settings.days_before_your_own"), on(terrain)) { edits["staleDays"] = it }
                +toggle("skysmapexposer.settings.prefer_bluemap_terrain", "skysmapexposer.settings.prefer_bluemap_terrain_tip", "preferBlueMapTerrain", on(terrain))
                +selector("skysmapexposer.settings.sea_floor", "skysmapexposer.settings.low_res_sea_from", "seaFloorHires", arrayOf(false, true)) {
                    Ui.text(if (it) "skysmapexposer.settings.high_res" else "skysmapexposer.settings.low_res")
                }
            }
            +group("skysmapexposer.settings.map_markers_group", true) {
                markers = +toggle("skysmapexposer.settings.markers", "skysmapexposer.settings.show_bluemaps_markers_shops", "showMarkers")
                +toggle("skysmapexposer.settings.borders", "skysmapexposer.settings.draw_bluemaps_world_border", "showOutlines")
                +choice("skysmapexposer.settings.marker_refresh", "skysmapexposer.settings.marker_refresh_tip", "markerRefreshSeconds", MARKER_REFRESH_CHOICES) { seconds ->
                    if (seconds % 60 == 0) Ui.plural("skysmapexposer.settings.every_minutes", seconds / 60) else Ui.plural("skysmapexposer.settings.every_seconds", seconds)
                }
                +toggle("skysmapexposer.settings.filter_minimap", "skysmapexposer.settings.filter_minimap_tip", "filterMinimap")
                +toggle("skysmapexposer.settings.minimap_tint", "skysmapexposer.settings.biomes_picked_in_map", "minimapBiomes")
            }
            +group("skysmapexposer.settings.map_dimensions_group", true) {
                +toggle("skysmapexposer.settings.other_dimension_xz", "skysmapexposer.settings.on_world_map_under", "otherDimensionCoords")
                +toggle("skysmapexposer.settings.other_dimension_arrow", "skysmapexposer.settings.your_arrow_on_full", "otherDimensionArrow")
                if (MapMods.xaeroWorldMap) {
                    +toggle("skysmapexposer.settings.waypoints_follow_map", "skysmapexposer.settings.world_map_shows_waypoints", "matchWaypointsToDimension")
                }
            }
            +group("skysmapexposer.settings.marker_sizes", true) {
                +percent("skysmapexposer.settings.map_icons", "skysmapexposer.settings.size_bluemaps_markers_on", "worldMapMarkerScale", SCALE_MIN, SCALE_MAX, on(markers))
                +percent("skysmapexposer.settings.minimap_icons", "skysmapexposer.settings.minimap_marker_size_tip", "minimapMarkerScale", SCALE_MIN, SCALE_MAX, on(markers))
                +slider(
                    "skysmapexposer.settings.minimap_marker_reach", "skysmapexposer.settings.bluemap_markers_show_on", "minimapShrinkChunks",
                    Config.MIN_SHRINK_CHUNKS, Config.MAX_SHRINK_CHUNKS, on(markers),
                ) { Ui.text("skysmapexposer.settings.chunks", it) }
            }
            +group("skysmapexposer.settings.map_bar", false) {
                +slider("skysmapexposer.settings.bar_rows", "skysmapexposer.settings.bar_rows_tip", "barRows", 1, 40) { Ui.plural("skysmapexposer.settings.rows", it) }
                +percent("skysmapexposer.settings.bar_size", "skysmapexposer.settings.bar_size_tip", "barScale", 50, 400)
                +percent("skysmapexposer.settings.panel_max_size", "skysmapexposer.settings.panel_max_size_tip", "panelMaxScale", 100, 400)
            }
            val menuMap = if (MapMods.xaeroWorldMap) MenuLayout.XAERO else MenuLayout.JOURNEYMAP
            +button("skysmapexposer.settings.right_click_menu", "skysmapexposer.settings.edit", "skysmapexposer.settings.world_maps_right_click", { MapMods.any }) {
                Ui.open(MenuEditScreen(screen, menuMap))
            }
        }

        // ---- Players ----

        private fun playersTab() = tab("skysmapexposer.settings.players_tab") {
            +hint("skysmapexposer.settings.players_intro")
            +group("skysmapexposer.settings.player_heads_group", true) {
                val players = +toggle("skysmapexposer.settings.players", "skysmapexposer.settings.show_other_players_bluemap", "showPlayers")
                +selector("skysmapexposer.settings.minimap_players", "skysmapexposer.settings.which_players_minimap_shows", "minimapPlayers", Config.MinimapPlayers.values(), on(players))
                +selector("skysmapexposer.settings.far_heads", "skysmapexposer.settings.far_heads_tip", "headMotion", Config.HeadMotion.values())
                +toggle("skysmapexposer.settings.share_position", "skysmapexposer.settings.share_position_tip", "shareMyPosition")
                +percent("skysmapexposer.settings.map_heads", "skysmapexposer.settings.size_other_players_heads", "playerHeadScale", SCALE_MIN, SCALE_MAX, on(players))
                +percent("skysmapexposer.settings.minimap_heads", "skysmapexposer.settings.minimap_head_size_tip", "minimapHeadScale", SCALE_MIN, SCALE_MAX, on(players))
                +button("skysmapexposer.settings.player_list", "skysmapexposer.settings.open", "skysmapexposer.settings.everyone_bluemap_can_see") {
                    Ui.open(PlayerListScreen(screen))
                }
            }
            +group("skysmapexposer.settings.pings", true) {
                val pings = +toggle("skysmapexposer.settings.pings", "skysmapexposer.settings.show_spots_players_you", "pings")
                val sound = +toggle("skysmapexposer.settings.ping_sound", "skysmapexposer.settings.play_bell_when_ping", "pingSound", on(pings))
                +slider("skysmapexposer.settings.ping_volume", "skysmapexposer.settings.ping_volume_tip", "pingVolume", 0, 100, on(pings, sound)) {
                    Ui.text("skysmapexposer.settings.percent", it)
                }
                +slider("skysmapexposer.settings.ping_flashes", "skysmapexposer.settings.ping_flashes_tip", "pingFlashes", 1, 20, on(pings)) {
                    Ui.text("skysmapexposer.settings.seconds", Ui.number(it * PlayerPings.FLASH_MILLIS / 1000.0))
                }
                +toggle("skysmapexposer.settings.ping_key_double_press", "skysmapexposer.settings.while_block_creature_litematica", "pingDoublePressNear", on(pings))
            }
        }

        // ---- Downloads ----

        /** What the Download button said last. */
        private var downloadNote = ""

        private fun downloadsTab() = tab("skysmapexposer.settings.downloads_tab") {
            +hint("skysmapexposer.settings.downloads_intro")
            +button(
                "skysmapexposer.settings.download_into_map",
                text = { Ui.text(if (RegionJob.downloading) "skysmapexposer.settings.stop_download" else "skysmapexposer.settings.download") },
                tip = { RegionJob.busyStatus() ?: Ui.text("skysmapexposer.settings.saves_your_changes_asks") },
                // Downloads write into the map's own files: Xaero's World Map or JourneyMap.
                active = { RegionJob.busyStatus() != null || (Session.current != null && MapMods.adapter?.canDownload == true) },
            ) {
                val status = RegionJob.busyStatus()
                when (DownloadPress.of(RegionJob.downloading, status)) {
                    DownloadPress.STOP -> downloadNote =
                        if (RegionJob.cancelRunning()) Ui.text("skysmapexposer.common.stopping_after_region") else status.orEmpty()
                    DownloadPress.SAY_WHAT_HOLDS_THE_MAP -> downloadNote = status.orEmpty()
                    DownloadPress.OFFER -> saveAndOfferDownload()
                }
            }
            +StatusEntry({ downloadNote })
            +selector("skysmapexposer.settings.download_quality", "skysmapexposer.settings.download_quality_tip", "downloadQuality", Config.DownloadQuality.values())
            +selector("skysmapexposer.settings.detailed_look", "skysmapexposer.settings.detailed_look_tip", "detailedLook", Config.DetailedLook.values())
            +toggle("skysmapexposer.settings.downloads_guess_biomes", "skysmapexposer.settings.when_downloading_guess_biome", "guessBiomes")
        }

        /** Saves as Save does, then, unless something is wrong, asks in chat what to download ([DownloadOffer]). */
        private fun saveAndOfferDownload() {
            val screen = screen as? AbstractConfigScreen ?: return
            if (screen.categorizedEntries.values.any { list -> list.any { it.configError.isPresent } }) {
                downloadNote = Ui.text("skysmapexposer.settings.fix_red_first")
                return
            }
            screen.saveAll(false)
            // Not back to the parent first: the offer closes whatever screen is up, so the parent
            // (often the world map) would only be set up again to be closed in the same tick.
            val player = minecraft.player ?: return Ui.open(parent)
            DownloadOffer.offer(player.blockX, player.blockZ, null, null, Ui.text("skysmapexposer.settings.512_block_region_you"))
        }

        // ---- Far terrain ----

        private var fillSaid = ""
        private var checkingFill = false
        private val installedFar = FillTarget.installed()

        /** The one place where the far terrain mods are ticked. */
        private lateinit var farMods: TicksEntry

        /** How far to fill, as a place in [fillRadii]: the far end is everything BlueMap has. */
        private lateinit var fillRadius: IntegerSliderEntry
        private var fillRadii: List<Int> = emptyList()

        private fun chosenRadius(): Int = fillRadii[fillRadius.value]
        private lateinit var fillSource: SelectionListEntry<Config.TerrainFillSource>

        /** The mods ticked here, whether saved yet or not. */
        private fun chosenFill(): List<String> = installedFar.filter { it in farMods.value }

        private fun farTerrainTab() = tab("skysmapexposer.settings.far_terrain_tab") {
            val warning = Ui.text("skysmapexposer.settings.these_may_get_you")
            +StatusEntry({ warning }, StatusEntry.WARNING)
            +hint("skysmapexposer.settings.far_terrain_intro")
            farMods = +TicksEntry(
                Component.translatable("skysmapexposer.settings.save_far_terrain_to"),
                tip("skysmapexposer.settings.save_far_terrain_to_tip"),
                Config.FAR_MODS.map { TicksEntry.Tick(it, it in installedFar, it in Config.farTerrain) },
            )
            +group("skysmapexposer.settings.in_use_now", true) { +StatusEntry({ SourceLines.text(Sources.now) }) }
            +group("skysmapexposer.settings.server_data_group", true) {
                +hint("skysmapexposer.settings.server_data_intro")
                +toggle("skysmapexposer.settings.server_data", "skysmapexposer.settings.server_data_tip", "serverData")
                // How far to ask the server for land, in chunks. The far end is all it sends.
                +steps(
                    "skysmapexposer.settings.server_data_distance", "skysmapexposer.settings.server_data_distance_tip", "serverDataDistance",
                    choices(Config.SERVER_DISTANCES, edits["serverDataDistance"]),
                ) { if (it == 0) Ui.text("skysmapexposer.settings.server_data_furthest") else Ui.plural("skysmapexposer.settings.chunks", it) }
                +StatusEntry({ ServerData.limitStatus() })
                +StatusEntry({ ServerData.status() })
            }
            +group("skysmapexposer.settings.live_sync_group", Config.anyLiveSync) {
                +hint("skysmapexposer.settings.live_sync_intro")
                +toggle("skysmapexposer.settings.far_live_sync", "skysmapexposer.settings.far_live_sync_tip", "farLiveSync")
                val worldMapSync = +toggle("skysmapexposer.settings.worldmap_live_sync", "skysmapexposer.settings.worldmap_live_sync_tip", "worldMapLiveSync")
                +toggle("skysmapexposer.settings.live_sync_prefer_bluemap", "skysmapexposer.settings.live_sync_prefer_bluemap_tip", "liveSyncPreferBlueMap", on(worldMapSync))
                +choice("skysmapexposer.settings.live_sync_radius", "skysmapexposer.settings.live_sync_radius_tip", "voxySyncRadius", Config.VOXY_SYNC_RADII, ::blocksLabel)
                +StatusEntry({ LiveSync.status() ?: "" })
                +StatusEntry({ LiveSync.worldMapStatus() ?: "" })
            }
            // Filling the ticked mods from BlueMap's 3D map ([TerrainFill]): how far, and a start/stop button, with how
            // it is going underneath.
            +group("skysmapexposer.settings.far_terrain", TerrainFill.running) {
                +StatusEntry({
                    val chosen = chosenFill()
                    when {
                        installedFar.isEmpty() -> Ui.text("skysmapexposer.settings.far_terrain_from_bluemap")
                        chosen.isEmpty() -> Ui.text("skysmapexposer.settings.far_terrain_switch_on_mods")
                        else -> Ui.plural("skysmapexposer.settings.fill_with", chosen.size, chosen.joinToString(Ui.text("skysmapexposer.common.and")))
                    }
                })
                fillSource = +selector("skysmapexposer.settings.fill_source", "skysmapexposer.settings.fill_source_tip", "terrainFillSource", Config.TerrainFillSource.values())
                val radii = choices(TerrainFill.RADII, TerrainFill.radius)
                fillRadii = radii
                fillRadius = +stepSlider(
                    "skysmapexposer.settings.around_you", "skysmapexposer.settings.how_far_from_where", radii,
                    shown = radii.indexOf(TerrainFill.radius), default = radii.indexOf(TerrainFill.DEFAULT_RADIUS), text = ::blocksLabel,
                )
                +button(
                    "skysmapexposer.settings.rebuild_around_you",
                    text = { Ui.text(if (TerrainFill.running) "skysmapexposer.settings.stop_filling" else "skysmapexposer.settings.fill_from_bluemap") },
                    // Known not to work here (no 3D tiles): greyed out, saying why.
                    tip = {
                        if (TerrainFill.running) null
                        else FillEstimate.knownProblem(fillSource.value) ?: Ui.text(
                            "skysmapexposer.settings.rebuilds_chunks_around_you",
                            chosenFill().joinToString(Ui.text("skysmapexposer.common.and")).ifEmpty { Ui.text("skysmapexposer.settings.mods_switched_on_above") },
                        )
                    },
                    active = { TerrainFill.running || (chosenFill().isNotEmpty() && FillEstimate.knownProblem(fillSource.value) == null && !checkingFill) },
                ) {
                    if (TerrainFill.running) TerrainFill.cancel() else askToFill()
                }
                +StatusEntry({ TerrainFill.status() ?: fillSaid })
            }
        }

        /** So many blocks, or everything BlueMap has for 0. */
        private fun blocksLabel(blocks: Int): String =
            if (blocks == 0) Ui.text("skysmapexposer.settings.full_bluemap") else Ui.text("skysmapexposer.settings.blocks", blocks)

        /** The far terrain mods ticked here, put into effect. One that is not installed keeps what it had. */
        private fun applyFarMods() {
            for (mod in installedFar) if (mod in farMods.value) Config.farTerrain.add(mod) else Config.farTerrain.remove(mod)
        }

        /**
         * Fill from BlueMap: the mods ticked here and the distance are put into effect, then BlueMap
         * is checked for 3D tiles here, and how much it would download is shown, starting only on **Start**.
         */
        private fun askToFill() {
            applyFarMods()
            TerrainFill.radius = chosenRadius()
            // Nothing to fill here: say so, rather than estimate and ask about a fill that cannot start.
            TerrainFill.cannotStart()?.let {
                fillSaid = it
                return
            }
            checkingFill = true
            fillSaid = Ui.text("skysmapexposer.settings.checking_bluemaps_3d_tiles")
            val source = fillSource.value
            FillEstimate.check(source) { problem, estimate ->
                checkingFill = false
                if (problem != null || estimate == null) {
                    fillSaid = problem ?: ""
                    return@check
                }
                if (minecraft.gui.screen() !== screen) return@check
                Ui.open(
                    ConfirmScreen(
                        { start ->
                            fillSaid = if (start) TerrainFill.start(source).also { Log.info("Terrain fill: {}", it) } else Ui.text("skysmapexposer.settings.not_started_nothing_was")
                            Ui.open(screen)
                        },
                        Component.translatable("skysmapexposer.settings.fill_from_bluemap_ask"),
                        Component.literal(estimate.text),
                        Component.translatable("skysmapexposer.settings.start"),
                        CommonComponents.GUI_CANCEL,
                    ),
                )
            }
        }

        // ---- Storage ----

        private var prepareSaid = ""
        private var cacheLine = Ui.text("skysmapexposer.settings.tile_cache_counting")

        /** Bumped by Clear: a size count started before it is out of date and must not overwrite what came after. */
        private var clears = 0

        private fun storageTab() = tab("skysmapexposer.settings.storage_tab") {
            +hint("skysmapexposer.settings.storage_intro")
            ServerData.askDisk()
            +StatusEntry({ ServerData.diskStatus() })
            countCache()
            +group("skysmapexposer.settings.storage_cache_group", true) {
                +choice("skysmapexposer.settings.tile_cache_cap", "skysmapexposer.settings.tile_cache_cap_tip", "tileCacheMb", CACHE_CHOICES, ::sizeLabel)
                +StatusEntry({ cacheLine })
                +button("skysmapexposer.settings.tile_cache", "skysmapexposer.settings.clear", "skysmapexposer.settings.deletes_bluemaps_tiles_kept", { Session.current != null }) {
                    clears++
                    cacheLine = Ui.text("skysmapexposer.settings.clearing_tile_cache")
                    Session.current?.clearTiles { said, cleared ->
                        // Also makes a count started for an earlier Clear out of date, so it cannot
                        // overwrite what this one says.
                        clears++
                        cacheLine = said
                        // Cleared: the new size says so. Not all of it: the reason stays on the line,
                        // not overwritten a moment later by the size.
                        if (cleared) countCache()
                    }
                }
            }
            BackupLimit.look()
            +group("skysmapexposer.settings.storage_backups_group", true) {
                +selector("skysmapexposer.settings.back_up", "skysmapexposer.settings.back_up_tip", "backUpBefore", Config.BackUp.values())
                // The limit on the copies of your map: at the step nearest to it.
                +steps(
                    "skysmapexposer.settings.backup_limit", "skysmapexposer.settings.backup_limit_tip", "backupLimitMb", BackupLimit.STEPS,
                    place = { mb -> BackupLimit.STEPS.run { if (mb == 0) lastIndex else indices.minBy { abs(this[it] - mb) } } },
                    text = ::sizeLabel,
                )
                +StatusEntry({ BackupLimit.status() })
            }
            +group("skysmapexposer.settings.storage_vram_group", true) {
                +choice("skysmapexposer.settings.texture_budget", "skysmapexposer.settings.texture_budget_tip", "textureBudgetMb", TEXTURE_CHOICES) { TileCache.megabytes(it * MB) }
                +StatusEntry({ Session.current?.let { MapExposerClient.textureMemory(it) } ?: Ui.text("skysmapexposer.common.no_bluemap") })
            }
            +group("skysmapexposer.settings.storage_prepare_group", false) {
                val prepare = +toggle("skysmapexposer.settings.prepare_map", "skysmapexposer.settings.after_you_join_download", "prepareMap")
                +slider("skysmapexposer.settings.prepare_speed", "skysmapexposer.settings.prepare_speed_tip", "prepareTilesPerSecond", 1, 50, on(prepare)) {
                    Ui.plural("skysmapexposer.settings.tiles_a_second", it)
                }
                +button(
                    "skysmapexposer.settings.prepare_whole_map",
                    text = { Ui.text(if (MapPrep.preparing) "skysmapexposer.settings.stop_preparing" else "skysmapexposer.settings.prepare_now") },
                    tip = { if (MapPrep.preparing) null else Ui.text("skysmapexposer.settings.go_over_whole_map") },
                    active = { Session.current != null },
                ) {
                    if (MapPrep.preparing) {
                        MapPrep.cancel()
                        prepareSaid = Ui.text("skysmapexposer.settings.stopped_what_done_stays")
                    } else {
                        prepareSaid = Session.current?.let { MapPrep.start(it, MapMods.adapter?.shownDimension()) } ?: ""
                    }
                }
                +StatusEntry({ prepareLine() })
            }
            +group("skysmapexposer.settings.checking_bluemap", false) {
                +choice("skysmapexposer.settings.check_tiles", "skysmapexposer.settings.check_tiles_tip", "tileCheckMinutes", TILE_CHECK_CHOICES) { minutes ->
                    if (minutes % 60 == 0) Ui.plural("skysmapexposer.settings.every_hours", minutes / 60) else Ui.plural("skysmapexposer.settings.every_minutes", minutes)
                }
                +choice("skysmapexposer.settings.full_download", "skysmapexposer.settings.full_download_tip", "fullDownloadHours", Config.FULL_DOWNLOAD_CHOICES, ::everyLabel)
            }
        }

        /** [mb] as a size, or that there is no limit for 0. */
        private fun sizeLabel(mb: Int): String = if (mb == 0) Ui.text("skysmapexposer.settings.no_limit") else TileCache.megabytes(mb * MB)

        private fun prepareLine(): String = MapPrep.status() ?: prepareSaid.ifEmpty {
            Ui.text(if (Session.current == null) "skysmapexposer.common.no_bluemap" else "skysmapexposer.settings.not_preparing_map_now")
        }

        /** "Every 3 days" for 72 hours; "Off" for 0. */
        private fun everyLabel(hours: Int): String = when {
            hours == 0 -> Ui.text("skysmapexposer.settings.off")
            hours % 168 == 0 -> Ui.plural("skysmapexposer.settings.every_weeks", hours / 168)
            hours % 24 == 0 -> Ui.plural("skysmapexposer.settings.every_days", hours / 24)
            else -> Ui.plural("skysmapexposer.settings.every_hours", hours)
        }

        /** Counts the tile cache on another thread, so a big cache does not freeze the screen. */
        private fun countCache() {
            val asked = clears
            val session = Session.current
            val root = minecraft.gameDirectory.toPath().resolve("skysmapexposer")
            background("SkysMapExposer cache size") {
                val line = try {
                    val all = TileCache.measureAll(root)
                    if (session == null) Ui.text("skysmapexposer.settings.tile_cache_all_servers", all)
                    else Ui.text("skysmapexposer.settings.tile_cache_here_for", TileCache.measure(session.blueMapFolder.resolve("tiles")), all)
                } catch (e: Exception) {
                    Ui.text("skysmapexposer.settings.tile_cache_could_not", e.said)
                }
                minecraft.execute { if (asked == clears) cacheLine = line }
            }
        }

        // ---- Chat ----

        private var declinedNote = ""

        private fun chatTab() = tab("skysmapexposer.settings.chat") {
            +hint("skysmapexposer.settings.chat_intro")
            +toggle("skysmapexposer.settings.chat_positions", "skysmapexposer.settings.chat_positions_tip", "chatPositions")
            +toggle("skysmapexposer.settings.cave_notice", "skysmapexposer.settings.cave_notice_tip", "caveNotice")
            +toggle("skysmapexposer.settings.progress_lines", "skysmapexposer.settings.progress_lines_tip", "progressLines")
            +toggle("skysmapexposer.settings.progress_boss_bar", "skysmapexposer.settings.progress_boss_bar_tip", "progressBossBar")
            +toggle("skysmapexposer.settings.update_check", "skysmapexposer.settings.update_check_tip", "updateCheck")
            +toggle("skysmapexposer.settings.setup_prompt", "skysmapexposer.settings.setup_prompt_tip", "setupPrompt")
            +ButtonsEntry(
                { Component.literal(Ui.plural("skysmapexposer.settings.turned_down", Config.setupDeclined.size)) },
                listOf(
                    RowButton(
                        text = { Ui.text("skysmapexposer.settings.ask_again") },
                        tip = { Ui.text("skysmapexposer.settings.ask_declined_again_tip") },
                        active = { Config.setupDeclined.isNotEmpty() },
                    ) {
                        declinedNote = Ui.plural("skysmapexposer.settings.declined_forgotten", Config.setupDeclined.size)
                        Config.setupDeclined.clear()
                        Config.save()
                        SetupPrompt.askAgain()
                    },
                ),
            )
            +StatusEntry({ declinedNote })
        }

        // ---- Saving ----

        /** **Save**, after each entry has put its value into [edits]: puts into effect what was changed, and starts the server again only if its own settings changed. */
        private fun save() {
            if (Config.seaFloorHires && !edits.get<Boolean>("seaFloorHires")) Session.current?.seaFloor?.clear()
            edits.apply()
            applyFarMods()
            if (!TerrainFill.running) TerrainFill.radius = chosenRadius()
            rows.forEach { it.applyOnMaps() }
            Config.servers = rows.mapNotNull { it.toServer() }
            // A failed save would otherwise be lost at the next restart without a word.
            BackupLimit.look()
            if (!Config.trySave()) Ui.tell(Ui.text("skysmapexposer.chat.settings_save_failed"))
            // Start again, as if just joined, only if what this server's session is built on changed:
            // that drops every tile, marker and icon in memory. Everything else is read as it is drawn.
            val serverAfter = connectedAddress?.let(Config::serverFor)?.let(SettingsCheck::serverKey)
            if (connectedAddress != null && serverAfter != serverBefore) {
                Session.settingsChanged(connectedAddress)
            } else {
                // Switching background preparation on or off takes effect at once.
                val session = Session.current
                if (session != null && Config.prepareMap && !prepareWasOn && !MapPrep.preparing) MapPrep.start(session, MapMods.adapter?.shownDimension())
                if (!Config.prepareMap && prepareWasOn && MapPrep.preparing) MapPrep.cancel()
            }
        }

        /** A text row's box, to put text in it (Cloth Config's own setValue is deprecated) or move its cursor. */
        private fun StringListEntry.box(): EditBox? = children().firstNotNullOfOrNull { it as? EditBox }
    }

    private val TILE_CHECK_CHOICES = listOf(1, 5, 10, 15, 30, 60, 120, 360, 720, 1440)
    private val MARKER_REFRESH_CHOICES = listOf(5, 10, 15, 30, 60, 120, 300, 600)
    private val TEXTURE_CHOICES = listOf(64, 128, 256, 512, 1024, 2048, 4096, 8192)
    private val CACHE_CHOICES = listOf(256, 512, 1024, 2048, 4096, 8192, 16384, 0)
    private const val MB = 1024L * 1024L
    private val SCALE_MIN = (Config.MIN_SCALE * 100).roundToInt()
    private val SCALE_MAX = (Config.MAX_SCALE * 100).roundToInt()
}
