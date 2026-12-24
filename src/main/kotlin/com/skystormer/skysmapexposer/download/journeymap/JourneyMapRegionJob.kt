package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.NotCopied
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.download.ChunkCount
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import com.skystormer.skysmapexposer.daemonThreads
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Changing JourneyMap's own map ([JourneyMapFiles]) region by region, as `XaeroRegionJob` changes Xaero's, in the
 * dimension its map shows ([JourneyMapAdapter.shownDimension]) or the one asked for: a download
 * ([JourneyMapDownload]), a clear ([JourneyMapClear]) or a shared map file ([JourneyMapTerrainAdd]).
 *
 * All run the same way ([RegionJob], as Xaero's do), and end with the same line. Regions are found
 * off the client thread, changed on the job's own writer thread, up to [MAX_WRITING] at once, and
 * told to JourneyMap on the client thread. Each is copied aside into this edit's own batch of copies
 * ([Backups]) before it changes, which `/mapexposer restore` puts back ([restore]), as on Xaero's
 * map. A region JourneyMap holds in memory, and that this JourneyMap won't let be changed there, is
 * not written (it would write its own over it): it waits until JourneyMap lets go, and the edit
 * isn't over until it has, as Xaero's waits for its regions to load and save, so a second edit can
 * never start under it.
 *
 * Only the day map: its night, topo and biome maps of what was added are drawn, and wiped again,
 * from its chunk cache ([JourneyMapOtherMaps]); its cave maps are its own to make as you explore.
 */
internal object JourneyMapRegionJob {

    /**
     * One region to change: [apply] changes its pixels in place, and counts the chunks it changed; then [cache]
     * is shown the region's pixels as they now are, to put in JourneyMap's chunk cache what took
     * ([JourneyMapCacheWrites]). [prepare] runs on the game thread first, for what may only be read
     * there (a clear's chunk dates); [apply] and [cache] may then run on the writer thread.
     */
    internal class Edit(
        val regionX: Int,
        val regionZ: Int,
        val cache: ((IntArray) -> Unit)? = null,
        val prepare: (() -> Unit)? = null,
        /** The chunk cache has it already, so it goes on after a cancel too. */
        val begun: Boolean = false,
        /** Told once the region is as [apply] made it: on the game thread, or, if you left meanwhile, the writer's ([forget]). */
        val wrote: (() -> Unit)? = null,
        val apply: (IntArray, Path) -> ChunkCount,
    )

    /**
     * What the writer thread did with an [Edit]: the pixels written, or null if nothing changed or it
     * [failed] (why it is skipped). For a region JourneyMap held, [before] is its picture as it was
     * taken and [native] the new one as the game holds pictures ([JourneyMapFiles.toNative]), and
     * nothing is written: the game thread hands JourneyMap what changed.
     */
    internal class Written(
        val edit: Edit, val pixels: IntArray?, val changed: ChunkCount = ChunkCount(), val failed: String? = null,
        val before: IntArray? = null, val native: IntArray? = null,
        /** The region's file as it was read, before the change, for a region not held then. */
        val was: IntArray? = null,
    )

    internal class Job(kind: RegionJob.Kind, session: Session?, dimension: String, val folder: Path) :
        RegionJob<Edit>(kind, dimension, QUEUE, MapLayers.SURFACE, ".png", session) {
        /** Its batch of copies, named by its [label] as its [Undo] is. */
        lateinit var backups: Path
        /** Stopped by an error in [tick]: only what the writer still has is waited for ([drain]). */
        var crashed = false
        /** Downloaded and shared columns into JourneyMap's chunk cache, or, for a clear, back out of it. */
        var cache: JourneyMapCacheWrites.Batch? = null
        /** Everything is written but what [cache] still has: the job is not over, nor can it be undone, until that is ([finish]). */
        var closing = false
        /** Set once [cache] is done, off the game thread. */
        @Volatile var cacheOver = false
        /** What [cache] had left when last looked at, and since when ([closed]). */
        var cacheLeft = 0
        var cacheSince = 0L
        /** Edits for regions JourneyMap held when their turn came, by region, and since when. */
        val waiting = LinkedHashMap<Pair<Int, Int>, Pair<Edit, Long>>()
        var retriedAt = 0L
        /** The edit whose turn it is, while JourneyMap still saves what it had of its region. */
        var next: Edit? = null

        /**
         * Region files are read, changed and written here, one at a time, so a 512 × 512 picture's
         * decoding and encoding never holds up a frame. Only the writer touches the batch of copies
         * while the job runs.
         */
        val writer: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer JourneyMap writes"))
        /** What the writer has finished, for the game thread to tell JourneyMap about. */
        val written = ConcurrentLinkedQueue<Written>()
        /** Edits handed to the writer and not yet back in [written]. */
        val writing = AtomicInteger()
    }

    private var job: Job? = null

    /**
     * The chunks of region ([rx], [rz]) from before the season ([age]), asked on the client thread,
     * where the visit log is; null without a season start, or if asking was cut short.
     */
    internal fun oldChunks(job: Job, age: MapAge?, rx: Int, rz: Int): java.util.BitSet? {
        age ?: return null
        val asked = Minecraft.getInstance().submit(java.util.function.Supplier {
            if (!age.mayHoldOld(rx, rz)) java.util.BitSet()
            else java.util.BitSet(1024).also { old -> for (i in 0 until 1024) if (age.isOld(rx * 32 + (i and 31), rz * 32 + (i shr 5))) old.set(i) }
        })
        return job.await(asked)?.takeUnless { it.isEmpty }
    }

    /**
     * For an [Edit]: once its region's pixels are as they will stay, [columns] into JourneyMap's chunk
     * cache wherever the picture took this edit's colour ([picture]), so the cache shows what the map
     * shows; not where your own map stayed, or where nothing was put.
     */
    internal fun cacheWhereTaken(job: Job, columns: SharedTerrain.Region, picture: IntArray, changed: java.util.BitSet? = null): ((IntArray) -> Unit)? {
        val batch = job.cache ?: return null
        return { pixels ->
            val taken = changed ?: java.util.BitSet(pixels.size).also { used ->
                for (i in pixels.indices) if (picture[i] ushr 24 != 0 && pixels[i] == picture[i]) used.set(i)
            }
            if (!taken.isEmpty) batch.add(columns) { index, column ->
                val px = (index and 31) * 16 + (column shr 4)
                val pz = (index shr 5) * 16 + (column and 15)
                taken.get(pz * JourneyMapFiles.REGION + px)
            }
        }
    }

    /**
     * Puts [picture]'s pixels into [pixels], over your map or only where it has nothing, and over
     * chunks from before the season ([old], index `z * 32 + x`). Counts the chunks changed, as Xaero's
     * are: new where your map had nothing of the chunk, else updated. [wrote] is told each chunk
     * changed, and whether your map had nothing of it before (or only from before the season).
     */
    internal fun merge(
        pixels: IntArray, picture: IntArray, unexploredOnly: Boolean, old: java.util.BitSet? = null, taken: java.util.BitSet? = null,
        wrote: ((Int, Boolean) -> Unit)? = null,
    ): ChunkCount {
        taken?.clear()
        val changed = java.util.BitSet(CHUNKS * CHUNKS)
        val had = java.util.BitSet(CHUNKS * CHUNKS)
        for (i in pixels.indices) {
            val chunk = chunkOf(i)
            if (pixels[i] ushr 24 != 0) had.set(chunk)
            val colour = picture[i]
            if (colour ushr 24 == 0) continue
            // Your own explored pixel, which a fill of only unexplored chunks leaves as it is, unless
            // its chunk is from before the season.
            val yours = unexploredOnly && pixels[i] ushr 24 != 0
            val wasTaken = yours && old?.get(chunk) == true
            if (pixels[i] == colour) {
                if (!yours || wasTaken) taken?.set(i)
                continue
            }
            if (yours && !wasTaken) continue
            pixels[i] = colour
            taken?.set(i)
            changed.set(chunk)
        }
        // Each chunk changed, and whether your map had nothing of it before (or only from before the season).
        if (wrote != null) {
            var chunk = changed.nextSetBit(0)
            while (chunk >= 0) {
                wrote(chunk, !had.get(chunk) || old?.get(chunk) == true)
                chunk = changed.nextSetBit(chunk + 1)
            }
        }
        val updated = changed.clone() as java.util.BitSet
        updated.and(had)
        return ChunkCount(new = changed.cardinality() - updated.cardinality(), updated = updated.cardinality())
    }

    /** The chunks [picture] has anything in. */
    internal fun chunksOf(picture: IntArray): Set<Int> = HashSet<Int>().also { for (i in picture.indices) if (picture[i] ushr 24 != 0) it += chunkOf(i) }

    /** The chunk (index `z * 32 + x`) of pixel [i] of a region's picture. */
    internal fun chunkOf(i: Int) = (i / JourneyMapFiles.REGION shr 4) * CHUNKS + (i % JourneyMapFiles.REGION shr 4)

    // ---- running an edit ----

    /**
     * A job of [kind]; [session] for a download. Or, with no job, why it can't start, to tell you:
     * the map busy ([RegionJob.busy]), no map folder, not in a world, or no folder for its copies.
     */
    internal fun begin(kind: RegionJob.Kind, session: Session?, dimension: String, keepInCache: Boolean = false): Pair<Job?, String?> {
        if (job != null || RegionJob.busy() != null) {
            return null to (RegionJob.busy() ?: Ui.text("skysmapexposer.download.something_already_being_written"))
        }
        val folder = JourneyMapFiles.dayFolder(dimension) ?: return null to Ui.text("skysmapexposer.edit.journeymap_has_no_map")
        Minecraft.getInstance().player ?: return null to Ui.text("skysmapexposer.common.not_in_world")
        // Each edit's copies go into a batch of their own, so it can be put back in one go.
        Backups.forget()
        val started = Job(kind, session, dimension, folder)
        started.backups = try {
            Backups.batchFolder(started.label, Backups.Origin(dimension, MapLayers.SURFACE, folder, Backups.server()))
        } catch (e: java.io.IOException) {
            // Nothing is changed without its copy, so nothing is changed at all: said in a few words,
            // the full error logged.
            Log.warn("{}: could not make the folder for its copies: {}", started.title, e.toString())
            return null to Ui.text("skysmapexposer.edit.couldnt_make_copies_folder", SkippedRegions.whyNotCopied(e))
        } ?: return null to Ui.text("skysmapexposer.common.no_copies_folder")
        if (keepInCache && JourneyMapCacheWrites.working) {
            started.cache = JourneyMapCacheFiles.placeOf(dimension)?.let { JourneyMapCacheWrites.Batch(it, started.backups) }
        }
        job = started.also { RegionJob.last = it }
        return started to null
    }

    /** Hands [edit] to the client thread; false once cancelled. */
    internal fun queue(job: Job, edit: Edit): Boolean {
        // The cache's writing keeps up, or the finding waits for it: a region's columns take memory.
        while (!job.cancelled && (job.cache?.pending ?: 0) > MAX_CACHE_BEHIND) Thread.sleep(50)
        return job.hand(edit)
    }

    /** Leaving a world: the edit stops and what was waiting is dropped. */
    fun forget() {
        val running = job ?: return
        running.cancel()
        job = null
        val noted = running.whenLeft()
        // Writes already handed over finish; what they changed shows when you come back. They hand
        // the chunk cache their columns: only after them is it closed, what it has written, and its thread ended.
        if (!running.closing) {
            running.writer.execute {
                // What the game thread did not get to: the lamps and records of what is in the files now. A
                // region JourneyMap held is not: it was never handed what changed.
                while (true) {
                    val done = running.written.poll() ?: break
                    if (done.before == null && done.failed == null) Log.guarded("Could not note a region written while leaving") { done.edit.wrote?.invoke() }
                }
                Log.guarded("Could not save what was written while leaving") { running.records?.saveLate() }
                running.cache?.close { chunks -> if (chunks > 0) Log.info("{}: {} chunks kept in JourneyMap's chunk cache before leaving", running.title, chunks) }
                Log.guarded("Could not note the download you left for undo", noted)
            }
            running.writer.shutdown()
        } else Log.guarded("Could not note the download you left for undo", noted)
        RegionJob.last = null
        if (running.waiting.isNotEmpty()) Log.info("{} region(s) of JourneyMap's map were still open in JourneyMap and were not changed", running.waiting.size)
    }

    /**
     * Client thread, every tick: tells JourneyMap about regions the writer finished, hands it the next
     * one (keeping at most [MAX_WRITING] in hand, as each holds a region's pixels), and retries
     * waiting ones every so often. An error stops the job, not the game, as on Xaero's map.
     */
    fun tick() {
        val running = job ?: return
        if (running.closing) {
            if (closed(running)) end(running)
            return
        }
        if (running.crashed) return drain(running)
        TickGuard.run(running.title, { why ->
            running.crashed = true
            running.stopOnError(why)
        }) { tick(running) }
    }

    /**
     * Stopped by an error: nothing more is handed over, nor told to JourneyMap (its internals may be
     * what failed), but the job only ends once the writer is done, so nothing else writes alongside
     * it. What the writer still finishes is in the files, backed up, and counted.
     */
    private fun drain(running: Job) {
        running.ready.clear()
        running.waiting.clear()
        running.next = null
        // Looked at first: a result is added before the count drops, so none is left behind.
        val idle = running.writing.get() == 0
        while (true) {
            val done = running.written.poll() ?: break
            done.failed?.let { running.skipped.add(done.edit.regionX, done.edit.regionZ, it) }
            // A region JourneyMap held is only changed by handing it to JourneyMap, which is not done now.
            if (done.before == null) {
                running.counted(done.changed)
                if (done.failed == null) done.edit.wrote?.invoke()
            }
        }
        if (idle) finish(running)
    }

    private fun tick(running: Job) {
        while (true) afterWrite(running, running.written.poll() ?: break)
        val now = System.currentTimeMillis()
        if (running.cancelled) {
            // It stops after what the writer has, as Xaero's map stops after the region it is on:
            // regions handed over but not begun, and those waiting for JourneyMap, are let go.
            running.ready.clear()
            running.waiting.values.removeIf { (edit) -> !edit.begun }
            running.next = null
        } else {
            if (running.writing.get() < MAX_WRITING) (running.next ?: running.ready.poll())?.let { edit ->
                // New land it only just let go of is not in the file yet, nor in the copy that would be made of it.
                running.next = edit.takeIf { !JourneyMapFiles.isInFile(running.folder.parent, it.regionX, it.regionZ) && !JourneyMapFiles.held(running.folder.parent, it.regionX, it.regionZ) }
                if (running.next == null) change(running, edit)
            }
        }
        if (running.waiting.isNotEmpty() && now - running.retriedAt > RETRY_MS) {
            running.retriedAt = now
            for ((at, waited) in running.waiting.entries.toList()) {
                val (edit, since) = waited
                if (JourneyMapFiles.isInFile(running.folder.parent, edit.regionX, edit.regionZ)) {
                    running.waiting.remove(at)
                    write(running, edit)
                } else if (JourneyMapFiles.held(running.folder.parent, edit.regionX, edit.regionZ) && writeHeld(running, edit)) {
                    // Opened again since.
                    running.waiting.remove(at)
                } else if (now - since > WAIT_MS) {
                    running.waiting.remove(at)
                    running.skipped.add(edit.regionX, edit.regionZ, KEPT_OPEN)
                }
            }
        }
        val handedAll = running.found && running.ready.isEmpty() && running.next == null && running.writing.get() == 0 && running.written.isEmpty()
        if (handedAll && running.waiting.isEmpty()) return finish(running)
        // Only regions JourneyMap holds are left: the edit isn't over until it lets go.
        running.waitingFor = if (handedAll) Ui.plural("skysmapexposer.edit.waiting_for_journeymap_let", running.waiting.size, running.title) else null
    }

    private fun change(job: Job, edit: Edit) {
        job.done.incrementAndGet()
        edit.prepare?.invoke()
        if (JourneyMapFiles.held(job.folder.parent, edit.regionX, edit.regionZ)) {
            // Open in JourneyMap: changed in its memory, shown at once and saved by it, as Xaero's
            // regions are refreshed while its map is open. Waits only if this JourneyMap will not take it.
            if (writeHeld(job, edit)) return
            // Each waiting edit holds a region's pixels; past a few, the rest are named as skipped.
            if (job.waiting.size < MAX_WAITING) job.waiting[edit.regionX to edit.regionZ] = edit to System.currentTimeMillis()
            else job.skipped.add(edit.regionX, edit.regionZ, KEPT_OPEN)
            return
        }
        write(job, edit)
    }

    /**
     * On the writer thread: changes the region's file, after a backup, if [Edit.apply] changes
     * anything; [afterWrite] then tells JourneyMap on the game thread.
     */
    private fun write(job: Job, edit: Edit) {
        job.writing.incrementAndGet()
        job.writer.execute {
            val file = JourneyMapFiles.regionFile(job.folder, edit.regionX, edit.regionZ)
            val result = try {
                val pixels = JourneyMapFiles.read(file)
                if (pixels == null) {
                    Written(edit, null, failed = UNREADABLE)
                } else {
                    val was = pixels.copyOf()
                    val visited = visitedIn(job, edit)
                    val changed = edit.apply(pixels, file)
                    val notCopied = if (changed.any) backedUp(job) { seeTo(job, file, was, visited) { Backups.copyAside(file.parent, job.backups, file.fileName.toString()) } } else null
                    if (notCopied != null) {
                        Written(edit, null, failed = notCopied)
                    } else {
                        // The cache only beside a region copied first: its list of chunks goes in the
                        // same batch, and a batch with no region copy is deleted at the end, list and all.
                        if (changed.any) {
                            JourneyMapFiles.write(file, pixels)
                            keepInCache(edit, pixels)
                        }
                        Written(edit, pixels.takeIf { changed.any }, changed, was = was)
                    }
                }
            } catch (e: Exception) {
                notChanged(edit, e)
            }
            // Added before the count drops, so the job never looks finished with a result unread.
            job.written.add(result)
            job.writing.decrementAndGet()
        }
    }

    /** On the writer thread, before [edit] is applied, which changes the records: whose land its region has. */
    private fun visitedIn(job: Job, edit: Edit) = VisitedLand.of(job.records, job.dimensionId, edit.regionX, edit.regionZ, job.folder, job.sure)

    /**
     * On the writer thread: region [file], whose picture was [was], copied by [copy]; or only noted, if it has no land you
     * were in ([visited]) and this is no undo, or you said to go on without room for its copy ([NotCopied]). Once for each job.
     */
    private fun seeTo(job: Job, file: Path, was: IntArray, visited: VisitedLand, copy: () -> Unit) {
        val region = file.fileName.toString()
        if (Backups.isSeenTo(job.backups, region)) return
        val size = if (Files.exists(file)) Files.size(file) else 0L
        // One with no file is noted as such by [copy].
        val nothing = Files.notExists(file) && was.none { it ushr 24 != 0 }
        fun copyWithRecords() {
            copy()
            visited.then?.write(job.backups, region)
        }
        when {
            nothing -> copyWithRecords()
            !job.isUndo && !visited.worthCopying(JourneyMapFiles.landIn(was)) ->
                NotCopied.write(job.backups, region, if (job.clears) NotCopied.Why.TAKEN_OFF else NotCopied.Why.NOT_VISITED)
            Backups.withoutRoom(size) -> NotCopied.write(job.backups, region, NotCopied.Why.NO_ROOM)
            else -> copyWithRecords()
        }
    }

    /** On the writer thread: [copy] made; null once it is, else why the region is skipped, as on Xaero's map. */
    private fun backedUp(job: Job, copy: () -> Unit): String? = try {
        copy()
        job.copied(job.backups.fileName.toString())
        null
    } catch (e: Exception) {
        Log.warn("Could not back up a region of JourneyMap's map: {}", e.toString())
        SkippedRegions.notBackedUp(SkippedRegions.whyNotCopied(e))
    }

    /** On the writer thread: [edit] failed with [e], so its region is left as it was and named at the end. */
    private fun notChanged(edit: Edit, e: Exception): Written {
        Log.warn("Could not change JourneyMap's region {}, {}: {}", edit.regionX, edit.regionZ, e.toString())
        return Written(edit, null, failed = SkippedRegions.notChanged(e))
    }

    /** Client thread: a region the writer finished, told to JourneyMap; one it could not change is named at the end. */
    private fun afterWrite(job: Job, done: Written) {
        val edit = done.edit
        done.failed?.let { return job.skipped.add(edit.regionX, edit.regionZ, it) }
        // Nothing to change: the region is already as this would make it.
        val pixels = done.pixels ?: return edit.wrote?.invoke() ?: Unit
        done.before?.let { before -> return afterHeld(job, edit, before, pixels, done.native, done.changed) }
        // JourneyMap may have opened the region while it was being written, from the file as it was:
        // handed what changed, or it would save the old one over the file; not over what it has drawn
        // there since ([JourneyMapFiles.handOver]). If it will not take it,
        // the region is named as written but kept open, as it may yet be saved over; its copy stays
        // for an undo. The rest is told of the file either way, so it matches what is on the drive.
        val holder = JourneyMapFiles.heldToChange(job.folder.parent, job.dimensionId, edit.regionX, edit.regionZ)
        if (holder != null && !JourneyMapFiles.handOver(holder, done.was ?: pixels, pixels)) job.skipped.add(edit.regionX, edit.regionZ, WRITTEN_KEPT_OPEN)
        else {
            job.counted(done.changed)
            edit.wrote?.invoke()
        }
        JourneyMapFiles.written(job.dimensionId, job.folder, edit.regionX, edit.regionZ, exists = true)
        JourneyMapTerrain.changed(job.dimensionId, edit.regionX, edit.regionZ)
    }

    /**
     * Changes a region JourneyMap holds, in its memory, after a backup of it as held; false if that
     * cannot be done here. Its picture is read here; the change and the backup are made on the
     * writer thread, and [afterHeld] hands JourneyMap the result.
     */
    private fun writeHeld(job: Job, edit: Edit): Boolean {
        // Held, but not its day picture: nothing of JourneyMap's would be written over the file.
        val holder = JourneyMapFiles.heldToChange(job.folder.parent, job.dimensionId, edit.regionX, edit.regionZ)
            ?: return true.also { write(job, edit) }
        if (!JourneyMapFiles.canReplace(holder)) return false
        val before = JourneyMapFiles.pixelsOf(holder) ?: return false
        job.writing.incrementAndGet()
        job.writer.execute {
            val file = JourneyMapFiles.regionFile(job.folder, edit.regionX, edit.regionZ)
            val result = try {
                val pixels = before.copyOf()
                val visited = visitedIn(job, edit)
                val changed = edit.apply(pixels, file)
                val notCopied = if (changed.any) backedUp(job) { seeTo(job, file, before, visited) { JourneyMapFiles.backUpHeld(before, job.backups.resolve(file.fileName)) } } else null
                if (notCopied != null) {
                    Written(edit, null, failed = notCopied)
                } else {
                    // As in [write]: the cache only once the region is copied, never for one skipped.
                    if (changed.any) keepInCache(edit, pixels)
                    Written(edit, pixels.takeIf { changed.any }, changed, before = before, native = if (changed.any) JourneyMapFiles.toNative(pixels) else null)
                }
            } catch (e: Exception) {
                notChanged(edit, e)
            }
            job.written.add(result)
            job.writing.decrementAndGet()
        }
        return true
    }

    /**
     * Client thread: a held region's change ([pixels], made from [before]; [native] the same as the game
     * holds pictures) handed to JourneyMap, only where JourneyMap has drawn nothing since. If it let
     * go of the region meanwhile, its file is changed instead, once that has what it drew ([JourneyMapFiles.isInFile]).
     */
    private fun afterHeld(job: Job, edit: Edit, before: IntArray, pixels: IntArray, native: IntArray?, changed: ChunkCount) {
        val holder = JourneyMapFiles.heldToChange(job.folder.parent, job.dimensionId, edit.regionX, edit.regionZ)
        // Its columns are in the chunk cache already.
        if (holder == null || JourneyMapFiles.pixelsOf(holder) == null) {
            // Not before JourneyMap has saved what it drew there last.
            job.waiting[edit.regionX to edit.regionZ] = Edit(edit.regionX, edit.regionZ, begun = true, wrote = edit.wrote, apply = edit.apply) to System.currentTimeMillis()
            return
        }
        val replaced = JourneyMapFiles.handOver(holder, before, pixels, native)
        // JourneyMap would not take it: listed as kept open, never dropped without a word. Its
        // backup stays, and a later download fills it in once JourneyMap lets the region go.
        if (!replaced) return job.skipped.add(edit.regionX, edit.regionZ, KEPT_OPEN)
        job.counted(changed)
        edit.wrote?.invoke()
        JourneyMapTerrain.changed(job.dimensionId, edit.regionX, edit.regionZ)
    }

    /** Where the lamps [job] changes in region ([rx], [rz]) are kept for an undo ([JourneyMapLights.note]): beside its copy of the region, or nowhere if it has none. */
    internal fun keptIn(job: Job, rx: Int, rz: Int): Path? =
        job.backups.takeIf { Backups.hasFirstCopy(it, JourneyMapFiles.regionFile(job.folder, rx, rz).fileName.toString()) }

    private fun keepInCache(edit: Edit, pixels: IntArray) {
        try {
            edit.cache?.invoke(pixels)
        } catch (e: Exception) {
            Log.warn("Could not keep JourneyMap's region {}, {} in its chunk cache: {}", edit.regionX, edit.regionZ, e.toString())
        }
    }

    /**
     * Nothing is left to write into the map: the job ends ([end]) once the chunk cache has what it was
     * handed too, whether or not that went well. Undone before then, what was still on its way there
     * would go in after the undo.
     */
    private fun finish(job: Job) {
        job.writer.shutdown()
        // A copy with no regions in it would only be in the way of the next restore: gone once the cache is done with it.
        val dropIfEmpty = { if (!Backups.hasCopies(job.backups)) runCatching { job.backups.toFile().deleteRecursively() } }
        val cache = job.cache
        if (cache == null) {
            dropIfEmpty()
            return end(job)
        }
        job.closing = true
        job.cacheSince = System.currentTimeMillis()
        job.waitingFor = Ui.text("skysmapexposer.edit.filling_other_maps", job.title)
        cache.close { chunks ->
            try {
                if (chunks > 0) Log.info("{}: {} chunks kept in JourneyMap's chunk cache, for saving terrain files", job.title, chunks)
                dropIfEmpty()
            } finally {
                job.cacheOver = true
            }
        }
    }

    /** Whether the chunk cache is done with [job]; or it has got no further in [CACHE_STUCK_MS], for the map never to stay busy for good. */
    private fun closed(job: Job): Boolean {
        if (job.cacheOver) return true
        val left = job.cache?.pending ?: 0
        val now = System.currentTimeMillis()
        if (left != job.cacheLeft) {
            job.cacheLeft = left
            job.cacheSince = now
        }
        if (now - job.cacheSince < CACHE_STUCK_MS) return false
        Log.warn("{}: JourneyMap's chunk cache is taking too long; not waited for any more", job.title)
        // An undo from here on must have the last word.
        job.cache?.abandon()
        Ui.notice(Ui.text("skysmapexposer.edit.other_maps_not_filled", job.title))
        return true
    }

    /** The job's end line ([RegionJob.end]), unless it ended before writing. */
    private fun end(job: Job) {
        this.job = null
        job.waitingFor = null
        // What it took off regions JourneyMap holds is only in memory so far.
        if (job.isUndo) JourneyMapFiles.saveHeld()
        job.end()
    }

    internal const val CHUNKS = JourneyMapFiles.REGION / 16
    private val UNREADABLE get() = Ui.text("skysmapexposer.edit.unreadable")
    private const val QUEUE = 4
    private const val MAX_WAITING = 32
    private const val RETRY_MS = 2_000L
    /** Regions handed to the writer and not yet back, at most: each holds a region's pixels. */
    private const val MAX_WRITING = 2
    /** How long a region may stay open in JourneyMap before it is skipped, as Xaero's wait for a region to load. */
    private const val WAIT_MS = 60_000L
    private val KEPT_OPEN get() = Ui.text("skysmapexposer.edit.kept_open")
    private val WRITTEN_KEPT_OPEN get() = Ui.text("skysmapexposer.edit.written_kept_open")
    private const val MAX_CACHE_BEHIND = 3
    /** One region into the chunk cache takes seconds at the most, or as long as JourneyMap is waited for there. */
    private const val CACHE_STUCK_MS = 120_000L
}
