package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.TilePixels
import java.util.BitSet

/**
 * Where BlueMap has anything in a whole world, read off its coarsest tiles: a few tiles for a
 * whole world, each saying which finest tiles under it have something. Scanned ring by ring from
 * the middle outwards until a whole ring has nothing, so a world of any size is covered and the
 * empty beyond its border costs one ring. Used by "download everything" and by the background
 * preparation of the map ([MapPrep]); [coverage] answers block by block, for a terrain fill's size guess.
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
     * Scans from the coarsest tile holding block ([centreX], [centreZ]). [fetch] gives where a
     * coarsest tile has anything (`tileSize + 1` wide, as [BlueMapPicture.finestTilesIn] reads it),
     * or null where BlueMap has nothing. Returns null if [cancelled] says so part way.
     */
    fun scan(
        layout: BlueMap.MapLayout, centreX: Int, centreZ: Int, cancelled: () -> Boolean,
        fetch: (tileX: Int, tileZ: Int) -> BitSet?,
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
                val present = fetch(tx, tz) ?: continue
                val before = finest.size
                BlueMapPicture.finestTilesIn(tx, tz, layout.tileSize, present, blocksPerPixel, layout.tileSize, finest)
                if (finest.size > before) found = true
            }
            ring++
            if (!found && ring >= MIN_RINGS) {
                return Result(finest, ring, (ring - 1).toLong() * span, limited = false)
            }
        }
    }

    /** A fetch for [scan], [over] and [coverage] straight from BlueMap: which pixels of coarsest tile (x, z) of map [mapId] have anything. Blocking. */
    fun fromBlueMap(blueMap: BlueMap, mapId: String, layout: BlueMap.MapLayout): (Int, Int) -> BitSet? =
        { tx, tz -> blueMap.tile(mapId, layout.lodCount, tx, tz)?.let { TilePixels.presence(it, layout.tileSize) } }

    /**
     * The finest tiles BlueMap has anything in under the blocks [minX]..[maxX], [minZ]..[maxZ]: every
     * coarsest tile over them is read, however far from you and whatever lies between. A box over
     * more than [MAX_TILES] coarsest tiles (one typed as the whole world) is [scan]ned instead, ring by
     * ring from the point of it nearest 0, 0, where worlds are, until a ring has nothing: read from
     * one corner, it would have found only empty tiles. [fetch] as for [scan]. Null if [cancelled].
     */
    fun over(
        layout: BlueMap.MapLayout, minX: Int, minZ: Int, maxX: Int, maxZ: Int, cancelled: () -> Boolean,
        fetch: (tileX: Int, tileZ: Int) -> BitSet?,
    ): Result? {
        val lod = layout.lodCount
        val span = layout.tileBlocks(lod)
        val blocksPerPixel = layout.blocksPerPixel(lod)
        val size = layout.tileSize
        val tiles = Squares(minX, minZ, maxX, maxZ, span)
        if (tiles.count > MAX_TILES) {
            // Corners either way round: a box given backwards must not throw here.
            val found = scan(layout, 0.coerceIn(minOf(minX, maxX), maxOf(minX, maxX)), 0.coerceIn(minOf(minZ, maxZ), maxOf(minZ, maxZ)), cancelled, fetch) ?: return null
            return Result(within(found.finest, size, minX, minZ, maxX, maxZ), found.rings, found.reach, found.limited)
        }
        val finest = HashSet<Pair<Int, Int>>()
        tiles.forEach { tx, tz ->
            if (cancelled()) return null
            val present = fetch(tx, tz) ?: return@forEach
            BlueMapPicture.finestTilesIn(tx, tz, size, present, blocksPerPixel, size, finest)
        }
        return Result(within(finest, size, minX, minZ, maxX, maxZ), 0, 0, limited = false)
    }

    /**
     * Where BlueMap has anything under the blocks [minX]..[maxX], [minZ]..[maxZ], to the coarsest
     * level's pixel ([BlueMap.MapLayout.blocksPerPixel], about 25 blocks with BlueMap's usual
     * settings) rather than to the finest tile (500 blocks): every coarsest tile over them is read
     * with [fetch], as for [scan]. Kept only as long as it is asked.
     */
    fun coverage(layout: BlueMap.MapLayout, minX: Int, minZ: Int, maxX: Int, maxZ: Int, fetch: (tileX: Int, tileZ: Int) -> BitSet?): Coverage {
        val tiles = HashMap<Pair<Int, Int>, BitSet?>()
        Squares(minX, minZ, maxX, maxZ, layout.tileBlocks(layout.lodCount)).forEach { tx, tz -> tiles[tx to tz] = fetch(tx, tz) }
        return Coverage(layout.tileSize, layout.blocksPerPixel(layout.lodCount), tiles)
    }

    /** [coverage]'s answer: the coarsest tiles read, each where it has anything (`size + 1` wide), or null for nothing. */
    class Coverage(private val size: Int, private val blocksPerPixel: Int, private val tiles: Map<Pair<Int, Int>, BitSet?>) {
        /** Whether any coarsest pixel over the blocks [minX]..[maxX], [minZ]..[maxZ] has anything. */
        fun any(minX: Int, minZ: Int, maxX: Int, maxZ: Int): Boolean {
            for (pz in Math.floorDiv(minZ, blocksPerPixel)..Math.floorDiv(maxZ, blocksPerPixel)) {
                for (px in Math.floorDiv(minX, blocksPerPixel)..Math.floorDiv(maxX, blocksPerPixel)) {
                    val present = tiles[Math.floorDiv(px, size) to Math.floorDiv(pz, size)] ?: continue
                    if (present[Math.floorMod(pz, size) * (size + 1) + Math.floorMod(px, size)]) return true
                }
            }
            return false
        }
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
