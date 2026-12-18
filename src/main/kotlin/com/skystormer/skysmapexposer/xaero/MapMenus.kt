package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.biomes.xaero.BiomeHighlight
import com.skystormer.skysmapexposer.pins.xaero.MarkerElements
import com.skystormer.skysmapexposer.sharing.xaero.WaypointShare
import com.skystormer.skysmapexposer.waypoints.xaero.Waypoints
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapCamera
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.gui.ShareScreen
import com.skystormer.skysmapexposer.mixin.menu.RightClickOptionAccess
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import xaero.map.WorldMapSession
import xaero.map.gui.GuiMap
import xaero.map.gui.IRightClickableElement
import xaero.map.gui.MapTileSelection
import xaero.map.gui.dropdown.rightclick.RightClickOption

/**
 * This mod's rows on Xaero's world map right-click menu ([MapMenu]'s entries, drawn Xaero's way),
 * a waypoint's Share, and opening and moving the world map.
 *
 * Called from `GuiMapMixin`; a failure here costs the options, not the menu.
 */
object MapMenus {

    /**
     * The map itself, right-clicked at block ([x], [z]) of [dimension] — Xaero's own reading of
     * which dimension that click landed in, falling back to the one the map is showing. [y] is the
     * height Xaero shows for that block, when this Xaero gives it. The entries are [MapMenu]'s.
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
            // A plain right-click selects only the chunk under the mouse: that is no pick.
            val picked = selection?.let { ShareFormat.Area(it.left, it.top, it.right, it.bottom) }?.takeIf { it.width > 1 || it.height > 1 }
            val entries = MapMenu.forMap(MapMenu.Click(x, y, z, where, picked, BiomeHighlight.biomeAt(x, z)))
            // Each by the id the menu layout knows it by ([MenuLayout]), whatever its label says just now.
            val ours = entries.map { it.id }.zip(rows(entries, target))
            // On the end for now: the menu is put in your layout as Xaero opens it, once every mod has added its rows.
            XaeroMenus.prepare(ours, selection) { Ui.copy(x, y, z, where) }
            options.addAll(ours.map { it.second })
        }
    }

    /**
     * [entries] as rows of Xaero's menu for [target], numbered on from [first]: one that can't do
     * anything just now greyed out, saying why when hovered ([MenuTooltips]).
     */
    fun rows(entries: List<MapMenu.Entry>, target: IRightClickableElement, first: Int = 0): List<RightClickOption> =
        entries.mapIndexed { i, entry ->
            MenuTooltips.Option(entry.label, first + i, target, entry.tooltip, entry.action).also { it.setActive(entry.why == null) }
        }

    /**
     * Moves Xaero's world map to ([x], [z]): the open map if [screen] is it, otherwise a new one,
     * opened at that spot the way Xaero's own map key would open it. Returns whether it worked.
     */
    fun goTo(screen: Screen?, x: Int, z: Int): Boolean {
        if (screen is MapCamera) {
            screen.skysmapexposerCentreOn(x, z)
            screen.skysmapexposerZoomIn(MapAdapter.GO_TO_ZOOM)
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
            camera.skysmapexposerZoomIn(MapAdapter.GO_TO_ZOOM)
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
