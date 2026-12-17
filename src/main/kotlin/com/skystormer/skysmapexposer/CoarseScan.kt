package com.skystormer.skysmapexposer

/**
 * Where BlueMap has anything in a whole world, read off its coarsest tiles: a few tiles for a
 * whole world, each saying which finest tiles under it have something. Scanned ring by ring from
 * the middle outwards until a whole ring has nothing, so a world of any size is covered and the
 * empty beyond its border costs one ring. Used by "download everything" and by the background
 * preparation of the map ([MapPrep]).
 */
object CoarseScan {

    /**
     * @property finest the finest tiles that have anything, as (x, z).
     * @property rings how many rings of coarsest tiles were read, the middle one counted.
     * @property reach blocks from the middle tile's edge to the edge of the last ring read.
     * @property limited whether it stopped at [MAX_TILES] rather than at an empty ring.
     */
    class Result(val finest: Set<Pair<Int, Int>>, val rings: Int, val reach: Long, val limited: Boolean) {
        override fun toString() =
            "${finest.size} finest tiles with something, $rings ring${if (rings == 1) "" else "s"} of coarsest tiles read " +
                "(±$reach blocks)${if (limited) ", stopped at the limit of $MAX_TILES coarsest tiles" else ""}"
    }

    /** Coarsest tiles read at most; far more than any world border needs. */
    const val MAX_TILES = 4096

    /** Rings read even when nothing has been found yet, as the old fixed ±4 did. */
    const val MIN_RINGS = 5

    /**
     * Scans from the coarsest tile holding block ([centreX], [centreZ]). [fetch] gives a coarsest
     * tile's PNG, or null where BlueMap has nothing. Returns null if [cancelled] says so part way.
     */
    fun scan(
        layout: BlueMap.MapLayout, centreX: Int, centreZ: Int, cancelled: () -> Boolean,
        fetch: (tileX: Int, tileZ: Int) -> ByteArray?,
    ): Result? {
        val lod = layout.lodCount
        val span = layout.tileBlocks(lod)
        val blocksPerPixel = layout.blocksPerPixel(lod)
        val middleX = Math.floorDiv(centreX, span)
        val middleZ = Math.floorDiv(centreZ, span)
        val finest = HashSet<Pair<Int, Int>>()
        var read = 0
        var ring = 0
        while (true) {
            var found = false
            for ((dx, dz) in ring(ring)) {
                if (cancelled()) return null
                if (read >= MAX_TILES) return Result(finest, ring, ring.toLong() * span, limited = true)
                read++
                val tx = middleX + dx
                val tz = middleZ + dz
                val bytes = fetch(tx, tz) ?: continue
                val before = finest.size
                BlueMapPicture.finestTilesIn(BlueMapPicture.decode(tx, tz, layout.tileSize, bytes), blocksPerPixel, layout.tileSize, finest)
                if (finest.size > before) found = true
            }
            ring++
            if (!found && ring >= MIN_RINGS) {
                return Result(finest, ring, (ring - 1).toLong() * span, limited = false)
            }
        }
    }

    /**
     * The finest tiles BlueMap has anything in under the blocks [minX]..[maxX], [minZ]..[maxZ]: every
     * coarsest tile over them is read, however far from you and whatever lies between. A box over
     * more than [MAX_TILES] coarsest tiles (one typed as the whole world) is [scan]ned instead, ring by
     * ring from the point of it nearest 0, 0, where worlds are, until a ring has nothing: read from
     * one corner, it would have found only empty tiles. Null if [cancelled].
     */
    fun over(
        layout: BlueMap.MapLayout, minX: Int, minZ: Int, maxX: Int, maxZ: Int, cancelled: () -> Boolean,
        fetch: (tileX: Int, tileZ: Int) -> ByteArray?,
    ): Result? {
        val lod = layout.lodCount
        val span = layout.tileBlocks(lod)
        val blocksPerPixel = layout.blocksPerPixel(lod)
        val size = layout.tileSize
        val across = Math.floorDiv(maxX, span).toLong() - Math.floorDiv(minX, span) + 1
        val down = Math.floorDiv(maxZ, span).toLong() - Math.floorDiv(minZ, span) + 1
        if (across * down > MAX_TILES) {
            val found = scan(layout, 0.coerceIn(minX, maxX), 0.coerceIn(minZ, maxZ), cancelled, fetch) ?: return null
            return Result(within(found.finest, size, minX, minZ, maxX, maxZ), found.rings, found.reach, found.limited)
        }
        val finest = HashSet<Pair<Int, Int>>()
        for (tx in Math.floorDiv(minX, span)..Math.floorDiv(maxX, span)) {
            for (tz in Math.floorDiv(minZ, span)..Math.floorDiv(maxZ, span)) {
                if (cancelled()) return null
                val bytes = fetch(tx, tz) ?: continue
                BlueMapPicture.finestTilesIn(BlueMapPicture.decode(tx, tz, size, bytes), blocksPerPixel, size, finest)
            }
        }
        return Result(within(finest, size, minX, minZ, maxX, maxZ), 0, 0, limited = false)
    }

    /** Those of finest tiles [tiles], [size] blocks a side, that overlap the blocks given. */
    private fun within(tiles: Set<Pair<Int, Int>>, size: Int, minX: Int, minZ: Int, maxX: Int, maxZ: Int): Set<Pair<Int, Int>> =
        tiles.filterTo(HashSet()) { (tx, tz) -> tx.toLong() * size + size - 1 >= minX && tx.toLong() * size <= maxX && tz.toLong() * size + size - 1 >= minZ && tz.toLong() * size <= maxZ }

    /** The tiles [r] steps out from the middle one, all the way round; the middle one alone for 0. */
    fun ring(r: Int): List<Pair<Int, Int>> {
        if (r == 0) return listOf(0 to 0)
        val out = ArrayList<Pair<Int, Int>>(8 * r)
        for (x in -r..r) {
            out.add(x to -r)
            out.add(x to r)
        }
        for (z in -r + 1 until r) {
            out.add(-r to z)
            out.add(r to z)
        }
        return out
    }
}
