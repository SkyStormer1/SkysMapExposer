package com.skystormer.skysmapexposer.overlay

import kotlin.math.cos
import kotlin.math.sin

/**
 * A turning ring of dots over each BlueMap tile still on its way, in the middle of the part of it
 * on screen: eight small squares, the brightest going round. Kept to a few screen units across, and
 * left out where a tile is too small on screen to hold one. For both maps, which each draw a dot their own way.
 */
object Spinner {

    const val RADIUS = 6f
    const val DOTS = 8

    /** How far the ring has turned: which dot is the brightest at [now] (ms). */
    fun lead(now: Long): Int = ((now / 90) % DOTS).toInt()

    /**
     * Has [dot] draw every dot, over the tiles of [tileSize] blocks at [origins] (x and z of each one's corner) where they are
     * between blocks [left], [top] and [right], [bottom], the map on screen: its middle and half its side in blocks, and how
     * bright it is, 0 to 1. A screen unit is [blocksPerUnit] blocks.
     */
    inline fun dots(
        origins: IntArray, tileSize: Int, blocksPerUnit: Double, left: Double, top: Double, right: Double, bottom: Double,
        lead: Int = lead(System.currentTimeMillis()), dot: (x: Double, z: Double, half: Double, bright: Float) -> Unit,
    ) {
        val radius = minOf(RADIUS.toDouble(), tileSize / blocksPerUnit / 4)
        if (radius < 2.5) return
        val r = radius * blocksPerUnit
        for (i in origins.indices step 2) {
            // The middle of the part of the tile that is on screen.
            val west = maxOf(origins[i].toDouble(), left)
            val east = minOf(origins[i] + tileSize.toDouble(), right)
            val north = maxOf(origins[i + 1].toDouble(), top)
            val south = minOf(origins[i + 1] + tileSize.toDouble(), bottom)
            if (east - west < r * 3 || south - north < r * 3) continue
            for (d in 0 until DOTS) {
                val angle = d * (2 * Math.PI / DOTS)
                val age = (lead - d + DOTS) % DOTS
                dot((west + east) / 2 + cos(angle) * r, (north + south) / 2 + sin(angle) * r, r * 0.32 * (if (age == 0) 0.6 else 0.5), 0.95f - age * 0.1f)
            }
        }
    }
}
