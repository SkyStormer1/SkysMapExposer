package com.skystormer.skysmapexposer.journeymap

import com.skystormer.skysmapexposer.backups.journeymap.JourneyMapBackups
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapBiomes
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapEdits
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapOtherMaps
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapMinimap
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.pins.journeymap.JourneyMapPins
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapTerrainSave
import com.skystormer.skysmapexposer.waypoints.journeymap.JourneyMapWaypoints
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.OptionalHook
import com.skystormer.skysmapexposer.levelKey
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.download.MapBorder
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.pins.MapPins
import net.minecraft.network.chat.Component
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.Ui
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.client.util.UIState
import journeymap.api.v2.common.Context
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.Registries
import java.util.UUID

/**
 * JourneyMap for the rest of the mod ([MapAdapter]), through its API. Only reached through
 * [com.skystormer.skysmapexposer.MapMods.adapter], so its classes load only with JourneyMap
 * installed. It keeps nothing but the API handle: everything it shows on JourneyMap is removed on
 * leaving a world.
 */
object JourneyMapAdapter : MapAdapter {

    const val MOD_ID = "skysmapexposer"

    /** Set by [MapExposerPlugin] once JourneyMap has started it; null until then. */
    @Volatile
    var api: IClientAPI? = null

    private var missingSaid = false

    /** When you joined, until this mod's leftover temporary waypoints have been tidied away; 0 once they have. */
    private var tidyAfter = 0L

    override fun init() = JourneyMapMenus.register()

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
        OptionalHook("journeymap.client.render.draw.DrawMarkerStep", "exactHead", "players' heads will move a block at a time"),
        OptionalHook("journeymap.client.render.map.MapRenderer", "underGrid", "its grid will be hidden under BlueMap's terrain and the biome tint"),
        OptionalHook("journeymap.client.model.chunk.ChunkRenderContext", "otherWorldNeighbour", "night, topo and biome maps of a toggled dimension will not be drawn"),
        OptionalHook("journeymap.common.chunk.JMChunkSnapshot", "otherWorldSections", "night, topo and biome maps of a toggled dimension will not be drawn"),
        OptionalHook("journeymap.client.cartography.render.TopoRenderer", "otherWorldTop", "the topo map of a toggled dimension will be shaded by your dimension's height"),
        OptionalHook("journeymap.client.ui.fullscreen.menu.FullScreenPopupMenu", "skysmapexposer\$layout", "its right-click menu will not follow your layout from Edit menu"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "keepPickedDimension", "changing the map's type will take another dimension's map back to yours"),
        OptionalHook("journeymap.client.ui.fullscreen.Fullscreen", "chatOfShown", "its Chat Position key on another dimension's map will give your dimension's scale"),
        OptionalHook("journeymap.client.model.map.MapState", "waypointsOfShown", "another dimension's map will lose its waypoints while you drag it"),
        OptionalHook("journeymap.client.event.handlers.PopupMenuEventHandler", "madeInShown", "a temporary waypoint made on another dimension's map will go into yours"),
        OptionalHook("journeymap.client.ui.waypointmanager.waypoint.WaypointEditor", "madeInShown", "a waypoint made in its editor from another dimension's map will go into yours"),
        OptionalHook("journeymap.client.command.CmdShareWaypoint", "ctrlShowsOnMap", "Ctrl+click on a position in chat will add it to its pending waypoints instead of showing it"),
    )

    /**
     * JourneyMap's own classes and methods this mod calls beyond its API, each with what goes without
     * it; those this JourneyMap lacks. Looked up once: a JourneyMap update that renames one costs
     * that part, says so, and never crashes the game.
     */
    val missingInternals: List<Pair<String, String>> by lazy {
        listOf(
            Triple("journeymap.client.ui.fullscreen.Fullscreen", "getBlockAtMouse", "the block under the mouse (right-click biome entry, other dimension's coordinates)"),
            Triple("journeymap.client.ui.fullscreen.Fullscreen", "getZoom", "BlueMap's terrain over all of the full-screen map at its zoom"),
            Triple("journeymap.client.ui.UIManager", "getOrOpenFullscreenMap", "Go to from the player list"),
            Triple("journeymap.client.render.draw.DrawUtil", "drawLabel", "Map Exposer's lines beside JourneyMap's own on its map (they go at the top instead)"),
            Triple("journeymap.client.io.FileHandler", "getJMWorldDir", "downloads, clearing, imports, saving and the biome tint (its folders)"),
            Triple("journeymap.client.model.region.RegionImageCache", "getRegionImageSets", "downloads, clearing and imports (which regions it holds)"),
            Triple("journeymap.client.model.block.BlockMD", "get", "shared terrain added in its colours"),
            Triple("journeymap.client.render.JmRenderRouter", "addGuiElement", "BlueMap's terrain and the biome tint on the minimap"),
            Triple("journeymap.client.render.map.Renderer", "markOverlaySurfaceDirty", "the minimap redrawing when this mod's pictures change"),
            Triple("journeymap.common.chunk.JMChunkCache", "getMemOnly", "downloaded and shared areas in saved terrain files (its chunk cache)"),
            Triple("journeymap.common.chunk.JMChunkStorage", "write", "downloaded and shared areas in saved terrain files (its chunk cache)"),
            Triple("journeymap.client.JourneymapClient", "getFullMapProperties", "the cave notice's Show the surface button"),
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
        tidyAfter = System.currentTimeMillis() + TIDY_DELAY_MS
        if (api == null && !missingSaid) {
            missingSaid = true
            Log.warn("JourneyMap has not started this mod's plugin; nothing will be drawn on it")
        }
    }

    override fun leave() {
        JourneyMapEdits.forget()
        // A terrain file being saved stops, as Xaero's does: it reads this world's files.
        JourneyMapTerrainSave.cancel()
        api?.let(JourneyMapWaypoints::forget)
        api?.removeAll(MOD_ID)
        JourneyMapPins.forget()
        JourneyMapTerrain.forget()
        JourneyMapBiomes.forget()
        JourneyMapOtherMaps.forget()
        JourneyMapImportedBiomes.forget()
        OverlayBiomes.forget()
        JourneyMapMinimap.forget()
        JourneyMapMenus.forget()
    }

    override fun tick(client: Minecraft, session: Session?) {
        val api = api ?: return
        val level = client.level ?: return
        if (tidyAfter != 0L && System.currentTimeMillis() >= tidyAfter) {
            tidyAfter = 0L
            JourneyMapWaypoints.tidy(api)
        }
        JourneyMapMenus.tick(client)
        JourneyMapEdits.tick()
        JourneyMapPins.tick(api, shownDimension(), MapExposerClient.dimensionOf(level))
        JourneyMapTerrain.tick(api, session)
        JourneyMapBiomes.tick(api)
        JourneyMapOtherMaps.tick(api)
    }

    /** Whether a head is drawn for the player [uuid], so JourneyMap's radar leaves them off ([MapPins.drawsPlayer]). */
    @JvmStatic
    fun drawsPlayer(client: Minecraft, minimap: Boolean, uuid: java.util.UUID): Boolean =
        api != null && MapMods.adapter === this &&
            MapPins.drawsPlayer(client.level?.let(MapExposerClient::dimensionOf), minimap, uuid)

    override val regionExtension get() = ".png"

    override fun backupTarget(): com.skystormer.skysmapexposer.backups.Backups.Target? = JourneyMapBackups.backupTarget()

    override fun mappedFolder(dimensionId: String): java.nio.file.Path? = JourneyMapFiles.dayFolder(dimensionId)

    override fun backUpWholeMap(done: (String) -> Unit): String = JourneyMapBackups.backUpWholeMap(done)

    override fun restore(preview: com.skystormer.skysmapexposer.backups.Backups.Preview, done: (com.skystormer.skysmapexposer.backups.Backups.Restored?, String?) -> Unit): String? = JourneyMapBackups.restore(preview, done)

    override fun clearPreview(kind: com.skystormer.skysmapexposer.overlay.ClearRules.Kind, box: MapBorder.Box?): Component = JourneyMapEdits.clearPreview(kind, box)

    override fun clear(kind: com.skystormer.skysmapexposer.overlay.ClearRules.Kind, box: MapBorder.Box?, previewed: Pair<String, Int>?): String =
        JourneyMapEdits.clear(kind, box, previewed)

    override fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {
        root.then(biomeCommand())
        // The same as Xaero's: the chunks between two block positions, from the map shown.
        root.then(SharedTerrain.command({ area, confirmed ->
            shownDimension()?.let { JourneyMapTerrainSave.save(it, area, confirmed) } ?: SharedTerrain.Answer(Ui.text("skysmapexposer.map.not_in_world"))
        }) {
            if (JourneyMapTerrainSave.cancel()) Ui.text("skysmapexposer.map.stopping_terrain_file_save") else Ui.text("skysmapexposer.map.no_map_file_being")
        })
    }

    /**
     * `biome` lists the biomes highlighted, `biome <name or id>` highlights one or stops, `biome clear`
     * stops them all; on Xaero's map the map bar does this, and JourneyMap's right-click menu offers
     * the biome under the click.
     */
    private fun biomeCommand(): LiteralArgumentBuilder<FabricClientCommandSource> {
        fun biomes() = Minecraft.getInstance().level?.registryAccess()?.lookupOrThrow(Registries.BIOME)?.listElementIds()?.toList().orEmpty()
        return ClientCommands.literal("biome")
            .executes {
                Ui.reply(it, if (!BiomePicks.any) Ui.text("skysmapexposer.map.no_biomes_are_highlighted") else BiomePicks.all.keys.joinToString(", ", Ui.text("skysmapexposer.map.highlighted")) { key -> BiomePicks.nameOf(key) })
            }
            .then(ClientCommands.literal("clear").executes { BiomePicks.clear(); Ui.reply(it, Ui.text("skysmapexposer.map.biome_highlights_cleared")) })
            .then(ClientCommands.argument("biome", StringArgumentType.greedyString())
                .suggests { _, builder ->
                    val typed = builder.remaining.lowercase()
                    biomes().map { it.identifier().toString() }.filter { it.contains(typed) }.sorted().forEach(builder::suggest)
                    builder.buildFuture()
                }
                .executes {
                    val typed = StringArgumentType.getString(it, "biome").trim()
                    val biome = biomes().firstOrNull { key -> key.identifier().toString() == typed || key.identifier().path == typed }
                        ?: biomes().firstOrNull { key -> BiomePicks.nameOf(key).equals(typed, ignoreCase = true) }
                        ?: return@executes Ui.reply(it, Ui.text("skysmapexposer.map.no_biome_called_here", typed))
                    BiomePicks.toggle(biome)
                    Ui.reply(it, Ui.text(if (BiomePicks.isPicked(biome)) "skysmapexposer.map.highlighting" else "skysmapexposer.map.no_longer_highlighting", BiomePicks.nameOf(biome)))
                })
    }

    override fun status(say: (String) -> Unit) {
        say(Ui.text("skysmapexposer.map.journeymap_plugin") + if (api != null) Ui.text("skysmapexposer.map.loaded") else Ui.text("skysmapexposer.map.not_started_api"))
        if (api != null) say(Ui.text("skysmapexposer.map.on_journeymap", JourneyMapPins.summary(), JourneyMapTerrain.summary(), JourneyMapBiomes.summary()?.let { ", $it" } ?: ""))
        fun mark(ok: Boolean) = if (ok) Ui.text("skysmapexposer.map.mark_ok") else Ui.text("skysmapexposer.map.mark_missing")
        say(Ui.text("skysmapexposer.map.journeymap_hooks_dimension_minimap", mark(dimensionHooked()), mark(minimapHooked() && JourneyMapMinimap.working), mark(JourneyMapChunkCache.knownFormat)) + if (missingInternals.isEmpty()) mark(true) else Ui.text("skysmapexposer.map.internals_missing", missingInternals.joinToString { it.first }))
    }

    /** The full-screen map's dimension while it is open; otherwise yours, which it opens on. */
    override fun shownDimension(): String? {
        val shown = fullscreen()?.dimension ?: Minecraft.getInstance().level?.dimension()
        return shown?.identifier()?.toString()
    }

    /** The dimension shown, while JourneyMap shows a layer BlueMap's picture does not belong in. */
    override fun cavesShown(session: Session): String? {
        val state = fullscreen() ?: return null
        val dimension = state.dimension?.identifier()?.toString() ?: return null
        val map = session.server.mapFor(dimension) ?: return null
        return dimension.takeIf { !blueMapLayerShown(session, dimension, map, state) }
    }

    /**
     * Whether JourneyMap is showing the layer BlueMap's picture belongs in, by Xaero's rule
     * ([MapLayers.blueMapLayer]): its day map is the surface and its cave map a cave layer.
     */
    fun blueMapLayerShown(session: Session, dimension: String, map: String, state: UIState): Boolean {
        val shown = if (state.mapType == Context.MapType.Underground) state.chunkY ?: 0 else MapLayers.SURFACE
        return MapLayers.blueMapLayer(shown, { SeaFloor.hasCeiling(dimension) }) { session.view(map) } != null
    }

    override fun goTo(dimension: String, x: Int, z: Int, from: Screen?, player: UUID?): Boolean =
        JourneyMapMenus.goTo(dimension, x, z, from)

    override fun fullMapOpen(screen: Screen?): Boolean = screen is journeymap.client.ui.fullscreen.Fullscreen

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
        JourneyMapEdits.addShared(file, unexploredOnly)

    override fun downloadStatus(): String? = JourneyMapEdits.status()?.takeIf { JourneyMapEdits.running }

    override val downloading: Boolean get() = JourneyMapEdits.downloading

    override fun cancelDownload(): Boolean = JourneyMapEdits.cancel()

    override val canDownload: Boolean get() = true

    override fun download(unexploredOnly: Boolean, area: ShareFormat.Area?): String = JourneyMapEdits.download(unexploredOnly, area)

    override fun myWaypoints(dimension: String?): Pair<String, List<ShareableWaypoint>>? = api?.let { JourneyMapWaypoints.mine(it, dimension) }

    override fun addWaypoints(dimension: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): MapAdapter.WaypointsAdded =
        api?.let { JourneyMapWaypoints.addShared(it, dimension, from, waypoints) } ?: MapAdapter.WaypointsAdded(Ui.text("skysmapexposer.map.plugin_not_started"))

    override fun setTemporary(dimension: String, name: String, x: Int, y: Int?, z: Int): String =
        api?.let { JourneyMapWaypoints.temporaryAt(it, dimension, name, x, y, z) } ?: Ui.text("skysmapexposer.map.plugin_not_started")

    /** How long after joining before leftover temporary waypoints are looked for: a server sends its waypoints a moment after you join. */
    private const val TIDY_DELAY_MS = 5_000L

    private fun fullscreen() = api?.getUIState(Context.UI.Fullscreen)?.takeIf { it.active }
}
