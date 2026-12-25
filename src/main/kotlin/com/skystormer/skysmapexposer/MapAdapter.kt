package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.biomes.BiomeColours
import com.skystormer.skysmapexposer.download.DownloadOffer
import com.skystormer.skysmapexposer.download.LandPatch
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.gui.MarkerListScreen
import com.skystormer.skysmapexposer.gui.PlayerListScreen
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.MapShapes
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.waypoints.WaypointStore
import com.skystormer.skysmapexposer.waypoints.Waypoints
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome

/**
 * What the rest of the mod asks of the map mod that is installed ([MapMods.adapter]). Everything
 * else works from BlueMap, chat and the game alone, so a map only has to answer these. Its classes
 * are only loaded through here, and only when that map is installed.
 *
 * The ones with a default are things a map may not have; the default is "this map can't".
 */
interface MapAdapter {

    /** Once, as the game starts: hooks into the map's own screens and events. */
    fun init()

    /** Hooks into the map that may not apply to another version of it, checked at start by [OptionalHooks]. */
    val optionalHooks: List<OptionalHook>

    /** Once the game is up: logs which of this mod's required hooks into the map did not take; the optional ones are [optionalHooks]. */
    fun checkHooks()

    fun join()

    /** Leaving a world: everything made for it is let go. */
    fun leave()

    /** Client thread, every tick. */
    fun tick(client: Minecraft, session: Session?)

    /** Commands under `/mapexposer` that only this map has. */
    fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {}

    /** This map's lines in `/mapexposer`, after the mod's own. */
    fun status(say: (String) -> Unit)

    /** The dimension the full-screen map is showing, which need not be the one you are in. */
    fun shownDimension(): String?

    /** This map's own colours for [biome], one the game knows; null for a map with none of its own, which gets the game's ([BiomeColours]). */
    fun biomeColours(biome: ResourceKey<Biome>): BiomeColours? = null

    /** Which of the server's worlds this map says you are in, with [level] the one you are in; null if it has nothing to say (yet) ([Worlds]). Client thread. */
    fun worlds(level: ClientLevel): Worlds.Reading? = null

    /** Whether its map of [dimension] with the region files in [folder] is of the world whose notes are in use ([Worlds.isHere]). Client thread. */
    fun isOfThisWorld(dimension: String, folder: java.nio.file.Path): Boolean = true

    /** The layer the full-screen map shows: [MapLayers.SURFACE] or a cave layer, as Xaero numbers them; null if not known. */
    fun shownLayer(): Int?

    /** The dimension shown, while the map shows caves that BlueMap's picture is not drawn over ([MapLayers.blueMapLayer]). */
    fun cavesShown(session: Session): String? {
        val dimension = shownDimension() ?: return null
        val layer = shownLayer() ?: return null
        val map = session.server.mapFor(dimension) ?: return null
        return dimension.takeIf { MapLayers.blueMapLayer(layer, { SeaFloor.hasCeiling(dimension) }) { session.view(map) } == null }
    }

    /** Whether [screen] is this map's full-screen map. */
    fun fullMapOpen(screen: Screen?): Boolean = false

    /**
     * Whether [screen] counts as being on the full-screen map: the map itself, or the player or
     * marker list or the question before a big save, which close it for a moment. Leaving it puts the map back on your dimension and drops the Go
     * to outline ([MapPins.tick]).
     */
    fun onTheMap(screen: Screen?): Boolean = fullMapOpen(screen) || screen is PlayerListScreen || screen is MarkerListScreen || (screen != null && screen === SharedTerrain.asking)

    /** Switches the full-screen map of [dimension] from caves to the surface, for good; what to tell you. */
    fun showSurface(dimension: String): String = Ui.text("skysmapexposer.chat.map_cant_switch_surface")

    /**
     * Shows [x], [z] of [dimension] on the full-screen map, opening it over [from] if needed; zoomed
     * in to [GO_TO_ZOOM]. False if it can't. Reached through [MapPins.goTo], which outlines the
     * player gone to.
     */
    fun goTo(dimension: String, x: Int, z: Int, from: Screen?): Boolean

    /** Whether a Go to is still on its way (the map opening, or switching dimension): you have not left the map yet. */
    val goToUnderWay: Boolean get() = false

    /** What the BlueMap layer drew last, for the settings screen and `/mapexposer`. */
    fun summary(): String = ""

    /** Whether this map's minimap shows the picked biomes too, so the map bar offers the switch for it. */
    val tintsMinimap: Boolean get() = false

    /** This map's own waypoints, for all that is done with them below ([Waypoints]); null when there are none to use ([waypointsUnavailable]). */
    val waypoints: WaypointStore? get() = null

    /** Why waypoints can't be saved, set or shared on this map, or null when they can. */
    fun waypointsUnavailable(): String? = Ui.text("skysmapexposer.chat.map_cant_take_waypoints")

    /** Your waypoints of [dimension] (the one you are in when null), to share; null with none to read. */
    fun myWaypoints(dimension: String? = null): Pair<String, List<ShareableWaypoint>>? = waypoints?.mine(dimension)

    /**
     * Every waypoint of yours in [dimension], temporary and death ones too, for the marker filter and
     * its list ([MarkerFilter]). A map that lists them also leaves out of its drawing those the
     * filter does not let in ([MarkerFilter.hidesWaypoint]).
     */
    fun waypointsIn(dimension: String): List<MarkerFilter.Item> = emptyList()

    /**
     * What adding waypoints did: the line to tell you ([said]) and how many went in ([added]; 0 when
     * you had them all, null when none could be added), so a caller never has to read the line.
     */
    class WaypointsAdded(val said: String, val added: Int? = null)

    /**
     * A temporary waypoint called [name] (where the map lets one be named) at ([x], [y], [z]) of
     * [dimension], in that dimension's own waypoints wherever you are, gone when you leave; [y] null
     * when not known. One rule on every map, from a pin too: it looks as the map's own temporary
     * waypoints do (Xaero names and colours them itself), never in a pin's colour, which only Save
     * as waypoint keeps. What to tell you.
     */
    fun setTemporary(dimension: String, name: String, x: Int, y: Int?, z: Int): String =
        waypoints?.let { Waypoints.setTemporary(it, dimension, name, x, y, z) } ?: waypointsUnavailable().orEmpty()

    /** Adds waypoints [from] someone else to [dimension]. */
    fun addWaypoints(dimension: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): WaypointsAdded =
        this.waypoints?.let { Waypoints.addShared(it, dimension, from, waypoints) } ?: WaypointsAdded(waypointsUnavailable().orEmpty())

    /** Saves [pin] as a waypoint of [dimension], the one its coordinates are in, wherever you are. What to tell you. */
    fun saveWaypoint(pin: Markers.Pin, dimension: String): String =
        waypoints?.let { Waypoints.save(it, pin, dimension) } ?: waypointsUnavailable().orEmpty()

    /** A temporary waypoint at block ([x], [z]) of [dimension]'s counterpart in the other dimension ([WaypointRules.counterpart]). What to tell you. */
    fun setCounterpart(x: Int, z: Int, dimension: String): String =
        waypoints?.let { Waypoints.setCounterpart(it, x, z, dimension) } ?: waypointsUnavailable().orEmpty()

    /** Whether Sky's Map Shapes draws on this map, so a pin's menu offers to add a shape there ([MapShapes]). */
    val takesShapes: Boolean get() = false

    /**
     * Starts saving the terrain of the chunks of [area], or of all the map shown when null, to a file
     * ([com.skystormer.skysmapexposer.sharing.TerrainSave]). [dimension] is the one the menu was opened
     * on (null: the one shown now): a save that asks first is answered from a question screen, and a
     * map that forgets what it showed once closed (JourneyMap's) must still save what was asked about.
     */
    fun saveTerrain(area: ShareFormat.Area?, confirmed: Boolean, dimension: String? = null): SharedTerrain.Answer =
        SharedTerrain.Answer(Ui.text("skysmapexposer.chat.this_map_mod_cannot"))

    /**
     * Adds shared terrain file [file] (opened as [id]) to this map; with [unexploredOnly], only where
     * it has nothing. What to tell the player, or null when it asked in chat instead.
     */
    fun addSharedTerrain(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean): String? =
        Ui.text("skysmapexposer.chat.this_map_mod_cannot")

    /** Whether BlueMap can be downloaded into this map ([download]). */
    val canDownload: Boolean get() = false

    /** Whether live BlueMap surface sync can write into this map ([enqueueLiveSync]). */
    val canLiveSync: Boolean get() = false

    /** Whether [enqueueLiveSync]'s patches are to have the ground around their chunks ([WorldMapLivePatch.ground]). */
    val liveSyncWantsGround: Boolean get() = false

    /** Whether land the server sends for the level you are in can go on this map ([com.skystormer.skysmapexposer.serverdata.MapLand]). */
    fun takesServerLand(level: ClientLevel): Boolean = false

    /** The layer this map draws now, if it shows the dimension of [level], the one you are in. Null if it shows nothing land can go on. Client thread. */
    fun drawnLayer(level: ClientLevel): MapLayers.Drawn? = null

    /** Works out what [patch] looks like on its layer ([LandPatch.drawn]) of this map, before it is written. Off the client thread. */
    fun prepareLand(patch: LandPatch) = patch.lookAtAll()

    /** Whether this map's live sync patch queue is full and the worker should wait. */
    fun liveSyncQueueFull(): Boolean = false

    /** Queues one region patch from [com.skystormer.skysmapexposer.terrain.LiveSync]. */
    fun enqueueLiveSync(patch: WorldMapLivePatch): Boolean = false

    /** Clears pending live sync patches (session end / live sync disabled). */
    fun forgetLiveSync() {}

    /**
     * Downloads BlueMap into this map, the chunks of [area] or everywhere BlueMap has the map, all of
     * it or only where the map has nothing ([DownloadOffer]), into [dimension]'s map (null: the one
     * shown; a map that writes only the one it shows refuses another); what to tell you.
     */
    fun download(unexploredOnly: Boolean, area: ShareFormat.Area? = null, dimension: String? = null): String = Ui.text("skysmapexposer.chat.map_cant_download")

    /** The ending of this map's region files (`.zip`, `.png`), so a copy of another map's is never put back into it ([Backups]). */
    val regionExtension: String get() = ""

    /** The map on screen, where a copy that does not say where it came from goes ([Backups]); null if none. */
    fun backupTarget(): Backups.Target? = null

    /** Where this map keeps the map you are playing with, the only place a copy goes back to; null if that can't be told. Client thread. */
    fun home(): MapHome? = null

    /**
     * The folder of your map's region files for the surface of [dimensionId], one file per region
     * you have mapped anything in; null if it cannot be told (by default, it is told only for the
     * dimension the map shows). Client thread.
     */
    fun mappedFolder(dimensionId: String): java.nio.file.Path? =
        backupTarget()?.takeIf { it.dimensionId == dimensionId && it.layer == MapLayers.SURFACE }?.folder

    /** Copies the whole map on screen ([Backups.copyWholeMap]), once nothing is being written into it; how it went is told in chat. What to say now. */
    fun backUpWholeMap(): String

    /**
     * Puts copy [preview] back into this map, off the game thread ([Backups.putBackInBackground]), and
     * has it read the regions again; [done] is told on the game thread what was done and a note, or
     * why not. Returns why it cannot start, or null once it has.
     */
    fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String?

    /**
     * The map a clear works on ([ClearRules.preview], [ClearRules.confirm]): [dimension]'s, where it
     * was asked for, else the one on screen, and of it [layer], likewise; or why it can't be cleared. A map that clears only the
     * one it shows gives that one, and [ClearRules.confirm] refuses another.
     */
    fun clearTarget(dimension: String? = null, layer: Int? = null): Pair<ClearRules.Target?, String?>

    /** Starts taking [rule]'s chunks off [regions] of [target], as a job of this map's; null once started, else why not. */
    fun startClear(target: ClearRules.Target, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>): String?

    companion object {
        /** How far [goTo] zooms in for a player, in window pixels a block: close enough to pick one out of a crowd. A closer zoom is kept. */
        const val GO_TO_ZOOM = 3.0

        /** How many ticks a Go to (or a dimension switch) waits for the map to open and show it before it is given up. */
        const val GIVE_UP_TICKS = 100
    }
}
