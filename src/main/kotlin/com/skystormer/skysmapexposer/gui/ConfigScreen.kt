package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.MenuLayout
import com.skystormer.skysmapexposer.BlueMap
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Seasons
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapPrep
import com.skystormer.skysmapexposer.TileCache
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.DownloadOffer
import com.skystormer.skysmapexposer.SettingsCheck
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.VoxyLiveSync
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.AbstractSliderButton
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.CycleButton
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.MultiLineTextWidget
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import kotlin.math.roundToInt
import kotlin.reflect.KProperty0

/**
 * Everything in `config/skysmapexposer.json`, without typing in chat or editing the file, on four
 * tabs: Map (what is shown, and how big), Server (where BlueMap is, and downloading from it), Tiles
 * (preparing the map in the background, and the tile cache) and
 * Experimental (settings that may get you in trouble, off unless you turn them on).
 *
 * The Server tab opens on the server you are connected to: its BlueMap address, which BlueMap map to use for each
 * dimension and whether its terrain is used, and the date before which your own overworld map is
 * covered regardless (for a map left over from a previous season). On a server not set up yet it
 * starts a new entry with that server's address filled in, and "Find maps" asks the BlueMap which
 * maps it has. Done saves and applies at once.
 *
 * Built from plain vanilla widgets rather than a config library, like About Face Easy Place's.
 */
class ConfigScreen(private val parent: Screen) : FramedScreen(Component.translatable("skysmapexposer.settings.skys_map_exposer")) {

    /** A server entry being edited. Kept across [rebuildWidgets], which switching server causes. */
    private class Draft(
        var addresses: String,
        var url: String,
        val maps: MutableMap<String, String>,
        val off: MutableSet<String>,
        var coverOverworld: String,
        val otherCover: Map<String, Long>,
    )

    private val connectedAddress: String? = MapExposerClient.addressOf(Minecraft.getInstance())

    private val drafts: MutableList<Draft> = Config.servers.map { server ->
        Draft(
            addresses = server.addresses.joinToString(", "),
            url = server.url,
            maps = server.maps.toMutableMap(),
            off = server.off.toMutableSet(),
            coverOverworld = server.coverBefore[Config.OVERWORLD]?.let(::formatTime) ?: "",
            otherCover = server.coverBefore - Config.OVERWORLD,
        )
    }.toMutableList()

    /** The tabs, their titles looked up when shown so they follow the game's language. */
    private enum class Page(private val key: String) {
        MAP("skysmapexposer.settings.map"),
        SERVER("skysmapexposer.settings.server"),
        TILES("skysmapexposer.settings.tiles"),
        EXPERIMENTAL("skysmapexposer.settings.experimental"),
        ;

        val title: String get() = Ui.text(key)
    }

    private var page = Page.MAP
    /** The settings as changed here, put into effect by Done. */
    private val edits = Config.edits()
    /** Typed as text, so a half-typed number is kept until Done checks it. */
    private var staleDays = ServerFields.formatDays(Config.staleDays)
    private var message: Component = Component.literal((Session.current?.let { MapExposerClient.textureMemory(it) + ". " } ?: "") + (MapMods.adapter?.summary() ?: ""))
    private var selected: Int = pickInitialServer() // after message, which it may replace

    /** Everything as it was on opening, to tell whether Cancel throws anything away. */
    private val initial = state()

    /** Switched live by the Experimental tab, so put back by Cancel. */
    private val fillOffBefore = Config.fillOff.toSet()
    private val fillSourceBefore = Config.terrainFillSource

    /** The connected server's settings on opening: the session starts again only if they change. */
    private val serverBefore = connectedAddress?.let(Config::serverFor)?.let(::describeServer)

    /** What Done or Escape found wrong, shown until fixed: where it is, and which box. */
    private class Problem(val page: Page, val server: Int, val field: SettingsCheck.Field)

    private var problem: Problem? = null
    private var problemText: String? = null

    override val cancellable = true

    // Only the boxes of the tab showing exist; the other tab's are null.
    private var staleBox: EditBox? = null
    private var coverBox: EditBox? = null
    private var addressBox: EditBox? = null
    private var urlBox: EditBox? = null
    private val mapBoxes = HashMap<String, EditBox>()
    private var messageWidget: MultiLineTextWidget? = null

    private fun newDraft(address: String) =
        Draft(address, "", mutableMapOf(), mutableSetOf(Config.NETHER), "", emptyMap())

    /** The entry for the server you are on, or a new one for it, or the first. */
    private fun pickInitialServer(): Int {
        val here = connectedAddress
        if (here != null) {
            val wanted = Config.normalise(here)
            val index = drafts.indexOfFirst { draft -> ServerFields.splitAddresses(draft.addresses).any { Config.normalise(it) == wanted } }
            if (index >= 0) return index
            drafts.add(newDraft(here))
            message = Component.translatable("skysmapexposer.settings.not_set_up_yet", here)
            page = Page.SERVER
            return drafts.size - 1
        }
        if (drafts.isEmpty()) drafts.add(newDraft(""))
        return 0
    }

    override val resetTip = Ui.text("skysmapexposer.settings.puts_map_tabs_switches")

    override fun resetToDefaults() {
        keepEdits()
        edits.reset(
            Config::enabled, Config::showMarkers, Config::showOutlines, Config::showPlayers, Config::minimapPlayers,
            Config::minimapShrinkChunks, Config::worldMapMarkerScale, Config::playerHeadScale, Config::minimapHeadScale,
            Config::minimapMarkerScale, Config::otherDimensionCoords, Config::otherDimensionArrow, Config::minimapBiomes, Config::pings,
            Config::matchWaypointsToDimension, Config::guessBiomes, Config::downloadQuality, Config::preferBlueMapTerrain,
        )
        staleDays = ServerFields.formatDays(edits.default(Config::staleDays))
    }

    override fun content(top: Int) {
        staleBox = null; coverBox = null; addressBox = null; urlBox = null; messageWidget = null; fillWidget = null; voxySyncWidget = null; worldMapSyncWidget = null; prepareWidget = null; cacheWidget = null
        mapBoxes.clear()
        val left = width / 2 - WIDTH / 2
        var y = top

        // The tabs: the one showing is greyed out.
        val tabs = Columns(left, Page.entries.size)
        Page.entries.forEachIndexed { i, tab -> button(tabs.x(i), y, tabs.width(i), tab.title) { switchPage(tab) }.active = tab != page }
        y += ROW + GAP * 3

        // Why Done did not save, above whichever tab it is on.
        problemText?.let { text -> y = note(left, y, Component.literal(text).withColor(PROBLEM_COLOUR)) + GAP * 3 }

        when (page) {
            Page.MAP -> mapPage(left, y)
            Page.SERVER -> serverPage(left, y)
            Page.TILES -> tilesPage(left, y)
            Page.EXPERIMENTAL -> experimentalPage(left, y)
        }
        // The box with the problem stands out, with the cursor in it.
        problem?.takeIf { it.page == page && (it.page != Page.SERVER || it.server == selected) }?.let { p ->
            val box = when (p.field) {
                SettingsCheck.Field.STALE -> staleBox
                SettingsCheck.Field.ADDRESS -> addressBox
                SettingsCheck.Field.URL -> urlBox
                SettingsCheck.Field.COVER -> coverBox
            } ?: return@let
            box.setTextColor(PROBLEM_COLOUR)
            focused = box
        }
    }

    /** Settings that may get you in trouble on some servers, off as the mod comes, and the ping sound. */
    private fun experimentalPage(left: Int, top: Int) {
        var y = top
        note(left, y, Component.translatable("skysmapexposer.settings.these_may_get_you"))
        y += font.lineHeight * 2 + GAP * 2
        val floor = CycleButton.builder<Boolean>({ Component.literal(if (it) Ui.text("skysmapexposer.settings.high_res") else Ui.text("skysmapexposer.settings.low_res")) }, edits[Config::seaFloorHires])
            .withValues(false, true)
            .create(left, y, WIDTH, ROW, Component.translatable("skysmapexposer.settings.sea_floor")) { _, value -> edits[Config::seaFloorHires] = value }
        floor.setTooltip(SafeTooltip.of(
            Ui.text("skysmapexposer.settings.low_res_sea_from")))
        addRenderableWidget(floor)
        y += ROW + GAP
        addRenderableWidget(toggle(left, y, WIDTH, Ui.text("skysmapexposer.settings.ping_sound"), Config::pingSound,
            Ui.text("skysmapexposer.settings.play_bell_when_ping")))
        y += ROW + GAP
        addRenderableWidget(toggle(left, y, WIDTH, Ui.text("skysmapexposer.settings.ping_key_double_press"), Config::pingDoublePressNear,
            Ui.text("skysmapexposer.settings.while_block_creature_litematica")))
        y += ROW + GAP * 3
        terrainFillRows(left, y)
    }

    /**
     * Filling Bobby, Voxy and Distant Horizons from BlueMap's 3D map ([TerrainFill]): which of them
     * are installed, how far, and a start/stop button, with how it is going underneath.
     */
    private fun terrainFillRows(left: Int, top: Int) {
        var y = top
        val installed = FillTarget.installed()
        val chosen = FillTarget.chosen()
        val about = when {
            installed.isEmpty() -> Ui.text("skysmapexposer.settings.far_terrain_from_bluemap")
            chosen.isEmpty() -> Ui.text("skysmapexposer.settings.far_terrain_switch_on_mods")
            else -> Ui.plural("skysmapexposer.settings.fill_with", chosen.size, chosen.joinToString(Ui.text("skysmapexposer.settings.and")))
        }
        // As many lines as the text wraps to, so the buttons never sit on it.
        y = note(left, y, Component.literal(about)) + GAP * 2
        // One switch per installed mod, so only the ones you want are filled.
        if (installed.isNotEmpty()) {
            val mods = Columns(left, installed.size)
            installed.forEachIndexed { i, mod ->
                addRenderableWidget(toggle(mods.x(i), y, mods.width(i), mod, mod !in Config.fillOff,
                    Ui.text("skysmapexposer.settings.whether_fill_gives_terrain", mod)) { on ->
                    if (on) Config.fillOff.remove(mod) else Config.fillOff.add(mod)
                    rebuildWidgets()
                }.also { it.active = !TerrainFill.running })
            }
            y += ROW + GAP
            val source = CycleButton.builder<Config.TerrainFillSource>({ Component.literal(it.label) }, Config.terrainFillSource)
                .withValues(Config.TerrainFillSource.entries.toList())
                .create(left, y, WIDTH, ROW, Component.translatable("skysmapexposer.settings.fill_source")) { _, value ->
                    Config.terrainFillSource = value
                    rebuildWidgets()
                }
            source.setTooltip(SafeTooltip.of(Ui.text("skysmapexposer.settings.fill_source_tip")))
            source.active = chosen.isNotEmpty() && !TerrainFill.running
            addRenderableWidget(source)
            y += ROW + GAP
        }
        val halves = Columns(left, 2)
        val size = CycleButton.builder<Int>({
            if (it == 0) Component.translatable("skysmapexposer.settings.full_bluemap")
            else Component.translatable("skysmapexposer.settings.blocks", it)
        }, TerrainFill.radius)
            .withValues(TerrainFill.RADII)
            .create(left, y, halves.width(0), ROW, Component.translatable("skysmapexposer.settings.around_you")) { _, value -> TerrainFill.radius = value }
        size.setTooltip(SafeTooltip.of(
            Ui.text("skysmapexposer.settings.how_far_from_where")))
        size.active = chosen.isNotEmpty() && !TerrainFill.running
        addRenderableWidget(size)
        val button = if (TerrainFill.running) {
            button(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.stop_filling")) { TerrainFill.cancel(); rebuildWidgets() }
        } else {
            // Known not to work here: greyed out, saying why.
            button(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.fill_from_bluemap"), TerrainFill.knownProblem() ?: (
                Ui.text("skysmapexposer.settings.rebuilds_chunks_around_you", chosen.joinToString(Ui.text("skysmapexposer.settings.and")).ifEmpty { Ui.text("skysmapexposer.settings.mods_switched_on_above") }))) { askToFill() }
        }
        button.active = TerrainFill.running || (chosen.isNotEmpty() && TerrainFill.knownProblem() == null && !checkingFill)
        y += ROW + GAP
        fillWidget = status(left, y, TerrainFill.status() ?: fillStatus, 3)
        y += font.lineHeight * 3 + GAP * 2
        val hasVoxy = "Voxy" in installed
        val hasWorldMap = MapMods.any
        if (hasVoxy || hasWorldMap) {
            when {
                hasVoxy && hasWorldMap -> {
                    addRenderableWidget(toggle(halves.x(0), y, halves.width(0), Ui.text("skysmapexposer.settings.voxy_live_sync"), Config::voxyLiveSync,
                        Ui.text("skysmapexposer.settings.voxy_live_sync_tip")))
                    addRenderableWidget(toggle(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.worldmap_live_sync"), Config::worldMapLiveSync,
                        Ui.text("skysmapexposer.settings.worldmap_live_sync_tip")))
                    y += ROW + GAP
                }
                hasVoxy -> {
                    addRenderableWidget(toggle(halves.x(0), y, halves.width(0), Ui.text("skysmapexposer.settings.voxy_live_sync"), Config::voxyLiveSync,
                        Ui.text("skysmapexposer.settings.voxy_live_sync_tip")))
                }
                else -> {
                    addRenderableWidget(toggle(halves.x(0), y, halves.width(0), Ui.text("skysmapexposer.settings.worldmap_live_sync"), Config::worldMapLiveSync,
                        Ui.text("skysmapexposer.settings.worldmap_live_sync_tip")))
                }
            }
            val syncRadiusBtn = CycleButton.builder<Int>({
                if (it == 0) Component.translatable("skysmapexposer.settings.full_bluemap")
                else Component.translatable("skysmapexposer.settings.blocks", it)
            }, edits[Config::voxySyncRadius])
                .withValues(Config.VOXY_SYNC_RADII)
                .create(if (hasVoxy && hasWorldMap) left else halves.x(1), y, if (hasVoxy && hasWorldMap) WIDTH else halves.width(1), ROW, Component.translatable("skysmapexposer.settings.voxy_sync_radius")) { _, value ->
                    edits[Config::voxySyncRadius] = value
                }
            syncRadiusBtn.setTooltip(SafeTooltip.of(Ui.text("skysmapexposer.settings.voxy_sync_radius_tip")))
            addRenderableWidget(syncRadiusBtn)
            y += ROW + GAP
            if (hasVoxy) {
                voxySyncWidget = status(left, y, voxySyncLine(), 2)
                y += font.lineHeight * 2 + GAP
            }
            if (hasWorldMap) {
                worldMapSyncWidget = status(left, y, worldMapSyncLine(), 2)
            }
        }
    }

    private fun voxySyncLine(): String =
        VoxyLiveSync.status() ?: if (edits[Config::voxyLiveSync]) {
            val r = edits[Config::voxySyncRadius]
            if (r == 0) Ui.text("skysmapexposer.voxy.sync_idle_full")
            else Ui.text("skysmapexposer.voxy.sync_idle", r)
        } else Ui.text("skysmapexposer.settings.voxy_sync_off")

    private fun worldMapSyncLine(): String = when {
        !MapMods.any -> Ui.text("skysmapexposer.worldmap.no_map_mod")
        edits[Config::worldMapLiveSync] && MapMods.adapter?.canLiveSync != true -> Ui.text("skysmapexposer.worldmap.singleplayer_xaero")
        else -> VoxyLiveSync.worldMapStatus() ?: if (edits[Config::worldMapLiveSync]) {
            val r = edits[Config::voxySyncRadius]
            if (r == 0) Ui.text("skysmapexposer.worldmap.sync_idle_full")
            else Ui.text("skysmapexposer.worldmap.sync_idle", r)
        } else Ui.text("skysmapexposer.settings.worldmap_sync_off")
    }

    private var fillStatus = ""
    private var fillWidget: MultiLineTextWidget? = null
    private var voxySyncWidget: MultiLineTextWidget? = null
    private var worldMapSyncWidget: MultiLineTextWidget? = null
    private var checkingFill = false

    /**
     * "Fill from BlueMap": checks first that BlueMap has usable tiles here, then shows how much it
     * would download and that it cannot be undone, and starts only on **Start**.
     */
    private fun askToFill() {
        // Nothing to fill here: say so, rather than estimate and ask about a fill that cannot start.
        TerrainFill.cannotStart()?.let {
            fillStatus = it
            rebuildWidgets()
            return
        }
        checkingFill = true
        fillStatus = Ui.text("skysmapexposer.settings.checking_bluemap_tiles")
        rebuildWidgets()
        TerrainFill.check { problem, estimate ->
            checkingFill = false
            if (problem != null || estimate == null) {
                fillStatus = problem ?: ""
                if (minecraft.gui.screen() === this) rebuildWidgets()
                return@check
            }
            if (minecraft.gui.screen() !== this) return@check
            minecraft.gui.setScreen(ConfirmScreen(
                { start ->
                    if (start) {
                        fillStatus = TerrainFill.start()
                        Log.info("Terrain fill: {}", fillStatus)
                    } else {
                        fillStatus = Ui.text("skysmapexposer.settings.not_started_nothing_was")
                    }
                    minecraft.gui.setScreen(this)
                },
                Component.translatable("skysmapexposer.settings.fill_from_bluemap_ask"),
                Component.literal(estimate.text),
                Component.translatable("skysmapexposer.settings.start"),
                CommonComponents.GUI_CANCEL,
            ))
        }
    }
    private var fillWasRunning = TerrainFill.running

    private var prepareWidget: MultiLineTextWidget? = null
    private var prepareWasRunning = MapPrep.running
    private var prepareSaid = ""
    private var cacheWidget: MultiLineTextWidget? = null
    private var cacheLine = Ui.text("skysmapexposer.settings.tile_cache_counting")
    private var cacheCounted = false

    override fun tick() {
        super.tick()
        fillWidget?.setMessage(Component.literal(TerrainFill.status() ?: fillStatus))
        voxySyncWidget?.setMessage(Component.literal(voxySyncLine()))
        worldMapSyncWidget?.setMessage(Component.literal(worldMapSyncLine()))
        prepareWidget?.setMessage(Component.literal(prepareLine()))
        cacheWidget?.setMessage(Component.literal(cacheLine))
        // The buttons turn back from Stop when the fill or the preparation ends.
        if (fillWasRunning != TerrainFill.running) {
            fillWasRunning = TerrainFill.running
            if (page == Page.EXPERIMENTAL) rebuildWidgets()
        }
        if (prepareWasRunning != MapPrep.running) {
            prepareWasRunning = MapPrep.running
            if (page == Page.TILES) rebuildWidgets()
        }
    }

    private fun prepareLine(): String = MapPrep.status() ?: prepareSaid.ifEmpty {
        if (Session.current == null) Ui.text("skysmapexposer.settings.not_on_server_with") else Ui.text("skysmapexposer.settings.not_preparing_map_now")
    }

    /** "Every 3 days" for 72 hours; "Off" for 0. */
    private fun everyLabel(hours: Int): String = when {
        hours == 0 -> Ui.text("skysmapexposer.settings.off")
        hours % 168 == 0 -> Ui.plural("skysmapexposer.settings.every_weeks", hours / 168)
        hours % 24 == 0 -> Ui.plural("skysmapexposer.settings.every_days", hours / 24)
        else -> Ui.text("skysmapexposer.settings.every_hours", hours)
    }

    /** Preparing the whole map in the background, how often tiles are downloaded whole, the video memory tiles hold, and the tile cache on disk. */
    private fun tilesPage(left: Int, top: Int) {
        var y = top
        val halves = Columns(left, 2)
        val session = Session.current
        addRenderableWidget(toggle(left, y, halves.width(0), Ui.text("skysmapexposer.settings.prepare_map"), Config::prepareMap,
            Ui.text("skysmapexposer.settings.after_you_join_download")))
        val button = if (MapPrep.running) {
            button(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.stop_preparing")) { MapPrep.cancel(); prepareSaid = Ui.text("skysmapexposer.settings.stopped_what_done_stays"); rebuildWidgets() }
        } else {
            button(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.prepare_now"), Ui.text("skysmapexposer.settings.go_over_whole_map")) {
                prepareSaid = session?.let { MapPrep.start(it, MapMods.adapter?.shownDimension(), manual = true) } ?: ""
                rebuildWidgets()
            }
        }
        button.active = session != null
        y += ROW + GAP
        prepareWidget = status(left, y, prepareLine(), 2)
        y += font.lineHeight * 2 + GAP * 2

        val hours = edits[Config::fullDownloadHours]
        val choices = (Config.FULL_DOWNLOAD_CHOICES + hours).distinct().sortedBy { if (it == 0) Int.MAX_VALUE else it }
        val full = CycleButton.builder<Int>({ Component.literal(everyLabel(it)) }, hours)
            .withValues(choices)
            .create(left, y, WIDTH, ROW, Component.translatable("skysmapexposer.settings.full_download")) { _, value -> edits[Config::fullDownloadHours] = value }
        full.setTooltip(SafeTooltip.of(
            Ui.text("skysmapexposer.settings.every_minutes_tile_on", Config.tileCheckMinutes)))
        addRenderableWidget(full)
        y += ROW + GAP * 3

        val memory = session?.let { MapExposerClient.textureMemory(it) } ?: Ui.text("skysmapexposer.settings.texture_memory_not_on")
        status(left, y, memory, 2)
        y += font.lineHeight * 2 + GAP * 3

        if (!cacheCounted) {
            cacheCounted = true
            countCache()
        }
        cacheWidget = status(left, y, cacheLine, 2)
        y += font.lineHeight * 2 + GAP
        button(left, y, WIDTH, Ui.text("skysmapexposer.settings.clear_tile_cache"),
            Ui.text("skysmapexposer.settings.deletes_bluemaps_tiles_kept")) {
            cacheLine = Ui.text("skysmapexposer.settings.clearing_tile_cache")
            session?.clearTiles { said ->
                cacheLine = said
                countCache()
            }
        }.active = session != null
    }

    /** Counts the tile cache on another thread, so a big cache does not freeze the screen. */
    private fun countCache() {
        val session = Session.current
        val root = minecraft.gameDirectory.toPath().resolve("skysmapexposer")
        background("SkysMapExposer cache size") {
            val line = try {
                val all = TileCache.measureAll(root)
                if (session == null) Ui.text("skysmapexposer.settings.tile_cache_all_servers", all)
                else Ui.text("skysmapexposer.settings.tile_cache_here_for", TileCache.measure(session.folder.resolve("tiles")), all)
            } catch (e: Exception) {
                Ui.text("skysmapexposer.settings.tile_cache_could_not", e.message ?: e.javaClass.simpleName)
            }
            minecraft.execute { cacheLine = line }
        }
    }

    /** What is shown on the maps, how big, and the players. */
    private fun mapPage(left: Int, top: Int) {
        var y = top
        val halves = Columns(left, 2)
        val quarters = Columns(left, 4)

        addRenderableWidget(toggle(quarters.x(0), y, quarters.width(0), Ui.text("skysmapexposer.settings.terrain"), Config::enabled, Ui.text("skysmapexposer.settings.fill_in_your_map")))
        addRenderableWidget(toggle(quarters.x(1), y, quarters.width(1), Ui.text("skysmapexposer.settings.markers"), Config::showMarkers, Ui.text("skysmapexposer.settings.show_bluemaps_markers_shops")))
        addRenderableWidget(toggle(quarters.x(2), y, quarters.width(2), Ui.text("skysmapexposer.settings.borders"), Config::showOutlines, Ui.text("skysmapexposer.settings.draw_bluemaps_world_border")))
        addRenderableWidget(toggle(quarters.x(3), y, quarters.width(3), Ui.text("skysmapexposer.settings.players"), Config::showPlayers, Ui.text("skysmapexposer.settings.show_other_players_bluemap")))
        y += ROW + GAP

        addRenderableWidget(toggle(left, y, halves.width(0), Ui.text("skysmapexposer.settings.other_dimension_xz"), Config::otherDimensionCoords,
            Ui.text("skysmapexposer.settings.on_world_map_under")))
        addRenderableWidget(toggle(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.other_dimension_arrow"), Config::otherDimensionArrow,
            Ui.text("skysmapexposer.settings.your_arrow_on_full")))
        y += ROW + GAP

        addRenderableWidget(toggle(left, y, halves.width(0), Ui.text("skysmapexposer.settings.minimap_tint"), Config::minimapBiomes,
            Ui.text("skysmapexposer.settings.biomes_picked_in_map")))
        addRenderableWidget(toggle(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.pings"), Config::pings,
            Ui.text("skysmapexposer.settings.show_spots_players_you")))
        y += ROW + GAP

        addRenderableWidget(toggle(left, y, halves.width(0), Ui.text("skysmapexposer.settings.waypoints_follow_map"), Config::matchWaypointsToDimension,
            Ui.text("skysmapexposer.settings.world_map_shows_waypoints")))
        val minimapChoice = CycleButton.builder<Config.MinimapPlayers>({ Component.literal(it.label) }, edits[Config::minimapPlayers])
            .withValues(Config.MinimapPlayers.entries.toList())
            .displayOnlyValue()
            .create(halves.x(1), y, halves.width(1), ROW, Component.translatable("skysmapexposer.settings.minimap_players")) { _, value -> edits[Config::minimapPlayers] = value }
        minimapChoice.setTooltip(SafeTooltip.of(
            Ui.text("skysmapexposer.settings.which_players_minimap_shows")
        ))
        addRenderableWidget(minimapChoice)
        y += ROW + GAP
        addRenderableWidget(toggle(left, y, WIDTH, Ui.text("skysmapexposer.settings.prefer_bluemap_terrain"), Config::preferBlueMapTerrain,
            Ui.text("skysmapexposer.settings.prefer_bluemap_terrain_tip")))
        y += ROW + GAP * 3

        // How old your map may get, and how far minimap markers reach.
        val staleLabel = 80
        val staleBoxWidth = 28
        label(left, y, staleLabel, Ui.text("skysmapexposer.settings.replace_after"))
        staleBox = field(left + staleLabel, y, staleBoxWidth, staleDays, "7").also {
            it.setTooltip(SafeTooltip.of(
                Ui.text("skysmapexposer.settings.days_before_your_own")
            ))
        }
        label(left + staleLabel + staleBoxWidth + 4, y, 26, Ui.text("skysmapexposer.settings.days"))
        val sliderLeft = left + staleLabel + staleBoxWidth + 32
        addRenderableWidget(StepSlider(sliderLeft, y, left + WIDTH - sliderLeft, Config.MIN_SHRINK_CHUNKS.toDouble(), Config.MAX_SHRINK_CHUNKS.toDouble(), 1.0,
            edits[Config::minimapShrinkChunks].toDouble(), { Ui.text("skysmapexposer.settings.markers_within_chunks", it.roundToInt()) },
            Ui.text("skysmapexposer.settings.bluemap_markers_show_on"),
        ) { edits[Config::minimapShrinkChunks] = it.roundToInt() })
        y += ROW + GAP

        // Sizes: markers and players' heads, on the world map and on the minimap, each on its own.
        addRenderableWidget(scaleSlider(halves.x(0), y, halves.width(0), Ui.text("skysmapexposer.settings.map_icons"), Config::worldMapMarkerScale,
            Ui.text("skysmapexposer.settings.size_bluemaps_markers_on")))
        addRenderableWidget(scaleSlider(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.map_heads"), Config::playerHeadScale,
            Ui.text("skysmapexposer.settings.size_other_players_heads")))
        y += ROW + GAP
        addRenderableWidget(scaleSlider(halves.x(0), y, halves.width(0), Ui.text("skysmapexposer.settings.minimap_icons"), Config::minimapMarkerScale,
            Ui.text("skysmapexposer.settings.minimap_marker_size_tip")))
        addRenderableWidget(scaleSlider(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.minimap_heads"), Config::minimapHeadScale,
            Ui.text("skysmapexposer.settings.minimap_head_size_tip")))
        y += ROW + GAP * 3

        button(halves.x(0), y, halves.width(0), Ui.text("skysmapexposer.settings.players_button"), Ui.text("skysmapexposer.settings.everyone_bluemap_can_see")) {
            minecraft.gui.setScreen(PlayerListScreen(this))
        }
        val menuMap = if (MapMods.xaeroWorldMap) MenuLayout.XAERO else MenuLayout.JOURNEYMAP
        button(halves.x(1), y, halves.width(1), Ui.text("skysmapexposer.settings.edit_right_click_menu"),
            Ui.text("skysmapexposer.settings.world_maps_right_click")) {
            minecraft.gui.setScreen(MenuEditScreen(this, menuMap))
        }.active = MapMods.any
    }

    /** Where this server's BlueMap is, which of its maps to use, and downloading from it. */
    private fun serverPage(left: Int, top: Int) {
        var y = top
        val labelWidth = 96
        val fieldLeft = left + labelWidth
        val fieldWidth = WIDTH - labelWidth
        val switchWidth = 48

        val choices = drafts.indices.toList() + NEW
        addRenderableWidget(
            CycleButton.builder<Int>({ index -> Component.literal(if (index == NEW) Ui.text("skysmapexposer.settings.add_server") else describe(drafts[index])) }, selected)
                .withValues(choices)
                .create(left, y, WIDTH, ROW, Component.translatable("skysmapexposer.settings.server")) { _, index -> switchTo(index) }
        )
        y += ROW + GAP

        val draft = drafts[selected]
        label(left, y, labelWidth, Ui.text("skysmapexposer.settings.server_address"))
        addressBox = field(fieldLeft, y, fieldWidth, draft.addresses, "play.example.com, 1.2.3.4").also {
            it.setTooltip(SafeTooltip.of(
                Ui.text("skysmapexposer.settings.every_name_you_join")
            ))
        }
        y += ROW + GAP
        label(left, y, labelWidth, Ui.text("skysmapexposer.settings.bluemap_address"))
        urlBox = field(fieldLeft, y, fieldWidth, draft.url, "https://map.example.com/").also {
            it.setTooltip(SafeTooltip.of(
                Ui.text("skysmapexposer.settings.web_address_servers_bluemap")
            ))
        }
        y += ROW + GAP

        for (dimension in DIMENSIONS) {
            val name = Ui.dimensionName(dimension) ?: dimension
            label(left, y, labelWidth, Ui.text("skysmapexposer.settings.map_of", name))
            val box = field(fieldLeft, y, fieldWidth - switchWidth - GAP, draft.maps[dimension] ?: "", Ui.text("skysmapexposer.settings.blank_none"))
            box.setTooltip(SafeTooltip.of(
                Ui.text("skysmapexposer.settings.which_bluemap_map_shows", name)
            ))
            mapBoxes[dimension] = box
            val terrain = CycleButton.onOffBuilder(dimension !in draft.off)
                .displayOnlyValue()
                .create(left + WIDTH - switchWidth, y, switchWidth, ROW, Component.translatable("skysmapexposer.settings.terrain_of", name)) { _, on ->
                    if (on) draft.off.remove(dimension) else draft.off.add(dimension)
                }
            terrain.setTooltip(SafeTooltip.of(Ui.text("skysmapexposer.settings.fill_in_with_this", name)))
            addRenderableWidget(terrain)
            y += ROW + GAP
        }

        label(left, y, labelWidth, Ui.text("skysmapexposer.settings.cover_map_before"))
        val cover = field(fieldLeft, y, fieldWidth - switchWidth - GAP, draft.coverOverworld, Ui.text("skysmapexposer.settings.blank_never"))
        cover.setTooltip(SafeTooltip.of(
            Ui.text("skysmapexposer.settings.your_overworld_map_from")
        ))
        coverBox = cover
        button(left + WIDTH - switchWidth, y, switchWidth, Ui.text("skysmapexposer.settings.now")) { cover.value = formatTime(System.currentTimeMillis()) }
        y += ROW + GAP

        addRenderableWidget(toggle(left, y, WIDTH, Ui.text("skysmapexposer.settings.downloads_guess_biomes"), Config::guessBiomes,
            Ui.text("skysmapexposer.settings.when_downloading_guess_biome")))
        y += ROW + GAP

        val quality = CycleButton.builder<Config.DownloadQuality>({ Component.literal(it.label) }, edits[Config::downloadQuality])
            .withValues(Config.DownloadQuality.entries.toList())
            .create(left, y, WIDTH, ROW, Component.translatable("skysmapexposer.settings.download_quality")) { _, value -> edits[Config::downloadQuality] = value }
        quality.setTooltip(SafeTooltip.of(Ui.text("skysmapexposer.settings.download_quality_tip")))
        addRenderableWidget(quality)
        y += ROW + GAP

        messageWidget = status(left, y, message, 2)
        y += font.lineHeight * 2 + GAP

        val thirds = Columns(left, 3)
        button(thirds.x(0), y, thirds.width(0), Ui.text("skysmapexposer.settings.find_maps")) { findMaps() }
        button(thirds.x(1), y, thirds.width(1), Ui.text("skysmapexposer.settings.remove_server")) { removeSelected() }
        downloadButton(thirds.x(2), y, thirds.width(2))
        // With an address and no maps picked yet, they are looked up at once, once per server shown.
        if (draft.url.isNotBlank() && DIMENSIONS.all { draft.maps[it].isNullOrBlank() } && autoFound.add(draft)) findMaps()
    }

    /** The servers whose maps were looked up on their own already, so it happens once each. */
    private val autoFound = HashSet<Any>()

    private fun switchPage(to: Page) {
        keepEdits()
        page = to
        rebuildWidgets()
    }

    private fun downloadButton(x: Int, y: Int, width: Int) {
        val downloading = MapMods.adapter?.downloadStatus()
        if (downloading != null) {
            button(x, y, width, Ui.text("skysmapexposer.settings.stop_download"), downloading) {
                MapMods.adapter?.cancelDownload()
                message = Component.translatable("skysmapexposer.settings.stopping_download_after_region")
                rebuildWidgets()
            }
            return
        }
        button(x, y, width, Ui.text("skysmapexposer.settings.download"),
            Ui.text("skysmapexposer.settings.saves_your_changes_asks")) { saveAndOfferDownload() }
            // Downloads write into the map's own files: Xaero's World Map or JourneyMap.
            .active = Session.current != null && MapMods.adapter?.canDownload == true
    }

    /** Saves as Done does, then, unless something stopped the save, asks in chat what to download ([DownloadOffer]). */
    private fun saveAndOfferDownload() {
        onClose()
        if (minecraft.gui.screen() === this) return
        val player = minecraft.player ?: return
        DownloadOffer.offer(player.blockX, player.blockZ, null, Ui.text("skysmapexposer.settings.512_block_region_you"))
    }

    /** A slider from [min] to [max] in steps of [step], reading [label] of the value. */
    private class StepSlider(
        x: Int, y: Int, width: Int, private val min: Double, private val max: Double, private val step: Double, initial: Double,
        private val label: (Double) -> String, explanation: String, private val onChange: (Double) -> Unit,
    ) : AbstractSliderButton(x, y, width, ROW, Component.empty(), (initial - min) / (max - min)) {
        init {
            updateMessage()
            setTooltip(SafeTooltip.of(explanation))
        }
        private val stepped get() = Math.round((min + value * (max - min)) / step) * step
        override fun updateMessage() { message = Component.literal(label(stepped)) }
        override fun applyValue() = onChange(stepped)
    }

    /** [count] columns across the screen's width from [left], [GAP] apart; the last takes what rounding leaves. */
    private class Columns(private val left: Int, private val count: Int) {
        private val each = (WIDTH - GAP * (count - 1)) / count
        fun x(i: Int) = left + i * (each + GAP)
        fun width(i: Int) = if (i < count - 1) each else WIDTH - (each + GAP) * i
    }

    private fun button(x: Int, y: Int, width: Int, text: String, explanation: String? = null, onPress: () -> Unit): Button =
        addRenderableWidget(Button.builder(Component.literal(text)) { onPress() }.bounds(x, y, width, ROW)
            .also { builder -> explanation?.let { builder.tooltip(SafeTooltip.of(it)) } }.build())

    /** Text across the screen's width, as many lines as it wraps to; where the next row can start. */
    private fun note(x: Int, y: Int, text: Component): Int {
        addRenderableWidget(MultiLineTextWidget(x, y, text, font).setMaxWidth(WIDTH))
        return y + font.lineHeight * font.split(text, WIDTH).size
    }

    /** A line of how something is going, up to [rows] lines, kept to be updated. */
    private fun status(x: Int, y: Int, text: String, rows: Int) = status(x, y, Component.literal(text), rows)
    private fun status(x: Int, y: Int, text: Component, rows: Int): MultiLineTextWidget =
        addRenderableWidget(MultiLineTextWidget(x, y + 1, text, font).setMaxWidth(WIDTH).setMaxRows(rows))

    private fun toggle(x: Int, y: Int, width: Int, name: String, value: Boolean, explanation: String, onChange: (Boolean) -> Unit): CycleButton<Boolean> =
        CycleButton.onOffBuilder(value).create(x, y, width, ROW, Component.literal(name)) { _, on -> onChange(on) }
            .also { it.setTooltip(SafeTooltip.of(explanation)) }

    /** An on/off switch for one of [edits]. */
    private fun toggle(x: Int, y: Int, width: Int, name: String, setting: KProperty0<Boolean>, explanation: String) =
        toggle(x, y, width, name, edits[setting], explanation) { edits[setting] = it }

    /** A size from 25% to 300%, in steps of 5%, for one of [edits]. */
    private fun scaleSlider(x: Int, y: Int, width: Int, name: String, setting: KProperty0<Float>, explanation: String) =
        StepSlider(x, y, width, Config.MIN_SCALE.toDouble(), Config.MAX_SCALE.toDouble(), 0.05, edits[setting].toDouble(),
            { "$name ${(it * 100).roundToInt()}%" }, explanation) { edits[setting] = it.toFloat() }

    private fun label(x: Int, y: Int, width: Int, text: String) {
        addRenderableWidget(StringWidget(x, y + 6, width, font.lineHeight, Component.literal(text), font))
    }

    private fun field(x: Int, y: Int, width: Int, value: String, hint: String): EditBox {
        val box = EditBox(font, x, y, width, ROW, Component.literal(hint))
        box.setMaxLength(256)
        box.setValue(value)
        box.setHint(Component.literal(hint))
        return addRenderableWidget(box)
    }

    /** Copies what is typed into the selected draft, before the widgets are thrown away. */
    private fun keepEdits() {
        staleBox?.let { staleDays = it.value }
        val draft = drafts[selected]
        addressBox?.let { draft.addresses = it.value }
        urlBox?.let { box ->
            val address = cleanUrl(box.value, draft.addresses)
            draft.url = address.url
            if (box.value != draft.url) box.value = draft.url
        }
        for ((dimension, box) in mapBoxes) {
            if (box.value.isBlank()) draft.maps.remove(dimension) else draft.maps[dimension] = box.value.trim()
        }
        coverBox?.let { draft.coverOverworld = it.value }
    }

    private fun switchTo(index: Int) {
        keepEdits()
        if (index == NEW) {
            drafts.add(newDraft(""))
            selected = drafts.size - 1
        } else {
            selected = index
        }
        message = Component.literal("")
        rebuildWidgets()
    }

    private fun removeSelected() {
        drafts.removeAt(selected)
        if (drafts.isEmpty()) drafts.add(newDraft(connectedAddress ?: ""))
        selected = selected.coerceAtMost(drafts.size - 1)
        message = Component.translatable("skysmapexposer.settings.removed_done_saves_that")
        rebuildWidgets()
    }

    /** Asks the BlueMap at the typed address to fill in any dimensions left blank. */
    private fun findMaps() {
        val box = urlBox ?: return
        val draft = drafts[selected]
        val address = cleanUrl(box.value, addressBox?.value ?: draft.addresses)
        val url = address.url
        if (url != box.value) box.value = url
        if (url.isEmpty()) {
            show(Ui.text("skysmapexposer.settings.type_bluemap_address_first"))
            return
        }
        address.problem?.let { return show(Ui.text("skysmapexposer.settings.bluemap_address_is", it)) }
        show(Ui.text("skysmapexposer.settings.asking", address.fixed?.let { Ui.text("skysmapexposer.settings.fixed_address", it) } ?: "", url))
        background("SkysMapExposer find maps", Thread.NORM_PRIORITY) {
            // A path after the address can be where BlueMap lives (behind a web server at /map/), or
            // left over from a browser; with no BlueMap there, the address's root is tried as well.
            val root = SettingsCheck.rootOf(url)
            var found = url
            val result = runCatching { BlueMap(url).use { it.maps() } }.recoverCatching { first ->
                if (root == null) throw first
                runCatching { BlueMap(root).use { it.maps() } }.getOrElse { throw first }.also { found = root }
            }
            minecraft.execute {
                if (minecraft.gui.screen() !== this || drafts.getOrNull(selected) !== draft || urlBox !== box || box.value != url) {
                    autoFound.remove(draft)
                    return@execute
                }
                if (found != url) {
                    box.value = found
                    draft.url = found
                }
                result.onSuccess { maps ->
                    // Each dimension's box, if empty, gets the map whose id or name says it is that dimension's.
                    for (dimension in DIMENSIONS) {
                        val box = mapBoxes[dimension] ?: continue
                        if (box.value.isBlank()) ServerFields.guessMap(dimension, maps)?.let { box.value = it }
                    }
                    show(Ui.text("skysmapexposer.settings.maps_here", if (found != url) Ui.text("skysmapexposer.settings.no_bluemap_at_so", url) else "", maps.joinToString(", ") { (id, name) -> "$id ($name)" }))
                }
                result.onFailure { show(Ui.text("skysmapexposer.settings.could_not_reach_bluemap", url, it.message ?: it.javaClass.simpleName)) }
            }
        }
    }

    private fun show(text: String) {
        message = Component.literal(text)
        messageWidget?.setMessage(message)
    }

    /**
     * Everything this screen edits, as one string, to compare. Only what Done would save: the
     * server list as it would be saved, so an untouched new entry is no change.
     */
    private fun state(): String = listOf(
        edits, staleDays.trim(), Config.fillOff.sorted(), Config.terrainFillSource,
        drafts.filter { ServerFields.splitAddresses(it.addresses).isNotEmpty() || it.url.isNotBlank() }.map { d ->
            listOf(ServerFields.splitAddresses(d.addresses), d.url.trim(), d.maps.toSortedMap(), d.off.sorted(), d.coverOverworld.trim(), d.otherCover.toSortedMap())
        },
    ).toString()

    /** **Cancel**: asks first if anything was changed, then leaves without saving. */
    override fun cancel() {
        keepEdits()
        if (state() == initial) return leave()
        minecraft.gui.setScreen(ConfirmScreen(
            { discard -> if (discard) leave() else minecraft.gui.setScreen(this) },
            Component.translatable("skysmapexposer.settings.discard_changes"),
            Component.translatable("skysmapexposer.settings.nothing_changed_here_saved"),
            Component.translatable("skysmapexposer.settings.discard"),
            Component.translatable("skysmapexposer.settings.keep_editing"),
        ))
    }

    private fun leave() {
        Config.fillOff.clear()
        Config.fillOff.addAll(fillOffBefore)
        Config.terrainFillSource = fillSourceBefore
        minecraft.setScreenAndShow(parent)
    }

    /**
     * What stops saving, with where it is, or null when everything can be saved. A new server entry
     * left completely empty is not a problem: it is simply not saved.
     */
    private fun check(): Pair<String, Problem>? {
        val entries = drafts.map { SettingsCheck.Entry(ServerFields.splitAddresses(it.addresses), it.url, it.coverOverworld) }
        val found = SettingsCheck.check(staleDays, entries, ::parseTime) ?: return null
        val where = if (found.field == SettingsCheck.Field.STALE) Problem(Page.MAP, selected, found.field)
        else Problem(Page.SERVER, found.server, found.field)
        return found.message to where
    }

    /** Done and Escape: saves, unless something is wrong, which is shown instead. */
    override fun onClose() {
        keepEdits()
        check()?.let { (said, where) ->
            problem = where
            problemText = Ui.text("skysmapexposer.settings.fix_cancel_leave_without", said)
            page = where.page
            selected = where.server
            rebuildWidgets()
            return
        }
        problem = null
        problemText = null
        if (Config.seaFloorHires && !edits[Config::seaFloorHires]) Session.current?.seaFloor?.clear()
        edits.apply()
        if (!Config.worldMapLiveSync) MapMods.adapter?.forgetLiveSync()
        if (!Config.voxyLiveSync && !Config.worldMapLiveSync) VoxyLiveSync.forget()
        staleDays.trim().toDoubleOrNull()?.takeIf { it >= 0 }?.let { Config.staleDays = it }
        Config.servers = drafts
            .filter { ServerFields.splitAddresses(it.addresses).isNotEmpty() && it.url.isNotBlank() }
            .map { draft ->
                val cover = LinkedHashMap(draft.otherCover)
                parseTime(draft.coverOverworld)?.let { cover[Config.OVERWORLD] = it }
                Config.Server(ServerFields.splitAddresses(draft.addresses), draft.url.trim(), draft.maps.toMap(), draft.off.toSet(), cover)
            }
        Config.save()
        // Start again, as if just joined, only if this server's own settings changed: that drops
        // every tile, marker and icon in memory. Everything else is read as it is drawn.
        val serverAfter = connectedAddress?.let(Config::serverFor)?.let(::describeServer)
        if (connectedAddress != null && serverAfter != serverBefore) {
            Session.start(connectedAddress)
        } else {
            // Switching background preparation on or off takes effect at once.
            val session = Session.current
            if (session != null && Config.prepareMap && !prepareWasOn && !MapPrep.running) MapPrep.start(session, MapMods.adapter?.shownDimension())
            if (!Config.prepareMap && prepareWasOn && MapPrep.preparing) MapPrep.cancel()
        }
        minecraft.setScreenAndShow(parent)
    }

    private val prepareWasOn = Config.prepareMap

    private fun describeServer(server: Config.Server): String = SettingsCheck.serverKey(server)

    private fun describe(draft: Draft): String =
        ServerFields.splitAddresses(draft.addresses).firstOrNull() ?: Ui.text("skysmapexposer.settings.new_server")

    /**
     * The BlueMap address typed, cleaned ([SettingsCheck.blueMapAddress]) after a bare port is
     * given the server's name ([withPort]); says under the boxes what was fixed or what is wrong.
     */
    private fun cleanUrl(typed: String, addresses: String): SettingsCheck.Address {
        val address = SettingsCheck.blueMapAddress(ServerFields.withPort(typed, addresses))
        when {
            address.problem != null -> show(Ui.text("skysmapexposer.settings.bluemap_address_is", address.problem))
            address.fixed != null -> show(Ui.text("skysmapexposer.settings.fixed_bluemap_address", address.fixed))
        }
        return if (address.problem == null) address else SettingsCheck.Address(typed.trim(), null, address.problem)
    }

    private fun formatTime(millis: Long): String = Seasons.format(Clock.minutesOf(millis))

    private fun parseTime(text: String): Long? = Seasons.parse(text)

    private companion object {
        const val WIDTH = 300
        const val ROW = 20
        const val GAP = 2
        const val NEW = -1
        const val PROBLEM_COLOUR = 0xFFFF5555.toInt()
        val DIMENSIONS = listOf(Config.OVERWORLD, Config.NETHER, Config.END)
    }
}
