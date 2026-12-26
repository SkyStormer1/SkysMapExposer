package com.skystormer.skysmapexposer.download.journeymap

/**
 * Where the ground is under a downloaded or shared chunk's trees and plants, for JourneyMap's topo
 * map, which looks down past both for something to stand on: only the top of each column is known,
 * so without it their ground was the bottom of the world.
 */
internal object JourneyMapGroundUnder {

    /** What the top block of a column is, as far as its ground goes. */
    enum class Top { NONE, GROUND, PLANT, TREE }

    /**
     * The height of the ground under each of a chunk's 256 columns (`x * 16 + z`) that needs one, or
     * [NONE]: a block under a plant; under a tree, that of the nearest open ground or plant in the
     * chunk, or, with none, a trunk's height ([TRUNK]) under the chunk's lowest treetop. A plant
     * stands [below] blocks tall on its ground: 1, but for the tall ones BlueMap has the ground of.
     */
    fun heights(tops: Array<Top>, height: ShortArray, below: (Int) -> Int = { 1 }): IntArray {
        val under = IntArray(tops.size) { NONE }
        val open = tops.indices.filter { tops[it] == Top.GROUND || tops[it] == Top.PLANT }
        val lowest = tops.indices.filter { tops[it] == Top.TREE }.minOfOrNull { height[it].toInt() } ?: Int.MAX_VALUE
        for (i in tops.indices) when (tops[i]) {
            Top.PLANT -> under[i] = height[i] - below(i)
            Top.TREE -> {
                val nearest = nearest(open, i)
                val ground = if (nearest == null) lowest - TRUNK else if (tops[nearest] == Top.PLANT) height[nearest] - below(nearest) else height[nearest].toInt()
                under[i] = ground.coerceAtMost(height[i] - 1)
            }
            else -> {}
        }
        return under
    }

    /** The one of [columns] nearest to column [i]; null if there are none. */
    fun nearest(columns: List<Int>, i: Int): Int? =
        columns.minByOrNull { val dx = (it shr 4) - (i shr 4); val dz = (it and 15) - (i and 15); dx * dx + dz * dz }

    const val NONE = Int.MIN_VALUE

    /** From the ground to the lowest leaves on top of a tree, about. */
    private const val TRUNK = 5
}
