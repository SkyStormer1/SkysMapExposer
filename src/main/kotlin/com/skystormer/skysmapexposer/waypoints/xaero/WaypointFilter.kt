package com.skystormer.skysmapexposer.waypoints.xaero

import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.MarkerFilter.Kind
import com.skystormer.skysmapexposer.pins.xaero.MarkerElements
import com.skystormer.skysmapexposer.sharing.xaero.WaypointShare
import xaero.common.minimap.waypoints.Waypoint
import xaero.hud.minimap.BuiltInHudModules
import xaero.hud.minimap.waypoint.WaypointPurpose
import java.util.IdentityHashMap

/**
 * Xaero's waypoints for the marker filter ([MarkerFilter]): read for its list, and left off both of
 * Xaero's maps where the filter does not let them in. Only that they are drawn changes; the
 * waypoints, their beams in the world and Xaero's own lists stay as they are.
 *
 * Only touched with Xaero's Minimap installed ([Waypoints.available]).
 */
object WaypointFilter {

    /** Every waypoint of [dimension], all sets, but those other mods put there. */
    fun of(dimension: String): List<MarkerFilter.Item> {
        val world = Waypoints.worldFor(levelKey(dimension)) ?: return emptyList()
        return world.iterableWaypointSets.flatMap { set ->
            set.waypoints.filter { !it.isThirdParty }.map { itemOf(it, WaypointShare.setName(set.name), dimension) }
        }
    }

    private fun itemOf(waypoint: Waypoint, set: String, dimension: String) = MarkerFilter.Item(
        waypoint.localizedName, set, waypoint.x, waypoint.y.takeIf { waypoint.isYIncluded }, waypoint.z,
        when {
            waypoint.purpose == WaypointPurpose.DEATH || waypoint.purpose == WaypointPurpose.OLD_DEATH -> Kind.DEATH
            waypoint.isTemporary -> Kind.TEMPORARY
            else -> Kind.WAYPOINT
        },
        MarkerFilter.ofWaypoint(waypoint.waypointColor.ordinal), dimension,
    )

    /** For `WorldMapWaypointsMixin`: whether the world map leaves out [waypoint], one of its own that stands for one of the minimap's. The one you set as your destination stays. */
    @JvmStatic
    fun hidesOnMap(waypoint: xaero.map.mods.gui.Waypoint): Boolean = MarkerFilter.hidesWaypoint(waypoint, minimap = false) { shown ->
        (shown.original as? Waypoint)?.takeIf { !it.isThirdParty && !it.isDestination }?.let(::item)
    }

    /** For `MinimapWaypointsMixin`: whether the minimap leaves out [waypoint]. Its beam in the world stays. */
    @JvmStatic
    fun hidesOnMinimap(waypoint: Waypoint): Boolean = MarkerFilter.hidesWaypoint(waypoint, minimap = true) { shown ->
        shown.takeIf { !it.isThirdParty && !it.isDestination }?.let(::item)
    }

    // A waypoint does not say which set it is in, so where each belongs is read with the sets, once a second at most.
    private var items: Map<Waypoint, MarkerFilter.Item> = emptyMap()
    private var readAt = 0L

    /** [waypoint] as the filter sees it, with its set and dimension; null for one in none of the sets looked in. */
    private fun item(waypoint: Waypoint): MarkerFilter.Item? {
        val now = System.currentTimeMillis()
        if (now - readAt !in 0 until READ_AGAIN_MS) {
            readAt = now
            val read = IdentityHashMap<Waypoint, MarkerFilter.Item>()
            // Those of the dimension the map shows, and the minimap's own, which the map shows instead
            // with Xaero's "only display current map waypoints" off.
            val current = BuiltInHudModules.MINIMAP.currentSession?.worldManager?.currentWorld?.dimId?.identifier()?.toString()
            for (dimension in listOfNotNull(MarkerElements.worldMapDimension(), current).distinct()) {
                val world = Waypoints.worldFor(levelKey(dimension)) ?: continue
                for (set in world.iterableWaypointSets) for (one in set.waypoints) {
                    read[one] = itemOf(one, WaypointShare.setName(set.name), dimension)
                }
            }
            items = read
        }
        return items[waypoint]
    }

    private const val READ_AGAIN_MS = 900L
}
