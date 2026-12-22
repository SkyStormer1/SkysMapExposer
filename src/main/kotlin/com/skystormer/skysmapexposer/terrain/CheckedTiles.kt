package com.skystormer.skysmapexposer.terrain

/**
 * Which flat tiles, of [tileSize] blocks a side, live sync has compared with what BlueMap has now, since its last full
 * check. It only looks within its radius around you, so where you go later is still to be checked, and a
 * tile partly outside the radius again once all of it is inside.
 */
class CheckedTiles(private val tileSize: Int) {

    /** Whether each checked tile was wholly within the radius then. */
    private val whole = HashMap<Pair<Int, Int>, Boolean>()

    /** Whether [tile] is to be checked with you at chunk ([chunkX], [chunkZ]) and [radius] blocks around you, 0 for no limit. */
    fun due(tile: Pair<Int, Int>, chunkX: Int, chunkZ: Int, radius: Int): Boolean = when (whole[tile]) {
        null -> true
        true -> false
        // In a radius smaller than a tile, one may never be wholly inside.
        false -> radius < tileSize || inside(tile, chunkX, chunkZ, radius)
    }

    fun checked(tile: Pair<Int, Int>, chunkX: Int, chunkZ: Int, radius: Int) {
        whole[tile] = inside(tile, chunkX, chunkZ, radius)
    }

    /** BlueMap changed [tile], or not all of it could be dealt with. */
    fun changed(tile: Pair<Int, Int>) {
        whole.remove(tile)
    }

    fun clear() = whole.clear()

    /** Counted in chunks, as live sync leaves out the ones further away. */
    private fun inside(tile: Pair<Int, Int>, chunkX: Int, chunkZ: Int, radius: Int): Boolean {
        if (radius == 0) return true
        fun along(at: Int, centre: Int): Boolean =
            Math.floorDiv(at * tileSize, 16) >= centre - radius / 16 && Math.floorDiv(at * tileSize + tileSize - 1, 16) <= centre + radius / 16
        return along(tile.first, chunkX) && along(tile.second, chunkZ)
    }
}
