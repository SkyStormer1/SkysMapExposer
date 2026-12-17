package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Backups
import com.skystormer.skysmapexposer.BackupCommands
import com.skystormer.skysmapexposer.BiomeGuide
import com.skystormer.skysmapexposer.BlockArea
import com.skystormer.skysmapexposer.BlueMap
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAge
import com.skystormer.skysmapexposer.MapLayers
import com.skystormer.skysmapexposer.RegionJob
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.SkippedRegions
import com.skystormer.skysmapexposer.TickGuard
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
 * The map screen and the settings show how far it has got ([status]); `/mapexposer download
 * cancel` or the settings' button stops it after the region it is on.
 *
 * A terrain file someone sent you ([TerrainFiles]) is written the same way, region by region with
 * a backup of each first ([startShared]); only where the pixels come from differs.
 *
 * Filling only unexplored chunks, each region is looked at on the client thread before BlueMap's
 * tiles for it are fetched ([Probe]): one your map already has everywhere is skipped, and only the
 * tiles over its gaps are fetched for the rest, so starting a cancelled download again does not
 * fetch what it already wrote.
 *
 * What it shares with JourneyMap's edits (finding, ordering, handing over, skipped regions) is
 * [RegionJob]'s; what is here is how Xaero's regions are backed up, loaded, written and saved.
 */
object BlueMapDownload {

    private enum class Phase { FINDING, WRITING, FINISHING, DONE, FAILED, CANCELLED }

    /**
     * One region to write, and how to make its pixels once there is a palette to make them with;
     * null while they are still being made elsewhere (a shared map's, read off the client thread).
     */
    private class Pending(val regionX: Int, val regionZ: Int, val pixels: (XaeroPalette) -> XaeroWriter.Pixels?)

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
    }

    private class Job(
        /** Null for a shared map, which needs no BlueMap. */
        val session: Session?,
        dimensionId: String,
        val mapId: String?,
        /** The region folder of [layer]. */
        val folder: Path,
        val area: BlockArea?,
        /** Only chunks you have never mapped are written; the rest of your map is left as it is. */
        val unexploredOnly: Boolean,
        /** "Download from BlueMap", or what else is being written, for the messages. */
        title: String = Ui.text("skysmapexposer.download.download_from_bluemap"),
        val doing: String = Ui.text("skysmapexposer.download.downloading_from_bluemap"),
        val source: String = Ui.text("skysmapexposer.download.bluemap"),
        capacity: Int = 2,
        /** Xaero's cave layer written into: the surface, except for a shared map read from a cave layer. */
        val layer: Int = MapLayers.SURFACE,
        /** Says what is said at the end, for a job that is not a download ([MapClear]); null for the usual. */
        val summary: ((XaeroWriter.Tally) -> String)? = null,
        /** Added to the end of what is said at the end, e.g. how many regions of a file could not be read. */
        val afterword: () -> String = { "" },
        /** Says nothing in chat or the action bar when done (the log still has it): Sky's Map Sync sums its own up. */
        val quiet: Boolean = false,
        val quality: Config.DownloadQuality = Config.DownloadQuality.STANDARD,
        /** For a Detailed pass after a Standard one: the chunks that one wrote, written over even when only filling unexplored ones. */
        fresh: Set<Long>? = null,
    ) : RegionJob<Pending>(title, dimensionId, capacity) {
        // Its own client: the session's is closed and replaced whenever the settings are saved.
        val blueMap = session?.let { BlueMap(it.server.url) }
        @Volatile var phase = Phase.FINDING
        @Volatile var message = ""
        @Volatile var error: String? = null
        // Regions Xaero was slow to load, tried once more at the end.
        val later = ArrayDeque<Active>()
        val tally = XaeroWriter.Tally()
        var active: Active? = null
        val saving = ArrayList<Pair<MapRegion, Long>>()
        var palette: XaeroPalette? = null
        val guide: BiomeGuide? by lazy { if (Config.guessBiomes) BiomeGuide.forDimension(dimensionId) else null }
        /** Season dates: a chunk mapped before the season began is written over like one never mapped. */
        val age: MapAge? = MapBackup.age(dimensionId, folder).let { dates ->
            if (fresh == null) dates else (dates ?: MapAge.none(dimensionId))?.alsoOld(fresh)
        }
        /** Chunks written, kept for the Detailed pass of "Standard, then Detailed" when only unexplored ones are written. */
        val wrote: MutableSet<Long>? = if (quality == Config.DownloadQuality.STANDARD_THEN_DETAILED && unexploredOnly) HashSet() else null
        /** Regions waiting to be looked at before their tiles are fetched, and those being looked at. */
        val probes = ConcurrentLinkedQueue<Probe>()
        val probing = ArrayList<Probe>()
        /** Where its copies come from and go back to, and the name of their folder. */
        val origin = Backups.Origin(dimensionId, layer, folder, Backups.server())
        val label = Backups.label(name, layer)
    }

    @Volatile
    private var job: Job? = null

    /** Whether a job of this file's is under way: it has not yet finished, failed or been cancelled. */
    private val writing: Boolean
        get() = job?.phase?.let { it != Phase.DONE && it != Phase.FAILED && it != Phase.CANCELLED } ?: false

    /** Whether a download is under way, or a restore or a whole-map copy is running: nothing else may write into the map. */
    val running: Boolean
        get() = writing || busyElsewhere() != null

    /**
     * Why nothing may be written into the map when it is a restore or a whole-map copy that holds it,
     * not a download, so the player is told what is really going on; null otherwise.
     */
    fun busyElsewhere(): String? = Backups.busyReason() ?: Ui.text("skysmapexposer.edit.copy_map_being_made").takeIf { MapBackup.taking }

    /**
     * Starts a download of [area], or of everything BlueMap has when [area] is null, into the
     * dimension the world map is showing; with [unexploredOnly], only into chunks you have never
     * mapped. Returns what to tell the player.
     */
    fun start(area: BlockArea?, unexploredOnly: Boolean = false): String {
        if (running) return busyElsewhere() ?: Ui.text("skysmapexposer.download.download_from_bluemap_already")
        if (Minecraft.getInstance().hasSingleplayerServer()) return SINGLE_PLAYER
        val session = Session.current ?: return Ui.text("skysmapexposer.download.this_server_has_no")
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor
            ?: return Ui.text("skysmapexposer.download.xaeros_world_map_not")
        val dimension = processor.mapWorld?.currentDimension ?: return Ui.text("skysmapexposer.download.xaero_has_no_dimension")
        val dimensionId = dimension.dimId?.identifier()?.toString() ?: return Ui.text("skysmapexposer.download.xaeros_dimension_has_no")
        val mapId = session.server.markersFor(dimensionId)
            ?: return Ui.text("skysmapexposer.download.no_bluemap_map_set", Ui.dimensionName(dimensionId))
        val multiworld = dimension.currentMultiworld ?: return Ui.text("skysmapexposer.download.xaero_has_not_chosen")
        val base = dimension.mainFolderPath?.resolve(multiworld) ?: return Ui.text("skysmapexposer.download.xaero_has_not_chosen")
        // In the Nether, a map of the roof into Xaero's roof layer and one of the inside into its cave layer, never the other way.
        val ceiling = XaeroWriter.hasCeiling(dimensionId)
        val (into, note) = MapLayers.downloadLayer(processor.currentCaveLayer, ceiling, if (ceiling) XaeroWriter.viewOf(mapId) else null)
        val layer = into ?: return note!!
        val started = Job(session, dimensionId, mapId, XaeroWriter.layerFolder(base, layer), area, unexploredOnly, layer = layer, quality = Config.downloadQuality)
        // Each download backs up into a folder of its own, so it can be put back in one go.
        MapBackup.forget()
        job = started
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
    fun startShared(
        regions: List<Triple<Int, Int, () -> XaeroWriter.Pixels?>>, dimensionId: String, layer: Int, from: String, unexploredOnly: Boolean,
        afterword: () -> String = { "" },
    ): String =
        if (Minecraft.getInstance().hasSingleplayerServer()) SINGLE_PLAYER
        else startLocal(regions, dimensionId, layer, unexploredOnly, Ui.text("skysmapexposer.download.adding_map", from), Ui.text("skysmapexposer.download.adding_map", from), Ui.text("skysmapexposer.download.map", from), afterword, summary = null)
            ?.let { Ui.text("skysmapexposer.download.adding_players_map", from) }
            ?: lastRefusal

    /** Why [startLocal] last said no. */
    var lastRefusal = ""
        private set

    /**
     * Writes [regions], whose pixels come from this computer rather than BlueMap — a shared map,
     * or [MapClear]'s nothing — into [dimensionId]'s cave [layer], which the world map has to be
     * showing. Returns the job's backup label once it has started, or null with [lastRefusal] set.
     */
    fun startLocal(
        regions: List<Triple<Int, Int, () -> XaeroWriter.Pixels?>>,
        dimensionId: String,
        layer: Int,
        unexploredOnly: Boolean,
        title: String,
        doing: String,
        source: String,
        afterword: () -> String = { "" },
        quiet: Boolean = false,
        summary: ((XaeroWriter.Tally) -> String)?,
    ): String? {
        fun no(why: String): String? = null.also { lastRefusal = why }
        if (running) return no(busyElsewhere() ?: Ui.text("skysmapexposer.download.something_already_being_written"))
        val (shown, why) = XaeroWriter.shown()
        shown ?: return no(why!!)
        val name = Ui.dimensionName(dimensionId) ?: dimensionId
        if (shown.dimensionId != dimensionId) return no(Ui.text("skysmapexposer.download.that_map_switch_world", name, name))
        val started = Job(
            null, dimensionId, null, XaeroWriter.layerFolder(shown.base, layer), null, unexploredOnly,
            title = title, doing = doing, source = source, capacity = Int.MAX_VALUE,
            layer = layer, summary = summary, afterword = afterword, quiet = quiet,
        )
        for ((rx, rz, pixels) in regions) started.ready.add(Pending(rx, rz) { pixels() })
        started.total = regions.size
        started.finding = false
        started.found = true
        started.phase = Phase.WRITING
        MapBackup.forget()
        job = started
        Log.info("{} in the {} (cave layer {}): {} regions{}", title, name, layer, regions.size, if (unexploredOnly) " (unexplored chunks only)" else "")
        return started.label
    }

    /** Stops after the region being written, which is finished rather than left half done. */
    fun cancel(): Boolean {
        val current = job ?: return false
        if (!writing) return false
        current.cancelled = true
        current.blueMap?.close()
        return true
    }

    /** Leaving the server: nothing more can be written, and Xaero saves what it holds itself. */
    fun forget() {
        job?.cancelled = true
        job?.blueMap?.close()
        job = null
        RegionJob.last = null
    }

    /**
     * One line on how the download is going, or null when there is nothing to say. A finished
     * download is reported for a while afterwards, a failed one for longer.
     */
    fun status(): String? {
        val current = job ?: return null
        // Sky's Map Sync's fills, with its chat setting on a summary: it says it all itself.
        if (current.quiet) return null
        val shownFor = if (current.phase == Phase.FAILED) 60_000L else 20_000L
        if (current.endedAt != 0L && System.currentTimeMillis() - current.endedAt > shownFor) return null
        return current.message
    }

    // ---- the download thread ----

    private fun find(job: Job) = job.findOff(
        "SkysMapExposer download",
        // Once writing has begun, what is already queued is finished and saved as usual.
        failed = { why -> if (job.phase == Phase.WRITING) job.error = why else fail(job, why) },
        after = {
            job.blueMap?.close()
            if (job.cancelled && job.phase == Phase.FINDING) {
                job.phase = Phase.CANCELLED
                job.message = Ui.text("skysmapexposer.download.download_from_bluemap_cancelled")
                job.endedAt = System.currentTimeMillis()
            }
        },
    ) {
        job.message = Ui.text("skysmapexposer.download.asking_bluemap_what_has")
        val blueMap = job.blueMap!!
        val map = job.mapId!!
        val found = job.findOnBlueMap(blueMap, map, job.area) ?: return@findOff
        val detailed = if (job.quality == Config.DownloadQuality.DETAILED) DetailedBlueMap(blueMap, job.session!!, map) { job.cancelled } else null
        job.total = found.regions.size
        if (found.regions.isEmpty()) return@findOff fail(job, Ui.text("skysmapexposer.download.bluemap_has_nothing_there"))
        Log.info("Download: {} regions to look at, {} BlueMap tiles", found.regions.size, found.finest.size)
        job.phase = Phase.WRITING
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
            job.hand(Pending(picture.regionX, picture.regionZ) { palette -> XaeroWriter.BlueMapPixels(picture, palette, detail) })
        }
    }

    /** What the client thread found of [probe]'s region; null if cancelled first. Download thread. */
    private fun answer(job: Job, probe: Probe): BitSet? = job.await(probe.answer)

    private fun fail(job: Job, why: String) {
        job.phase = Phase.FAILED
        job.message = why
        job.endedAt = System.currentTimeMillis()
        Log.warn("Download: {}", why)
    }

    // ---- the client thread ----

    /**
     * Each client tick: writes a little, and keeps an eye on what Xaero is saving. This reaches
     * deep into Xaero, so an error stops the job rather than the game: what was written and saved
     * before stays, and the end message offers the copies to put it all back.
     */
    fun tick() {
        val job = job ?: return
        if (job.phase != Phase.WRITING && job.phase != Phase.FINISHING) return
        TickGuard.run(job.title, { why -> crashed(job, why) }) { tick(job) }
    }

    private fun crashed(job: Job, why: String) {
        job.error = why
        job.cancelled = true
        job.active = null
        end(job)
    }

    private fun tick(job: Job) {
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor ?: return
        val now = System.currentTimeMillis()

        job.saving.removeAll { (region, since) ->
            val saved = XaeroWriter.saved(region)
            if (!saved && now - since > SAVE_WAIT) {
                Log.warn("Download: Xaero had not saved region {}_{} after {} s; it will save it later", region.regionX, region.regionZ, SAVE_WAIT / 1000)
            }
            saved || now - since > SAVE_WAIT
        }

        // A job cancelled between regions has nothing left to write, so it ends whatever the map shows.
        if (!(job.cancelled && job.active == null)) {
            pausedFor(job, processor)?.let { job.message = it; return }
        }
        probe(job, processor, now)

        val active = job.active ?: run {
            if (job.cancelled || job.saving.size >= MAX_SAVING) null
            else job.ready.poll()?.let { pending -> begin(job, pending) }
                ?: if (job.found) job.later.removeFirstOrNull()?.also { job.active = it } else null
        }
        if (active != null && backUp(job, active)) write(job, processor, active, now)

        val finished = job.found && job.ready.isEmpty() && job.later.isEmpty() && job.active == null
        if (finished || (job.cancelled && job.active == null)) {
            job.phase = Phase.FINISHING
            if (job.saving.isEmpty()) end(job)
            else job.message = Ui.text("skysmapexposer.download.waiting_for_xaero_save", job.title, job.saving.size)
        } else if (job.active?.backedUp == false) {
            job.message = Ui.text("skysmapexposer.download.having_xaero_save_region", job.doing, job.done.get() + 1, job.total)
        } else {
            job.message = Ui.text("skysmapexposer.download.region_chunks_so_far", job.doing, job.done.get() + 1, job.total, job.tally.newChunks + job.tally.replacedChunks)
        }
        // Away from the map, the action bar says how it is going (not for quiet fills from friends).
        if (!job.quiet) job.sayProgress(job.message)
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
        processor?.getLeafMapRegion(job.layer, probe.regionX, probe.regionZ, false)?.let(XaeroWriter::release)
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
        return when (val kept = MapBackup.keep(job.origin, job.label, pending.regionX, pending.regionZ)) {
            MapBackup.Kept.Yes -> true.also { active.backedUp = true }
            MapBackup.Kept.Wait -> false
            is MapBackup.Kept.No -> {
                job.skipped.add(pending.regionX, pending.regionZ, SkippedRegions.notBackedUp(kept.why))
                job.done.incrementAndGet()
                job.active = null
                Log.warn("Download: skipped region {}_{} because it could not be backed up first", pending.regionX, pending.regionZ)
                false
            }
        }
    }

    private fun write(job: Job, processor: MapProcessor, active: Active, now: Long) {
        val pending = active.pending
        val region = active.region ?: XaeroWriter.loaded(processor, job.folder, pending.regionX, pending.regionZ, job.layer)
        if (region == null) {
            if (now - active.since > LOAD_WAIT) {
                if (!active.retried) {
                    // Once more at the end, when Xaero is less busy.
                    job.later.addLast(Active(pending).also { it.retried = true; it.backedUp = active.backedUp })
                    job.active = null
                    Log.info("Download: Xaero has not loaded region {}_{} yet; trying it again at the end", pending.regionX, pending.regionZ)
                    return
                }
                job.skipped.add(pending.regionX, pending.regionZ, Ui.text("skysmapexposer.download.in", SkippedRegions.NOT_LOADED, LOAD_WAIT / 1000))
                job.done.incrementAndGet()
                job.active = null
                Log.warn("Download: Xaero did not load region {}_{} within {} s; skipped it", pending.regionX, pending.regionZ, LOAD_WAIT / 1000)
            }
            return
        }
        active.region = region
        // Made in one tick; its blocks' colours, read from Xaero's textures, in the next few: not all in one frame.
        val palette = job.palette ?: run {
            Minecraft.getInstance().level?.let { job.palette = XaeroPalette(it, job.dimensionId) }
            return
        }
        if (!palette.prepare(System.nanoTime() + WRITE_BUDGET)) return
        val pixels = active.pixels ?: pending.pixels(palette)?.also { active.pixels = it } ?: return
        val tally = XaeroWriter.Tally().also { it.wrote = job.wrote }
        // A tile chunk at a time, until this tick's share of time or of tile chunks is used up.
        val deadline = System.nanoTime() + WRITE_BUDGET
        val most = minOf(active.next + TILE_CHUNKS_PER_TICK, TILE_CHUNKS)
        var next = active.next
        var started = System.nanoTime()
        while (true) {
            val until = next + 1
            next = XaeroWriter.write(processor, region, pixels, next, until, tally, job.unexploredOnly, job.age)
            // Not one more if it would likely run past: the first few, before Java has compiled Xaero's
            // and this mod's code for them, take a few milliseconds each.
            val at = System.nanoTime()
            if (next != until || next >= most || at + (at - started) > deadline) break
            started = at
        }
        job.tally.add(tally)
        when {
            next < 0 -> {
                // Xaero let go of the region part way; load it again and go over it once more.
                // Pixels already written now match and are left as they are.
                active.region = null
                active.next = 0
            }
            next >= TILE_CHUNKS -> {
                XaeroWriter.finish(processor, region)
                job.saving.add(region to now)
                job.done.incrementAndGet()
                job.active = null
            }
            else -> active.next = next
        }
    }

    private fun end(job: Job) {
        val t = job.tally
        job.phase = when {
            job.error != null -> Phase.FAILED
            job.cancelled -> Phase.CANCELLED
            else -> Phase.DONE
        }
        job.endedAt = System.currentTimeMillis()
        // The job stays for its status line; regions it never got to (a cancelled job's, read
        // ahead from a file) would otherwise stay in memory with it until the next one.
        job.ready.clear()
        job.later.clear()
        job.active = null
        job.probes.clear()
        val processor = WorldMapSession.getCurrentSession()?.mapProcessor
        job.probing.forEach { letGo(processor, job, it) }
        job.probing.clear()
        val chunks = t.newChunks + t.replacedChunks
        val took = job.took()
        val head = if (job.cancelled) Ui.text("skysmapexposer.download.stopped_after", job.title, took) else if (job.session == null) Ui.text("skysmapexposer.download.done_in", job.title, took) else Ui.text("skysmapexposer.download.downloaded_from_bluemap_in", took)
        val skipped = job.skipped.size
        val skippedNote = if (skipped > 0) Ui.plural("skysmapexposer.download.skipped_note", skipped) else ""
        job.message = when {
            job.error != null -> Ui.text("skysmapexposer.download.written_before_stopped_chunks", job.error, chunks)
            job.summary != null -> (if (job.cancelled) "$head: " else "") + job.summary.invoke(t) + skippedNote
            chunks == 0 && !job.cancelled -> Ui.text("skysmapexposer.download.had_nothing_new_there", job.source, skippedNote)
            else -> Ui.text("skysmapexposer.download.chunks_new_updated", head, chunks, t.newChunks, t.replacedChunks, skippedNote)
        } + job.afterword() + job.downloadQualityNote
        Log.info(
            "{} finished{} in {}: {} new chunks, {} updated, {} pixels written, {} of yours kept as they matched, " +
                "{} unmapped chunks skipped for being only partly on BlueMap, {} cleared, {} regions skipped{}{}",
            job.title, if (job.cancelled) " (cancelled)" else "", took, t.newChunks, t.replacedChunks, t.written, t.kept, t.partialSkipped,
            t.cleared, skipped, if (skipped > 0) ": " + job.skipped.all().joinToString("; ") else "",
            job.fetchNote(),
        )
        // Quiet (fills from friends that Map Sync sums up itself): nothing said, but still in the undo history.
        val batch = Backups.batchName(job.label)?.takeIf { chunks > 0 || t.cleared > 0 || job.error != null }
        batch?.let { BackupCommands.changed(".zip", job.title.replaceFirstChar(Char::lowercase), it) }
        if (job.quiet && job.error == null) return
        Ui.say(job.message)
        // The action bar is gone in seconds: what was skipped, and the copies to undo it with, go to chat.
        // A clear offers its own [Undo] in its summary.
        val restore = batch?.takeIf { job.summary == null || job.error != null }
        if (skipped > 0 || restore != null || job.error != null) {
            val button = restore?.let { BackupCommands.undoButton() }
            Minecraft.getInstance().player?.sendSystemMessage(job.endLine(if (job.error != null) job.message else head, button))
        }
        if (job.quality == Config.DownloadQuality.STANDARD_THEN_DETAILED && !job.cancelled && job.error == null && chunks > 0) {
            Minecraft.getInstance().schedule { detailPass(job) }
        }
    }

    /**
     * "Standard, then Detailed": once [standard] is done, the same download again with BlueMap's 3D
     * models, over the same area. Where it only filled unexplored chunks, this writes over just those
     * it filled ([Job.wrote]); your own map is left alone as before. Its copies are a batch of their own.
     */
    private fun detailPass(standard: Job) {
        if (job !== standard || standard.session == null || standard.mapId == null) return
        val detailed = Job(
            standard.session, standard.dimensionId, standard.mapId, standard.folder, standard.area, standard.unexploredOnly,
            layer = standard.layer, quality = Config.DownloadQuality.DETAILED, fresh = standard.wrote?.toSet(),
        )
        MapBackup.forget()
        job = detailed
        find(detailed)
        Log.info("Download from BlueMap map '{}': filling in detail from the 3D models", standard.mapId)
        Ui.say(Ui.text("skysmapexposer.download.filling_in_detail"))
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
    private const val LOAD_WAIT = 60_000L
    private const val SAVE_WAIT = 120_000L
}
