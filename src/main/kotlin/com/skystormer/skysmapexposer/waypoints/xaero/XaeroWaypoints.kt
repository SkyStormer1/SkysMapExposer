package com.skystormer.skysmapexposer.waypoints.xaero

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.pins.xaero.MarkerElements
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import com.skystormer.skysmapexposer.waypoints.WaypointStore
import com.skystormer.skysmapexposer.waypoints.Waypoints
import net.minecraft.client.resources.language.I18n
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import xaero.common.minimap.waypoints.Waypoint
import xaero.hud.minimap.BuiltInHudModules
import xaero.hud.minimap.module.MinimapSession
import xaero.hud.minimap.waypoint.WaypointColor
import xaero.hud.minimap.waypoint.set.WaypointSet
import xaero.hud.minimap.world.MinimapWorld
import xaero.map.mods.SupportMods

/**
 * Waypoints in Xaero's Minimap ([WaypointStore]): a kept one is an ordinary waypoint, the same as one
 * made by hand, in the waypoint set selected; a temporary one the same as Xaero's own "Set Temporary
 * Waypoint". What is done with them is the same on every map ([Waypoints]). Nothing is ever sent to
 * the server.
 *
 * Only touched with Xaero's Minimap installed ([MapMods.xaeroMinimap]).
 */
object XaeroWaypoints : WaypointStore {

    override fun open(dimension: String): Pair<WaypointStore.Place?, String?> {
        val session = BuiltInHudModules.MINIMAP.currentSession ?: return null to Ui.text("skysmapexposer.xaero.xaeros_minimap_not_running")
        session.worldManager.currentWorld ?: return null to Ui.text("skysmapexposer.xaero.minimap_no_world_open")
        val name = Ui.dimensionName(dimension) ?: dimension
        val world = worldFor(levelKey(dimension)) ?: return null to Ui.text("skysmapexposer.xaero.minimap_no_waypoints_go_there", name)
        val set = world.currentWaypointSet ?: return null to Ui.text("skysmapexposer.xaero.minimap_no_set_for", name)
        return SelectedSet(session, world, set, dimension, Ui.text("skysmapexposer.waypoint.into_set", name, setName(set.name))) to null
    }

    /** The waypoint set selected in [world], [dimension]'s waypoints. */
    private class SelectedSet(
        private val session: MinimapSession, private val world: MinimapWorld, private val set: WaypointSet, private val dimension: String,
        override val into: String,
    ) : WaypointStore.Place {

        override fun has(waypoint: ShareFormat.SharedWaypoint): Boolean =
            set.waypoints.any { it.x == waypoint.x && it.z == waypoint.z && it.getName() == waypoint.name }

        override fun add(waypoint: ShareFormat.SharedWaypoint) {
            // Xaero's colours by number: one past the end would break its waypoint screens.
            val colour = WaypointColor.values()[waypoint.color.coerceIn(0, WaypointColor.values().lastIndex)]
            val made = Waypoint(waypoint.x, waypoint.y, waypoint.z, waypoint.name, WaypointRules.initialsOr(waypoint.initials, waypoint.name), colour)
            made.isYIncluded = waypoint.yIncluded
            set.add(made)
        }

        /** Made by Xaero as its own menu makes one. Xaero names and colours it itself, so [name] is not used. */
        override fun addTemporary(name: String, x: Int, y: Int?, z: Int) {
            // Given in the dimension's own coordinates at its own scale, so Xaero converts nothing.
            session.waypointSession.temporaryHandler.createTemporaryWaypoint(world, x, y ?: 0, z, y != null, WaypointRules.scaleOf(dimension))
            SupportMods.xaeroMinimap?.requestWaypointsRefresh()
        }

        override fun save() {
            session.worldManagerIO.saveWorld(world)
            SupportMods.xaeroMinimap?.requestWaypointsRefresh()
        }
    }

    /**
     * Where Xaero's Minimap keeps [target]'s waypoints on this server: the world you are in if it
     * is of [target], else the one found the way its world map finds it — the dimension's folder
     * under the same root as the world you are in. Null if there is none yet.
     */
    fun worldFor(target: ResourceKey<Level>): MinimapWorld? {
        val session = BuiltInHudModules.MINIMAP.currentSession ?: return null
        val manager = session.worldManager
        val current = manager.currentWorld ?: return null
        if (current.dimId == target) return current
        val path = current.container.root.path.resolve(session.dimensionHelper.getDimensionDirectoryName(target))
        val container = manager.getWorldContainerNullable(path)
        return container?.getFirstWorldConnectedTo(current) ?: container?.firstWorld ?: manager.getWorld(path.resolve("waypoints"))
    }

    /** A set's name as Xaero shows it: its default set is named by a translation key, which this turns into words. */
    fun setName(name: String): String = I18n.get(name)

    /**
     * [dimension] (the one you are in when null) and its waypoints, every set, without temporary
     * ones; null if Xaero has none for it (one you have never been to).
     */
    override fun mine(dimension: String?): Pair<String, List<ShareableWaypoint>>? {
        val world = (if (dimension == null) BuiltInHudModules.MINIMAP.currentSession?.worldManager?.currentWorld
        else worldFor(levelKey(dimension))) ?: return null
        val dimensionId = dimension ?: world.dimId?.identifier()?.toString() ?: return null
        val entries = ArrayList<ShareableWaypoint>()
        for (set in world.iterableWaypointSets) {
            for (waypoint in set.waypoints) {
                if (waypoint.isTemporary || waypoint.isThirdParty || waypoint.isDestination) continue
                entries.add(ShareableWaypoint(setName(set.name), sharedOf(waypoint)))
            }
        }
        return dimensionId to entries
    }

    /**
     * [original] (one of Xaero's Minimap's waypoints, as the world map holds it) to share, with the
     * dimension whose waypoints it is among; null if it is in none of the three.
     */
    fun shareable(original: Any?): Pair<String, ShareFormat.SharedWaypoint>? {
        val waypoint = original as? Waypoint ?: return null
        val dimension = listOfNotNull(MarkerElements.worldMapDimension(), Config.OVERWORLD, Config.NETHER, Config.END).distinct().firstOrNull { dimension ->
            worldFor(levelKey(dimension))?.iterableWaypointSets?.any { set -> set.waypoints.any { it === waypoint } } == true
        } ?: return null
        return dimension to sharedOf(waypoint)
    }

    private fun sharedOf(waypoint: Waypoint) = ShareFormat.SharedWaypoint(
        waypoint.getName(), waypoint.initials, waypoint.x, waypoint.y, waypoint.z, waypoint.isYIncluded, waypoint.waypointColor.ordinal,
    )
}
