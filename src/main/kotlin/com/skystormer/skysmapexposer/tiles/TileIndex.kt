package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.bluemap.BlueMap

/**
 * BlueMap's coarsest lowres tiles as an index of where its finest tiles have anything, so a
 * zoomed-out map does not ask the server for thousands of tiles beyond what BlueMap has rendered.
 * For Xaero's map and JourneyMap's alike. Client thread.
 */
object TileIndex {

    /** Whether to ask the index first, on any map, with [tiles] finest tiles on screen: more than 16, and BlueMap has coarser tiles. */
    fun worthReading(layout: BlueMap.MapLayout, tiles: Long): Boolean = layout.lodCount > 1 && tiles > 16

    /** The coarsest tile over the finest tile ([tileX], [tileZ]). */
    fun over(
        session: Session, layout: BlueMap.MapLayout, mapId: String, tileX: Int, tileZ: Int, refresh: TileStore.VisibleRefresh? = null,
    ): TileStore.Tile = index(session.tiles, layout, coarsestKey(layout, mapId, tileX, tileZ), refresh)

    /** Coarsest tile [key], loading it if need be. */
    private fun index(tiles: TileStore, layout: BlueMap.MapLayout, key: TileStore.Key, refresh: TileStore.VisibleRefresh?): TileStore.Tile =
        tiles.get(key, layout.blocksPerPixel(key.lod), layout.tileSize, refreshBefore = refresh?.cutoff(key, layout.coarsestRatio) ?: 0)

    /** The key of the coarsest tile over the finest tile ([tileX], [tileZ]). */
    fun coarsestKey(layout: BlueMap.MapLayout, mapId: String, tileX: Int, tileZ: Int): TileStore.Key {
        val ratio = layout.coarsestRatio
        return TileStore.Key(mapId, layout.lodCount, coarser(tileX, ratio), coarser(tileZ, ratio))
    }

    /**
     * Along one axis, the tile [ratio] finest tiles across that finest tile [tile] lies in: BlueMap's
     * coarsest when [ratio] is [BlueMap.MapLayout.coarsestRatio].
     */
    fun coarser(tile: Int, ratio: Int): Int = Math.floorDiv(tile, ratio)

    /**
     * Whether BlueMap's coarsest tiles say finest tiles have anything in them, for a whole view at
     * once: each coarsest tile is looked up once, rather than once for every finest tile under it
     * (hundreds), which zoomed far out added up every frame.
     */
    class Reader(
        private val tiles: TileStore, private val layout: BlueMap.MapLayout, private val mapId: String,
        private val refresh: TileStore.VisibleRefresh?,
    ) {
        private val ratio = layout.coarsestRatio
        private val looked = HashMap<Long, TileStore.Tile>()

        private fun pixelsUnder(local: Int) = pixelsUnder(local, layout.tileSize, ratio)

        /** Whether the finest tile ([tileX], [tileZ]) has anything in it: null while that is not known yet. */
        fun says(tileX: Int, tileZ: Int): Boolean? {
            val coarseX = coarser(tileX, ratio)
            val coarseZ = coarser(tileZ, ratio)
            val index = looked.getOrPut((coarseX.toLong() shl 32) or (coarseZ.toLong() and 0xFFFFFFFFL)) {
                index(tiles, layout, coarsestKey(layout, mapId, tileX, tileZ), refresh)
            }
            val indexed = synchronized(index) {
                when (index.state) {
                    TileStore.State.LOADING -> null
                    TileStore.State.EMPTY -> false
                    TileStore.State.FAILED -> true // no index to go by: ask for the fine tile itself
                    TileStore.State.READY -> {
                        val localX = tileX - coarseX * ratio
                        val localZ = tileZ - coarseZ * ratio
                        val known = index.finerPresence ?: ByteArray(ratio * ratio).also { index.finerPresence = it }
                        val slot = localZ * ratio + localX
                        if (known[slot] == UNKNOWN) {
                            // The coarse pixels under this fine tile: a fraction of one each side
                            // when the tile size is not a multiple of the ratio, so both ends are in.
                            var any = false
                            search@ for (z in pixelsUnder(localZ)) {
                                for (x in pixelsUnder(localX)) {
                                    if (index.hasDataAt(x, z)) {
                                        any = true
                                        break@search
                                    }
                                }
                            }
                            known[slot] = if (any) SOMETHING else NOTHING
                        }
                        known[slot] == SOMETHING
                    }
                }
            }
            if (indexed == true) return true
            val fine = TileStore.Key(mapId, 1, tileX, tileZ)
            return if (tiles.checkDespiteIndex(fine, refresh?.cutoff(fine) ?: 0)) true else indexed
        }
    }

    /** Pixels of a coarse tile [tileSize] across under fine tile [local] of [ratio] across it: those it touches at all. */
    internal fun pixelsUnder(local: Int, tileSize: Int, ratio: Int): IntRange =
        (local * tileSize / ratio) until ((local + 1) * tileSize + ratio - 1) / ratio

    private const val UNKNOWN: Byte = 0
    private const val NOTHING: Byte = 1
    private const val SOMETHING: Byte = 2
}
