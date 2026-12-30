package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.download.xaero.XaeroDownload
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainAdd
import com.skystormer.skysmapexposer.backups.xaero.XaeroBackups
import com.skystormer.skysmapexposer.biomes.xaero.XaeroBiomes
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob
import com.skystormer.skysmapexposer.download.xaero.XaeroClear
import com.skystormer.skysmapexposer.download.xaero.XaeroLiveSync
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan
import com.skystormer.skysmapexposer.overlay.xaero.XaeroGapFinder
import com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrain
import com.skystormer.skysmapexposer.pins.xaero.XaeroPins
import com.skystormer.skysmapexposer.pins.xaero.XaeroMinimapPins
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainSave
import com.skystormer.skysmapexposer.waypoints.WaypointStore
import com.skystormer.skysmapexposer.waypoints.xaero.XaeroWaypoints
import com.skystormer.skysmapexposer.waypoints.xaero.XaeroWaypointFilter
import com.skystormer.skysmapexposer.waypoints.xaero.XaeroWaypointScope
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.OptionalHook
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.levelKey
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Worlds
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
                XaeroPins.register()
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
                    XaeroMinimapPins.register()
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
        val dimension = MapExposerClient.dimensionOf(level)
        // Only while Xaero is mapping the dimension you are in: its open regions are around you.
        val mapped = mapProcessor.mapWorld?.currentDimension?.dimId?.identifier()?.toString() ?: return
        if (mapped != dimension) return
        // Only from the layer the overlay draws over, and kept for that layer alone: one cave layer's
        // gaps are not another's, nor the surface's.
        val layer = XaeroWriter.blueMapLayer(dimension, session.server.mapFor(dimension), mapProcessor.currentCaveLayer) ?: return
        XaeroTerrainPlan.learnGapsAround(
            mapProcessor, session.xaeroGapsIn(dimension, layer),
            player.chunkPosition().x(), player.chunkPosition().z(),
            client.options.effectiveRenderDistance + 2,
        )
    }

    override fun addSharedTerrain(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean): String? =
        XaeroTerrainAdd.add(file, id, unexploredOnly, confirmed)

    override val regionExtension get() = ".zip"

    override fun backupTarget(): Backups.Target? = XaeroBackups.backupTarget()

    override fun home() = XaeroBackups.home()

    /** The surface's region folder of [dimensionId] while the map shows it, a cave layer of it too (the surface folder holds the cave layers' folders). */
    override fun mappedFolder(dimensionId: String): java.nio.file.Path? = XaeroWriter.shown(dimensionId).first?.base

    override fun backUpWholeMap(): String = XaeroBackups.backUpWholeMap()

    override fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? = XaeroBackups.restore(preview, done)

    override fun init() {
        addToMapScreen()
        // Every frame, even under a screen: saving a terrain file reads a thin slice of your map.
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("skysmapexposer", "terrain_save"), object : HudElement {
            //? if >=26.4 {
            /*override fun extractRenderState(graphics: GuiGraphicsExtractor) = XaeroTerrainSave.frame()
            *///?} else {
            override fun extractRenderState(graphics: GuiGraphicsExtractor, delta: DeltaTracker) = XaeroTerrainSave.frame()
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
        XaeroWaypointScope.matchToMapDimension()
        XaeroBackups.join()
    }

    override fun leave() {
        XaeroRegionJob.forget()
        XaeroLiveSync.forget()
        XaeroGapFinder.forget()
        XaeroTerrainSave.forget()
        XaeroDimension.forget()
        XaeroMenuLayout.forget()
        XaeroBackups.leave()
        XaeroTerrain.forget()
        XaeroBiomes.forget()
        OverlayBiomes.forget()
    }

    override fun tick(client: Minecraft, session: Session?) {
        addPins()
        XaeroDimension.tick(client)
        XaeroMenuLayout.tick(client)
        XaeroRegionJob.tick()
        XaeroLiveSync.tick()
        XaeroBackups.tick()
        XaeroTerrainSave.tick()
        XaeroGapFinder.tick()
        if (session != null && ++ticks % 40 == 0L) learnGaps(client, session)
    }

    override fun clearTarget(dimension: String?, layer: Int?): Pair<ClearRules.Target?, String?> = XaeroClear.target()

    override fun startClear(target: ClearRules.Target, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>): String? = XaeroClear.start(target, rule, regions)

    override fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {
        root
            .then(ClientCommands.literal("debug").then(ClientCommands.literal("regions").executes {
                XaeroTerrain.debugRegions = true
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

    override fun shownDimension(): String? = XaeroPins.worldMapDimension()

    override val tintsMinimap: Boolean get() = MapMods.xaeroMinimap

    override fun shownLayer(): Int? = WorldMapSession.getCurrentSession()?.mapProcessor?.currentCaveLayer

    override fun goTo(dimension: String, x: Int, z: Int, from: Screen?): Boolean = XaeroDimension.goTo(dimension, x, z, from)

    override val goToUnderWay: Boolean get() = XaeroDimension.goingTo

    /**
     * By the class's name, not by `XaeroCamera`: that is only there while this mod's mixin applied, and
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
        val name = Ui.nameOf(dimension)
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

    override fun summary(): String = XaeroTerrain.lastSummary

    override val waypoints: WaypointStore? get() = if (MapMods.xaeroMinimap) XaeroWaypoints else null

    override fun waypointsIn(dimension: String): List<MarkerFilter.Item> = if (MapMods.xaeroMinimap) XaeroWaypointFilter.of(dimension) else emptyList()

    override fun waypointsUnavailable(): String? = if (MapMods.xaeroMinimap) null else Ui.text("skysmapexposer.xaero.waypoints_need_minimap")

    override val takesShapes: Boolean get() = true

    override fun saveTerrain(area: ShareFormat.Area?, confirmed: Boolean, dimension: String?): SharedTerrain.Answer = XaeroTerrainSave.save(area, confirmed, dimension)

    override val canDownload: Boolean get() = true

    override val canLiveSync: Boolean get() = !Minecraft.getInstance().hasSingleplayerServer()

    override fun takesServerLand(level: ClientLevel): Boolean = canLiveSync

    /** Its map for each dimension, by its own Map Selection: one, by the world's spawn, by hand, or as the server says. */
    override fun worlds(level: ClientLevel): Worlds.Reading? {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return null
        val world = processor.mapWorld ?: return null
        val ids = HashMap<String, String>()
        val here = world.getDimension(level.dimension())
        // Only what it draws or shows: of the others it may still say the map of last time.
        for (dimension in listOfNotNull(world.currentDimension?.takeIf { it.currentMultiworldWritable }, here)) ids[dimension.dimId?.identifier()?.toString() ?: continue] = dimension.currentMultiworld ?: continue
        // It draws the level you are in, into a map it has chosen and may write to.
        val settled = processor.world === level && processor.isMapWorldUsable && !processor.isWaitingForWorldUpdate &&
            here?.currentMultiworld != null && here.currentMultiworldWritable
        return Worlds.Reading(ids, settled, patience = 600, byHand = world.currentMultiworldType == PICKED_BY_HAND)
    }

    override fun isOfThisWorld(dimension: String, folder: java.nio.file.Path): Boolean = Worlds.current?.isNotesOf(dimension, Worlds.xaeroIdOf(folder)) != false

    /** Xaero's Map Selection where you pick the map yourself. */
    private const val PICKED_BY_HAND = 1

    override fun drawnLayer(level: ClientLevel): MapLayers.Drawn? = XaeroWriter.drawn(MapExposerClient.dimensionOf(level))

    override fun liveSyncQueueFull(): Boolean = XaeroLiveSync.queueFull()

    override fun enqueueLiveSync(patch: WorldMapLivePatch): Boolean = XaeroLiveSync.enqueue(patch)

    override fun forgetLiveSync() = XaeroLiveSync.forget()

    override fun download(unexploredOnly: Boolean, area: ShareFormat.Area?, dimension: String?): String =
        XaeroDownload.start(area?.let(BlockArea::ofChunks), unexploredOnly, dimension)
}
