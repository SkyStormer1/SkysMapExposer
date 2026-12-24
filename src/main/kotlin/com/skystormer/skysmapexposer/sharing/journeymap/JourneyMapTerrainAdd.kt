package com.skystormer.skysmapexposer.sharing.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.CHUNKS
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapOtherMaps
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.keptIn
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.chunksOf
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapShared
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.download.UnreadableRegion
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import java.nio.file.Path
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.Edit
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.Job
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.begin
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.queue
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.oldChunks
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.cacheWhereTaken
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.merge
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLights

/** Adding a shared map file to JourneyMap's map, coloured as JourneyMap colours its own ([JourneyMapShared]). Xaero's is `XaeroTerrainAdd`. */
internal object JourneyMapTerrainAdd {

    // ---- a shared map file ----

    /**
     * Adds shared map file [file] to JourneyMap's day map of its dimension; with [unexploredOnly],
     * only where JourneyMap has nothing. What to tell you.
     */
    fun add(file: SharedTerrain.Opened, unexploredOnly: Boolean): String {
        val name = Ui.dimensionName(file.dimensionId) ?: file.dimensionId
        // JourneyMap's day map is the surface; Xaero's cave layers have no place in it.
        if (file.layer != MapLayers.SURFACE) {
            return Ui.text("skysmapexposer.edit.this_map_journeymaps_day", SharedTerrain.layerName(file.layer), name)
        }
        val (job, cannot) = begin(RegionJob.Kind.adding(file.from), null, file.dimensionId, keepInCache = true)
        job ?: return cannot!!
        val biomes = JourneyMapImportedBiomes.folder(file.dimensionId)
        val age = if (unexploredOnly) JourneyMapFiles.dayFolder(file.dimensionId)?.let { JourneyMapFiles.age(file.dimensionId, it) } else null
        // Where the night map looks for lamps, with a BlueMap here or not.
        val server = Session.folderHere()
        job.findOff("SkysMapExposer JourneyMap shared map") { find(job, file, unexploredOnly, biomes, age, server) }
        Log.info("Adding {} ({} regions of the {}) to JourneyMap's map{}", file.path.fileName, file.entries.size, file.dimensionId, if (unexploredOnly) " (unexplored only)" else "")
        return Ui.text("skysmapexposer.download.adding_players_map", file.from)
    }

    private fun find(job: Job, file: SharedTerrain.Opened, unexploredOnly: Boolean, biomes: Path?, age: MapAge?, server: Path?) {
        val session = Session.current
        val entries = file.entries.associateBy { it.regionX to it.regionZ }
        job.checkCopies(entries.keys, job.folder, job.friendsLine(entries.keys, job.folder, unexploredOnly))?.let { why -> return job.refuse(why) }
        job.total = entries.size
        job.finding = false
        for ((rx, rz) in job.nearestFirst(entries.keys)) {
            if (job.cancelled) break
            val (region, picture) = try {
                val region = SharedTerrain.region(file, entries.getValue(rx to rz))
                // Its biomes too, which JourneyMap's pictures have no room for ([JourneyMapImportedBiomes]).
                biomes?.let { folder ->
                    try {
                        JourneyMapImportedBiomes.add(folder, rx, rz, region)
                    } catch (e: Exception) {
                        Log.warn("Could not keep the biomes of region {}, {} of {}: {}", rx, rz, file.path.fileName, e.toString())
                    }
                }
                region to JourneyMapShared.picture(region)
            } catch (e: UnreadableRegion) {
                job.done.incrementAndGet()
                job.skipped.add(rx, rz, SkippedRegions.UNREADABLE)
                continue
            }
            val old = oldChunks(job, age, rx, rz)
            // A friend's map is not in the Natural look: the lamps of a download there go ([JourneyMapLights]).
            val unlit = HashMap<Int, Boolean>()
            // The chunks written, and those your map had nothing of (or only from before the
            // season), whose biomes are now the file's, unconfirmed until you load them.
            val written = ArrayList<Pair<Int, Int>>()
            val unconfirmed = ArrayList<Pair<Int, Int>>()
            // Noted once the region is written, so one that could not be copied first is not taken for the friend's.
            val noteWritten: () -> Unit = {
                session?.let { DownloadedGuesses.note(it, file.dimensionId, unconfirmed) }
                job.records?.let { DownloadedGround.noteFriends(it, file.dimensionId, rx, rz, written, region.explored, job.folder) }
                server?.let {
                    JourneyMapLights.note(JourneyMapLights.folder(it, file.dimensionId), rx, rz, unlit, null, keptIn(job, rx, rz)) { x, z -> JourneyMapOtherMaps.changed(file.dimensionId, x, z) }
                }
            }
            if (!queue(job, Edit(rx, rz, cacheWhereTaken(job, region, picture), wrote = noteWritten) { pixels, _ ->
                    unlit.clear()
                    if (!unexploredOnly) chunksOf(picture).forEach { unlit[it] = false }
                    written.clear()
                    unconfirmed.clear()
                    merge(pixels, picture, unexploredOnly, old) { chunk, fresh ->
                        unlit[chunk] = true
                        val at = rx * CHUNKS + chunk % CHUNKS to rz * CHUNKS + chunk / CHUNKS
                        written += at
                        if (fresh) unconfirmed += at
                    }
                })
            ) {
                break
            }
        }
    }
}
