package com.skystormer.skysmapexposer.waypoints.journeymap

import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.common.waypoint.Waypoint
import journeymap.api.v2.common.waypoint.WaypointFactory
import journeymap.api.v2.common.waypoint.WaypointGroup
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import kotlin.math.floor

/**
 * Waypoints on JourneyMap, by the same rules as on Xaero's ([WaypointRules]): markers saved, shares
 * and pings added, and temporary ones, all in a "Map Exposer" group of JourneyMap's so they can be
 * switched off together; and yours read back to share. Temporary ones last until you delete them or
 * leave the world ([forget]), as Xaero's do, a change of dimension included.
 *
 * Temporary ones carry a mark of this mod's ([TEMPORARY]), not JourneyMap's "persistent" flag: where
 * a server keeps the waypoints (JourneyMap on the server, as in single player), saved ones come back
 * flagged as not kept, which would have shared nothing and deleted saved ones on leaving; and that
 * server keeps temporary ones too, so any left over are removed shortly after joining ([tidy]).
 */
internal object JourneyMapWaypoints {

    private const val GROUP = "Map Exposer"

    /** The mark on this mod's temporary waypoints, kept by JourneyMap with the waypoint. */
    private const val TEMPORARY = "skysmapexposer.temporary"

    /** [pin] of [dimension] as a kept waypoint. */
    fun save(api: IClientAPI, pin: Markers.Pin, dimension: String): String = WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.save", pin.label)) {
        val x = floor(pin.x).toInt()
        val z = floor(pin.z).toInt()
        if (has(api, dimension, pin.label, x, z)) return@attempt Ui.text("skysmapexposer.waypoint.already_waypoint", pin.label)
        add(api, dimension, pin.label, x, floor(pin.y).toInt(), z, WaypointRules.RGB[WaypointRules.colourFor(pin)], temporary = false)
        Ui.text("skysmapexposer.waypoint.saved_as_waypoint", pin.label)
    }

    /** Waypoints [from] someone else, added to [dimension]'s, leaving out any you already have ([WaypointRules.addMissing]). */
    fun addShared(api: IClientAPI, dimension: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): MapAdapter.WaypointsAdded =
        WaypointRules.addMissing(
            from, waypoints, Ui.text("skysmapexposer.waypoint.into_group", Ui.dimensionName(dimension) ?: dimension, GROUP),
            has = { w -> has(api, dimension, w.name, w.x, w.z) },
            add = { w -> add(api, dimension, w.name, w.x, w.y.takeIf { w.yIncluded }, w.z, WaypointRules.RGB[w.color.coerceIn(0, WaypointRules.RGB.lastIndex)], temporary = false) },
        )

    /**
     * A temporary waypoint at block ([x], [z])'s counterpart in the other dimension, an eighth as far
     * out in the Nether and eight times in the Overworld, as Xaero's menu sets one.
     */
    fun counterpart(api: IClientAPI, x: Int, z: Int, dimension: String): String = WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.set_waypoint_in_other")) {
        val other = WaypointRules.counterpartName(dimension) ?: return@attempt Ui.text("skysmapexposer.jm.only_overworld_nether_have")
        val target = if (dimension == Config.OVERWORLD) Config.NETHER else Config.OVERWORLD
        val (cx, cy, cz) = WaypointRules.counterpart(x, z, dimension)
        // The Overworld has no rule for a height ([add]).
        add(api, target, Ui.text("skysmapexposer.jm.from", Ui.dimensionName(dimension)), cx, cy, cz, WHITE, temporary = true)
        Ui.text("skysmapexposer.waypoint.temporary_waypoint_set_in", other, WaypointRules.counterpartCoordinates(x, z, dimension))
    }

    /**
     * A temporary waypoint called [name] at ([x], [y], [z]) of [dimension], for a [Go to] in chat or
     * a pin ([MapAdapter.setTemporary]): white, JourneyMap's own colour for one.
     */
    fun temporaryAt(api: IClientAPI, dimension: String, name: String, x: Int, y: Int?, z: Int): String = WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.set_temporary_on", name)) {
        add(api, dimension, name, x, y, z, WHITE, temporary = true)
        Ui.text("skysmapexposer.waypoint.temporary_waypoint_set_on", name)
    }

    /** Your waypoints of the dimension you are in, but not this mod's temporary ones, with the group each is in, to share. */
    fun mine(api: IClientAPI, dimension: String? = null): Pair<String, List<ShareableWaypoint>>? {
        val level = Minecraft.getInstance().level ?: return null
        val wanted = dimension ?: level.dimension().identifier().toString()
        val waypoints = api.getAllWaypoints(levelKey(wanted)).filter { !isTemporary(it) }
        return wanted to waypoints.map { w ->
            val group = w.groupId?.let { api.getWaypointGroup(it)?.name } ?: Ui.text("skysmapexposer.screen.journeymap")
            ShareableWaypoint(group, shareable(w, wanted))
        }
    }

    /**
     * [waypoint] to share as in [dimension]: JourneyMap gives a waypoint's place at the scale of
     * where you are, so a Nether one read from the Overworld comes out eight times too far; read at
     * [dimension]'s scale ([JourneyMapDimension.inScaleOf]). Client thread.
     */
    fun shareable(waypoint: Waypoint, dimension: String): ShareFormat.SharedWaypoint = JourneyMapDimension.inScaleOf(levelKey(dimension)) {
        ShareFormat.SharedWaypoint(waypoint.name, WaypointRules.initials(waypoint.name), waypoint.x, waypoint.y, waypoint.z, true, WaypointRules.nearest(waypoint.color))
    }

    /** Leaving a world: this mod's temporary waypoints go, as Xaero's do. */
    fun forget(api: IClientAPI) = tidy(api)

    /**
     * Removes this mod's temporary waypoints. On leaving; and again shortly after joining, for a
     * server that kept them ([JourneyMapAdapter] calls it once JourneyMap has its waypoints).
     */
    fun tidy(api: IClientAPI) {
        try {
            api.getWaypoints(JourneyMapAdapter.MOD_ID).filter(::isTemporary).forEach { api.removeWaypoint(JourneyMapAdapter.MOD_ID, it) }
        } catch (e: Exception) {
            Log.warn("Could not remove the temporary waypoints from JourneyMap: {}", e.toString())
        }
    }

    private fun isTemporary(waypoint: Waypoint): Boolean = waypoint.getCustomData(TEMPORARY) != null

    /**
     * Adds a waypoint. Every one is handed to JourneyMap as kept: JourneyMap drops the ones it is
     * told not to keep whenever you change dimension, and a temporary one is meant to last until you
     * delete it or leave the world. Those carry [TEMPORARY], by which they go on leaving ([tidy]).
     * Where the height is not known ([y] null), as for a shared waypoint without one, Xaero's map keeps
     * it unknown; JourneyMap needs one, so sea level stands in, for every waypoint the same.
     */
    private fun add(api: IClientAPI, dimension: String, name: String, x: Int, y: Int?, z: Int, rgb: Int, temporary: Boolean) {
        val waypoint = WaypointFactory.createWaypoint(JourneyMapAdapter.MOD_ID, BlockPos(x, y ?: SEA_LEVEL, z), name, levelKey(dimension), true)
        waypoint.setColor(rgb)
        if (temporary) waypoint.setCustomData(TEMPORARY, "1")
        group(api).addWaypoint(waypoint)
        api.addWaypoint(JourneyMapAdapter.MOD_ID, waypoint)
    }

    /**
     * Whether [dimension] already has a waypoint [name] at ([x], [z]). JourneyMap hands waypoints back
     * converted to the dimension you are in, so they are read at [dimension]'s own scale
     * ([JourneyMapDimension.inScaleOf]), as for sharing: converting the place by hand rounded
     * negative coordinates differently from JourneyMap, and missed waypoints you already had.
     */
    private fun has(api: IClientAPI, dimension: String, name: String, x: Int, z: Int): Boolean = JourneyMapDimension.inScaleOf(levelKey(dimension)) {
        api.getAllWaypoints(levelKey(dimension)).any { it.x == x && it.z == z && it.name == name }
    }

    /** JourneyMap's "Map Exposer" group, made the first time it is needed. */
    private fun group(api: IClientAPI): WaypointGroup =
        api.getWaypointGroupByName(JourneyMapAdapter.MOD_ID, GROUP)
            ?: WaypointFactory.createWaypointGroup(JourneyMapAdapter.MOD_ID, GROUP).also(api::addWaypointGroup)

    private const val SEA_LEVEL = 63
    private const val WHITE = 0xFFFFFF
}
