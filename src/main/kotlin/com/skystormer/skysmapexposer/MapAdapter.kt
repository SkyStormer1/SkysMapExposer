package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.download.DownloadOffer
import com.skystormer.skysmapexposer.download.MapBorder
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.pins.MapShapes
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import java.util.UUID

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
    fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>)

    /** This map's lines in `/mapexposer`, after the mod's own. */
    fun status(say: (String) -> Unit)

    /** The dimension the full-screen map is showing, which need not be the one you are in. */
    fun shownDimension(): String?

    /** The dimension shown, while the map shows caves that BlueMap's picture is not drawn over. */
    fun cavesShown(session: Session): String?

    /** Whether [screen] is this map's full-screen map. */
    fun fullMapOpen(screen: Screen?): Boolean = false

    /** Switches the full-screen map of [dimension] from caves to the surface, for good; what to tell you. */
    fun showSurface(dimension: String): String = Ui.text("skysmapexposer.chat.map_cant_switch_surface")

    /**
     * Shows [x], [z] of [dimension] on the full-screen map, opening it over [from] if needed; zoomed
     * in to [GO_TO_ZOOM]; Xaero's also outlines [player]'s head ([com.skystormer.skysmapexposer.pins.MapPins.goneTo]). False if it can't.
     */
    fun goTo(dimension: String, x: Int, z: Int, from: Screen?, player: UUID?): Boolean

    /** What the BlueMap layer drew last, for the settings screen and `/mapexposer`. */
    fun summary(): String = ""

    /** Whether this map's minimap shows the picked biomes too, so the map bar offers the switch for it. */
    val tintsMinimap: Boolean get() = false

    /** Biomes the map has recorded in [dimension] that this game version does not know, for the map bar's list. */
    fun unknownBiomes(dimension: String?): Set<net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>> = emptySet()

    /** Bumped whenever another of [unknownBiomes] turns up. */
    val unknownBiomesVersion: Int get() = 0

    /** Your waypoints of [dimension] (the one you are in when null), to share; null with none to read. */
    fun myWaypoints(dimension: String? = null): Pair<String, List<ShareableWaypoint>>? = null

    /**
     * What adding waypoints did: the line to tell you ([said]) and how many went in ([added]; 0 when
     * you had them all, null when none could be added), so a caller never has to read the line.
     */
    class WaypointsAdded(val said: String, val added: Int? = null)

    /**
     * A temporary waypoint called [name] (where the map lets one be named) at ([x], [y], [z]) of
     * [dimension], in that dimension's own waypoints wherever you are, gone when you leave; [y] null
     * when not known. What to tell you.
     */
    fun setTemporary(dimension: String, name: String, x: Int, y: Int?, z: Int): String =
        Ui.text("skysmapexposer.chat.map_cant_take_waypoints")

    /** Adds waypoints [from] someone else to [dimension]. */
    fun addWaypoints(dimension: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): WaypointsAdded =
        WaypointsAdded(Ui.text("skysmapexposer.chat.map_cant_take_waypoints"))

    /** Why waypoints can't be saved, set or shared on this map, or null when they can. */
    fun waypointsUnavailable(): String? = Ui.text("skysmapexposer.chat.map_cant_take_waypoints")

    /** Saves [pin] as a waypoint of [dimension], the one its coordinates are in, wherever you are. What to tell you. */
    fun saveWaypoint(pin: Markers.Pin, dimension: String): String = Ui.text("skysmapexposer.chat.map_cant_take_waypoints")

    /** A temporary waypoint at block ([x], [z]) of [dimension]'s counterpart in the other dimension ([WaypointRules.counterpart]). What to tell you. */
    fun setCounterpart(x: Int, z: Int, dimension: String): String = Ui.text("skysmapexposer.chat.map_cant_take_waypoints")

    /** Whether Sky's Map Shapes draws on this map, so a pin's menu offers to add a shape there ([MapShapes]). */
    val takesShapes: Boolean get() = false

    /** Whether a terrain file is being saved from this map, so the menu offers to stop it. */
    val savingTerrain: Boolean get() = false

    /** Starts saving the terrain of the chunks of [area], or of all the map shown when null, to a file ([SharedTerrain]). */
    fun saveTerrain(area: ShareFormat.Area?, confirmed: Boolean): SharedTerrain.Answer =
        SharedTerrain.Answer(Ui.text("skysmapexposer.chat.this_map_mod_cannot"))

    /** Stops the terrain file being saved; what to tell you. */
    fun stopSavingTerrain(): String = Ui.text("skysmapexposer.menu.no_terrain_file_being")

    /** Tells you an answer about saving a terrain file. */
    fun tellSave(message: String) = Ui.tell(message)

    /** How saving a terrain file is going, for the line at the top of the map; null when there is nothing to say. */
    fun saveStatus(): String? = null

    /**
     * Adds shared terrain file [file] (opened as [id]) to this map; with [unexploredOnly], only where
     * it has nothing. What to tell the player, or null when it asked in chat instead.
     */
    fun addSharedTerrain(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean): String? =
        Ui.text("skysmapexposer.chat.this_map_mod_cannot")

    /** Whether BlueMap can be downloaded into this map ([download]). */
    val canDownload: Boolean get() = false

    /**
     * Downloads BlueMap into this map, the chunks of [area] or everywhere BlueMap has the map, all of
     * it or only where the map has nothing ([DownloadOffer]); what to tell you.
     */
    fun download(unexploredOnly: Boolean, area: ShareFormat.Area? = null): String = Ui.text("skysmapexposer.chat.map_cant_download")

    /** The ending of this map's region files (`.zip`, `.png`), so a copy of another map's is never put back into it ([Backups]). */
    val regionExtension: String get() = ""

    /** The map on screen, where a copy that does not say where it came from goes ([Backups]); null if none. */
    fun backupTarget(): Backups.Target? = null

    /**
     * The folder of your map's region files for the surface of [dimensionId], one file per region
     * you have mapped anything in; null if it cannot be told (by default, it is told only for the
     * dimension the map shows). Client thread.
     */
    fun mappedFolder(dimensionId: String): java.nio.file.Path? =
        backupTarget()?.takeIf { it.dimensionId == dimensionId && it.layer == MapLayers.SURFACE }?.folder

    /** Copies the whole map on screen ([Backups]); [done] is told the outcome. What to say now. */
    fun backUpWholeMap(done: (String) -> Unit): String = Ui.text("skysmapexposer.chat.map_cant_copy")

    /**
     * Puts copy [preview] back into this map, off the game thread ([Backups.putBackInBackground]), and
     * has it read the regions again; [done] is told on the game thread what was done and a note, or
     * why not. Returns why it cannot start, or null once it has.
     */
    fun restore(preview: Backups.Preview, done: (Backups.Restored?, String?) -> Unit): String? = Ui.text("skysmapexposer.chat.map_cant_restore")

    /** What clearing [kind] would take off this map, with a button to go ahead ([ClearRules.command]); or why it can't. */
    fun clearPreview(kind: ClearRules.Kind, box: MapBorder.Box?): net.minecraft.network.chat.Component =
        net.minecraft.network.chat.Component.translatable("skysmapexposer.chat.map_cant_clear")

    /**
     * Starts clearing [kind] off this map; [previewed] is the dimension and layer the preview's button
     * was for, refused if the map has moved on since. What to tell you.
     */
    fun clear(kind: ClearRules.Kind, box: MapBorder.Box?, previewed: Pair<String, Int>?): String = Ui.text("skysmapexposer.chat.map_cant_clear")

    companion object {
        /** How far [goTo] zooms in for a player, in window pixels a block: close enough to pick one out of a crowd. A closer zoom is kept. */
        const val GO_TO_ZOOM = 3.0
    }
}
