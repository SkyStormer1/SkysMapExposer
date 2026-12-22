package com.skystormer.skysmapexposer.waypoints.journeymap

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.MarkerFilter.Kind
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.common.waypoint.Waypoint
import journeymap.client.waypoint.ClientWaypointImpl
import net.minecraft.client.Minecraft

/**
 * JourneyMap's waypoints for the marker filter ([MarkerFilter]): read for its list, and left off
 * its maps where the filter does not let them in. Its groups are the filter's sets. Only that they
 * are drawn on the maps changes; the waypoints and their beams in the world stay.
 */
object JourneyMapWaypointFilter {

    /** Every waypoint of [dimension], at that dimension's own scale ([JourneyMapDimension.inScaleOf]). */
    fun of(api: IClientAPI, dimension: String): List<MarkerFilter.Item> {
        val key = levelKey(dimension)
        return JourneyMapDimension.inScaleOf(key) { api.getAllWaypoints(key).map { itemOf(api, it, dimension) } }
    }

    private fun itemOf(api: IClientAPI, waypoint: Waypoint, dimension: String) = MarkerFilter.Item(
        waypoint.name, waypoint.groupId?.let { api.getWaypointGroup(it)?.name } ?: Ui.text("skysmapexposer.screen.journeymap"),
        waypoint.x, waypoint.y, waypoint.z,
        when {
            (waypoint as? ClientWaypointImpl)?.isDeathPoint == true -> Kind.DEATH
            JourneyMapWaypoints.isTemporary(waypoint) -> Kind.TEMPORARY
            else -> Kind.WAYPOINT
        },
        MarkerFilter.ofWaypoint(WaypointRules.nearest(waypoint.color)), dimension,
    )

    /**
     * For `MapStateMixin`: [waypoints] without those the filter leaves out, on the full-screen map
     * (of the dimension it shows) or the [minimap] (yours). Called where JourneyMap already gives
     * waypoints at that dimension's scale. With Xaero's World Map installed too, the filter is on
     * Xaero's maps alone ([MapMods.adapter]), and JourneyMap keeps all of its waypoints.
     */
    @JvmStatic
    fun shown(waypoints: Collection<ClientWaypointImpl>, minimap: Boolean): Collection<ClientWaypointImpl> {
        if (!MarkerFilter.active || MapMods.adapter !== JourneyMapAdapter) return waypoints
        val api = JourneyMapAdapter.api ?: return waypoints
        val here = Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf)
        val dimension = (if (minimap) here else JourneyMapDimension.shown()?.identifier()?.toString()) ?: return waypoints
        return waypoints.filterNot { waypoint -> MarkerFilter.hidesWaypoint(waypoint, minimap) { itemOf(api, it, dimension) } }
    }
}
