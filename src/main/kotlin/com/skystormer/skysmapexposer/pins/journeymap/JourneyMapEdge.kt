package com.skystormer.skysmapexposer.pins.journeymap

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.pins.Markers
import journeymap.api.v2.client.display.Overlay
import journeymap.api.v2.common.Context
import journeymap.client.render.map.MapRenderer
import journeymap.client.render.map.Renderer
import journeymap.client.ui.UIManager
import journeymap.client.ui.minimap.Shape
import java.awt.geom.Point2D
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Players you have locked on to, and pings, kept at the edge of JourneyMap's minimap when they are off it, as on Xaero's, so
 * you can always see which way they are. JourneyMap does so with its waypoints but not with a mod's markers, and draws nothing
 * outside its minimap; so these are placed just inside its edge, whole, as it works out where they go (`HeadPointMixin`).
 */
internal object JourneyMapEdge {

    /** The [pin] a marker is for, or its beam, and half the size of its head. */
    private class Kept(val pin: Markers.Pin, val half: Double)

    private val kept = IdentityHashMap<Overlay, Kept>()
    private var failed = false

    /** [overlay], for [pin] with a head [size] across, is one to keep at the edge; a player only while locked on to. */
    fun keep(overlay: Overlay, pin: Markers.Pin, size: Double) {
        kept[overlay] = Kept(pin, size / 2)
    }

    fun remove(overlay: Overlay) {
        kept.remove(overlay)
    }

    fun clear() = kept.clear()

    /**
     * Where to draw [overlay], which goes at pixel [at] of the map: there, or at the edge of the minimap. JourneyMap adds half a
     * block to it. Render thread.
     */
    @JvmStatic
    fun placed(overlay: Any?, renderer: Renderer, at: Point2D.Double): Point2D.Double {
        val pin = kept[overlay] ?: return at
        if (pin.pin is Markers.Player && !LockedPlayers.isLocked(pin.pin.uuid)) return at
        return try {
            val state = renderer.uiState
            if (state.ui != Context.UI.Minimap || renderer !is MapRenderer) return at
            val map = UIManager.INSTANCE.miniMap.displayVars
            val middle = renderer.getBlockPixelInGridExact(renderer.centerBlockX, renderer.centerBlockZ)
            val halfBlock = state.blockSize / 2
            val (dx, dy) = within(
                at.x + halfBlock - middle.x, at.y + halfBlock - middle.y, map.minimapWidth / 2.0, map.minimapHeight / 2.0, map.shape == Shape.Circle, pin.half,
            )
            Point2D.Double(middle.x + dx - halfBlock, middle.y + dy - halfBlock)
        } catch (e: LinkageError) {
            if (!failed) Log.warn("This JourneyMap does not say how big its minimap is; what is off it is not kept at its edge: {}", e.toString())
            failed = true
            at
        }
    }

    /**
     * ([dx], [dy]) from the middle of a map [halfWidth] and [halfHeight] to each side, or [round]; if a head [half] to each side
     * would not be wholly on it there, as far that way as it is.
     */
    internal fun within(dx: Double, dy: Double, halfWidth: Double, halfHeight: Double, round: Boolean, half: Double): Pair<Double, Double> {
        val share = if (round) {
            // A head's corners reach further out than its sides; a little of them may go under the frame.
            val reach = (halfWidth - half * ROUND_MARGIN).coerceAtLeast(0.0)
            reach / hypot(dx, dy)
        } else {
            minOf((halfWidth - half).coerceAtLeast(0.0) / abs(dx), (halfHeight - half).coerceAtLeast(0.0) / abs(dy))
        }
        return if (share < 1.0) dx * share to dy * share else dx to dy
    }

    private const val ROUND_MARGIN = 1.3
}
