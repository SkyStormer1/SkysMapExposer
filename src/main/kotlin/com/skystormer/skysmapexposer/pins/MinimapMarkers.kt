package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Config
import net.minecraft.client.Minecraft
import kotlin.math.sqrt

/** Which of BlueMap's markers go on a minimap, and how big, on Xaero's and JourneyMap's alike: only near ones, smaller with distance, so a server's hundreds do not crowd it. */
object MinimapMarkers {

    /** A marker's size when you are standing on it, relative to the world map's. */
    const val NEAREST = 0.5f

    /** A marker's size at the edge of its range, relative to the world map's. */
    const val FARTHEST = 0.2f

    /** Whether [pin] is close enough to show: within [Config.minimapShrinkChunks]. */
    fun inRange(pin: Markers.Pin): Boolean = (distanceTo(pin) ?: return true) <= reach()

    /** How big [pin] is drawn, inside the minimap or pinned to its edge alike ([scaleAt]). */
    fun scaleFor(pin: Markers.Pin): Float = scaleAt(distanceTo(pin) ?: return NEAREST, reach())

    /** Largest ([NEAREST]) at no [distance], then only smaller, down to [FARTHEST] at [reach] blocks. */
    internal fun scaleAt(distance: Double, reach: Double): Float = NEAREST + (distance / reach).coerceIn(0.0, 1.0).toFloat() * (FARTHEST - NEAREST)

    private fun reach() = Config.minimapShrinkChunks * 16.0

    /**
     * How far from you, in blocks, [pin] is. Asked a dozen times per pin per frame on Xaero's (each box edge asks for the
     * size), so a plain square root rather than the slower, overflow-safe `hypot`.
     */
    private fun distanceTo(pin: Markers.Pin): Double? {
        val player = Minecraft.getInstance().player ?: return null
        val dx = pin.x - player.x
        val dz = pin.z - player.z
        return sqrt(dx * dx + dz * dz)
    }
}
