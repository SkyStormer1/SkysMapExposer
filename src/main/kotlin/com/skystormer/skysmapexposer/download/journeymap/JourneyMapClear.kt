package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.CHUNKS
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.download.ChunkCount
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.Edit
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.Job
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.begin
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.queue

/**
 * Taking parts of JourneyMap's map off it: chunks from before the season began, or wholly past the world border, asked
 * as on Xaero's by [ClearRules]. Xaero's is `XaeroClear`.
 */
internal object JourneyMapClear {

    // ---- clear ----

    /**
     * [asked]'s map, else the one JourneyMap shows, and of that the [layer] asked for, else the one on screen, as Xaero's
     * is; or why it can't be cleared.
     */
    fun target(asked: String?, layer: Int?): Pair<ClearRules.Target?, String?> {
        val dimension = asked ?: JourneyMapAdapter.shownDimension() ?: return null to Ui.text("skysmapexposer.common.not_in_world")
        val shown = layer?.takeIf(MapLayers::validLayer) ?: JourneyMapAdapter.lastLayer(dimension)
        val folder = JourneyMapFiles.layerFolder(dimension, shown) ?: return null to Ui.text("skysmapexposer.edit.journeymap_has_no_map")
        return ClearRules.Target(dimension, shown, { JourneyMapFiles.regions(dimension, folder, shown) }, folder) { JourneyMapFiles.age(dimension, folder) } to null
    }

    /** Starts clearing [rule]'s chunks off [regions]; null once started, else why not. */
    fun start(target: ClearRules.Target, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>): String? {
        if (target.folder != null && !JourneyMapFiles.isShown(target.dimensionId, target.layer, target.folder)) {
            return Ui.text("skysmapexposer.backup.other_world")
        }
        val (job, cannot) = begin(RegionJob.Kind.clearing(rule), null, target.dimensionId, keepInCache = true, target.layer)
        job ?: return cannot
        job.findOff("SkysMapExposer JourneyMap clear") { findClear(job, rule, regions) }
        return null
    }

    private fun findClear(job: Job, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>) {
        job.checkCopies(regions, job.folder)?.let { why -> return job.refuse(why) }
        job.total = regions.size
        job.finding = false
        for ((rx, rz) in job.nearestFirst(regions)) {
            if (job.cancelled) break
            // Which chunks go is worked out on the game thread (chunk dates are kept there); the
            // pixels are cleared on the writer thread.
            val clears = java.util.BitSet(CHUNKS * CHUNKS)
            val prepare = {
                for (chunkZ in 0 until CHUNKS) for (chunkX in 0 until CHUNKS) {
                    if (rule.clears(rx * CHUNKS + chunkX, rz * CHUNKS + chunkZ)) clears.set(chunkZ * CHUNKS + chunkX)
                }
            }
            // What downloads and shared files filled in of them on JourneyMap's other maps goes too ([JourneyMapOtherMaps]).
            val takeOut: ((IntArray) -> Unit)? = job.cache?.let { cache -> { _ -> cache.clear(rx, rz, clears) } }
            val handed = queue(job, Edit(rx, rz, takeOut, prepare = prepare, wrote = { job.regionDone(rx, rz) }) { pixels, _ ->
                var cleared = 0
                for (chunkZ in 0 until CHUNKS) for (chunkX in 0 until CHUNKS) {
                    if (!clears.get(chunkZ * CHUNKS + chunkX)) continue
                    var any = false
                    for (z in chunkZ * 16 until chunkZ * 16 + 16) for (x in chunkX * 16 until chunkX * 16 + 16) {
                        val i = z * JourneyMapFiles.REGION + x
                        if (pixels[i] != 0) { pixels[i] = 0; any = true }
                    }
                    if (any) cleared++
                }
                ChunkCount(cleared = cleared)
            })
            if (!handed) break
        }
    }
}
