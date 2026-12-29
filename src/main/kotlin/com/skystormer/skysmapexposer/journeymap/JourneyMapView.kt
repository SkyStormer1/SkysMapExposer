package com.skystormer.skysmapexposer.journeymap

import com.skystormer.skysmapexposer.overlay.Spinner
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import journeymap.api.v2.client.fullscreen.IFullscreen
import journeymap.api.v2.client.util.UIState
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor

/**
 * Where blocks are on JourneyMap's full-screen map, in the screen's own units, for what this mod draws over it: by the map's
 * live centre and zoom, as the terrain is, and moved along while it is dragged. JourneyMap's own account of both ([UIState]) lags behind.
 */
internal class JourneyMapView private constructor(private val map: IFullscreen, private val perBlock: Double) {

    private val centreX = map.getCenterBlockX(true)
    private val centreZ = map.getCenterBlockZ(true)

    fun x(block: Double): Int = (map.screen.width / 2.0 + (block - centreX) * perBlock).toInt()
    fun y(block: Double): Int = (map.screen.height / 2.0 + (block - centreZ) * perBlock).toInt()

    /** A turning ring over each BlueMap tile still on its way, as on Xaero's map ([Spinner]). */
    fun drawLoading(graphics: GuiGraphicsExtractor, dimension: String) {
        val (tiles, size) = JourneyMapTerrain.loadingOn(dimension) ?: return
        val halfWide = map.screen.width / 2.0 / perBlock
        val halfHigh = map.screen.height / 2.0 / perBlock
        Spinner.dots(tiles, size, 1 / perBlock, centreX - halfWide, centreZ - halfHigh, centreX + halfWide, centreZ + halfHigh) { x, z, half, bright ->
            val (left, top) = x(x - half) to y(z - half)
            // Never less than a pixel: the dots are about two across.
            graphics.fill(left, top, maxOf(x(x + half), left + 1), maxOf(y(z + half), top + 1), ((bright * 255).toInt() shl 24) or 0xFFFFFF)
        }
    }

    companion object {
        /** Null while the zoom is not known. */
        fun of(map: IFullscreen, state: UIState): JourneyMapView? {
            val perBlock = JourneyMapMapMenus.pixelsPerBlock(state) / Minecraft.getInstance().window.guiScale
            return if (perBlock > 0) JourneyMapView(map, perBlock) else null
        }
    }
}
