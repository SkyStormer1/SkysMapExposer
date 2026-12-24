package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.backups.xaero.MapBackup
import com.skystormer.skysmapexposer.sharing.xaero.TerrainFiles
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.download.ChunkCount
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.sharing.xaero.TerrainFormat
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.download.UnreadableRegion
import net.minecraft.client.Minecraft
import xaero.map.MapProcessor
import xaero.map.WorldMapSession
import xaero.map.region.MapRegion
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Downloading BlueMap into Xaero's own map: for a rectangle picked on the world map, or for
 * everything BlueMap has in the dimension the map is showing.
 *
 * In order:
 * 1. BlueMap is asked what it has: every finest tile under the rectangle, or, for everything, the
 *    tiles its coarsest level shows anything in.
 * 2. Region by region, nearest to you first: BlueMap's tiles are read into a picture of the region
 *    off the client thread. On the client thread, that region's file is copied aside
 *    ([MapBackup.keep]) — and if the copy fails, the region is not touched — then Xaero loads the
 *    region, [XaeroWriter] writes the picture a few tile chunks per tick, and Xaero saves it before
 *    the next is written over. Each region is backed up just before it is replaced, rather than
 *    the whole map up front.
 *
 * It runs on its own connection to BlueMap and on client ticks, so it carries on while you play,
 * walk about and open and close screens; only leaving the server stops it.
 *
 * The map screen and the settings show how far it has got ([RegionJob.status]); `/mapexposer
 * download cancel` or the settings' button stops it after the region it is on.
 *
 * A terrain file someone sent you ([TerrainFiles]) is written the same way, region by region with
 * a backup of each first ([startShared]); only where the pixels come from differs.
 *
 * Filling only unexplored chunks, each region is looked at on the client thread before BlueMap's
 * tiles for it are fetched ([Probe]): one your map already has everywhere is skipped, and only the
 * tiles over its gaps are fetched for the rest, so starting a cancelled download again does not
 * fetch what it already wrote.
 *
 * What it shares with JourneyMap's edits (finding, ordering, handing over, skipped regions, how
 * it ends and what it says) is [RegionJob]'s; what is here is how Xaero's regions are backed up,
 * loaded, written and saved.
 */
object BlueMapDownload {

    /**
     * One region to write, and how to make its pixels, from the job's palette when it has one
     * ([Job.coloured]); null while they are still being made elsewhere (a shared map's, read off the
     * client thread).
     */
    private class Pending(val regionX: Int, val regionZ: Int, val pixels: (XaeroPalette?) -> XaeroWriter.Pixels?)

    /**
     * A region about to have BlueMap's tiles fetched for it, which the client thread looks at first:
     * [answer] is its gaps ([XaeroWriter.gaps]), empty when your map has it all, or null when it
     * could not be looked at, and everything is fetched.
     */
    private class Probe(val regionX: Int, val regionZ: Int) {
        val answer = CompletableFuture<BitSet?>()
        var since = 0L
    }

    private class Active(val pending: Pending) {
        var pixels: XaeroWriter.Pixels? = null
        var region: MapRegion? = null
        var next = 0
        val since = System.currentTimeMillis()
        var retried = false
        /** Whether its file has been copied aside, which comes before anything is written to it. */
        var backedUp = false
        /** Not copied, as it had no land you were in. */
        var noted = false
        /** What has been written into it so far. */
        var changed = ChunkCount()
        /** When the last tile chunk was written for an incremental save waiting on cache preparation. */
        var writtenAt = 0L
    }

    /** A region written whose save Xaero was asked for, and what was [changed] in it: counted once that is saved. */
    private class Saving(val save: XaeroWriter.Save, val changed: ChunkCount)

    private class Job(
        /** Null for a shared map or a clear, which need no BlueMap. */
        session: Session?,
        dimensionId: String,
        val mapId: String?,
        /** The region folder of [layer]. */
        val folder: Path,
        val area: BlockArea?,
        /** Only chunks you have never mapped are written; the rest of your map is left as it is. */
        val unexploredOnly: Boolean,
        kind: RegionJob.Kind = RegionJob.Kind.download(),
        capacity: Int = 2,
        /** Xaero's cave layer written into: the surface, except for a shared map read from a cave layer. */
        val layer: Int = MapLayers.SURFACE,
        val quality: Config.DownloadQuality = Config.DownloadQuality.STANDARD,
    ) : RegionJob<Pending>(kind, dimensionId, capacity, layer, ".zip", session) {
        // Regions Xaero was slow to load, tried once more at the end.
        val later = ArrayDeque<Active>()
        /** Everything written, for the log. */
        val tally = XaeroWriter.Tally()
        var active: Active? = null
        val saving = ArrayList<Saving>()
        var palette: XaeroPalette? = null
        /**
         * Whether its pixels are coloured from Xaero's textures ([XaeroPalette]): a download's are; a
         * shared map's come with their blocks, and a clear writes none, so neither waits for a palette.
         */
        val coloured: Boolean get() = mapId != null
        val guide: BiomeGuide? by lazy { if (Config.guessBiomes) BiomeGuide.forDimension(dimensionId) else null }
        /** Season dates: a chunk mapped before the season began is written over like one never mapped. */
        val age: MapAge? = MapBackup.age(dimensionId, folder)
        /** Regions waiting to be looked at before their tiles are fetched, and those being looked at. */
        val probes = ConcurrentLinkedQueue<Probe>()
        val probing = ArrayList<Probe>()
        /** Where its copies come from and go back to. */
        val origin = Backups.Origin(dimensionId, layer, folder, Backups.server())
    }

    @Volatile
    private var job: Job? = null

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
        MapBackup.forget()
        job = started.also { RegionJob.last = it }
        find(started)
        Log.info(
            "Download from BlueMap map '{}' into the {} started: {}{}", mapId, started.name,
            area?.let { "blocks ${it.minX}, ${it.minZ} to ${it.maxX}, ${it.maxZ}" } ?: "everything BlueMap has",
            if (unexploredOnly) " (unexplored chunks only)" else "",
        )
        return Ui.text("skysmapexposer.download.downloading_with_note", note?.let { " ($it)" } ?: "")
    }

    /**
     * Writes [regions] — a map [from] shared, each region's position and how to read it when its
     * turn comes — into [dimensionId], which the world map has to be showing; with
     * [unexploredOnly], only into chunks you have never mapped. Returns what to tell the player.
     */
    fun startShared(regions: List<Triple<Int, Int, () -> XaeroWriter.Pixels?>>, dimensionId: String, layer: Int, from: String, unexploredOnly: Boolean): String =
        if (Minecraft.getInstance().hasSingleplayerServer()) SINGLE_PLAYER
        else startLocal(regions, dimensionId, layer, unexploredOnly, RegionJob.Kind.adding(from)) ?: Ui.text("skysmapexposer.download.adding_players_map", from)

    /**
     * Writes [regions], whose pixels come from this computer rather than BlueMap — a shared map,
     * or [MapClear]'s nothing — into [dimensionId]'s cave [layer], which the world map has to be
     * showing. Null once it has started, else why not.
     */
    fun startLocal(regions: List<Triple<Int, Int, () -> XaeroWriter.Pixels?>>, dimensionId: String, layer: Int, unexploredOnly: Boolean, kind: RegionJob.Kind, folder: Path? = null): String? {
        RegionJob.busy()?.let { return it }
        val (shown, why) = XaeroWriter.shown(dimensionId)
        shown ?: return why!!
        if (folder != null && !XaeroWriter.sameFolder(folder, XaeroWriter.layerFolder(shown.base, layer))) return Ui.text("skysmapexposer.backup.other_world")
        val started = Job(
            null, dimensionId, null, XaeroWriter.layerFolder(shown.base, layer), null, unexploredOnly,
            kind = kind, capacity = Int.MAX_VALUE, layer = layer,
        )
        MapBackup.forget()
        job = started.also { RegionJob.last = it }
        started.findOff("SkysMapExposer map copies") {
            val asked = regions.map { (rx, rz, _) -> rx to rz }
            started.checkCopies(asked, started.folder, started.friendsLine(asked, started.folder, unexploredOnly))?.let { why -> return@findOff started.refuse(why) }
            for ((rx, rz, pixels) in regions) started.ready.add(Pending(rx, rz) { pixels() })
            started.total = regions.size
        }
        Log.info("{} in the {} (cave layer {}): {} regions{}", kind.title, started.name, layer, regions.size, if (unexploredOnly) " (unexplored chunks only)" else "")
        return null
    }

    /** Leaving the server: nothing more can be written, and Xaero saves what it holds itself. */
    fun forget() {
        job?.let { left ->
            left.cancel()
            Log.guarded("Could not note the download you left for undo", left.whenLeft())
        }
        job = null
        RegionJob.last = null
    }

    // ---- the download thread ----

    private fun find(job: Job) = job.findOff("SkysMapExposer download") {
        val blueMap = job.blueMap!!
        val map = job.mapId!!
        val found = job.findOnBlueMap(blueMap, map, job.area) ?: return@findOff
        val detailed = job.detailed(blueMap, map, job.quality)
        job.total = found.regions.size
        job.checkBeforeWriting(found, job.area, listOf(job.folder), "xaero", DownloadCheck.XAERO_REGION, job.quality, job.unexploredOnly)?.let { why -> return@findOff job.refuse(why) }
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

    /**
     * Notes the chunks of a region just written that now have a download's guessed biomes, or a
     * shared map file's, unconfirmed until you load them ([DownloadedGuesses]), and whose ground
     * they now are ([DownloadedGround]). Client thread.
     */
    private fun noteBiomes(job: Job, pixels: XaeroWriter.Pixels) {
        val session = Session.current
        when (pixels) {
            is XaeroWriter.BlueMapPixels -> if (session != null) {
                DownloadedGuesses.note(session, job.dimensionId, pixels.guessedChunks)
                DownloadedGround.note(session, job.dimensionId, pixels.wholeChunks, job.folder)
            }
            is TerrainFormat.SharedRegion -> {
                // Cave layers have no record of their own: noted there, the surface would be taken for a guess.
                if (job.layer == MapLayers.SURFACE && session != null) DownloadedGuesses.note(session, job.dimensionId, pixels.writtenChunks)
                ServerRecords.current?.let {
                    if (job.layer == MapLayers.SURFACE) DownloadedGround.noteFriends(it, job.dimensionId, pixels.regionX, pixels.regionZ, pixels.writtenChunks, pixels.terrain.explored, job.folder)
                    else DownloadedGround.clear(it, job.dimensionId, pixels.writtenChunks, job.folder)
                }
            }
            else -> job.regionDone(pixels.regionX, pixels.regionZ)
        }
    }

    /** What the client thread found of [probe]'s region; null if cancelled first. Download thread. */
    private fun answer(job: Job, probe: Probe): BitSet? = job.await(probe.answer)

    // ---- the client thread ----

    /**
     * Each client tick: writes a little, and keeps an eye on what Xaero is saving. This reaches
     * deep into Xaero, so an error stops the job rather than the game: what was written and saved
     * before stays, and the end message offers the copies to put it all back.
     */
    fun tick() {
        val job = job ?: return
        // Still finding its regions (or asking you), or ended.
        if (job.finding || job.endedAt != 0L) return
        TickGuard.run(job.title, { why -> crashed(job, why) }) { tick(job) }
    }

    /**
     * Stopped by an error, as JourneyMap's are ([RegionJob.stopOnError]), and ended at once: Xaero's
     * internals may be what failed, so nothing more is written or waited for. A region asked of Xaero
     * and not yet written into, loaded or still loading, is let go of; one written into part way
     * stays marked, so Xaero saves what went in.
     */
    private fun crashed(job: Job, why: String) {
        val unwritten = job.active?.takeIf { it.pixels == null }
        val pendingSave = job.active?.takeIf { it.writtenAt != 0L }?.region
        job.stopOnError(why)
        // Nothing waits for these any more: Xaero saves them on its own time.
        job.saving.forEach { job.counted(it.changed) }
        job.saving.clear()
        end(job)
        if (pendingSave != null) {
            XaeroWriter.finishLive(pendingSave)
        } else if (unwritten != null) {
            unwritten.region?.let(XaeroWriter::release)
                ?: release(WorldMapSession.getCurrentSession()?.mapProcessor, job, unwritten.pending.regionX, unwritten.pending.regionZ)
        }
    }

    private fun tick(job: Job) {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return
        val now = System.currentTimeMillis()

        job.saving.removeAll { saving ->
            val region = saving.save.region
            val state = saving.save.state()
            if (state == XaeroWriter.SaveState.SAVED) return@removeAll true.also { job.counted(saving.changed) }
            val late = now - saving.save.asked > SAVE_WAIT
            if (state == XaeroWriter.SaveState.WAITING && !late) return@removeAll false
            if (late) Log.warn("Download: Xaero had not saved region {}_{} after {} s", region.regionX, region.regionZ, SAVE_WAIT / 1000)
            // Never said to be done: named at the end instead.
            job.skipped.add(region.regionX, region.regionZ, SkippedRegions.NOT_SAVED)
            true
        }

        // A job cancelled between regions has nothing left to write, so it ends whatever the map shows.
        if (!(job.cancelled && job.active == null)) {
            pausedFor(job, processor)?.let { job.waitingFor = it; return }
        }
        probe(job, processor, now)

        val active = job.active ?: run {
            if (job.cancelled || job.saving.size >= MAX_SAVING) null
            else job.ready.poll()?.let { pending -> begin(job, pending) }
                ?: if (job.found) job.later.removeFirstOrNull()?.also { job.active = it } else null
        }
        if (active != null && backUp(job, active)) write(job, processor, active, now)

        val finished = job.found && job.ready.isEmpty() && job.later.isEmpty() && job.active == null
        job.waitingFor = when {
            finished || (job.cancelled && job.active == null) ->
                if (job.saving.isEmpty()) return end(job) else Ui.plural("skysmapexposer.download.waiting_for_xaero_save", job.saving.size, job.title)
            job.active?.backedUp == false -> Ui.text("skysmapexposer.download.having_xaero_save_region", job.title, job.done.get() + 1, job.total)
            else -> null
        }
    }

    private fun begin(job: Job, pending: Pending): Active = Active(pending).also { job.active = it }

    /**
     * Looks at the regions the download thread is about to fetch tiles for ([Probe]), a few at a
     * time: Xaero loads each, and its gaps go back. One Xaero does not load in time gets everything
     * fetched, as before.
     */
    private fun probe(job: Job, processor: MapProcessor, now: Long) {
        while (job.probing.size < PROBES_AT_ONCE) job.probing.add(job.probes.poll()?.also { it.since = now } ?: break)
        job.probing.removeAll { probe ->
            if (job.cancelled) return@removeAll true.also { letGo(processor, job, probe) }
            val region = XaeroWriter.loaded(processor, job.folder, probe.regionX, probe.regionZ, job.layer)
            when {
                region != null -> {
                    val gaps = synchronized(region) { XaeroWriter.gaps(region, job.area, job.age) }
                    XaeroWriter.release(region)
                    probe.answer.complete(gaps)
                    true
                }
                now - probe.since > PROBE_WAIT -> true.also { letGo(processor, job, probe) }
                else -> false
            }
        }
    }

    /** Done with [probe] without an answer: everything is fetched, and Xaero need not keep its region in full. */
    private fun letGo(processor: MapProcessor?, job: Job, probe: Probe) {
        probe.answer.complete(null)
        release(processor, job, probe.regionX, probe.regionZ)
    }

    /**
     * Region ([x], [z]) asked of Xaero ([XaeroWriter.loaded]) and given up on before it loaded: its
     * "being written" mark taken back, so that if Xaero loads it later it neither keeps it in full
     * nor saves it again for nothing.
     */
    private fun release(processor: MapProcessor?, job: Job, x: Int, z: Int) {
        processor?.getLeafMapRegion(job.layer, x, z, false)?.let(XaeroWriter::release)
    }

    /** Why the job has to wait until the world map shows its map again, or null when it does. */
    private fun pausedFor(job: Job, processor: MapProcessor): String? {
        // By name: Xaero can make its dimensions anew while you play (on some servers, after a trip to the
        // Nether and back), so the one the job started with may no longer be the one it shows.
        val dimension = processor.mapWorld?.currentDimension
        if (dimension == null || dimension.dimId?.identifier()?.toString() != job.dimensionId) {
            return Ui.text("skysmapexposer.download.paused_switch_world_map", job.title, job.name)
        }
        // On a server with several worlds behind a proxy, Xaero can switch map folders (its
        // multiworld) within the same dimension; the job's regions are in the folder it started in.
        val base = dimension.currentMultiworld?.let { dimension.mainFolderPath?.resolve(it) }
        if (base == null || !job.folder.startsWith(base)) {
            return Ui.text("skysmapexposer.download.paused_xaero_showing_another", job.title, job.name)
        }
        return null
    }

    /**
     * Copies the region aside before anything is written to it, once Xaero has saved what it holds
     * of it; without that copy, it is skipped. True once it may be written.
     */
    private fun backUp(job: Job, active: Active): Boolean {
        if (active.backedUp) return true
        val pending = active.pending
        return when (val kept = MapBackup.keep(job.origin, job.label, pending.regionX, pending.regionZ, job.records, job.sure, job.clears, job.isUndo, job::copied)) {
            MapBackup.Kept.Yes -> true.also { active.backedUp = true }
            MapBackup.Kept.Noted -> true.also {
                active.backedUp = true
                active.noted = true
            }
            MapBackup.Kept.Wait, is MapBackup.Kept.Without -> false
            is MapBackup.Kept.No -> false.also {
                skip(job, pending, SkippedRegions.notBackedUp(kept.why))
                Log.warn("Download: skipped region {}_{} because it could not be backed up first", pending.regionX, pending.regionZ)
            }
        }
    }

    /** Region [pending] left as it was, and named at the end. */
    private fun skip(job: Job, pending: Pending, why: String) {
        job.skipped.add(pending.regionX, pending.regionZ, why)
        job.done.incrementAndGet()
        job.active = null
    }

    private fun write(job: Job, processor: MapProcessor, active: Active, now: Long) {
        val pending = active.pending
        val region = active.region ?: XaeroWriter.loaded(processor, job.folder, pending.regionX, pending.regionZ, job.layer)
        if (region == null) {
            if (now - active.since > LOAD_WAIT) {
                if (!active.retried) {
                    // Once more at the end, when Xaero is less busy.
                    job.later.addLast(Active(pending).also { it.retried = true; it.backedUp = active.backedUp; it.noted = active.noted })
                    job.active = null
                    Log.info("Download: Xaero has not loaded region {}_{} yet; trying it again at the end", pending.regionX, pending.regionZ)
                    return
                }
                release(processor, job, pending.regionX, pending.regionZ)
                skip(job, pending, Ui.text("skysmapexposer.download.in", SkippedRegions.NOT_LOADED, LOAD_WAIT / 1000))
                Log.warn("Download: Xaero did not load region {}_{} within {} s; skipped it", pending.regionX, pending.regionZ, LOAD_WAIT / 1000)
            }
            return
        }
        active.region = region
        // Made in one tick; its blocks' colours, read from Xaero's textures, in the next few: not all in one frame.
        val palette = if (!job.coloured) null else job.palette ?: run {
            Minecraft.getInstance().level?.let { job.palette = XaeroPalette(it, job.dimensionId) }
            return
        }
        if (palette != null && !palette.prepare(System.nanoTime() + WRITE_BUDGET)) return
        val pixels = active.pixels ?: try {
            pending.pixels(palette)?.also { active.pixels = it } ?: return
        } catch (e: UnreadableRegion) {
            // Nothing written: Xaero need not save it, nor keep it in full.
            XaeroWriter.release(region)
            return skip(job, pending, SkippedRegions.UNREADABLE)
        }
        if (active.writtenAt != 0L) {
            // Wait for Xaero to upload only the modified tile chunks before saving,
            // so MapSaveLoad does not refresh all 64 tile chunks back to blank.
            if (!XaeroWriter.liveCacheReady(region) && now - active.writtenAt < LIVE_CACHE_WAIT) return
            save(job, active, region) { XaeroWriter.finishLive(region) }
            job.done.incrementAndGet()
            job.active = null
            return
        }
        val tally = XaeroWriter.Tally()
        val careful = if (!active.noted) pixels else XaeroWriter.NotOverYours(pixels) { x, z -> job.records?.visits?.lastSeen(job.dimensionId, x, z) != 0 }
        // A tile chunk at a time, until this tick's share of time or of tile chunks is used up.
        val deadline = System.nanoTime() + WRITE_BUDGET
        val most = minOf(active.next + TILE_CHUNKS_PER_TICK, TILE_CHUNKS)
        var next = active.next
        var started = System.nanoTime()
        while (true) {
            val until = next + 1
            next = XaeroWriter.write(processor, region, careful, next, until, tally, job.unexploredOnly, job.age)
            // Not one more if it would likely run past: the first few, before Java has compiled Xaero's
            // and this mod's code for them, take a few milliseconds each.
            val at = System.nanoTime()
            if (next != until || next >= most || at + (at - started) > deadline) break
            started = at
        }
        job.tally.add(tally)
        active.changed += ChunkCount(tally.newChunks, tally.replacedChunks, tally.cleared)
        when {
            next < 0 -> {
                // Xaero let go of the region part way; load it again and go over it once more.
                // Pixels already written now match and are left as they are.
                active.region = null
                active.next = 0
            }
            next >= TILE_CHUNKS -> {
                noteBiomes(job, pixels)
                Session.current?.let { XaeroWriter.rememberGaps(it, job.dimensionId, job.layer, region) }
                if (active.changed.any) {
                    if (job.coloured) {
                        if (!XaeroWriter.liveCacheReady(region)) {
                            active.writtenAt = now
                            active.next = TILE_CHUNKS
                            return
                        }
                        save(job, active, region) { XaeroWriter.finishLive(region) }
                    } else {
                        save(job, active, region) { XaeroWriter.finish(processor, region) }
                    }
                } else if (XaeroWriter.saveFailed(region)) {
                    // It matches already, but only in Xaero's memory: a job before could not have it saved.
                    save(job, active, region) { XaeroWriter.finishLive(region) }
                } else {
                    XaeroWriter.release(region)
                }
                job.done.incrementAndGet()
                job.active = null
            }
            else -> active.next = next
        }
    }

    /** Has Xaero save [active]'s region by [ask], and looks after that until it has ([Job.saving]). */
    private fun save(job: Job, active: Active, region: MapRegion, ask: () -> Unit) {
        val save = XaeroWriter.Save(region, job.folder)
        ask()
        job.saving.add(Saving(save, active.changed))
    }

    private fun end(job: Job) {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor
        // The job stays for its status line; regions it never got to (a cancelled job's, read
        // ahead from a file) would otherwise stay in memory with it until the next one.
        job.ready.clear()
        // Those Xaero was slow to load were asked of it already: let go of, as after a second wait.
        job.later.forEach { release(processor, job, it.pending.regionX, it.pending.regionZ) }
        job.later.clear()
        job.active = null
        job.probes.clear()
        job.probing.forEach { letGo(processor, job, it) }
        job.probing.clear()
        val t = job.tally
        job.end("; ${t.written} pixels written, ${t.kept} of yours kept as they matched, ${t.partialSkipped} unmapped chunks skipped for being only partly on BlueMap")
    }

    private const val TILE_CHUNKS = 64
    /**
     * In single player Xaero builds its map from the world's own save, and a region written here is
     * dropped when it does, sometimes with what an earlier download put in it (measured: a region
     * of 1,024 downloaded chunks saved as 4 after a second download into it). The overlay still
     * draws BlueMap's terrain there; JourneyMap keeps downloads in single player too.
     */
    private val SINGLE_PLAYER get() = Ui.text("skysmapexposer.download.downloads_shared_maps_go")
    /** Regions looked at ahead of the one whose tiles are being fetched, and at once on the client thread. */
    private const val PROBE_AHEAD = 4
    private const val PROBES_AT_ONCE = 2
    private const val PROBE_WAIT = 30_000L
    private const val TILE_CHUNKS_PER_TICK = 8
    /** Time spent writing into your map per tick, so the game keeps its frame rate. */
    private const val WRITE_BUDGET = 4_000_000L
    private const val MAX_SAVING = 3
    private const val LIVE_CACHE_WAIT = 1_500L
    private const val LOAD_WAIT = 60_000L
    private const val SAVE_WAIT = 120_000L
}
