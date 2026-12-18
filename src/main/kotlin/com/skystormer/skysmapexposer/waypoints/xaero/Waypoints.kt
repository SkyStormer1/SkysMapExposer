package com.skystormer.skysmapexposer.waypoints.xaero

import com.skystormer.skysmapexposer.waypoints.WaypointRules
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.levelKey
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import xaero.common.minimap.waypoints.Waypoint
import xaero.hud.minimap.BuiltInHudModules
import xaero.hud.minimap.module.MinimapSession
import xaero.hud.minimap.waypoint.WaypointColor
import xaero.hud.minimap.world.MinimapWorld
import xaero.map.mods.SupportMods
import kotlin.math.floor

/**
 * Xaero's Minimap's waypoints for the rest of the mod: a BlueMap marker as an ordinary, permanent
 * waypoint — the same as one made by hand, in the waypoint set selected — or a temporary one, the
 * same as Xaero's own "Set Temporary Waypoint"; each in the dimension it is of, wherever you are.
 * Nothing is ever sent to the server.
 */
object Waypoints {

    fun available(): Boolean = MapMods.xaeroMinimap

    /** [pin] as an ordinary waypoint in the selected set of [dimension]'s waypoints, wherever you are, the same as one made by hand. */
    fun save(pin: Markers.Pin, dimension: String): String = WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.save", pin.label)) {
        inWorld(dimension, { it }) { session, world ->
            val set = world.currentWaypointSet
                ?: return@inWorld Ui.text("skysmapexposer.xaero.minimap_no_set_for", Ui.dimensionName(dimension) ?: dimension)
            val x = floor(pin.x).toInt()
            val y = floor(pin.y).toInt()
            val z = floor(pin.z).toInt()
            if (set.waypoints.any { it.x == x && it.z == z && it.name == pin.label }) return@inWorld Ui.text("skysmapexposer.waypoint.already_waypoint", pin.label)
            set.add(Waypoint(x, y, z, pin.label, WaypointRules.initials(pin.label), WaypointColor.values()[WaypointRules.colourFor(pin)]))
            session.worldManagerIO.saveWorld(world)
            SupportMods.xaeroMinimap?.requestWaypointsRefresh()
            Ui.text("skysmapexposer.waypoint.saved_as_waypoint", pin.label)
        }
    }

    /**
     * A temporary waypoint at the other dimension's counterpart of block ([x], [z]) of [dimension]:
     * an eighth as far out in the Nether, eight times in the Overworld. It goes in that dimension's
     * own waypoints, so it is there when you arrive, wherever you are when you set it.
     *
     * In the Nether it is put at Y [WaypointRules.NETHER_Y], on top of the bedrock roof, where Nether highways
     * usually run. The Overworld has no such height, so there Y is left out and Xaero shows it as
     * unknown.
     */
    fun setCounterpart(x: Int, z: Int, dimension: String): String = WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.set_waypoint_in_other")) {
        val toNether = dimension == Config.OVERWORLD
        inWorld(if (toNether) Config.NETHER else Config.OVERWORLD, { it }) { session, world ->
            // Xaero converts from the scale it is given to the world's own, so the coordinates go in as
            // they are in the dimension clicked, with that dimension's scale.
            val scale = if (toNether) 1.0 else Config.NETHER_SCALE.toDouble()
            val y = if (toNether) WaypointRules.NETHER_Y else 0
            session.waypointSession.temporaryHandler.createTemporaryWaypoint(world, x, y, z, toNether, scale)
            SupportMods.xaeroMinimap?.requestWaypointsRefresh()
            Ui.text("skysmapexposer.waypoint.temporary_waypoint_set_in", WaypointRules.counterpartName(dimension), WaypointRules.counterpartCoordinates(x, z, dimension))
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

    /** [dimension]'s waypoints in Xaero's Minimap, wherever you are, for [use]; or why there are none, through [refuse]. */
    inline fun <T> inWorld(dimension: String, refuse: (String) -> T, use: (MinimapSession, MinimapWorld) -> T): T {
        if (!available()) return refuse(Ui.text("skysmapexposer.xaero.waypoints_need_minimap"))
        val session = BuiltInHudModules.MINIMAP.currentSession ?: return refuse(Ui.text("skysmapexposer.xaero.xaeros_minimap_not_running"))
        session.worldManager.currentWorld ?: return refuse(Ui.text("skysmapexposer.xaero.minimap_no_world_open"))
        val world = worldFor(levelKey(dimension))
            ?: return refuse(Ui.text("skysmapexposer.xaero.minimap_no_waypoints_go_there", Ui.dimensionName(dimension) ?: dimension))
        return use(session, world)
    }

    /**
     * A temporary waypoint at ([x], [y], [z]) of [dimension], in that dimension's own waypoints
     * wherever you are, made by Xaero as its own menu makes one: gone when you leave. Xaero names
     * it itself, so [name] is only for what to tell you.
     */
    fun temporaryAt(dimension: String, name: String, x: Int, y: Int?, z: Int): String = WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.set_temporary_on", name)) {
        inWorld(dimension, { it }) { session, world ->
            // Given in the dimension's own coordinates at its own scale, so Xaero converts nothing.
            val scale = if (dimension == Config.NETHER) Config.NETHER_SCALE.toDouble() else 1.0
            session.waypointSession.temporaryHandler.createTemporaryWaypoint(world, x, y ?: 0, z, y != null, scale)
            Ui.text("skysmapexposer.waypoint.temporary_waypoint_set_on", name)
        }
    }
}
