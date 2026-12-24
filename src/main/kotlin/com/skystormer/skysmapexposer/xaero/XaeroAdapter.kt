package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.backups.xaero.MapBackup
import com.skystormer.skysmapexposer.biomes.xaero.BiomeHighlight
import com.skystormer.skysmapexposer.download.xaero.BlueMapDownload
import com.skystormer.skysmapexposer.download.xaero.MapClear
import com.skystormer.skysmapexposer.download.xaero.XaeroLiveSync
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.overlay.xaero.Backfill
import com.skystormer.skysmapexposer.overlay.xaero.GapFinder
import com.skystormer.skysmapexposer.overlay.xaero.Overlay
import com.skystormer.skysmapexposer.pins.xaero.MarkerElements
import com.skystormer.skysmapexposer.pins.xaero.MinimapMarkerElements
import com.skystormer.skysmapexposer.sharing.xaero.TerrainFiles
import com.skystormer.skysmapexposer.sharing.xaero.WaypointShare
import com.skystormer.skysmapexposer.waypoints.xaero.WaypointFilter
import com.skystormer.skysmapexposer.waypoints.xaero.WaypointScope
import com.skystormer.skysmapexposer.waypoints.xaero.Waypoints
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.OptionalHook
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.gui.MapPanels
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
//? if <26.4 {
import net.minecraft.client.DeltaTracker
//?}
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.resources.Identifier
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.multiplayer.ClientLevel
import xaero.map.WorldMapSession

/**
 * Xaero's World Map, and its Minimap when installed, for the rest of the mod ([MapAdapter]). Only
 * reached through [MapMods.adapter], so its classes load only with Xaero's World Map installed.
 */
object XaeroAdapter : MapAdapter {

    private var ticks = 0L

    /** Where this mod's lines go on the world map: below Xaero's three lines, which are 10 apart from 2. */
    private const val STATUS_TOP = 34

    private var worldMapPinsAdded = false

    private var minimapPinsAdded = false

    /**
     * Whether `GuiMapMixin` made it into Xaero's map screen. It is optional, so that an unsupported
     * Xaero version costs the backfill and not the game; this is how that case gets noticed.
     * Loading the class is harmless: Xaero's own screen code does nothing until it is opened.
     */
    private fun hookInstalled(): Boolean = MapExposerClient.injected(GUI_MAP, "drawBackfill")

    private fun minimapHookInstalled(): Boolean = MapExposerClient.injected("xaero.common.mods.SupportXaeroWorldmap", "drawBackfill")

    /** This mod's panels ([MapPanels]) on Xaero's world map. */
    private fun addToMapScreen() {
        ScreenEvents.AFTER_INIT.register { _, screen, _, _ ->
            if (!fullMapOpen(screen)) return@register
            try {
                MapPanels.addTo(screen)
            } catch (e: Throwable) {
                Log.error("Could not add the panels to Xaero's world map", e)
            }
        }
    }

    /**
     * For `GuiMapMixin`, before the screen's widgets, so the panels cover it: the lines at the top of
     * the map ([MapMenu.lines]), under Xaero's own (the block under the mouse, its biome, and the
     * other dimension's coordinates), never over them.
     */
    @JvmStatic
    fun drawStatusLine(screen: Screen, graphics: GuiGraphicsExtractor) = MapMenu.draw(graphics, MapMenu.lines(screen.width), screen.width / 2, STATUS_TOP)

    /**
     * Registers the marker pins with Xaero's world map and minimap, once each has started. A
     * failure here costs the pins, not the game.
     */
    private fun addPins() {
        if (!worldMapPinsAdded) {
            worldMapPinsAdded = try {
                MarkerElements.register()
            } catch (e: Throwable) {
                Log.error("Could not add BlueMap markers to Xaero's world map", e)
                true
            }
        }
        if (!minimapPinsAdded) {
            minimapPinsAdded = if (!MapMods.xaeroMinimap) {
                true
            } else {
                try {
                    MinimapMarkerElements.register()
                } catch (e: Throwable) {
                    Log.error("Could not add BlueMap markers to Xaero's minimap", e)
                    true
                }
            }
        }
    }

    /**
     * Every two seconds, asks Xaero which chunks around you it has actually mapped, so the ones it
     * has not (the ring at the edge of render distance) stay filled from BlueMap instead of
     * showing black once you zoom out or walk on.
     */
    private fun learnGaps(client: Minecraft, session: Session) {
        val level = client.level ?: return
        val player = client.player ?: return
        val mapProcessor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return
        val dimension = level.dimension().identifier().toString()
        // Only while Xaero is mapping the dimension you are in: its open regions are around you.
        val mapped = mapProcessor.mapWorld?.currentDimension?.dimId?.identifier()?.toString() ?: return
        if (mapped != dimension) return
        // Only from the layer the overlay draws over, and kept for that layer alone: one cave layer's
        // gaps are not another's, nor the surface's.
        val layer = XaeroWriter.blueMapLayer(dimension, session.server.mapFor(dimension), mapProcessor.currentCaveLayer) ?: return
        Backfill.learnGapsAround(
            mapProcessor, session.xaeroGapsIn(dimension, layer),
            player.chunkPosition().x(), player.chunkPosition().z(),
            client.options.effectiveRenderDistance + 2,
        )
    }

    override fun addSharedTerrain(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean): String? =
        TerrainFiles.add(file, id, unexploredOnly, confirmed)

    override val regionExtension get() = ".zip"

    override fun backupTarget(): Backups.Target? = MapBackup.shownTarget()

    override fun home() = MapBackup.home()

    /** The surface's region folder of [dimensionId] while the map shows it, a cave layer of it too (the surface folder holds the cave layers' folders). */
    override fun mappedFolder(dimensionId: String): java.nio.file.Path? = XaeroWriter.shown(dimensionId).first?.base

    override fun backUpWholeMap(): String = MapBackup.snapshot()

    override fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? = MapBackup.restore(preview, done)

    override fun init() {
        addToMapScreen()
        // Every frame, even under a screen: saving a terrain file reads a thin slice of your map.
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("skysmapexposer", "terrain_save"), object : HudElement {
            //? if >=26.4 {
            /*override fun extractRenderState(graphics: GuiGraphicsExtractor) = TerrainFiles.frame()
            *///?} else {
            override fun extractRenderState(graphics: GuiGraphicsExtractor, delta: DeltaTracker) = TerrainFiles.frame()
            //?}
        })
    }

    override fun checkHooks() {
        if (!hookInstalled()) Log.warn("This version of Xaero's World Map is not supported; nothing will be drawn on it")
        if (MapMods.xaeroMinimap && !minimapHookInstalled()) {
            Log.warn("This version of Xaero's Minimap is not supported; nothing will be drawn on it")
        }
        if (!arrowHooked()) Log.warn("Could not hook Xaero's player arrow; it will show on another dimension's map")
        if (!elementsHooked()) Log.warn("Could not hook the minimap's elements on Xaero's map; they will show on another dimension's map")
        if (MapMods.xaeroMinimap) {
            // The drawing gate is the one that has to hold; the other is only a shortcut.
            if (!radarHooked()) {
                Log.warn("Could not hook Xaero's entity radar; entities will show on another dimension's map")
            } else if (!MapExposerClient.injected(RADAR, "hideRadarInOtherDimension")) {
                Log.warn("Only half of the entity radar hook applied; entities are still hidden, less cheaply")
            }
            if (!trackerHooked()) Log.warn("Could not hook Xaero's tracked players; they will show on another dimension's map")
        }
    }

    /** Hooks that may not apply to another Xaero (`require = 0`) and have no line of their own in [checkHooks] and [status]. */
    override val optionalHooks: List<OptionalHook> get() = HOOKS + if (MapMods.xaeroMinimap) MINIMAP_HOOKS else emptyList()

    private val MINIMAP_HOOKS = listOf(
        OptionalHook("xaero.hud.minimap.player.tracker.PlayerTrackerMinimapElementRenderer", "hideTrackerInOtherDimension", "only half of the tracked-player hook applied; they are still hidden, less cheaply"),
        OptionalHook("xaero.map.mods.gui.WaypointReader", "filterWaypoints", "the marker filter will not hide waypoints on the world map"),
        OptionalHook("xaero.hud.minimap.waypoint.render.WaypointMapRenderReader", "filterWaypoints", "the marker filter will not hide waypoints on the minimap"),
    )

    private val HOOKS = listOf(
        OptionalHook("xaero.map.MapWriter", "leaveServerLand", "land from the server that Bobby shows can't be kept off its map"),
        OptionalHook("xaero.map.gui.GuiMap", "drawBiomeHighlight", "picking a biome will show nothing on the map"),
        OptionalHook("xaero.map.gui.GuiMap", "panelsLetGo", "letting go of the mouse over a panel will also reach Xaero's map"),
        OptionalHook("xaero.map.gui.GuiMap", "resetTopLines", "the other dimension's coordinates will not sit under Xaero's lines at the top of the map"),
        OptionalHook("xaero.map.gui.GuiMap", "coordinatesLine", "the other dimension's coordinates will not sit under Xaero's lines at the top of the map"),
        OptionalHook("xaero.map.gui.GuiMap", "biomeLine", "the other dimension's coordinates will not sit under Xaero's lines at the top of the map"),
        OptionalHook("xaero.map.gui.GuiMap", "biomeText", "a biome a download guessed will not be marked (guessed) on Xaero's line at the top of the map"),
        OptionalHook("xaero.map.gui.GuiMap", "beforeMenu", "Xaero's right-click menu will be drawn under the map bar's panels"),
        OptionalHook("xaero.map.gui.GuiMap", "menuOpened", "a group of the right-click menu will not open where the menu was"),
        OptionalHook("xaero.lib.client.gui.widget.dropdown.DropDownWidget", "quietPage", "opening a page of the right-click menu will click twice"),
        OptionalHook("net.minecraft.client.gui.screens.Screen", "noHoverUnderPanels", "Xaero's buttons under a panel will light up and show tooltips while the mouse is over the panel"),
        OptionalHook("xaero.map.region.MapPixel", "skysmapexposer\$light", "terrain files saved from the map will keep full light and no glow"),
        OptionalHook("xaero.map.gui.GuiMap", "panelsFirst", "clicks on the map's panels will also reach Xaero's buttons under them"),
        OptionalHook("xaero.map.gui.GuiMap", "scrollBar", "the mouse wheel over the map bar will zoom the map instead"),
        OptionalHook("xaero.map.gui.GuiMap", "addMenuOptions", "this mod's lines will be missing from the map's right-click menu"),
        OptionalHook("xaero.map.gui.GuiMap", "beforeWidgets", "the other dimension's coordinates and the download line will not show at the top of the map"),
        OptionalHook("xaero.map.gui.dropdown.rightclick.GuiRightClickMenu", "skysmapexposer\$layout", "its right-click menu will not follow your layout from Edit menu"),
        // `GuiMapExtrasMixin`, apart from `GuiMapMixin` so that a rename among these few fields costs only this.
        OptionalHook("xaero.map.gui.GuiMap", "skysmapexposerStopGlide", "the guessed biome and the other dimension's coordinates will not show under the mouse, and a Go to may be carried a little way after it lands"),
        OptionalHook("xaero.map.mods.gui.WaypointReader", "ourShare", "a waypoint's Share will post it in global chat, as Xaero's own does"),
        OptionalHook("xaero.lib.client.gui.widget.dropdown.DropDownWidget", "optionTooltip", "this mod's lines on the right-click menu will have no tooltips"),
    )

    private fun arrowHooked() = MapExposerClient.injected(GUI_MAP, "hideArrowInOtherDimension")

    /**
     * `MinimapElementWrapperMixin`, which is left out whole if its field is not in this Xaero, so the
     * method it adds is missing then. Without the minimap it never applies, and there is nothing of
     * the minimap's to hide.
     */
    private fun elementsHooked() = !MapMods.xaeroMinimap ||
        MapExposerClient.injected("xaero.map.mods.minimap.element.MinimapElementRendererWrapper", "hideMinimapElementsInOtherDimension")
    private fun radarHooked() = MapExposerClient.injected(RADAR, "hideRadarDot")
    private fun trackerHooked() = MapExposerClient.injected("xaero.hud.minimap.player.tracker.PlayerTrackerMinimapElementRenderer", "hideTrackerDot")
    private const val RADAR = "xaero.hud.minimap.radar.render.element.RadarRenderer"
    private const val GUI_MAP = "xaero.map.gui.GuiMap"

    // Xaero's config is up by now; this is a one-off nudge to one of its own options.
    override fun join() {
        WaypointScope.matchToMapDimension()
        MapBackup.join()
    }

    override fun leave() {
        BlueMapDownload.forget()
        XaeroLiveSync.forget()
        GapFinder.forget()
        TerrainFiles.forget()
        MapView.forget()
        XaeroMenus.forget()
        MapBackup.leave()
        BiomeHighlight.forget()
        OverlayBiomes.forget()
    }

    override fun tick(client: Minecraft, session: Session?) {
        addPins()
        MapView.tick(client)
        XaeroMenus.tick(client)
        BlueMapDownload.tick()
        XaeroLiveSync.tick()
        MapBackup.tick()
        TerrainFiles.tick()
        GapFinder.tick()
        if (session != null && ++ticks % 40 == 0L) learnGaps(client, session)
    }

    override fun clearTarget(dimension: String?): Pair<ClearRules.Target?, String?> = MapClear.target()

    override fun startClear(target: ClearRules.Target, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>): String? = MapClear.start(target, rule, regions)

    override fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {
        root
            .then(ClientCommands.literal("debug").then(ClientCommands.literal("regions").executes {
                Overlay.debugRegions = true
                Ui.reply(it, Ui.text("skysmapexposer.map.open_world_map_where"))
            }))
    }

    override fun status(say: (String) -> Unit) {
        say(Ui.text("skysmapexposer.map.xaero_hook") + if (hookInstalled()) Ui.text("skysmapexposer.map.ok") else Ui.text("skysmapexposer.map.unsupported_xaero"))
        fun mark(ok: Boolean) = if (ok) Ui.text("skysmapexposer.map.mark_ok") else Ui.text("skysmapexposer.map.mark_missing")
        say(
            Ui.text("skysmapexposer.map.hidden_on_another_dimensions", mark(arrowHooked()), mark(elementsHooked())) +
                if (MapMods.xaeroMinimap) Ui.text("skysmapexposer.map.entities_tracked_players", mark(radarHooked()), mark(trackerHooked())) else ""
        )
        val session = Session.current ?: return
        say(if (Minecraft.getInstance().hasSingleplayerServer()) Ui.text("skysmapexposer.map.xaeros_map_built_from") else Ui.text("skysmapexposer.map.xaero_region_files", session.regionAges.count()))
        val unshowable = session.unshowable.count
        if (unshowable > 0) say(Ui.plural("skysmapexposer.map.unshowable_regions", unshowable))
    }

    override fun shownDimension(): String? = MarkerElements.worldMapDimension()

    override val tintsMinimap: Boolean get() = MapMods.xaeroMinimap

    override fun shownLayer(): Int? = WorldMapSession.getCurrentSession()?.mapProcessor?.currentCaveLayer

    override fun goTo(dimension: String, x: Int, z: Int, from: Screen?): Boolean = MapView.goTo(dimension, x, z, from)

    override val goToUnderWay: Boolean get() = MapView.moving

    /**
     * By the class's name, not by `MapCamera`: that is only there while this mod's mixin applied, and
     * without it an unsupported Xaero would look like leaving the map and switch the dimension back
     * underneath someone still looking at it.
     */
    override fun fullMapOpen(screen: Screen?): Boolean = screen?.javaClass?.name == GUI_MAP

    /**
     * Sets [dimension]'s cave mode type to Off, as the cave mode button on Xaero's world map does:
     * Xaero then shows the surface even when its cave mode comes on, until that button turns it back.
     */
    override fun showSurface(dimension: String): String {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return Ui.text("skysmapexposer.map.xaero_not_started")
        val name = Ui.dimensionName(dimension) ?: dimension
        val mapDimension = try {
            processor.mapWorld?.getDimension(levelKey(dimension))
        } catch (e: Exception) {
            null
        } ?: return Ui.text("skysmapexposer.map.xaero_no_map_of", name)
        if (mapDimension.caveModeType == 0) return Ui.text("skysmapexposer.map.cave_mode_already_off", name)
        repeat(3) { if (mapDimension.caveModeType != 0) mapDimension.toggleCaveModeType(true) }
        synchronized(processor.uiSync) { mapDimension.saveConfigUnsynced() }
        return Ui.text("skysmapexposer.map.cave_mode_off_on", name)
    }

    override fun summary(): String = Overlay.lastSummary

    override fun myWaypoints(dimension: String?): Pair<String, List<ShareableWaypoint>>? =
        if (!Waypoints.available()) null else WaypointShare.mine(dimension)

    override fun waypointsIn(dimension: String): List<MarkerFilter.Item> = if (Waypoints.available()) WaypointFilter.of(dimension) else emptyList()

    override fun addWaypoints(dimension: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): MapAdapter.WaypointsAdded =
        WaypointShare.add(dimension, from, waypoints)

    override fun waypointsUnavailable(): String? = if (Waypoints.available()) null else Ui.text("skysmapexposer.xaero.waypoints_need_minimap")

    override fun saveWaypoint(pin: Markers.Pin, dimension: String): String = Waypoints.save(pin, dimension)

    override fun setCounterpart(x: Int, z: Int, dimension: String): String = Waypoints.setCounterpart(x, z, dimension)

    override val takesShapes: Boolean get() = true

    // The question before a big save is on the map too: left, the map would go back to your own dimension, and that be saved.
    override fun onTheMap(screen: Screen?): Boolean = super.onTheMap(screen) || (screen != null && screen === SharedTerrain.asking)

    override fun saveTerrain(area: ShareFormat.Area?, confirmed: Boolean, dimension: String?): SharedTerrain.Answer = TerrainFiles.save(area, confirmed, dimension)

    override fun setTemporary(dimension: String, name: String, x: Int, y: Int?, z: Int): String = Waypoints.temporaryAt(dimension, name, x, y, z)

    override val canDownload: Boolean get() = true

    override val canLiveSync: Boolean get() = !Minecraft.getInstance().hasSingleplayerServer()

    override fun takesServerLand(level: ClientLevel): Boolean = canLiveSync

    override fun drawnLayer(level: ClientLevel): MapLayers.Drawn? = XaeroWriter.drawn(level.dimension().identifier().toString())

    override fun liveSyncQueueFull(): Boolean = XaeroLiveSync.queueFull()

    override fun enqueueLiveSync(patch: WorldMapLivePatch): Boolean = XaeroLiveSync.enqueue(patch)

    override fun forgetLiveSync() = XaeroLiveSync.forget()

    override fun download(unexploredOnly: Boolean, area: ShareFormat.Area?, dimension: String?): String =
        BlueMapDownload.start(area?.let(BlockArea::ofChunks), unexploredOnly, dimension)
}
