package com.skystormer.skysmapexposer

/**
 * A move of the full-screen map to ([x], [z]) of [dimension] that waits until the map is open and shows
 * that dimension: a Go to ([fromGoTo]), or the map finding its place after a change of dimension
 * ([toPlayer]: back onto you). The same on every map: held one at a time, and given up in the end.
 */
class HeldMove(val dimension: String, val x: Int, val z: Int, val toPlayer: Boolean = false, val fromGoTo: Boolean = true) {
    private var waited = 0

    /** Once each tick it waits: whether it has waited [MapAdapter.GIVE_UP_TICKS] and is to be given up. */
    fun waitedTooLong(): Boolean = ++waited > MapAdapter.GIVE_UP_TICKS
}
