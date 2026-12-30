package com.skystormer.skysmapexposer.journeymap

import com.skystormer.skysmapexposer.plain
import com.skystormer.skysmapexposer.download.LandPatch
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapOtherWorld
import net.minecraft.world.level.Level
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapRegionReturn
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapDownload
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapTerrainAdd
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapClear
import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapBackups
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapBiomes
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapGuessMap
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLiveSync
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapOtherMaps
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapPictures
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.pins.journeymap.JourneyMapPins
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapTerrainSave
import com.skystormer.skysmapexposer.waypoints.journeymap.JourneyMapWaypointFilter
import com.skystormer.skysmapexposer.waypoints.WaypointStore
import com.skystormer.skysmapexposer.waypoints.journeymap.JourneyMapWaypoints
import com.skystormer.skysmapexposer.biomes.BiomeColours
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.OptionalHook
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Worlds
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.client.util.UIState
import journeymap.api.v2.common.Context
import journeymap.client.model.map.MapType
import journeymap.client.ui.minimap.MiniMap
import journeymap.client.model.block.BiomeMD
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome

/**
 * JourneyMap for the rest of the mod ([MapAdapter]), through its API. Only reached through
 * [com.skystormer.skysmapexposer.MapMods.adapter], so its classes load only with JourneyMap
 * installed. Of its own it keeps the API handle and two small notes (whether the missing plugin was
 * said, when to tidy leftover waypoints); everything it shows on JourneyMap is removed on leaving a
 * world.
 */
object JourneyMapAdapter : MapAdapter {

    const val MOD_ID = "skysmapexposer"

    /** Set by [MapExposerPlugin] once JourneyMap has started it; null until then. */
    @Volatile
    var api: IClientAPI? = null

    private var missingSaid = false

    /** When you joined, until this mod's leftover temporary waypoints have been tidied away; 0 once they have. */
    private var tidyAfter = 0L

    override fun init() = JourneyMapMapMenus.register()

    /**
     * The hooks into JourneyMap with lines of their own and the internals it calls ([missingInternals]),
     * checked once at start; whatever is missing is said in the log, and the internals in
     * `/mapexposer` too. The other optional hooks are [optionalHooks].
     */
    override fun checkHooks() {
        if (!dimensionHooked()) Log.warn("Could not hook JourneyMap's full-screen map; its dimension button will snap back to yours")
        if (!minimapHooked()) Log.warn("Could not hook JourneyMap's map drawing; BlueMap's terrain and the biome tint will not show on its maps")
        missingInternals.forEach { Log.warn("This JourneyMap has no {}; {}", it.first, it.second) }
    }

    /** Hooks that may not apply to another JourneyMap (`require = 0`): where, the hook's name, and what goes without it. */
    override val optionalHooks = listOf(
        OptionalHook("journeymap.client.task.multi.BaseMapTask", "leaveServerLand", "land from the server that Bobby shows can't be kept off it"),
        OptionalHook("journeymap.client.ui.fullscreen.menu.FullScreenPopupMenu", "basicStart", "its right-click menu will not follow your layout from Edit menu"),
        OptionalHook("journeymap.client.ui.fullscreen.menu.FullScreenPopupMenu", "basicEnd", "its right-click menu will not follow your layout from Edit menu"),
        OptionalHook("journeymap.client.ui.waypointmanager.waypoint.WaypointEditor", "placeInShown", "a waypoint made where you stand from another dimension's map will take your own place, not that dimension's"),
        OptionalHook("journeymap.client.ui.fullscreen.layer.BlockInfoLayer", "keptBiome", "its line under the mouse will not name the biome of downloaded and shared areas"),
        OptionalHook("journeymap.client.data.SnapshotBlockDataAccessor", "sharedBiome", "downloaded and shared areas will not have their biomes in its own lookups"),
        OptionalHook("journeymap.client.ui.component.dropdown.PopupMenu", "barUnderMenu", "the map bar will not show while its right-click menu is open"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "selfOnlyWhereItMeansSomething", "your arrow will show on the End's map, or with the setting off"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "selfInShownDimension", "your arrow on another dimension's map will sit at your own coordinates, not that dimension's"),
        OptionalHook("journeymap.client.model.map.MapState", "radarOnlyAtHome", "the creatures and players around you will show on another dimension's map"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "waypointsOfShown", "another dimension's map will show your own dimension's waypoints"),
        OptionalHook("journeymap.client.waypoint.ClientWaypointImpl", "waypointsOfShown", "another dimension's map will show your own dimension's waypoints"),
        OptionalHook("journeymap.common.waypoint.WaypointImpl", "scaleOfShown", "waypoints on another dimension's map will be placed at your dimension's scale"),
        OptionalHook("journeymap.client.event.handlers.PopupMenuEventHandler", "noChatPosition", "its own Chat Position will stay on the right-click menu beside Copy coordinates"),
        OptionalHook("journeymap.client.render.draw.DrawMarkerStep", "exactHead", "players' heads will move a block at a time, and locked players and pings will not be kept at the minimap's edge"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "noHoverUnderPanels", "its buttons under a panel will light up while the mouse is over the panel"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "noTooltipUnderPanels", "its buttons under a panel will show tooltips while the mouse is over the panel"),
        OptionalHook("journeymap.client.render.map.MapRenderer", "tileAlpha", "guessed biomes on its biome map will be brighter than those it drew"),
        OptionalHook("journeymap.client.render.map.MapRenderer", "underGrid", "its grid will be hidden under BlueMap's terrain and the biome tint"),
        OptionalHook("journeymap.client.model.chunk.ChunkRenderContext", "otherWorldNeighbour", "night, topo and biome maps of a toggled dimension will not be drawn"),
        OptionalHook("journeymap.common.chunk.JMChunkSnapshot", "otherWorldSections", "night, topo and biome maps of a toggled dimension will not be drawn"),
        OptionalHook("journeymap.client.cartography.render.TopoRenderer", "otherWorldTop", "the topo map of a toggled dimension will be shaded by your dimension's height"),
        OptionalHook("journeymap.client.ui.fullscreen.menu.FullScreenPopupMenu", "skysmapexposer\$layout", "its right-click menu will not follow your layout from Edit menu"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "keepPickedDimension", "changing the map's type will take another dimension's map back to yours"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "chatOfShown", "its Chat Position key on another dimension's map will give your dimension's scale"),
        OptionalHook("journeymap.client.model.map.MapState", "waypointsOfShown", "another dimension's map will lose its waypoints while you drag it"),
        OptionalHook("journeymap.client.model.map.MapState", "filterWaypoints", "the marker filter will not hide waypoints"),
        OptionalHook("journeymap.client.event.handlers.PopupMenuEventHandler", "madeInShown", "a temporary waypoint made on another dimension's map will go into yours"),
        OptionalHook("journeymap.client.ui.waypointmanager.waypoint.WaypointEditor", "madeInShown", "a waypoint made in its editor from another dimension's map will go into yours"),
        OptionalHook("journeymap.client.command.CmdShareWaypoint", "ctrlShowsOnMap", "Ctrl+click on a position in chat will add it to its pending waypoints instead of showing it"),
    )

    /**
     * The internals of JourneyMap (beyond its API) whose loss costs a whole feature, each with what
     * goes without it; those this JourneyMap lacks, looked up once, for the log and `/mapexposer`.
     * This mod calls more of them than these; each call is caught where it is made, so a JourneyMap
     * update that renames one costs that part and never crashes the game.
     */
    val missingInternals: List<Pair<String, String>> by lazy {
        listOf(
            Triple("journeymap.client.ui.fullscreen.Fullscreen", "getBlockAtMouse", "the block under the mouse (right-click biome entry, other dimension's coordinates)"),
            Triple("journeymap.client.ui.fullscreen.Fullscreen", "getZoom", "BlueMap's terrain over all of the full-screen map at its zoom"),
            Triple("journeymap.client.ui.UIManager", "getOrOpenFullscreenMap", "Go to from the player list"),
            Triple("journeymap.client.render.draw.DrawUtil", "drawLabel", "Map Exposer's lines beside JourneyMap's own on its map (they go at the top instead)"),
            Triple("journeymap.client.io.FileHandler", "getJMWorldDir", "downloads, clearing, imports, saving and the biome tint (its folders)"),
            Triple("journeymap.client.io.FileHandler", "getDimPath", "downloads, clearing, imports, saving and the biome tint (its folders)"),
            Triple("journeymap.client.model.region.RegionImageCache", "getRegionImageSets", "downloads, clearing and imports (which regions it holds)"),
            Triple("journeymap.client.model.block.BlockMD", "get", "shared terrain added in its colours"),
            Triple("journeymap.client.model.block.BiomeMD", "getGrassColor", "biome colours you changed in it (the game's own are used)"),
            Triple("journeymap.client.render.JmRenderRouter", "addGuiElement", "BlueMap's terrain and the biome tint on the minimap"),
            Triple("journeymap.client.render.map.Renderer", "markOverlaySurfaceDirty", "the minimap redrawing when this mod's pictures change"),
            Triple("journeymap.common.chunk.JMChunkCache", "getMemOnly", "downloaded and shared areas in saved terrain files (its chunk cache)"),
            Triple("journeymap.common.chunk.JMChunkStorage", "write", "downloaded and shared areas in saved terrain files (its chunk cache)"),
            Triple("journeymap.client.JourneymapClient", "getFullMapProperties", "the cave notice's Show the surface button"),
            Triple("journeymap.client.ui.minimap.MiniMap", "state", "land from the server on the layer the minimap shows, as you climb with the full-screen map closed"),
            Triple("journeymap.client.ui.fullscreen.Fullscreen", "state", "the cave notice's Show the surface button"),
            Triple("journeymap.client.model.region.LodChainRegistry", "registerRegion", "downloads, imports and undo showing at once (they show after rejoining)"),
            Triple("journeymap.client.model.region.LodRegionCache", "invalidate", "downloads, imports and undo showing zoomed out at once"),
        ).filter { (type, method, _) ->
            try {
                Class.forName(type).methods.none { it.name == method }
            } catch (e: Throwable) {
                true
            }
        }.map { (type, method, what) -> "${type.substringAfterLast('.')}.$method" to "$what will not work" }
    }

    private fun dimensionHooked() = MapExposerClient.injected("journeymap.client.model.map.MapState", "keepDimension")

    private fun minimapHooked() = MapExposerClient.injected("journeymap.client.render.map.PolygonGeometryDrawPass", "drawTerrain")

    override val tintsMinimap: Boolean get() = true

    // JourneyMap starts its plugins with itself, so by the time a world opens it has, or never will.
    override fun join() {
        JourneyMapRegionReturn.join()
        tidyAfter = System.currentTimeMillis() + TIDY_DELAY_MS
        if (api == null && !missingSaid) {
            missingSaid = true
            Log.warn("JourneyMap has not started this mod's plugin; nothing will be drawn on it")
        }
    }

    override fun leave() {
        lastShown = null
        JourneyMapRegionReturn.leave()
        JourneyMapRegionJob.forget()
        JourneyMapLiveSync.forget()
        api?.let(JourneyMapWaypoints::tidy)
        api?.let(JourneyMapPins::removeDrawn)
        JourneyMapPins.forget()
        JourneyMapTerrain.forget()
        JourneyMapBiomes.forget()
        JourneyMapGuessMap.forget()
        JourneyMapOtherMaps.forget()
        JourneyMapImportedBiomes.forget()
        OverlayBiomes.forget()
        JourneyMapPictures.forget()
        JourneyMapMapMenus.forget()
        JourneyMapChunkCache.forget()
    }

    override fun tick(client: Minecraft, session: Session?) {
        // First, and even without the plugin: a Go to opens JourneyMap's map itself, and must still be given up in time.
        JourneyMapDimension.tick(client)
        val api = api ?: return
        val level = client.level ?: return
        if (tidyAfter != 0L && System.currentTimeMillis() >= tidyAfter) {
            tidyAfter = 0L
            JourneyMapWaypoints.tidy(api)
        }
        fullscreen()?.let { state -> JourneyMapDimension.of(state)?.let { lastShown = it to (layerOf(state).takeIf(MapLayers::validLayer) ?: MapLayers.SURFACE) } }
        JourneyMapFiles.look()
        JourneyMapRegionJob.tick()
        JourneyMapLiveSync.tick()
        JourneyMapPins.tick(api, shownDimension(), MapExposerClient.dimensionOf(level))
        JourneyMapTerrain.tick(api, session)
        JourneyMapBiomes.tick(api)
        JourneyMapGuessMap.tick(api)
        JourneyMapOtherMaps.tick(api)
    }

    /** As its biome map paints them, your changes to its colours included; null (the game's own) if this JourneyMap keeps them elsewhere. */
    override fun biomeColours(biome: ResourceKey<Biome>): BiomeColours? = try {
        BiomeMD.get(biome)?.let { BiomeColours(it.getGrassColor(0.0, 0.0), it.waterColor, it.fogColor) }
    } catch (e: Throwable) {
        null
    }

    override val regionExtension get() = ".png"

    override fun backupTarget(): com.skystormer.skysmapexposer.backups.Backups.Target? = JourneyMapBackups.backupTarget()

    override fun home() = JourneyMapBackups.home()

    override fun mappedFolder(dimensionId: String): java.nio.file.Path? = JourneyMapFiles.dayFolder(dimensionId)

    override fun backUpWholeMap(): String = JourneyMapBackups.backUpWholeMap()

    override fun restore(preview: com.skystormer.skysmapexposer.backups.Backups.Preview, done: (com.skystormer.skysmapexposer.backups.Backups.Restored?, String?) -> Unit): String? = JourneyMapBackups.restore(preview, done)

    override fun clearTarget(dimension: String?, layer: Int?): Pair<ClearRules.Target?, String?> = JourneyMapClear.target(dimension, layer)

    override fun startClear(target: ClearRules.Target, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>): String? =
        JourneyMapClear.start(target, rule, regions)

    override fun summary(): String = if (api == null) "" else JourneyMapTerrain.summary()

    override fun status(say: (String) -> Unit) {
        say(Ui.text("skysmapexposer.map.journeymap_plugin") + if (api != null) Ui.text("skysmapexposer.map.loaded") else Ui.text("skysmapexposer.map.not_started_api"))
        if (api != null) say(Ui.text("skysmapexposer.map.on_journeymap", JourneyMapPins.summary(), JourneyMapBiomes.summary()?.let { ", $it" } ?: ""))
        fun mark(ok: Boolean) = if (ok) Ui.text("skysmapexposer.map.mark_ok") else Ui.text("skysmapexposer.map.mark_missing")
        say(Ui.text("skysmapexposer.map.journeymap_hooks_dimension_minimap", mark(dimensionHooked()), mark(minimapHooked()), mark(JourneyMapChunkCache.knownFormat)) + if (missingInternals.isEmpty()) mark(true) else Ui.text("skysmapexposer.map.internals_missing", missingInternals.joinToString { it.first }))
    }

    /** The full-screen map's dimension ([JourneyMapDimension.shown]). */
    override fun shownDimension(): String? = JourneyMapDimension.shown()?.identifier()?.toString()

    override fun shownLayer(): Int? = fullscreen()?.let(::layerOf)

    /** The dimension and layer the full-screen map showed last. */
    private var lastShown: Pair<String, Int>? = null

    /**
     * The layer the full-screen map shows of [dimension], or showed last: it is closed by the time a button in chat is
     * pressed. The surface if it has not shown that dimension.
     */
    fun lastLayer(dimension: String): Int = lastShown?.takeIf { it.first == dimension }?.second ?: MapLayers.SURFACE

    /** The layer [state]'s map shows, as Xaero numbers them ([MapLayers]): its day map is the surface and its cave map a cave layer. */
    fun layerOf(state: UIState): Int = if (state.mapType == Context.MapType.Underground) state.chunkY ?: 0 else MapLayers.SURFACE

    override fun goTo(dimension: String, x: Int, z: Int, from: Screen?): Boolean = JourneyMapDimension.goTo(dimension, x, z, from)

    override val goToUnderWay: Boolean get() = JourneyMapDimension.goingTo

    override fun fullMapOpen(screen: Screen?): Boolean = screen is journeymap.client.ui.fullscreen.Fullscreen

    /** Also JourneyMap's own screens opened from the map (its right-click menu, waypoint editor, pickers), which close it for a moment. */
    override fun onTheMap(screen: Screen?): Boolean =
        super.onTheMap(screen) || screen?.javaClass?.name?.startsWith("journeymap.client.ui.") == true

    /**
     * Switches off JourneyMap's "show caves" for the full-screen map, which takes it to the cave map
     * whenever you are underground, and puts it back on the day map.
     */
    override fun showSurface(dimension: String): String = try {
        val properties = journeymap.client.JourneymapClient.getInstance().fullMapProperties
        properties.showCaves.set(false)
        properties.save()
        val state = journeymap.client.ui.fullscreen.Fullscreen.state()
        if (state.mapType?.isUnderground == true) state.setMapType(journeymap.client.model.map.MapType.day(levelKey(dimension)))
        Ui.text("skysmapexposer.map.journeymaps_full_screen_map")
    } catch (e: Throwable) {
        Log.error("Could not switch JourneyMap's full-screen map to the surface", e)
        Ui.text("skysmapexposer.map.could_not_switch_to_surface")
    }

    override fun addSharedTerrain(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean): String =
        JourneyMapTerrainAdd.add(file, unexploredOnly)

    override val canDownload: Boolean get() = true

    /** The kind of map and the layer JourneyMap's minimap draws now, or null if this JourneyMap keeps that elsewhere. */
    private fun minimapDraws(): MapType? = try {
        MiniMap.state()?.mapType
    } catch (_: LinkageError) {
        null
    }

    override val canLiveSync: Boolean get() = api != null

    override val liveSyncWantsGround: Boolean get() = com.skystormer.skysmapexposer.Config.detailedLook == com.skystormer.skysmapexposer.Config.DetailedLook.EXPLORED

    /**
     * It has one id for the whole server, from the server or made by its own settings, and none on most. That can come some
     * seconds after you joined. Kept shortened, as it may have the server's address in it.
     */
    override fun worlds(level: ClientLevel): Worlds.Reading {
        val id = journeymap.client.JourneymapClient.getInstance().currentWorldId?.takeIf { it.isNotEmpty() }?.let { java.util.UUID.nameUUIDFromBytes(it.toByteArray()).toString().take(13) }
        val dimensions = (Minecraft.getInstance().connection?.levels().orEmpty() + level.dimension()).map { it.identifier().toString() }
        return Worlds.Reading(if (id == null) emptyMap() else dimensions.associateWith { id }, settled = id != null, patience = 100, mayBeOld = true)
    }

    /** It has one folder open at a time, that of the world you are in. Not while it has none. */
    override fun isOfThisWorld(dimension: String, folder: java.nio.file.Path): Boolean =
        JourneyMapFiles.dimensionFolder(dimension)?.parent?.plain()?.let { folder.plain().startsWith(it) } == true

    /** Under a ceiling only in the Nether, which JourneyMap has a renderer of its own for. */
    override fun takesServerLand(level: ClientLevel): Boolean =
        canLiveSync && (!level.dimensionType().hasCeiling() || (level.dimension() == Level.NETHER && JourneyMapOtherWorld.hooked))

    /** Of the full-screen map while that is open, else of the minimap. Its day map of the Nether is the roof. */
    override fun drawnLayer(level: ClientLevel): MapLayers.Drawn? {
        val full = fullscreen()
        val state = full ?: api?.getUIState(Context.UI.Minimap)?.takeIf { it.active } ?: return null
        val dimension = MapExposerClient.dimensionOf(level)
        // What JourneyMap says of its minimap stays as it was while you climb, until the full-screen map is opened.
        val drawn = if (full == null) minimapDraws() else null
        val layer = if (drawn != null) {
            if (drawn.dimension != level.dimension()) return null
            if (drawn.isUnderground) drawn.vSlice ?: return null else if (drawn.isDay) MapLayers.SURFACE else return null
        } else {
            if (JourneyMapDimension.of(state) != dimension || (state.mapType != Context.MapType.Underground && state.mapType != Context.MapType.Day)) return null
            layerOf(state)
        }
        if (!MapLayers.validLayer(layer)) return null
        val folder = JourneyMapFiles.layerFolder(dimension, layer) ?: return null
        if (layer == MapLayers.SURFACE) return MapLayers.Drawn(layer, folder)
        // JourneyMap looks for the floor as far down as it goes.
        return MapLayers.Drawn(layer, folder, MapLayers.topOf(layer), MapLayers.topOf(layer) + 1 - level.minY)
    }

    override fun prepareLand(patch: LandPatch) = JourneyMapLiveSync.prepareLand(patch)

    override fun liveSyncQueueFull(): Boolean = JourneyMapLiveSync.queueFull()

    override fun enqueueLiveSync(patch: WorldMapLivePatch): Boolean = JourneyMapLiveSync.enqueue(patch)

    override fun forgetLiveSync() = JourneyMapLiveSync.forget()

    override fun download(unexploredOnly: Boolean, area: ShareFormat.Area?, dimension: String?): String = JourneyMapDownload.start(unexploredOnly, area, dimension)

    override val waypoints: WaypointStore? get() = api?.let(::JourneyMapWaypoints)

    override fun waypointsIn(dimension: String): List<MarkerFilter.Item> = api?.let { JourneyMapWaypointFilter.of(it, dimension) }.orEmpty()

    override fun waypointsUnavailable(): String? = if (api != null) null else Ui.text("skysmapexposer.map.plugin_not_started")

    override fun saveTerrain(area: ShareFormat.Area?, confirmed: Boolean, dimension: String?): SharedTerrain.Answer =
        (dimension ?: shownDimension())?.let { JourneyMapTerrainSave.save(it, area, confirmed) } ?: SharedTerrain.Answer(Ui.text("skysmapexposer.common.not_in_world"))
    /** How long after joining before leftover temporary waypoints are looked for: a server sends its waypoints a moment after you join. */
    private const val TIDY_DELAY_MS = 5_000L

    private fun fullscreen() = api?.getUIState(Context.UI.Fullscreen)?.takeIf { it.active }
}
