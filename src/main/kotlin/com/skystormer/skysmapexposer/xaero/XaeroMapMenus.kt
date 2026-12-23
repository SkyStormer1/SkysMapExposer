package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.biomes.xaero.XaeroBiomes
import com.skystormer.skysmapexposer.pins.xaero.XaeroPins
import com.skystormer.skysmapexposer.waypoints.xaero.XaeroWaypoints
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.gui.ShareScreen
import com.skystormer.skysmapexposer.mixin.menu.RightClickOptionAccess
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import xaero.map.gui.IRightClickableElement
import xaero.map.gui.MapTileSelection
import xaero.map.gui.dropdown.rightclick.RightClickOption

/**
 * This mod's rows on Xaero's world map right-click menu ([MapMenu]'s entries, drawn Xaero's way),
 * and a waypoint's Share.
 *
 * Called from `GuiMapMixin`; a failure here costs the options, not the menu.
 */
object XaeroMapMenus {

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
            val where = dimension?.identifier()?.toString() ?: XaeroPins.worldMapDimension()
            // A plain right-click selects only the chunk under the mouse: that is no pick.
            val picked = selection?.let { ShareFormat.Area(it.left, it.top, it.right, it.bottom) }?.takeIf { it.width > 1 || it.height > 1 }
            val entries = MapMenu.forMap(MapMenu.Click(x, y, z, where, picked, XaeroBiomes.biomeAt(x, z)))
            // Each by the id the menu layout knows it by ([MenuLayout]), whatever its label says just now.
            val ours = entries.map { it.id }.zip(rows(entries, target))
            // On the end for now: the menu is put in your layout as Xaero opens it, once every mod has added its rows.
            XaeroMenuLayout.prepare(ours, selection) { Ui.copy(x, y, z, where) }
            options.addAll(ours.map { it.second })
        }
    }

    /**
     * [entries] as rows of Xaero's menu for [target]: one that can't do anything just now greyed
     * out, saying why when hovered ([XaeroMenuTooltips]).
     */
    fun rows(entries: List<MapMenu.Entry>, target: IRightClickableElement): List<RightClickOption> =
        entries.map { entry ->
            XaeroMenuTooltips.Option(entry.label, target, entry.tooltip, entry.action).also { it.setActive(entry.why == null) }
        }

    /**
     * A waypoint's menu on the world map (`WaypointMenuMixin`): Xaero's Share, which posts it in
     * global chat, becomes this mod's, to one player or to everyone ([ShareScreen]).
     */
    @JvmStatic
    fun replaceWaypointShare(options: ArrayList<RightClickOption>, waypoint: xaero.map.mods.gui.Waypoint, target: IRightClickableElement) {
        guard {
            val at = options.indexOfFirst { (it as? RightClickOptionAccess)?.`skysmapexposer$name`() == "gui.xaero_right_click_waypoint_share" }
            if (at < 0 || !MapMods.xaeroMinimap) return@guard
            val (dimension, shared) = XaeroWaypoints.shareable(waypoint.original) ?: return@guard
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
