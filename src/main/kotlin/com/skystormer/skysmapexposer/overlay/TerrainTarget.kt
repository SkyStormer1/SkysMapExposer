package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.download.MapLayers

/**
 * What BlueMap's terrain is drawn from on a map showing [dimensionId], the same on Xaero's maps and
 * JourneyMap's: the server's [session], its BlueMap map [mapId] and that map's [layout], and the
 * [layer] of the map it goes over ([MapLayers.blueMapLayer]).
 */
open class TerrainTarget(val session: Session, val dimensionId: String, val mapId: String, val layout: BlueMap.MapLayout, val layer: Int) {

    /** Whether BlueMap's sea floor ([SeaFloor]) is wanted: switched on, and not under a roof, where there is no sea to see the floor of. */
    val wantsSeaFloor: Boolean get() = Config.seaFloorHires && !SeaFloor.hasCeiling(dimensionId)

    companion object {
        /** Why nothing is drawn on any map just now: switched off, or no BlueMap here; null if something may be. */
        fun offReason(session: Session?): String? = when {
            !Config.enabled -> Ui.text("skysmapexposer.overlay.switched_off")
            session == null -> Ui.text("skysmapexposer.overlay.no_bluemap")
            else -> null
        }

        /**
         * The target for a map showing [dimensionId] at [shownLayer] ([MapLayers.SURFACE] or a cave
         * layer), or null after handing [notDrawing] the reason, worded the same for both maps.
         */
        fun of(session: Session?, dimensionId: String?, shownLayer: Int, notDrawing: (String) -> Unit): TerrainTarget? {
            fun no(reason: String): TerrainTarget? = null.also { notDrawing(reason) }
            offReason(session)?.let { return no(it) }
            // offReason has already answered for a missing session; this only tells the compiler so.
            checkNotNull(session)
            if (dimensionId == null) return no(Ui.text("skysmapexposer.overlay.no_dimension"))
            val mapId = session.server.mapFor(dimensionId) ?: return no(Ui.text("skysmapexposer.overlay.not_used_for", dimensionId))
            // In the Nether, BlueMap's map of the roof goes over the surface, and a map of the inside over the cave map.
            val ceiling = SeaFloor.hasCeiling(dimensionId)
            val view = if (ceiling) session.view(mapId) else null
            val layer = MapLayers.blueMapLayer(shownLayer, { ceiling }) { view }
                ?: return no(MapLayers.notShownReason(mapId, ceiling, view))
            val layout = session.layout(mapId) ?: return no(Ui.text("skysmapexposer.overlay.waiting_for_settings", mapId))
            return TerrainTarget(session, dimensionId, mapId, layout, layer)
        }
    }
}
