package com.skystormer.skysmapexposer.serverdata

/**
 * The outermost chunks the game has loaded around you. A map draws a chunk only once those around it are loaded too, so
 * while you stand still it leaves a black ring there. This picks the ones to fill in. The map's writer only fills what is
 * empty, and once the map draws a chunk itself, that takes its place. One thread at a time.
 */
internal class MapEdge {

    /** At the edge the last time, so not only for a moment while you move. */
    private var before = emptySet<Long>()

    /** When each may be tried again (ms). */
    private val tried = HashMap<Long, Long>()

    /** What to fill in now, given the chunks [atEdge] ([of]), at most [most]. */
    fun next(atEdge: Set<Long>, now: Long, most: Int): List<Long> {
        val still = atEdge.filter { it in before }
        before = atEdge
        tried.keys.retainAll(atEdge)
        return still.filter { (tried[it] ?: 0L) <= now }.take(most).onEach { tried[it] = now + AGAIN_MS }
    }

    /** The map has something there now, so it is left alone until it is at the edge anew. */
    fun done(at: Long) {
        if (at in tried) tried[at] = Long.MAX_VALUE
    }

    companion object {
        private const val AGAIN_MS = 60_000L

        /** How near a chunk that is not loaded has to be. Two, as the maps leave more out at the corners. */
        const val NEAR = 2

        fun isAtEdge(x: Int, z: Int, loaded: (Int, Int) -> Boolean): Boolean =
            (-NEAR..NEAR).any { dz -> (-NEAR..NEAR).any { dx -> !loaded(x + dx, z + dz) } }

        /** The chunks at the edge of what is [loaded], up to [distance] around chunk ([centreX], [centreZ]). */
        fun of(centreX: Int, centreZ: Int, distance: Int, loaded: (Int, Int) -> Boolean): Set<Long> {
            val side = 2 * (distance + NEAR) + 1
            val has = BooleanArray(side * side) { loaded(centreX - distance - NEAR + it % side, centreZ - distance - NEAR + it / side) }
            val edge = LinkedHashSet<Long>()
            for (z in centreZ - distance..centreZ + distance) for (x in centreX - distance..centreX + distance) {
                fun at(x: Int, z: Int) = has[(z - centreZ + distance + NEAR) * side + x - centreX + distance + NEAR]
                if (at(x, z) && isAtEdge(x, z, ::at)) edge.add(Protocol.pack(x, z))
            }
            return edge
        }
    }
}
