package com.skystormer.skysmapexposer.waypoints

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat

/**
 * Saving, setting and adding waypoints, the same on every map. Only plain waypoints
 * ([ShareFormat.SharedWaypoint]) are seen here: each map puts them into its own ([WaypointStore]).
 * What each answers is the line to tell you.
 */
object Waypoints {

    /** [pin] as an ordinary waypoint of [dimension], the same as one made by hand ([WaypointRules.savePin]). */
    fun save(store: WaypointStore, pin: Markers.Pin, dimension: String): String =
        WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.save", pin.label)) {
            store.inDimension(dimension, { it }) { place ->
                WaypointRules.savePin(pin, has = place::has) { w ->
                    place.add(w)
                    place.save()
                }
            }
        }

    /** Adds [waypoints] from [from] to [dimension]'s, leaving out any you already have ([WaypointRules.addMissing]). */
    fun addShared(store: WaypointStore, dimension: String, from: String, waypoints: List<ShareFormat.SharedWaypoint>): MapAdapter.WaypointsAdded =
        store.inDimension(dimension, { MapAdapter.WaypointsAdded(it) }) { place ->
            WaypointRules.addMissing(from, waypoints, place.into, has = place::has, add = place::add, save = place::save)
        }

    /**
     * A temporary waypoint at the other dimension's counterpart of block ([x], [z]) of [dimension]
     * ([WaypointRules.counterpart]): an eighth as far out in the Nether, eight times in the Overworld.
     * It goes in that dimension's own waypoints, so it is there when you arrive.
     *
     * In the Nether it is put at Y [WaypointRules.NETHER_Y], on top of the bedrock roof, where Nether
     * highways usually run. The Overworld has no such height, so there it is left unknown.
     */
    fun setCounterpart(store: WaypointStore, x: Int, z: Int, dimension: String): String =
        WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.set_waypoint_in_other")) {
            val other = WaypointRules.counterpartName(dimension) ?: return@attempt Ui.text("skysmapexposer.jm.only_overworld_nether_have")
            store.inDimension(if (dimension == Config.OVERWORLD) Config.NETHER else Config.OVERWORLD, { it }) { place ->
                val (cx, cy, cz) = WaypointRules.counterpart(x, z, dimension)
                place.addTemporary(Ui.text("skysmapexposer.jm.from", Ui.dimensionName(dimension)), cx, cy, cz)
                Ui.text("skysmapexposer.waypoint.temporary_waypoint_set_in", other, WaypointRules.counterpartCoordinates(x, z, dimension))
            }
        }

    /** A temporary waypoint called [name] at ([x], [y], [z]) of [dimension], wherever you are: gone when you leave. */
    fun setTemporary(store: WaypointStore, dimension: String, name: String, x: Int, y: Int?, z: Int): String =
        WaypointRules.attempt(Ui.text("skysmapexposer.waypoint.set_temporary_on", name)) {
            store.inDimension(dimension, { it }) { place ->
                place.addTemporary(name, x, y, z)
                Ui.text("skysmapexposer.waypoint.temporary_waypoint_set_on", name)
            }
        }

    /** [use] with [dimension]'s waypoints, or [refuse] with why there are none. */
    private inline fun <T> WaypointStore.inDimension(dimension: String, refuse: (String) -> T, use: (WaypointStore.Place) -> T): T {
        val (place, why) = open(dimension)
        return if (place != null) use(place) else refuse(why!!)
    }
}

/** A map's own waypoints: only what each map does its own way. The rest is [Waypoints]. */
interface WaypointStore {

    /** [dimension]'s waypoints, wherever you are, to add to; or why there are none. */
    fun open(dimension: String): Pair<Place?, String?>

    /** Yours of [dimension] (the one you are in when null), without temporary ones, each with its set or group; null with none to read. */
    fun mine(dimension: String?): Pair<String, List<ShareableWaypoint>>?

    /** One dimension's waypoints. Coordinates are that dimension's own. */
    interface Place {
        /** Where waypoints go in, to say so: "Overworld (set "Default")". */
        val into: String

        /** Whether there is one with [waypoint]'s name and place. */
        fun has(waypoint: ShareFormat.SharedWaypoint): Boolean

        fun add(waypoint: ShareFormat.SharedWaypoint)

        /** One that looks as the map's own temporary ones do, and goes when you leave; [y] null when not known. */
        fun addTemporary(name: String, x: Int, y: Int?, z: Int)

        /** Once, after the last [add]. */
        fun save() {}
    }
}
