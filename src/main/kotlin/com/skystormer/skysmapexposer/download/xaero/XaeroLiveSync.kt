package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.xaero.MapBackup
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapPatchQueue
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.overlay.xaero.Backfill
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import xaero.map.MapProcessor
import xaero.map.WorldMapSession
import xaero.map.region.MapBlock
import xaero.map.region.MapRegion
import java.nio.file.Path
import java.util.BitSet

/**
 * Applies [WorldMapLivePatch]es from BlueMap live sync into Xaero's World Map on the client
 * thread, throttled to a small per-tick time/chunk budget so frame rate stays smooth.
 */
internal object XaeroLiveSync {

    private class Active(
        val patch: WorldMapLivePatch,
        val folder: Path,
        val tileChunks: IntArray,
        val age: MapAge?,
    ) {
        /** Whether there is something to write, so the region is copied first; until its map is looked at, not known. */
        var toWrite = false
        var backedUp = false
        var region: MapRegion? = null
        var tileChunkPos = 0
        var writtenAt = 0L
        val since = System.currentTimeMillis()
        var loadSince = since
        val tally = XaeroWriter.Tally()
        val synced = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
        val external = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
    }

    private class LivePixels(
        private val patch: WorldMapLivePatch,
        private val delegate: XaeroWriter.BlueMapPixels,
        private val level: ClientLevel,
        private val synced: BitSet,
        private val external: BitSet,
    ) : XaeroWriter.Pixels {
        override val regionX: Int get() = patch.regionX
        override val regionZ: Int get() = patch.regionZ

        /** Re-validates loaded state and recent visit grace immediately before writing (`review-1.11.md` P1 #1). */
        private fun freshOrLoaded(chunkInRegionX: Int, chunkInRegionZ: Int): Boolean {
            val cx = patch.regionX * 32 + chunkInRegionX
            val cz = patch.regionZ * 32 + chunkInRegionZ
            if (level.chunkSource.hasChunk(cx, cz)) return true
            val seen = patch.session?.visits?.lastSeenMillis(patch.dimension, cx, cz) ?: 0L
            return seen > 0L && System.currentTimeMillis() - seen <= VoxySyncPolicy.SELF_VOXEL_GRACE_MS
        }

        override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int {
            val idx = chunkInRegionZ * 32 + chunkInRegionX
            if (!patch.fillEmpty.get(idx) && !patch.replace.get(idx)) return 0
            if (freshOrLoaded(chunkInRegionX, chunkInRegionZ)) return 0
            // A live update is accepted only with the complete replacement in hand.
            return delegate.countInChunk(chunkInRegionX, chunkInRegionZ).takeIf { it == 256 } ?: 0
        }

        override fun block(processor: MapProcessor, px: Int, pz: Int, old: MapBlock?, tally: XaeroWriter.Tally): MapBlock? =
            delegate.block(processor, px, pz, old, tally)

        override fun mayReplace(chunkInRegionX: Int, chunkInRegionZ: Int, unexploredOnly: Boolean): Boolean {
            if (freshOrLoaded(chunkInRegionX, chunkInRegionZ)) return false
            return patch.replace.get(chunkInRegionZ * 32 + chunkInRegionX)
        }

        override fun onKeptExistingChunk(chunkInRegionX: Int, chunkInRegionZ: Int) {
            external.set(chunkInRegionZ * 32 + chunkInRegionX)
        }

        /** A guessed biome written here is noted, as a download's is, so the map says "(guessed)". */
        override fun chunkWritten(chunkX: Int, chunkZ: Int, newBiomes: Boolean) {
            patch.session?.let { DownloadedGround.note(it, patch.dimension, listOf(chunkX to chunkZ)) }
            if (newBiomes) patch.session?.let { DownloadedGuesses.note(it, patch.dimension, listOf(chunkX to chunkZ)) }
        }

        override fun onSyncedChunk(chunkInRegionX: Int, chunkInRegionZ: Int) {
            synced.set(chunkInRegionZ * 32 + chunkInRegionX)
        }
    }

    private val queue = WorldMapPatchQueue(MAX_QUEUE)
    private var active: Active? = null
    private class Saving(
        val region: MapRegion,
        val session: Session?,
        val dimension: String,
        val regionX: Int,
        val regionZ: Int,
        val hashes: IntArray,
        val activeSince: Long,
        val synced: BitSet,
        val external: BitSet,
        val since: Long,
    )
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

    fun forget() {
        releaseUntouched(active)
        active = null
        saving.clear()
        queue.clear()
        palette = null
        paletteSession = null
        paletteDimension = null
    }

    fun tick() {
        TickGuard.run("Worldmap live sync", { forget() }) { tickInner() }
    }

    private fun tickInner() {
        val now = System.currentTimeMillis()
        saving.removeAll { pending ->
            val saved = XaeroWriter.saved(pending.region)
            if (saved && pending.session === Session.current) {
                val visits = pending.session?.visits
                val synced = pending.synced
                val external = pending.external
                val touched = (synced.clone() as BitSet).apply { or(external) }
                var i = touched.nextSetBit(0)
                while (i >= 0) {
                    val seen = visits?.lastSeenMillis(pending.dimension, pending.regionX * 32 + (i and 31), pending.regionZ * 32 + (i shr 5)) ?: 0L
                    if (seen >= pending.activeSince) {
                        synced.clear(i)
                        external.clear(i)
                    }
                    i = touched.nextSetBit(i + 1)
                }
                WorldMapLivePatch.recordOutcome(pending.session, pending.dimension, pending.regionX, pending.regionZ, pending.hashes, synced, external)
            }
            if (!saved && now - pending.since > SAVE_WAIT) {
                Log.warn("Worldmap live sync: Xaero had not saved region {}_{} after {} s; continuing", pending.region.regionX, pending.region.regionZ, SAVE_WAIT / 1000)
            }
            saved || now - pending.since > SAVE_WAIT
        }

        val minecraft = Minecraft.getInstance()
        val session = Session.current
        if (!Config.worldMapLiveSync || RegionJob.running != null || Backups.busyReason() != null || minecraft.hasSingleplayerServer() || session == null) {
            releaseUntouched(active)
            active = null
            return
        }

        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return
        val dimension = processor.mapWorld?.currentDimension ?: return
        val currentDimId = dimension.dimId?.identifier()?.toString() ?: return
        val multiworld = dimension.currentMultiworld ?: return
        val base = dimension.mainFolderPath?.resolve(multiworld) ?: return

        if (active == null && saving.size < MAX_SAVING) {
            val next = queue.poll()
            if (next != null) {
                if (next.session !== session) return
                if (next.dimension != currentDimId) {
                    queue.enqueue(next)
                    return
                }
                val tileChunks = next.targetTileChunks()
                if (tileChunks.isEmpty()) return
                val folder = XaeroWriter.layerFolder(base, MapLayers.SURFACE)
                active = Active(next, folder, tileChunks, MapBackup.age(next.dimension, folder))
            }
        }

        val current = active ?: return
        if (current.patch.session !== session) {
            releaseUntouched(current)
            active = null
            return
        }
        if (current.patch.dimension != currentDimId) return

        val level = minecraft.level ?: return
        if (level.dimension().identifier().toString() != current.patch.dimension) return

        val activePalette = palette?.takeIf { paletteSession === session && paletteDimension == current.patch.dimension }
            ?: XaeroPalette(level, current.patch.dimension).also {
                palette = it
                paletteSession = session
                paletteDimension = current.patch.dimension
            }
        val deadline = System.nanoTime() + WRITE_BUDGET
        if (!activePalette.prepare(deadline)) return

        if (current.region == null && current.patch.replace.isEmpty) {
            val existing = processor.getLeafMapRegion(MapLayers.SURFACE, current.patch.regionX, current.patch.regionZ, false)
            if (existing != null && existing.isLoaded && allFillEmptyAlreadyMapped(processor, current)) {
                current.external.or(current.patch.fillEmpty)
                current.patch.recordOutcome(current.synced, current.external)
                active = null
                return
            }
        }

        // Your map of this region is copied before anything is written over it.
        if (current.toWrite && !current.backedUp) {
            val origin = Backups.Origin(current.patch.dimension, MapLayers.SURFACE, current.folder, Backups.server())
            val label = Backups.label(current.patch.dimension, MapLayers.SURFACE)
            when (val kept = MapBackup.keep(origin, label, current.patch.regionX, current.patch.regionZ, live = session)) {
                MapBackup.Kept.Yes -> current.backedUp = true
                MapBackup.Kept.Wait -> return
                is MapBackup.Kept.No -> {
                    Log.warn("Worldmap live sync: left region {}_{} as it was, since it could not be copied first: {}", current.patch.regionX, current.patch.regionZ, kept.why)
                    active = null
                    return
                }
            }
            // Loading the region is timed from here, not from the start of the copy.
            current.loadSince = now
        }

        val region = current.region ?: XaeroWriter.loaded(processor, current.folder, current.patch.regionX, current.patch.regionZ, MapLayers.SURFACE)
        if (region == null) {
            if (now - current.loadSince > LOAD_WAIT) {
                processor.getLeafMapRegion(MapLayers.SURFACE, current.patch.regionX, current.patch.regionZ, false)?.let(XaeroWriter::release)
                Log.warn("Worldmap live sync: Xaero did not load region {}_{} within {} s; skipped", current.patch.regionX, current.patch.regionZ, LOAD_WAIT / 1000)
                active = null
            }
            return
        }
        if (!current.toWrite) {
            // Loaded to see whether anything is to be written: a region with nothing to fill is never copied.
            XaeroWriter.rememberGaps(session, current.patch.dimension, MapLayers.SURFACE, region)
            XaeroWriter.release(region)
            if (current.patch.replace.isEmpty && allFillEmptyAlreadyMapped(processor, current)) {
                current.external.or(current.patch.fillEmpty)
                current.patch.recordOutcome(current.synced, current.external)
                active = null
            } else {
                current.toWrite = true
            }
            return
        }
        current.region = region

        val pixels = LivePixels(
            current.patch,
            XaeroWriter.BlueMapPixels(current.patch.picture, activePalette),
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
                XaeroWriter.rememberGaps(session, current.patch.dimension, MapLayers.SURFACE, region)
                XaeroWriter.finishLive(region)
                saving.add(
                    Saving(
                        region = region,
                        session = current.patch.session,
                        dimension = current.patch.dimension,
                        regionX = current.patch.regionX,
                        regionZ = current.patch.regionZ,
                        hashes = current.patch.hashes,
                        activeSince = current.since,
                        synced = current.synced,
                        external = current.external,
                        since = now,
                    ),
                )
            } else {
                XaeroWriter.release(region)
                current.patch.recordOutcome(current.synced, current.external)
            }
            active = null
        }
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
            if (Backfill.xaeroHasNothing(processor, cx, cz) != false || current.age?.isOld(cx, cz) == true) return false
            idx = patch.fillEmpty.nextSetBit(idx + 1)
        }
        return true
    }

    private fun releaseUntouched(current: Active?) {
        val region = current?.region ?: return
        if (current.tally.newChunks + current.tally.replacedChunks == 0) {
            XaeroWriter.release(region)
        } else if (current.writtenAt != 0L) {
            XaeroWriter.finishLive(region)
        }
    }

    private const val MAX_QUEUE = 4
    private const val MAX_SAVING = 2
    private const val TILE_CHUNKS_PER_TICK = 4
    private const val WRITE_BUDGET = 2_000_000L
    private const val CACHE_PREPARE_WAIT = 1_500L
    private const val LOAD_WAIT = 30_000L
    private const val SAVE_WAIT = 120_000L
}
