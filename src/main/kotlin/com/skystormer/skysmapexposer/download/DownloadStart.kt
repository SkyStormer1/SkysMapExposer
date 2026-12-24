package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import java.util.BitSet

/** What starting a download of BlueMap has in common, whichever map it goes into (`XaeroDownload`, `JourneyMapDownload`). */
internal object DownloadStart {

    /** BlueMap's map of [dimensionId]; or why there is nothing to download, to tell you. */
    fun mapOf(session: Session, dimensionId: String): Pair<String?, String?> =
        session.server.markersFor(dimensionId)?.let { it to null }
            ?: (null to Ui.text("skysmapexposer.download.no_bluemap_map_set", Ui.dimensionName(dimensionId)))

    /** A download of [mapId] has begun, [into] (for the log): what to tell you, [note] besides if there is one. */
    fun begun(mapId: String, into: String, area: BlockArea?, unexploredOnly: Boolean, note: String? = null): String {
        Log.info(
            "Download from BlueMap map '{}' into {} started: {}{}", mapId, into,
            area?.let { "blocks ${it.minX}, ${it.minZ} to ${it.maxX}, ${it.maxZ}" } ?: "everything BlueMap has",
            if (unexploredOnly) " (unexplored chunks only)" else "",
        )
        return Ui.text("skysmapexposer.download.downloading_with_note", note?.let { " ($it)" } ?: "")
    }

    /**
     * For "only unexplored chunks": the chunks (`z * 32 + x`) of region ([regionX], [regionZ]) to fill, which are those
     * your map has nothing of ([isEmpty]) or only from before the season ([isOld]). Only those wholly in [area].
     */
    inline fun gapsIn(
        regionX: Int, regionZ: Int, area: BlockArea?, isOld: (index: Int, chunkX: Int, chunkZ: Int) -> Boolean, isEmpty: (index: Int) -> Boolean,
    ): BitSet {
        val gaps = BitSet(REGION_CHUNKS)
        for (i in 0 until REGION_CHUNKS) {
            val cx = InRegion.x(regionX, i)
            val cz = InRegion.z(regionZ, i)
            if (area != null && !(area.contains(cx * 16, cz * 16) && area.contains(cx * 16 + 15, cz * 16 + 15))) continue
            if (isOld(i, cx, cz) || isEmpty(i)) gaps.set(i)
        }
        return gaps
    }

    const val REGION_CHUNKS = 32 * 32
}
