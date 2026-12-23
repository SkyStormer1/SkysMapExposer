package com.skystormer.skysmapexposer.waypoints.xaero

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.xaero.MarkerElements
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import net.minecraft.client.resources.language.I18n
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import xaero.common.minimap.waypoints.Waypoint
import xaero.hud.minimap.BuiltInHudModules
import xaero.hud.minimap.module.MinimapSession
import xaero.hud.minimap.waypoint.WaypointColor
import xaero.hud.minimap.world.MinimapWorld
import xaero.map.mods.SupportMods

/**
 * Xaero's Minimap's waypoints for the rest of the mod: a BlueMap marker as an ordinary, permanent
 * waypoint — the same as one made by hand, in the waypoint set selected — or a temporary one, the
 * same as Xaero's own "Set Temporary Waypoint"; each in the dimension it is of, wherever you are.
 * Nothing is ever sent to the server.
 *
 * And sharing them ([ChatShare.shareWaypoints]): the waypoints you can pick from, every set of the
 * waypoint world you are in, and adding ones shared with you to the selected set of that dimension's
 * waypoints, the same as ones made by hand.
 *
 * Only touched with Xaero's Minimap installed ([available]).
 */
object XaeroWaypoints {

    fun available(): Boolean = MapMods.xaeroMinimap

    /**
     * [pin] as an ordinary waypoint in the selected set of [dimension]'s waypoints, wherever you are,
     * the same as one made by hand ([WaypointRules.savePin]). Finding Xaero's world and set is
     * guarded too ([WaypointRules.attempt]): it is called from Xaero's right-click menu, which a
     * failure must not reach.
     */
    fun save(pin: Markers.Pin, dimension: String): String = WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.save", pin.label)) {
        inWorld(dimension, { it }) { session, world ->
            val set = world.currentWaypointSet
                ?: return@inWorld Ui.text("skysmapexposer.xaero.minimap_no_set_for", Ui.dimensionName(dimension) ?: dimension)
            WaypointRules.savePin(pin, has = { w -> set.waypoints.any { it.x == w.x && it.z == w.z && it.name == w.name } }) { w ->
                set.add(Waypoint(w.x, w.y, w.z, w.name, w.initials, WaypointColor.values()[w.color]))
                session.worldManagerIO.saveWorld(world)
                SupportMods.xaeroMinimap?.requestWaypointsRefresh()
            }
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
            val y = if (toNether) WaypointRules.NETHER_Y else 0
            session.waypointSession.temporaryHandler.createTemporaryWaypoint(world, x, y, z, toNether, WaypointRules.scaleOf(dimension))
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
            session.waypointSession.temporaryHandler.createTemporaryWaypoint(world, x, y ?: 0, z, y != null, WaypointRules.scaleOf(dimension))
            Ui.text("skysmapexposer.waypoint.temporary_waypoint_set_on", name)
        }
    }

    // ---- sharing ----

    /** A set's name as Xaero shows it: its default set is named by a translation key, which this turns into words. */
    fun setName(name: String): String = I18n.get(name)

    /**
     * [dimension] (the one you are in when null) and its waypoints, every set, without temporary
     * ones; null if Xaero has none for it (one you have never been to).
     */
    fun mine(dimension: String? = null): Pair<String, List<ShareableWaypoint>>? {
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

    /**
     * Adds [waypoints] from [from] to the selected set of [dimensionId]'s waypoints, leaving out
     * any you already have ([WaypointRules.addMissing]).
     */
    fun add(dimensionId: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): MapAdapter.WaypointsAdded =
        inWorld(dimensionId, { MapAdapter.WaypointsAdded(it) }) { session, world ->
            val name = Ui.dimensionName(dimensionId) ?: dimensionId
            val set = world.currentWaypointSet ?: return@inWorld MapAdapter.WaypointsAdded(Ui.text("skysmapexposer.xaero.minimap_no_set_for", name))
            WaypointRules.addMissing(
                from, waypoints, Ui.text("skysmapexposer.waypoint.into_set", name, setName(set.name)),
                has = { w -> set.waypoints.any { it.x == w.x && it.z == w.z && it.getName() == w.name } },
                add = { w ->
                    // Xaero's colours by number: one past the end would break its waypoint screens.
                    val colour = w.color.coerceIn(0, WaypointColor.values().lastIndex)
                    val waypoint = Waypoint(w.x, w.y, w.z, w.name, WaypointRules.initialsOr(w.initials, w.name), WaypointColor.values()[colour])
                    waypoint.isYIncluded = w.yIncluded
                    set.add(waypoint)
                },
            ) {
                session.worldManagerIO.saveWorld(world)
                SupportMods.xaeroMinimap?.requestWaypointsRefresh()
            }
        }
}
