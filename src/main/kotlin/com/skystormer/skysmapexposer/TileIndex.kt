package com.skystormer.skysmapexposer

/**
 * BlueMap's coarsest lowres tiles as an index of where its finest tiles have anything, so a
 * zoomed-out map does not ask the server for thousands of tiles beyond what BlueMap has rendered.
 * For Xaero's map and JourneyMap's alike. Client thread.
 */
object TileIndex {

    /** Ask the index first once more finest tiles than this are on screen. */
    const val ABOVE = 16L

    /** The coarsest tile over the finest tile ([tileX], [tileZ]). */
    fun over(
        session: Session, layout: BlueMap.MapLayout, mapId: String, tileX: Int, tileZ: Int, refresh: TileStore.VisibleRefresh? = null,
    ): TileStore.Tile {
        val lod = layout.lodCount
        val ratio = layout.tileBlocks(lod) / layout.tileSize
        val key = TileStore.Key(mapId, lod, Math.floorDiv(tileX, ratio), Math.floorDiv(tileZ, ratio))
        return session.tiles.get(
            key, layout.blocksPerPixel(lod), layout.tileSize, refreshBefore = refresh?.cutoff(key, ratio) ?: 0,
        )
    }

    /**
     * Whether BlueMap's coarsest tile says the finest tile ([tileX], [tileZ]) has anything in it:
     * null while that is not known yet.
     */
    fun says(
        session: Session, layout: BlueMap.MapLayout, mapId: String, tileX: Int, tileZ: Int, refresh: TileStore.VisibleRefresh? = null,
    ): Boolean? {
        val ratio = layout.tileBlocks(layout.lodCount) / layout.tileSize
        val index = over(session, layout, mapId, tileX, tileZ, refresh)
        val indexed = synchronized(index) {
            when (index.state) {
                TileStore.State.LOADING -> null
                TileStore.State.EMPTY -> false
                TileStore.State.FAILED -> true // no index to go by: ask for the fine tile itself
                TileStore.State.READY -> {
                    val localX = tileX - index.key.x * ratio
                    val localZ = tileZ - index.key.z * ratio
                    val known = index.finerPresence ?: ByteArray(ratio * ratio).also { index.finerPresence = it }
                    val slot = localZ * ratio + localX
                    if (known[slot] == UNKNOWN) {
                        val span = layout.tileSize / ratio
                        var any = false
                        search@ for (z in localZ * span until (localZ + 1) * span) {
                            for (x in localX * span until (localX + 1) * span) {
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
        return if (session.tiles.checkDespiteIndex(fine, refresh?.cutoff(fine) ?: 0)) true else indexed
    }

    private const val UNKNOWN: Byte = 0
    private const val NOTHING: Byte = 1
    private const val SOMETHING: Byte = 2
}
