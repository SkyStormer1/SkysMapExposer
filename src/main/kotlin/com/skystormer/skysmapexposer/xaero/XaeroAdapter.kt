package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.backups.xaero.MapBackup
import com.skystormer.skysmapexposer.biomes.xaero.BiomeHighlight
import com.skystormer.skysmapexposer.download.xaero.BlueMapDownload
import com.skystormer.skysmapexposer.download.xaero.MapClear
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.overlay.xaero.Backfill
import com.skystormer.skysmapexposer.overlay.xaero.Overlay
import com.skystormer.skysmapexposer.pins.xaero.MarkerElements
import com.skystormer.skysmapexposer.pins.xaero.MinimapMarkerElements
import com.skystormer.skysmapexposer.sharing.xaero.TerrainFiles
import com.skystormer.skysmapexposer.sharing.xaero.WaypointShare
import com.skystormer.skysmapexposer.waypoints.xaero.WaypointScope
import com.skystormer.skysmapexposer.waypoints.xaero.Waypoints
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.OptionalHook
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.download.MapBorder
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.gui.MapBar
import java.util.UUID
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.minecraft.client.DeltaTracker
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.resources.Identifier
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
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
     * Whether the mixin made it into Xaero's map screen. It is optional, so that an unsupported
     * Xaero version costs the backfill and not the game; this is how that case gets noticed.
     * Loading the class is harmless: Xaero's own screen code does nothing until it is opened.
     */
    fun hookInstalled(): Boolean = try {
        Class.forName("xaero.map.gui.GuiMap").declaredMethods.any { it.name.contains("drawBackfill") }
    } catch (e: Throwable) {
        Log.error("Could not look for the Xaero hook", e)
        false
    }

    fun minimapHookInstalled(): Boolean = try {
        Class.forName("xaero.common.mods.SupportXaeroWorldmap").declaredMethods.any { it.name.contains("drawBackfill") }
    } catch (e: Throwable) {
        false
    }

    /** This mod's bar ([MapBar]) on Xaero's world map. */
    private fun addToMapScreen() {
        ScreenEvents.AFTER_INIT.register { _, screen, _, _ ->
            if (screen.javaClass.name != "xaero.map.gui.GuiMap") return@register
            try {
                MapBar.addTo(screen)
            } catch (e: Throwable) {
                Log.error("Could not add the bar to Xaero's world map", e)
            }
        }
    }

    /**
     * For `GuiMapMixin`, before the screen's widgets, so the panels cover it: the lines at the top of
     * the map ([MapMenu.lines]), under Xaero's own (the block under the mouse, its biome, and the
     * other dimension's coordinates), never over them.
     */
    @JvmStatic
    fun drawStatusLine(screen: Screen, graphics: GuiGraphicsExtractor) = MapMenu.draw(graphics, MapMenu.lines(), screen.width / 2, STATUS_TOP)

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
        // Only from the layer the overlay draws over, so cave gaps never count as surface gaps.
        XaeroWriter.blueMapLayer(dimension, session.server.mapFor(dimension), mapProcessor.currentCaveLayer) ?: return
        Backfill.learnGapsAround(
            mapProcessor, session.xaeroGapsIn(dimension),
            player.chunkPosition().x(), player.chunkPosition().z(),
            client.options.effectiveRenderDistance + 2,
        )
    }

    override fun addSharedTerrain(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean): String? =
        TerrainFiles.add(file, id, unexploredOnly, confirmed)

    override val regionExtension get() = ".zip"

    override fun backupTarget(): Backups.Target? = MapBackup.shownTarget()

    override fun backUpWholeMap(done: (String) -> Unit): String = MapBackup.snapshot(done)

    override fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? = MapBackup.restore(preview, done)

    override fun init() {
        addToMapScreen()
        // Every frame, even under a screen: saving a terrain file reads a thin slice of your map.
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("skysmapexposer", "terrain_save"), object : HudElement {
            override fun extractRenderState(graphics: GuiGraphicsExtractor, delta: DeltaTracker) = TerrainFiles.frame()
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
    )

    private val HOOKS = listOf(
        OptionalHook("xaero.map.gui.GuiMap", "drawBiomeHighlight", "picking a biome will show nothing on the map"),
        OptionalHook("xaero.map.gui.GuiMap", "panelsLetGo", "letting go of the mouse over a panel will also reach Xaero's map"),
        OptionalHook("xaero.map.gui.GuiMap", "resetTopLines", "the other dimension's coordinates will not sit under Xaero's lines at the top of the map"),
        OptionalHook("xaero.map.gui.GuiMap", "coordinatesLine", "the other dimension's coordinates will not sit under Xaero's lines at the top of the map"),
        OptionalHook("xaero.map.gui.GuiMap", "biomeLine", "the other dimension's coordinates will not sit under Xaero's lines at the top of the map"),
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
        OptionalHook("xaero.map.mods.gui.WaypointReader", "ourShare", "a waypoint's Share will post it in global chat, as Xaero's own does"),
        OptionalHook("xaero.lib.client.gui.widget.dropdown.DropDownWidget", "optionTooltip", "this mod's lines on the right-click menu will have no tooltips"),
    )

    private fun arrowHooked() = MapExposerClient.injected("xaero.map.gui.GuiMap", "hideArrowInOtherDimension")
    private fun elementsHooked() = MapExposerClient.injected("xaero.map.mods.minimap.element.MinimapElementRendererWrapper", "hideMinimapElementsInOtherDimension")
    private fun radarHooked() = MapExposerClient.injected(RADAR, "hideRadarDot")
    private fun trackerHooked() = MapExposerClient.injected("xaero.hud.minimap.player.tracker.PlayerTrackerMinimapElementRenderer", "hideTrackerDot")
    private const val RADAR = "xaero.hud.minimap.radar.render.element.RadarRenderer"

    // Xaero's config is up by now; this is a one-off nudge to one of its own options.
    override fun join() = WaypointScope.matchToMapDimension()

    override fun leave() {
        BlueMapDownload.forget()
        TerrainFiles.forget()
        MapView.forget()
        MapBackup.leave()
        BiomeHighlight.forget()
        OverlayBiomes.forget()
    }

    override fun tick(client: Minecraft, session: Session?) {
        addPins()
        MapView.tick(client)
        XaeroMenus.tick(client)
        BlueMapDownload.tick()
        MapBackup.tick()
        TerrainFiles.tick()
        if (session != null && ++ticks % 40 == 0L) learnGaps(client, session)
    }

    override fun clearPreview(kind: ClearRules.Kind, box: MapBorder.Box?): Component = MapClear.preview(kind, box)

    override fun clear(kind: ClearRules.Kind, box: MapBorder.Box?, previewed: Pair<String, Int>?): String = MapClear.confirm(kind, box, previewed)

    override fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {
        root
            // The terrain of the chunks picked, or of the whole map, to a file in the shared maps folder.
            .then(SharedTerrain.command(TerrainFiles::save) {
                if (TerrainFiles.cancel()) Ui.text("skysmapexposer.map.stopped_saving_map_file") else Ui.text("skysmapexposer.map.no_map_file_being")
            })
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
        if (unshowable > 0) say(Ui.text("skysmapexposer.map.unshowable_regions", unshowable))
    }

    override fun shownDimension(): String? = MarkerElements.worldMapDimension()

    override fun unknownBiomes(dimension: String?) = BiomeHighlight.unknownIn(dimension)

    override val tintsMinimap: Boolean get() = MapMods.xaeroMinimap

    override val unknownBiomesVersion: Int get() = BiomeHighlight.unknownVersion

    override fun cavesShown(session: Session): String? {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return null
        val dimension = processor.mapWorld?.currentDimension?.dimId?.identifier()?.toString() ?: return null
        // Only caves the overlay does not draw over: the Nether's usual cave layer is drawn over.
        return dimension.takeIf { XaeroWriter.blueMapLayer(it, session.server.mapFor(it), processor.currentCaveLayer) == null }
    }

    override fun goTo(dimension: String, x: Int, z: Int, from: Screen?, player: UUID?): Boolean =
        MapView.goTo(dimension, x, z, from, player)

    override fun fullMapOpen(screen: Screen?): Boolean = screen?.javaClass?.name == "xaero.map.gui.GuiMap"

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

    override fun addWaypoints(dimension: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): MapAdapter.WaypointsAdded =
        WaypointShare.add(dimension, from, waypoints)

    override fun waypointsUnavailable(): String? = if (Waypoints.available()) null else Ui.text("skysmapexposer.xaero.waypoints_need_minimap")

    override fun saveWaypoint(pin: Markers.Pin, dimension: String): String = Waypoints.save(pin, dimension)

    override fun setCounterpart(x: Int, z: Int, dimension: String): String = Waypoints.setCounterpart(x, z, dimension)

    override val takesShapes: Boolean get() = true

    override val savingTerrain: Boolean get() = TerrainFiles.busy

    override fun saveTerrain(area: ShareFormat.Area?, confirmed: Boolean): SharedTerrain.Answer = TerrainFiles.save(area, confirmed)

    override fun stopSavingTerrain(): String =
        if (TerrainFiles.cancel()) Ui.text("skysmapexposer.menu.stopped_saving_terrain_file") else Ui.text("skysmapexposer.menu.no_terrain_file_being")

    override fun tellSave(message: String) = TerrainFiles.tell(message)

    override fun saveStatus(): String? = TerrainFiles.status()

    override fun setTemporary(dimension: String, name: String, x: Int, y: Int?, z: Int): String = Waypoints.temporaryAt(dimension, name, x, y, z)

    override val canDownload: Boolean get() = true

    override fun download(unexploredOnly: Boolean, area: ShareFormat.Area?): String =
        BlueMapDownload.start(area?.let(BlockArea::ofChunks), unexploredOnly)
}
