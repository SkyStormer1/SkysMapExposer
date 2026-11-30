package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.ClearRules
import com.skystormer.skysmapexposer.WaypointRules
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.ChatShare
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapCamera
import com.skystormer.skysmapexposer.PlayerPings
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.DownloadOffer
import com.skystormer.skysmapexposer.ShareFormat
import com.skystormer.skysmapexposer.gui.PlayerListScreen
import com.skystormer.skysmapexposer.gui.ShareScreen
import com.skystormer.skysmapexposer.mixin.menu.RightClickOptionAccess
import com.skystormer.skysmapexposer.gui.WaypointShareScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import xaero.map.WorldMapSession
import xaero.map.gui.GuiMap
import xaero.map.gui.IRightClickableElement
import xaero.map.gui.MapTileSelection
import xaero.map.gui.dropdown.rightclick.RightClickOption

/**
 * What this mod adds to Xaero's world map right-click menu, and the odd jobs those options do:
 * copying coordinates, opening the player list, downloading BlueMap into the map, and moving the
 * map's camera.
 *
 * Called from `GuiMapMixin`; a failure here costs the options, not the menu.
 */
object MapMenus {

    /**
     * The map itself, right-clicked at block ([x], [z]) of [dimension] — Xaero's own reading of
     * which dimension that click landed in, falling back to the one the map is showing. [y] is the
     * height Xaero shows for that block, when this Xaero gives it.
     */
    @JvmStatic
    fun addMapOptions(
        options: ArrayList<RightClickOption>,
        target: IRightClickableElement,
        x: Int,
        z: Int,
        y: Int?,
        dimension: ResourceKey<Level>?,
        selection: MapTileSelection?,
    ) {
        guard {
            // Xaero gives 32767 for a block it has not mapped: no height, rather than one past the sky.
            val level = Minecraft.getInstance().level
            @Suppress("NAME_SHADOWING")
            val y = y?.takeIf { level == null || it in level.minY..level.maxY }
            val where = dimension?.identifier()?.toString() ?: MarkerElements.worldMapDimension()
            // Each by the id the menu layout knows it by ([MenuLayout]), whatever its label says just now.
            val ours = ArrayList<Pair<String, RightClickOption>>()
            ours += "copy" to option(Ui.text("skysmapexposer.menu.copy_coordinates"), 0, target) { Ui.copy(x, y, z, where) }
            ours += "save" to saveOption(target, selection)
            ours += "sharewp" to waypointsOption(target)
            if (where != null) ours += "ping" to pingOption(target, x, y, z, where)
            if (where != null) counterpartOption(target, x, z, where)?.let { ours += "counter" to it }
            // The list reads BlueMap, so it is only worth offering on a server that has one.
            if (Session.current != null) {
                ours += "players" to option(Ui.text("skysmapexposer.menu.players_2"), 0, target) { parent -> Ui.open(PlayerListScreen(parent)) }
                if (selection != null) ours += "download" to downloadOption(target, x, z, selection)
                ours += "season" to clearOption(target, ClearRules.Kind.OLD_SEASON, Ui.text("skysmapexposer.menu.clear_old_season"),
                    Ui.text("skysmapexposer.menu.takes_your_map_from"))
            }
            ours += "border" to clearOption(target, ClearRules.Kind.BORDER, Ui.text("skysmapexposer.menu.clear_past_border"),
                Ui.text("skysmapexposer.menu.takes_your_map_beyond"))
            // On the end for now: the menu is put in your layout as Xaero opens it, once every mod has added its rows.
            XaeroMenus.prepare(ours, selection) { Ui.copy(x, y, z, where) }
            options.addAll(ours.map { it.second })
        }
    }

    /**
     * "Clear …": closes the map and asks in chat, where the button to go ahead is. Nothing is
     * taken off the map from here.
     */
    private fun clearOption(target: IRightClickableElement, kind: ClearRules.Kind, name: String, tip: String): RightClickOption {
        val busy = BlueMapDownload.running
        val tooltip = listOf(
            Component.literal(name.removeSuffix("…")),
            Component.literal(if (busy) Ui.text("skysmapexposer.menu.7something_already_being_written") else Ui.text("skysmapexposer.menu.7", tip)),
        )
        return MenuTooltips.Option(name, target, tooltip) {
            Ui.open(null)
            Minecraft.getInstance().player?.sendSystemMessage(MapClear.preview(kind))
        }.also { it.setActive(!busy) }
    }

    /**
     * A temporary waypoint at this block's counterpart in the other dimension, for the Overworld
     * and the Nether. Xaero's menu is 150 wide at every GUI scale and cuts off anything longer, so
     * the name is short and the tooltip says the rest.
     */
    private fun counterpartOption(target: IRightClickableElement, x: Int, z: Int, dimension: String): RightClickOption? {
        val other = WaypointRules.counterpartName(dimension) ?: return null
        val tooltip = listOf(
            Component.translatable("skysmapexposer.menu.temporary_waypoint_in", other),
            Component.translatable("skysmapexposer.menu.7", WaypointRules.counterpartTip(x, z, dimension)),
        )
        return MenuTooltips.Option(Ui.text("skysmapexposer.menu.temp_waypoint", other), target, tooltip) { Waypoints.setCounterpart(x, z, dimension) }
            .also { it.setActive(Waypoints.available()) }
    }

    /**
     * "Download BlueMap…": closes the map and asks in chat, as on JourneyMap's ([DownloadOffer]): the
     * chunks Xaero has selected, when a right-button drag picked more than one, else the region of
     * block ([x], [z]); or everything.
     */
    private fun downloadOption(target: IRightClickableElement, x: Int, z: Int, selection: MapTileSelection): RightClickOption {
        val busy = BlueMapDownload.running
        val picked = ShareFormat.Area(selection.left, selection.top, selection.right, selection.bottom).takeIf { it.width > 1 || it.height > 1 }
        val tooltip = listOf(
            Component.translatable("skysmapexposer.menu.download_bluemap"),
            Component.literal(
                if (busy) Ui.text("skysmapexposer.menu.7a_download_already_running")
                else Ui.text("skysmapexposer.menu.7asks_in_chat_everything", picked?.let { Ui.text("skysmapexposer.menu.chunks_picked", it.width, it.height) } ?: Ui.text("skysmapexposer.menu.this_region"))
            ),
        )
        return MenuTooltips.Option(Ui.text("skysmapexposer.menu.download_bluemap_2"), target, tooltip) { DownloadOffer.offer(x, z, picked) }
            .also { it.setActive(!busy) }
    }

    private fun sizeOf(selection: MapTileSelection): String {
        val wide = selection.right - selection.left + 1
        val high = selection.bottom - selection.top + 1
        return if (wide == 1 && high == 1) Ui.text("skysmapexposer.menu.this_chunk") else Ui.text("skysmapexposer.menu.these_chunks", wide, high)
    }

    /**
     * "Save terrain file": the chunks dragged over with the right button held, or, after a plain
     * right-click (which selects only the chunk under the mouse), all of this dimension's map; every
     * block, to send however you like. While one is saving, "Stop saving" in its place.
     */
    private fun saveOption(target: IRightClickableElement, selection: MapTileSelection?): RightClickOption {
        if (TerrainFiles.busy) {
            val tooltip = listOf(Component.translatable("skysmapexposer.menu.stop_saving_terrain_file"), Component.translatable("skysmapexposer.menu.7nothing_kept"))
            return MenuTooltips.Option(Ui.text("skysmapexposer.menu.stop_saving"), target, tooltip) {
                TerrainFiles.tell(if (TerrainFiles.cancel()) Ui.text("skysmapexposer.menu.stopped_saving_terrain_file") else Ui.text("skysmapexposer.menu.no_terrain_file_being"))
            }
        }
        val dragged = selection != null && (selection.right > selection.left || selection.bottom > selection.top)
        val what = if (dragged) Ui.text("skysmapexposer.menu.your_map", sizeOf(selection)) else Ui.text("skysmapexposer.menu.all_this_dimensions_map")
        val tooltip = listOf(
            Component.translatable("skysmapexposer.menu.save_terrain_file"),
            Component.translatable("skysmapexposer.menu.7_every_block_saved", what),
        )
        return MenuTooltips.Option(Ui.text("skysmapexposer.menu.save_terrain_file_2"), target, tooltip) { parent ->
            startSave(parent, if (dragged) ShareFormat.Area(selection.left, selection.top, selection.right, selection.bottom) else null)
        }
    }

    /** Starts a save of [area] (null: the whole map); a big one asks first, then comes back to the map ([parent]). */
    private fun startSave(parent: Screen, area: ShareFormat.Area?) {
        val answer = TerrainFiles.save(area, confirmed = false)
        if (!answer.confirm) return TerrainFiles.tell(answer.text)
        Ui.open(ConfirmScreen(
            { yes ->
                Ui.open(parent)
                TerrainFiles.tell(if (yes) TerrainFiles.save(area, confirmed = true).text else Ui.text("skysmapexposer.menu.not_saved"))
            },
            Component.translatable("skysmapexposer.menu.save_this_much"),
            Component.literal(answer.text),
            Component.translatable("skysmapexposer.menu.save_2"),
            CommonComponents.GUI_CANCEL,
        ))
    }

    /** "Share waypoints…": pick some of the waypoints of the dimension you are in, then who gets them. */
    private fun waypointsOption(target: IRightClickableElement): RightClickOption {
        val busy = ChatShare.sending
        val tooltip = listOf(
            Component.translatable("skysmapexposer.menu.share_waypoints_with_player"),
            Component.literal(
                when {
                    !Waypoints.available() -> Ui.text("skysmapexposer.menu.7needs_xaeros_minimap")
                    busy -> Ui.text("skysmapexposer.menu.7something_already_being_shared")
                    else -> Ui.text("skysmapexposer.menu.7pick_waypoints_any_dimension")
                }
            ),
        )
        return MenuTooltips.Option(Ui.text("skysmapexposer.menu.share_waypoints"), target, tooltip) { parent ->
            val mine = WaypointShare.mine()
            if (mine == null) Ui.say(Ui.text("skysmapexposer.menu.xaeros_minimap_has_no"))
            else Ui.open(WaypointShareScreen(parent, mine.first, mine.second))
        }.also { it.setActive(Waypoints.available() && !busy) }
    }

    /** "Ping here": flashes a beam on this block for those online you ping. */
    private fun pingOption(target: IRightClickableElement, x: Int, y: Int?, z: Int, dimension: String): RightClickOption {
        val to = PlayerPings.recipients()
        val tooltip = listOf(
            Component.translatable("skysmapexposer.menu.ping_this_spot"),
            Component.literal(
                if (to.isEmpty()) Ui.text("skysmapexposer.menu.7nobody_you_ping_online")
                else Ui.text("skysmapexposer.menu.7a_flashing_beam_here", to.joinToString())
            ),
        )
        return MenuTooltips.Option(Ui.text("skysmapexposer.menu.ping_here"), target, tooltip) { Ui.say(PlayerPings.sendFromMap(dimension, x, z, y)) }
            .also { it.setActive(to.isNotEmpty()) }
    }

    /**
     * Moves Xaero's world map to ([x], [z]): the open map if [screen] is it, otherwise a new one,
     * opened at that spot the way Xaero's own map key would open it. Returns whether it worked.
     */
    fun goTo(screen: Screen?, x: Int, z: Int): Boolean {
        if (screen is MapCamera) {
            screen.skysmapexposerCentreOn(x, z)
            screen.skysmapexposerZoomIn(MapView.GO_TO_ZOOM)
            return true
        }
        return try {
            val map = newMap() ?: return false.also { Log.warn("Go to: Xaero's world map has no session yet") }
            val camera = map as Any as? MapCamera
            if (camera == null) {
                Log.warn("Go to: the world map hook is missing, so the map cannot be moved")
                return false
            }
            camera.skysmapexposerCentreOn(x, z)
            camera.skysmapexposerZoomIn(MapView.GO_TO_ZOOM)
            Ui.open(map)
            true
        } catch (e: Throwable) {
            Log.error("Could not open the world map at $x, $z", e)
            false
        }
    }

    /** Opens Xaero's world map, the way its own key does. Returns whether it opened. */
    fun openMap(): Boolean = try {
        newMap()?.also(Ui::open) != null
    } catch (e: Throwable) {
        Log.error("Could not open the world map", e)
        false
    }

    /** A new world map screen, as Xaero's own key makes one; null before you are in a world with it. */
    private fun newMap(): GuiMap? {
        val player = Minecraft.getInstance().player ?: return null
        val session = WorldMapSession.getCurrentSession() ?: return null
        return GuiMap(null, null, session.mapProcessor, player)
    }

    /**
     * A waypoint's menu on the world map (`WaypointMenuMixin`): Xaero's Share, which posts it in
     * global chat, becomes this mod's, to one player or to everyone ([ShareScreen]).
     */
    @JvmStatic
    fun replaceWaypointShare(options: ArrayList<RightClickOption>, waypoint: xaero.map.mods.gui.Waypoint, target: IRightClickableElement) {
        guard {
            val at = options.indexOfFirst { (it as? RightClickOptionAccess)?.`skysmapexposer$name`() == "gui.xaero_right_click_waypoint_share" }
            if (at < 0 || !Waypoints.available()) return@guard
            val (dimension, shared) = WaypointShare.shareable(waypoint.original) ?: return@guard
            options[at] = option(Ui.text("skysmapexposer.menu.share"), at, target) { parent ->
                Ui.open(ShareScreen.forWaypoint(parent, dimension, shared))
            }
        }
    }

    fun option(name: String, index: Int, target: IRightClickableElement, action: (Screen) -> Unit) =
        object : RightClickOption(name, index, target) {
            override fun onAction(screen: Screen) = action(screen)
        }

    private inline fun guard(block: () -> Unit) = Log.guarded("Could not add options to Xaero's right-click menu", block)
}
