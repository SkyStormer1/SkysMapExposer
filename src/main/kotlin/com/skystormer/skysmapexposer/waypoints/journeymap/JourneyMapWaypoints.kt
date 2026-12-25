package com.skystormer.skysmapexposer.waypoints.journeymap

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import com.skystormer.skysmapexposer.waypoints.WaypointStore
import com.skystormer.skysmapexposer.waypoints.Waypoints
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.common.waypoint.Waypoint
import journeymap.api.v2.common.waypoint.WaypointFactory
import journeymap.api.v2.common.waypoint.WaypointGroup
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos

/**
 * Waypoints on JourneyMap ([WaypointStore]): markers saved, shares and pings added, and temporary ones, all in a "Map Exposer" group of JourneyMap's so they can be
 * switched off together; and yours read back to share. Temporary ones last until you delete them or
 * leave the world ([tidy]), as Xaero's do, a change of dimension included.
 *
 * Temporary ones carry a mark of this mod's ([TEMPORARY]), not JourneyMap's "persistent" flag: where
 * a server keeps the waypoints (JourneyMap on the server, as in single player), saved ones come back
 * flagged as not kept, which would have shared nothing and deleted saved ones on leaving; and that
 * server keeps temporary ones too, so any left over are removed shortly after joining ([tidy]).
 *
 * What is done with them is the same on every map ([Waypoints]).
 */
internal class JourneyMapWaypoints(private val api: IClientAPI) : WaypointStore {

    override fun open(dimension: String): Pair<WaypointStore.Place?, String?> = Dimension(dimension) to null

    /** The waypoints of [dimension]. */
    private inner class Dimension(private val dimension: String) : WaypointStore.Place {

        override val into: String get() = Ui.text("skysmapexposer.waypoint.into_group", Ui.nameOf(dimension), GROUP)

        /**
         * JourneyMap hands waypoints back converted to the dimension you are in, so they are read at
         * [dimension]'s own scale ([JourneyMapDimension.inScaleOf]), as for sharing: converting the
         * place by hand rounded negative coordinates differently from JourneyMap, and missed waypoints
         * you already had.
         */
        override fun has(waypoint: ShareFormat.SharedWaypoint): Boolean = JourneyMapDimension.inScaleOf(levelKey(dimension)) {
            api.getAllWaypoints(levelKey(dimension)).any { it.x == waypoint.x && it.z == waypoint.z && it.name == waypoint.name }
        }

        override fun add(waypoint: ShareFormat.SharedWaypoint) {
            val colour = WaypointRules.RGB[waypoint.color.coerceIn(0, WaypointRules.RGB.lastIndex)]
            add(waypoint.name, waypoint.x, waypoint.y.takeIf { waypoint.yIncluded }, waypoint.z, colour, temporary = false)
        }

        /** White, JourneyMap's own colour for one. */
        override fun addTemporary(name: String, x: Int, y: Int?, z: Int) = add(name, x, y, z, WHITE, temporary = true)

        /**
         * Adds a waypoint. Every one is handed to JourneyMap as kept: JourneyMap drops the ones it is
         * told not to keep whenever you change dimension, and a temporary one is meant to last until you
         * delete it or leave the world. Those carry [TEMPORARY], by which they go on leaving ([tidy]).
         * Where the height is not known ([y] null), as for a shared waypoint without one, Xaero's map keeps
         * it unknown; JourneyMap needs one, so [WaypointRules.UNKNOWN_Y] stands in, for every waypoint the same.
         */
        private fun add(name: String, x: Int, y: Int?, z: Int, rgb: Int, temporary: Boolean) {
            val waypoint = WaypointFactory.createWaypoint(JourneyMapAdapter.MOD_ID, BlockPos(x, y ?: WaypointRules.UNKNOWN_Y, z), name, levelKey(dimension), true)
            waypoint.setColor(rgb)
            if (temporary) waypoint.setCustomData(TEMPORARY, "1")
            group().addWaypoint(waypoint)
            api.addWaypoint(JourneyMapAdapter.MOD_ID, waypoint)
        }
    }

    /** JourneyMap's "Map Exposer" group, made the first time it is needed. */
    private fun group(): WaypointGroup =
        api.getWaypointGroupByName(JourneyMapAdapter.MOD_ID, GROUP)
            ?: WaypointFactory.createWaypointGroup(JourneyMapAdapter.MOD_ID, GROUP).also(api::addWaypointGroup)

    /** Your waypoints of the dimension you are in, but not this mod's temporary ones, with the group each is in, to share. */
    override fun mine(dimension: String?): Pair<String, List<ShareableWaypoint>>? {
        val level = Minecraft.getInstance().level ?: return null
        val wanted = dimension ?: MapExposerClient.dimensionOf(level)
        val waypoints = api.getAllWaypoints(levelKey(wanted)).filter { !isTemporary(it) }
        return wanted to waypoints.map { w ->
            val group = w.groupId?.let { api.getWaypointGroup(it)?.name } ?: Ui.text("skysmapexposer.screen.journeymap")
            ShareableWaypoint(group, shareable(w, wanted))
        }
    }

    companion object {
        private const val GROUP = "Map Exposer"

        /** The mark on this mod's temporary waypoints, kept by JourneyMap with the waypoint. */
        private const val TEMPORARY = "skysmapexposer.temporary"
        private const val WHITE = 0xFFFFFF

        /**
         * [waypoint] to share as in [dimension]: JourneyMap gives a waypoint's place at the scale of
         * where you are, so a Nether one read from the Overworld comes out eight times too far; read at
         * [dimension]'s scale ([JourneyMapDimension.inScaleOf]). Client thread.
         */
        fun shareable(waypoint: Waypoint, dimension: String): ShareFormat.SharedWaypoint = JourneyMapDimension.inScaleOf(levelKey(dimension)) {
            ShareFormat.SharedWaypoint(waypoint.name, WaypointRules.initials(waypoint.name), waypoint.x, waypoint.y, waypoint.z, true, WaypointRules.nearest(waypoint.color))
        }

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

        fun isTemporary(waypoint: Waypoint): Boolean = waypoint.getCustomData(TEMPORARY) != null
    }
}
