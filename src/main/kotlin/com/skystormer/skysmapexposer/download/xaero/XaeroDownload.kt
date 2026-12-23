package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.backups.xaero.XaeroBackups
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.Session
import net.minecraft.client.Minecraft
import java.util.BitSet
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.Job
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.Pending
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.Probe
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.PROBE_AHEAD
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.SINGLE_PLAYER
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.job

/**
 * Downloading BlueMap into Xaero's own map: for a rectangle picked on the world map, or for everything BlueMap has in
 * the dimension the map is showing. JourneyMap's is `JourneyMapDownload`. How the regions are written is
 * [XaeroRegionJob]'s.
 */
internal object XaeroDownload {

    /**
     * Starts a download of [area], or of everything BlueMap has when [area] is null, into the
     * dimension the world map is showing, which has to be [dimension] when given; with
     * [unexploredOnly], only into chunks you have never mapped. Returns what to tell the player.
     */
    fun start(area: BlockArea?, unexploredOnly: Boolean, dimension: String?): String {
        RegionJob.busy()?.let { return it }
        if (Minecraft.getInstance().hasSingleplayerServer()) return SINGLE_PLAYER
        val session = Session.current ?: return Ui.text("skysmapexposer.common.no_bluemap")
        val (shown, why) = XaeroWriter.shown(dimension)
        shown ?: return why!!
        val dimensionId = shown.dimensionId
        val mapId = session.server.markersFor(dimensionId)
            ?: return Ui.text("skysmapexposer.download.no_bluemap_map_set", Ui.dimensionName(dimensionId))
        // In the Nether, a map of the roof into Xaero's roof layer and one of the inside into its cave layer, never the other way.
        val (into, note) = MapLayers.downloadLayer(shown.layer, SeaFloor.hasCeiling(dimensionId)) { XaeroWriter.viewOf(mapId) }
        val layer = into ?: return note!!
        val started = Job(session, dimensionId, mapId, XaeroWriter.layerFolder(shown.base, layer), area, unexploredOnly, layer = layer, quality = Config.downloadQuality)
        // Each download backs up into a folder of its own, so it can be put back in one go.
        XaeroBackups.forget()
        job = started.also { RegionJob.last = it }
        find(started)
        Log.info(
            "Download from BlueMap map '{}' into the {} started: {}{}", mapId, started.name,
            area?.let { "blocks ${it.minX}, ${it.minZ} to ${it.maxX}, ${it.maxZ}" } ?: "everything BlueMap has",
            if (unexploredOnly) " (unexplored chunks only)" else "",
        )
        return Ui.text("skysmapexposer.download.downloading_with_note", note?.let { " ($it)" } ?: "")
    }

    // ---- the download thread ----

    private fun find(job: Job) = job.findOff("SkysMapExposer download") {
        val blueMap = job.blueMap!!
        val map = job.mapId!!
        val found = job.findOnBlueMap(blueMap, map, job.area) ?: return@findOff
        val detailed = job.detailed(blueMap, map, job.quality)
        job.total = found.regions.size
        job.checkBeforeWriting(found, job.area, listOf(job.folder), "xaero", DownloadCheck.XAERO_REGION, job.quality)?.let { why -> return@findOff job.refuse(why) }
        Log.info("Download: {} regions to look at, {} BlueMap tiles", found.regions.size, found.finest.size)
        // Only unexplored chunks: the client thread looks at each region a few ahead ([Probe]).
        val asked = ArrayDeque<Probe>()
        var nextAsked = 0
        val gapsOf = if (!job.unexploredOnly) null else { _: Int, _: Int ->
            while (nextAsked < found.regions.size && asked.size < PROBE_AHEAD) {
                val (x, z) = found.regions[nextAsked++]
                asked.addLast(Probe(x, z).also(job.probes::add))
            }
            answer(job, asked.removeFirst())
        }
        job.forEachBlueMapRegion(found, job.area, job.guide, gapsOf, detailed) { picture, detail ->
            job.hand(Pending(picture.regionX, picture.regionZ) { palette -> XaeroWriter.BlueMapPixels(picture, palette!!, detail) })
        }
    }

    /** What the client thread found of [probe]'s region; null if cancelled first. Download thread. */
    private fun answer(job: Job, probe: Probe): BitSet? = job.await(probe.answer)
}
