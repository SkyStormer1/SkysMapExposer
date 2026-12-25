package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.tiles.TileStore

/**
 * Whether BlueMap's picture is drawn over a chunk: one rule for Xaero's map
 * ([com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan]) and JourneyMap's
 * ([com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrainPlan]), so the two never disagree.
 * Each map says only what is its own to know: where it shows nothing, and its region files' dates.
 */
object TerrainRules {

    /**
     * Whether chunk at block ([middleX], [middleZ], its middle) shows [tile], whose picture is a
     * blurry [standIn] (a coarsest tile) or BlueMap's own:
     * - "Prefer BlueMap" on: always, but a stand-in only where your map has nothing;
     * - BlueMap has nothing at the middle: never, or your map would be replaced with nothing;
     * - your map shows nothing there ([gap]): always;
     * - a stand-in: only on gaps;
     * - else by the chunk's date ([CoverDates.chunkDate]): when you last saw it ([seen]), else its
     *   region file's ([regionMinute]; null while the map's files are still being listed, when ground
     *   you have not seen waits rather than guess), before the cover date or out of date ([CoverDates.covers]).
     */
    fun wanted(
        tile: TileStore.Tile, middleX: Int, middleZ: Int, standIn: Boolean, preferBlueMap: Boolean,
        dates: CoverDates, seen: Int, regionMinute: Int?, gap: () -> Boolean,
    ): Boolean {
        if (preferBlueMap && !standIn) return true
        if (!hasDataAt(tile, middleX, middleZ)) return false
        if (gap()) return true
        if (standIn) return false
        if (seen == 0 && regionMinute == null) return false
        return dates.covers(CoverDates.chunkDate(seen, regionMinute ?: 0), tile.contentMinute)
    }

    /** Whether [tile] (finest or coarsest) has anything at block ([x], [z]), the nearest pixel of its edge for a block past it. */
    fun hasDataAt(tile: TileStore.Tile, x: Int, z: Int): Boolean {
        val per = tile.blocksPerPixel
        val reach = tile.tileSize * per
        val pixelX = Math.floorDiv(x - tile.key.x * reach, per).coerceIn(0, tile.tileSize - 1)
        val pixelZ = Math.floorDiv(z - tile.key.z * reach, per).coerceIn(0, tile.tileSize - 1)
        return tile.hasDataAt(pixelX, pixelZ)
    }
}
