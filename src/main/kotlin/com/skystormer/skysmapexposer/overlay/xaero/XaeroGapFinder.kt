package com.skystormer.skysmapexposer.overlay.xaero

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.download.xaero.XaeroLiveSync
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainSave
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import xaero.map.MapProcessor
import xaero.map.WorldMapSession
import kotlin.math.floor

/**
 * Finds the empty chunks of the regions on the world map that Xaero has a file for, so they show
 * BlueMap at every zoom. Zoomed out Xaero opens no region, only a small picture of each, and cannot
 * say which chunks it has nothing for; so while the map is open each region in view not looked at
 * before ([com.skystormer.skysmapexposer.overlay.XaeroGapChecks]) is opened once, one at a time and
 * nearest to the middle of the view first, its empty chunks noted, and let go again. Only reads your
 * map. Steps aside for anything that writes it or reads it to a file, and while memory is low.
 */
internal object XaeroGapFinder {

    /** What the map shows: asked for again and again while it is open, and dropped soon after it closes. */
    private class View(val target: XaeroTerrainPlan.Target, val xs: IntRange, val zs: IntRange, val centreX: Double, val centreZ: Double, val at: Long)

    private class Opening(val target: XaeroTerrainPlan.Target, val record: String, val x: Int, val z: Int, val minute: Int, val since: Long)

    private var view: View? = null
    private var opening: Opening? = null
    private var found = 0

    /** Called while the world map is drawn, about once a second, with the blocks on screen. */
    fun look(target: XaeroTerrainPlan.Target, minX: Double, maxX: Double, minZ: Double, maxZ: Double) {
        view = View(
            target, floor(minX / 512).toInt()..floor(maxX / 512).toInt(), floor(minZ / 512).toInt()..floor(maxZ / 512).toInt(),
            (minX + maxX) / 2, (minZ + maxZ) / 2, System.currentTimeMillis(),
        )
    }

    fun forget() {
        view = null
        opening = null
        found = 0
    }

    fun tick() = TickGuard.run("Looking for gaps in your map", { forget() }) { tickInner() }

    private fun tickInner() {
        val now = System.currentTimeMillis()
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor
        val session = Session.current
        val wanted = view?.takeIf { now - it.at <= VIEW_LASTS && it.target.session === session }
        if (processor == null || session == null) return forget()
        val current = opening
        // Whoever else uses a region now also lets go of it: this must not, under their hands.
        if (RegionJob.running != null || Backups.busyReason() != null || XaeroTerrainSave.readingMap ||
            current != null && XaeroLiveSync.isAt(current.x, current.z)
        ) {
            opening = null
            return
        }
        if (current != null) {
            read(processor, session, current, wanted != null, now)
            return
        }
        if (wanted == null || Config.preferBlueMapTerrain || MemoryGuard.game.low || !shows(processor, wanted.target)) return
        val ages = session.regionAges
        val folder = wanted.target.regionFolder
        if (!ages.isKnown(folder)) return
        val record = session.gapRecord(wanted.target.dimensionId, wanted.target.layer)
        val next = session.gapChecks.nearest(record, wanted.xs, wanted.zs, wanted.centreX, wanted.centreZ) { x, z ->
            if (XaeroLiveSync.isAt(x, z)) 0 else ages.minuteOf(folder, x, z)
        }
        if (next == null) {
            if (found > 0) {
                Log.info("Looked at {} regions of your map for chunks with nothing in them", found)
                session.gapChecks.save()
                session.gaps.save()
            }
            found = 0
            // Nothing left in this view: not searched again until the map is next drawn.
            view = null
            return
        }
        val (x, z) = next
        Opening(wanted.target, record, x, z, ages.minuteOf(folder, x, z), now).also {
            opening = it
            read(processor, session, it, true, now)
        }
    }

    private fun read(processor: MapProcessor, session: Session, current: Opening, mapOpen: Boolean, now: Long) {
        val target = current.target
        if (target.session !== session || !shows(processor, target)) {
            opening = null
            return
        }
        val region = XaeroWriter.loaded(processor, target.regionFolder, current.x, current.z, target.layer)
        if (region != null) {
            XaeroWriter.rememberGaps(session, target.dimensionId, target.layer, region)
            XaeroWriter.release(region)
            session.gapChecks.done(current.record, current.x, current.z, current.minute)
            found++
            opening = null
        } else if (!mapOpen || now - current.since > LOAD_WAIT) {
            processor.getLeafMapRegion(target.layer, current.x, current.z, false)?.let(XaeroWriter::release)
            if (mapOpen) session.gapChecks.giveUp(current.record, current.x, current.z, current.minute)
            opening = null
        }
    }

    /** Whether Xaero still shows the map [target] is of. */
    private fun shows(processor: MapProcessor, target: XaeroTerrainPlan.Target): Boolean {
        val shown = XaeroTerrainPlan.target(processor) ?: return false
        return shown.dimensionId == target.dimensionId && shown.layer == target.layer && shown.regionFolder == target.regionFolder
    }

    private const val VIEW_LASTS = 3_000L
    private const val LOAD_WAIT = 15_000L
}
