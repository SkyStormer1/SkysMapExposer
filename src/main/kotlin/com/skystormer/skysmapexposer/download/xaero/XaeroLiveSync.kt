package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.backups.xaero.XaeroBackups
import com.skystormer.skysmapexposer.download.LandPatch
import com.skystormer.skysmapexposer.download.LivePatch
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.PatchTurns
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapPatchQueue
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainFormat
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import xaero.map.MapProcessor
import xaero.map.WorldMapSession
import xaero.map.region.MapBlock
import xaero.map.region.MapRegion
import java.nio.file.Path
import java.util.BitSet

/**
 * Applies [LivePatch]es into Xaero's World Map on the client thread, throttled to a small per-tick time/chunk budget so frame rate stays smooth.
 */
internal object XaeroLiveSync {

    private class Active(
        val patch: LivePatch,
        val folder: Path,
        val tileChunks: IntArray,
        val age: MapAge?,
    ) {
        /** Whether there is something to write, so the region is copied first; until its map is looked at, not known. */
        var toWrite = false

        /** Where your map had land in it then. */
        var land: BitSet? = null
        var backedUp = false
        var region: MapRegion? = null

        /** Asked of Xaero and not loaded yet, or not written into: to be let go of if it is not needed after all ([releaseUntouched]). */
        var asked: MapRegion? = null
        var tileChunkPos = 0
        var writtenAt = 0L
        val since = System.currentTimeMillis()
        var loadSince = since
        val tally = XaeroWriter.Tally()
        val synced = BitSet(LivePatch.CHUNKS_PER_REGION)
        val external = BitSet(LivePatch.CHUNKS_PER_REGION)
    }

    private class LivePixels(
        private val patch: LivePatch,
        private val delegate: XaeroWriter.Pixels,
        private val level: ClientLevel,
        private val synced: BitSet,
        private val external: BitSet,
    ) : XaeroWriter.Pixels {
        override val regionX: Int get() = patch.regionX
        override val regionZ: Int get() = patch.regionZ
        override val caveStart: Int get() = patch.drawn?.start ?: MapLayers.SURFACE
        override val caveDepth: Int get() = patch.drawn?.depth ?: 0

        /** Asked right before writing, as you may have come there since this was planned. */
        private fun leaveAlone(chunkInRegionX: Int, chunkInRegionZ: Int): Boolean =
            patch.leaveAlone(level, patch.regionX * 32 + chunkInRegionX, patch.regionZ * 32 + chunkInRegionZ)

        override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int {
            val idx = chunkInRegionZ * 32 + chunkInRegionX
            if (!patch.fillEmpty.get(idx) && !patch.replace.get(idx)) return 0
            if (leaveAlone(chunkInRegionX, chunkInRegionZ)) return 0
            // A live update is accepted only with the complete replacement in hand.
            return delegate.countInChunk(chunkInRegionX, chunkInRegionZ).takeIf { it == 256 } ?: 0
        }

        override fun block(processor: MapProcessor, px: Int, pz: Int, old: MapBlock?, tally: XaeroWriter.Tally): MapBlock? =
            delegate.block(processor, px, pz, old, tally)

        override fun mayReplace(chunkInRegionX: Int, chunkInRegionZ: Int, unexploredOnly: Boolean): Boolean {
            if (leaveAlone(chunkInRegionX, chunkInRegionZ)) return false
            return patch.replace.get(chunkInRegionZ * 32 + chunkInRegionX)
        }

        override fun onKeptExistingChunk(chunkInRegionX: Int, chunkInRegionZ: Int) {
            external.set(chunkInRegionZ * 32 + chunkInRegionX)
        }

        override fun chunkWritten(chunkX: Int, chunkZ: Int, newBiomes: Boolean) {
            val chunk = listOf(chunkX to chunkZ)
            patch.wrote(chunk, if (newBiomes) chunk else emptyList())
        }

        override fun onSyncedChunk(chunkInRegionX: Int, chunkInRegionZ: Int) {
            synced.set(chunkInRegionZ * 32 + chunkInRegionX)
        }
    }

    private val queue = WorldMapPatchQueue(MAX_QUEUE)
    private var active: Active? = null
    private val turns = PatchTurns()
    private class Saving(val save: XaeroWriter.Save, val active: Active) {
        val region: MapRegion get() = save.region
    }
    private val saving = ArrayList<Saving>()
    private var palette: XaeroPalette? = null
    private var paletteSession: Session? = null
    private var paletteDimension: String? = null

    fun queueFull(): Boolean = queue.isFull()

    /** Whether region ([x], [z]) is the one being brought up to date, or is still being saved. */
    fun isAt(x: Int, z: Int): Boolean =
        active?.patch?.let { it.regionX == x && it.regionZ == z } == true || saving.any { it.region.regionX == x && it.region.regionZ == z }

    fun enqueue(patch: WorldMapLivePatch): Boolean {
        if (Minecraft.getInstance().hasSingleplayerServer()) return false
        queue.enqueue(patch)
        return true
    }

    /** Drops what is not written yet. The server's land goes back in line, and is still noted once saved, as it goes on after a change of settings. */
    fun forget() {
        stop(putBack = active?.patch?.isCurrent == true)
        saving.removeAll { !it.active.patch.isCurrent }
        queue.clear()
        palette = null
        paletteSession = null
        paletteDimension = null
    }

    fun tick() {
        TickGuard.run("Worldmap live sync", { afterError() }) { tickInner() }
    }

    /** Whatever caused it is not tried without end. */
    private fun afterError() {
        val asked = saving.map { it.active.patch }
        saving.clear()
        (asked + listOfNotNull(active?.patch)).forEach { if (it.isCurrent) it.putBack(failed = true) }
        releaseUntouched(active.also { active = null })
        forget()
    }

    private fun tickInner() {
        val now = System.currentTimeMillis()
        saving.removeAll { pending ->
            val state = pending.save.state()
            val saved = state == XaeroWriter.SaveState.SAVED
            if (saved && pending.active.patch.isCurrent) {
                val patch = pending.active.patch
                val visits = patch.records?.visits
                val synced = pending.active.synced
                val external = pending.active.external
                val touched = (synced.clone() as BitSet).apply { or(external) }
                var i = touched.nextSetBit(0)
                while (i >= 0) {
                    val seen = visits?.lastSeenMillis(patch.dimension, patch.regionX * 32 + (i and 31), patch.regionZ * 32 + (i shr 5)) ?: 0L
                    if (seen >= pending.active.since) {
                        synced.clear(i)
                        external.clear(i)
                    }
                    i = touched.nextSetBit(i + 1)
                }
                patch.recordOutcome(synced, external)
            }
            val late = !saved && now - pending.save.asked > SAVE_WAIT
            if (late) Log.warn("Worldmap live sync: Xaero had not saved region {}_{} after {} s; continuing", pending.region.regionX, pending.region.regionZ, SAVE_WAIT / 1000)
            // Not in the file: tried again later, never noted as up to date.
            val failed = late || state == XaeroWriter.SaveState.FAILED
            if (failed && pending.active.patch.isCurrent) pending.active.patch.putBack(failed = true)
            saved || failed
        }

        val minecraft = Minecraft.getInstance()
        val owner = LiveCopies.owner()
        if (RegionJob.running != null || Backups.busyReason() != null || minecraft.hasSingleplayerServer() || owner == null) {
            stop(putBack = true, failed = false)
            return
        }
        active?.patch?.let { if (!it.isCurrent || !it.switchedOn) stop(putBack = it.isCurrent) }

        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return
        val dimension = processor.mapWorld?.currentDimension ?: return
        val currentDimId = dimension.dimId?.identifier()?.toString() ?: return
        // None chosen yet.
        if (dimension.currentMultiworld == null) return

        if (active == null && saving.size < MAX_SAVING) {
            val next = turns.next { if (Config.worldMapLiveSync) queue.poll() else null }
            if (next != null) {
                if (!next.isCurrent) return
                // Another dimension's map is on screen, or this region is still being saved.
                if (next.dimension != currentDimId || saving.any { it.region.regionX == next.regionX && it.region.regionZ == next.regionZ }) {
                    next.putBack(failed = false)
                    return
                }
                val tileChunks = next.targetTileChunks()
                if (tileChunks.isEmpty()) return
                val folder = XaeroWriter.folderNow(dimension, next.layer) ?: return next.putBack(failed = false)
                // Xaero turned to another of the server's worlds since.
                if (next.drawn?.let { !XaeroWriter.sameFolder(it.folder, folder) } == true) return next.putBack(failed = false)
                next.map = folder
                active = Active(next, folder, tileChunks, XaeroBackups.age(next.dimension, folder))
            }
        }

        val current = active ?: return
        val level = minecraft.level ?: return
        // Others can go on meanwhile.
        if (current.patch.dimension != currentDimId || level.dimension().identifier().toString() != current.patch.dimension) {
            return stop(putBack = true, failed = false)
        }
        // Xaero turned to another of the server's worlds since it was picked: its regions are that one's now, and the copy
        // is of the other. Looked at each time, as JourneyMap's live sync does.
        if (!XaeroWriter.isShowing(processor, current.patch.dimension, current.patch.layer, current.folder)) return stop(putBack = true, failed = false)

        val deadline = System.nanoTime() + WRITE_BUDGET
        val land = pixelsOf(current.patch, level, deadline) ?: return

        if (current.region == null && current.patch.replace.isEmpty) {
            val existing = processor.getLeafMapRegion(current.patch.layer, current.patch.regionX, current.patch.regionZ, false)
            if (existing != null && existing.isLoaded && allFillEmptyAlreadyMapped(processor, current)) {
                return nothingToFill(current)
            }
        }

        // Your map of this region is copied before anything is written over it.
        if (current.toWrite && !current.backedUp) {
            val origin = Backups.Origin(current.patch.dimension, current.patch.layer, current.folder, Backups.server())
            val kept = XaeroBackups.keepLive(
                origin, current.patch.regionX, current.patch.regionZ, LiveCopies.of(owner), current.patch.records,
                Backups.isSure(current.patch.dimension, current.patch.layer), current.patch.touched(withEmpty = current.age != null), current.land,
            )
            when (kept) {
                XaeroBackups.Kept.Yes, XaeroBackups.Kept.Noted -> current.backedUp = true
                is XaeroBackups.Kept.Without -> {
                    current.patch.leaveOut(kept.chunks)
                    current.backedUp = true
                }
                XaeroBackups.Kept.Wait -> return
                is XaeroBackups.Kept.No -> {
                    Log.warn("Worldmap live sync: left region {}_{} as it was, since it could not be copied first: {}", current.patch.regionX, current.patch.regionZ, kept.why)
                    stop(putBack = true, failed = true)
                    return
                }
            }
            // Loading the region is timed from here, not from the start of the copy.
            current.loadSince = now
        }

        val region = current.region ?: XaeroWriter.loaded(processor, current.folder, current.patch.regionX, current.patch.regionZ, current.patch.layer)
        if (region == null) {
            current.asked = processor.getLeafMapRegion(current.patch.layer, current.patch.regionX, current.patch.regionZ, false)
            if (now - current.loadSince > LOAD_WAIT) {
                Log.warn("Worldmap live sync: Xaero did not load region {}_{} within {} s", current.patch.regionX, current.patch.regionZ, LOAD_WAIT / 1000)
                stop(putBack = true, failed = true)
            }
            return
        }
        if (!current.toWrite) {
            // Loaded to see whether anything is to be written: a region with nothing to fill is never copied.
            Session.current?.let { XaeroWriter.rememberGaps(it, current.patch.dimension, current.patch.layer, region) }
            current.land = XaeroWriter.landIn(region)
            XaeroWriter.release(region)
            if (current.patch.replace.isEmpty && allFillEmptyAlreadyMapped(processor, current)) nothingToFill(current) else current.toWrite = true
            return
        }
        current.region = region

        val pixels = LivePixels(
            current.patch,
            land,
            level,
            current.synced,
            current.external,
        )

        var doneInTick = 0
        while (current.tileChunkPos < current.tileChunks.size && doneInTick < TILE_CHUNKS_PER_TICK && System.nanoTime() <= deadline) {
            val tc = current.tileChunks[current.tileChunkPos]
            val next = XaeroWriter.write(processor, region, pixels, tc, tc + 1, current.tally, unexploredOnly = false, age = current.age)
            if (next < 0) {
                current.region = null
                current.tileChunkPos = 0
                return
            }
            if (next == tc) return
            current.tileChunkPos++
            doneInTick++
        }

        if (current.tileChunkPos >= current.tileChunks.size) {
            if (current.tally.newChunks + current.tally.replacedChunks > 0) {
                if (current.writtenAt == 0L) current.writtenAt = now
                // Let Xaero upload only the modified tile chunks and mark the region's cache prepared
                // before triggering save, so MapSaveLoad never calls requestRefresh on all 64 chunks.
                if (!XaeroWriter.liveCacheReady(region) && now - current.writtenAt < CACHE_PREPARE_WAIT) return
                Session.current?.let { XaeroWriter.rememberGaps(it, current.patch.dimension, current.patch.layer, region) }
                save(current, region)
            } else if (XaeroWriter.saveFailed(region)) {
                // Written the time before, but Xaero could not save it.
                save(current, region)
            } else {
                XaeroWriter.release(region)
                current.patch.recordOutcome(current.synced, current.external)
            }
            active = null
        }
    }

    /** Has Xaero save [region], written for [current], and looks after that until it has ([saving]). */
    private fun save(current: Active, region: MapRegion) {
        val save = XaeroWriter.Save(region, current.folder)
        XaeroWriter.finishLive(region)
        saving.add(Saving(save, current))
    }

    /** What to write for [patch], as Xaero's blocks. Null until the colours it needs have been worked out. */
    private fun pixelsOf(patch: LivePatch, level: ClientLevel, deadline: Long): XaeroWriter.Pixels? {
        if (patch is LandPatch) return XaeroTerrainFormat.SharedRegion(patch.land)
        if (patch !is WorldMapLivePatch) return null
        val colours = palette?.takeIf { paletteSession === patch.session && paletteDimension == patch.dimension }
            ?: XaeroPalette(level, patch.dimension).also {
                palette = it
                paletteSession = patch.session
                paletteDimension = patch.dimension
            }
        return if (colours.prepare(deadline)) XaeroWriter.BlueMapPixels(patch.picture, colours) else null
    }

    /** Stops with the patch being written. With [putBack] it goes back in line ([LivePatch.putBack]), else it is dropped. */
    private fun stop(putBack: Boolean, failed: Boolean = false) {
        val current = active ?: return
        active = null
        releaseUntouched(current)
        if (putBack) current.patch.putBack(failed)
    }

    /** Your map has all of what [current] was to fill: noted so, and Xaero need not keep the region for it. */
    private fun nothingToFill(current: Active) {
        current.external.or(current.patch.fillEmpty)
        current.patch.recordOutcome(current.synced, current.external)
        releaseUntouched(current)
        active = null
    }

    private fun allFillEmptyAlreadyMapped(processor: MapProcessor, current: Active): Boolean {
        val patch = current.patch
        val baseCx = patch.regionX * 32
        val baseCz = patch.regionZ * 32
        var idx = patch.fillEmpty.nextSetBit(0)
        while (idx >= 0) {
            val cx = baseCx + (idx and 31)
            val cz = baseCz + (idx shr 5)
            // Ground from before your "Cover map before" date is written over as if it were empty.
            if (XaeroTerrainPlan.xaeroHasNothing(processor, cx, cz, patch.layer) != false || current.age?.isOld(cx, cz) == true) return false
            idx = patch.fillEmpty.nextSetBit(idx + 1)
        }
        return true
    }

    /** Lets go of [current]'s region, also of one Xaero is still loading: it would keep that in full, and save it again for nothing. Not of one written into. */
    private fun releaseUntouched(current: Active?) {
        current ?: return
        val region = current.region ?: current.asked ?: return
        if (current.tally.newChunks + current.tally.replacedChunks == 0) {
            XaeroWriter.release(region)
        } else if (current.writtenAt != 0L) {
            XaeroWriter.finishLive(region)
        }
    }

    private const val MAX_QUEUE = 8
    private const val MAX_SAVING = 2
    private const val TILE_CHUNKS_PER_TICK = 4
    private const val WRITE_BUDGET = 2_000_000L
    private const val CACHE_PREPARE_WAIT = 1_500L
    private const val LOAD_WAIT = 30_000L
    private const val SAVE_WAIT = 120_000L
}
