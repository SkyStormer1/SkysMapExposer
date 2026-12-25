package com.skystormer.skysmapexposer

import java.util.BitSet

/** A region's 32 x 32 chunks by one number, `z * 32 + x`, as every record and picture in this mod has them. */
object InRegion {
    /** How many chunks a region has along a side, and in all. */
    const val SIDE = 32
    const val CHUNKS = SIDE * SIDE

    /** The number of chunk ([chunkX], [chunkZ]) in whichever region it is in. */
    fun index(chunkX: Int, chunkZ: Int): Int = (chunkZ and 31) * SIDE + (chunkX and 31)

    /** Chunk [index] of region [regionX]'s x. */
    fun x(regionX: Int, index: Int): Int = regionX * SIDE + (index and 31)

    /** Chunk [index] of region [regionZ]'s z. */
    fun z(regionZ: Int, index: Int): Int = regionZ * SIDE + (index shr 5)

    /** Those of [chunks] in region ([regionX], [regionZ]), as x and z. */
    fun chunks(regionX: Int, regionZ: Int, chunks: BitSet): List<Pair<Int, Int>> = buildList(chunks.cardinality()) { chunks.each { add(x(regionX, it) to z(regionZ, it)) } }
}

/** Each bit that is set, lowest first. */
inline fun BitSet.each(what: (Int) -> Unit) {
    var i = nextSetBit(0)
    while (i >= 0) {
        what(i)
        i = nextSetBit(i + 1)
    }
}
