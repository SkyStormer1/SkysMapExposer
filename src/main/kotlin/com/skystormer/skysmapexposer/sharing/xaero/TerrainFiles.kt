package com.skystormer.skysmapexposer.sharing.xaero

import com.skystormer.skysmapexposer.download.xaero.BlueMapDownload
import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.Ui
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import com.skystormer.skysmapexposer.sharing.ShareFormat.Step
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Sharing terrain by file on Xaero's map, as chat ([com.skystormer.skysmapexposer.sharing.ChatShare]) is far
 * too small for it: the chunks picked on the world map are saved, every block exactly as Xaero keeps
 * it, to a [SharedTerrain] file for you to send however you like. Whoever gets it drops it onto
 * their game window, and picks whether it fills only the chunks they have never mapped or replaces
 * their own map there too; each region is backed up just before it is changed
 * ([BlueMapDownload.startShared]). Regions are read back one at a time as they are written into the
 * map, so a big file is never all in memory.
 */
object TerrainFiles {

    /** Regions packed but not yet in the file; reading waits while this many are. */
    private const val QUEUED = 2
    /** Regions of an opened file read ahead of the one being written into your map. */
    private const val AHEAD = 2

    // ---- saving ----

    private class Saving(val reader: TerrainFormat.RegionReader, val part: Path, val file: Path, val out: DataOutputStream) {
        var ticks = 0
        /** Regions in the file so far, and still to go in; both counted on [worker]. */
        val regions = AtomicInteger()
        val queued = AtomicInteger()
        @Volatile var error: Exception? = null
        @Volatile var cancelled = false
    }

    /**
     * Packing a region and writing it to the file, and reading an opened file's regions back:
     * slow, and none of it needs Xaero, so it is done here rather than on the client thread.
     */
    private val worker = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer map file"))

    private var saving: Saving? = null

    val busy: Boolean get() = saving != null

    /**
     * Starts saving the terrain of the chunks of [wanted] (inclusive), or of the whole map of the
     * dimension shown when null, to a file. Anything over [SharedTerrain.WARN_SIDE] chunks a side
     * comes back as a warning to confirm, unless [confirmed]; it never starts without room for it.
     */
    fun save(wanted: ShareFormat.Area?, confirmed: Boolean): SharedTerrain.Answer {
        if (saving != null) return SharedTerrain.Answer(Ui.text("skysmapexposer.edit.map_already_being_saved"))
        val me = Minecraft.getInstance().player?.gameProfile?.name() ?: "?"
        val (reader, why) = TerrainFormat.RegionReader.plan(me, wanted)
        reader ?: return SharedTerrain.Answer(why!!)
        val area = reader.area
        SharedTerrain.noRoom(reader.batches)?.let { return SharedTerrain.Answer(it) }
        if (!confirmed) SharedTerrain.bigWarning(area.width, area.height, reader.batches)?.let { return SharedTerrain.Answer(it, confirm = true) }
        return SharedTerrain.Answer(try {
            val (file, part) = SharedTerrain.newFile(reader.dimensionId, area)
            val out = DataOutputStream(BufferedOutputStream(Files.newOutputStream(part)))
            SharedTerrain.startFile(out, me, reader.dimensionId, reader.layer, area)
            saving = Saving(reader, part, file, out)
            Log.info("Saving the terrain of {} regions (cave layer {}) to {}", reader.batches, reader.layer, file)
            Ui.text("skysmapexposer.edit.saving_terrain_chunks_file", area.width, area.height)
        } catch (e: Exception) {
            Log.error("Could not start saving terrain to a file", e)
            Ui.text("skysmapexposer.edit.could_not_save_shared", e.message ?: e.javaClass.simpleName)
        })
    }

    /** The last thing said about a save, shown on the world map until [noticeUntil]. */
    private var notice: String? = null
    private var noticeUntil = 0L

    /** Says [message] on the action bar and, for a while, on the world map, where the action bar does not show. */
    fun tell(message: String) {
        notice = message
        noticeUntil = System.currentTimeMillis() + NOTICE_MILLIS
        Ui.say(message)
    }

    /** The line on the world map: how a save is going, else what was last said about one, for a while. */
    fun status(): String? {
        saving?.let { return Ui.text("skysmapexposer.edit.saving_terrain_file_right", it.reader.progress) }
        return notice?.takeIf { System.currentTimeMillis() < noticeUntil }
    }

    private const val NOTICE_MILLIS = 10_000L

    fun cancel(): Boolean {
        val current = saving ?: return false
        abandon(current)
        Log.info("Saving terrain to {} cancelled", current.file)
        return true
    }

    private fun abandon(current: Saving) {
        saving = null
        current.cancelled = true
        current.reader.close()
        worker.execute {
            runCatching { current.out.close() }
            runCatching { Files.deleteIfExists(current.part) }
        }
    }

    private fun fail(current: Saving, message: String) {
        abandon(current)
        tell(Ui.text("skysmapexposer.edit.saving_stopped", message))
        Log.info("Saving terrain stopped: {}", message)
    }

    /**
     * Your map is read on the client thread, where Xaero keeps it, in thin slices: one each frame
     * ([frame], from the HUD), so it never holds up a frame for long; or, while no frame has come
     * for a while (the HUD hidden with F1), a slice each tick.
     */
    private const val FRAME_BUDGET = 1_000_000L
    private const val TICK_BUDGET = 2_000_000L
    private const val FRAMES_GONE = 250_000_000L
    private var framedAt = 0L

    /** Each frame, from the HUD: a slice of reading. */
    fun frame() {
        val current = saving ?: return
        framedAt = System.nanoTime()
        advance(current, FRAME_BUDGET)
    }

    fun tick() {
        val current = saving ?: return
        current.ticks++
        current.error?.let { e ->
            Log.error("Could not save terrain to ${current.part}", e)
            return fail(current, Ui.text("skysmapexposer.edit.could_not_write_file", e.message ?: e.javaClass.simpleName))
        }
        if (current.ticks % 40 == 0) Ui.say(Ui.text("skysmapexposer.edit.saving_terrain", current.reader.progress))
        if (System.nanoTime() - framedAt > FRAMES_GONE) advance(current, TICK_BUDGET)
    }

    private fun advance(current: Saving, budget: Long) {
        if (current.error != null) return
        // The file is behind: let it catch up rather than hold more packed regions in memory.
        if (current.queued.get() >= QUEUED) return
        current.reader.budget = budget
        when (val step = current.reader.next()) {
            is Step.Waiting -> {}
            is Step.Failed -> fail(current, step.message)
            is Step.Done -> finish(current)
            is Step.Ready -> {
                val (rx, rz) = current.reader.regionsOf(step.batch).single()
                current.queued.incrementAndGet()
                worker.execute {
                    try {
                        if (current.error == null && !current.cancelled) {
                            if (SharedTerrain.nearlyFull()) throw java.io.IOException(Ui.text("skysmapexposer.edit.drive_nearly_full"))
                            SharedTerrain.writeRegion(current.out, rx, rz, step.count, step.bytes)
                            current.regions.incrementAndGet()
                        }
                    } catch (e: Exception) {
                        current.error = e
                    } finally {
                        current.queued.decrementAndGet()
                    }
                }
            }
        }
    }

    private fun finish(current: Saving) {
        saving = null
        val chunks = current.reader.count
        val skipped = current.reader.skippedRegions
        val old = current.reader.oldChunks
        worker.execute {
            val size = try {
                current.out.close()
                current.error?.let { throw it }
                if (chunks == 0) {
                    Files.deleteIfExists(current.part)
                    -1L
                } else {
                    Files.move(current.part, current.file, StandardCopyOption.REPLACE_EXISTING)
                    Files.size(current.file)
                }
            } catch (e: Exception) {
                Log.error("Could not save terrain to ${current.part}", e)
                runCatching { Files.deleteIfExists(current.part) }
                Minecraft.getInstance().execute { tell(Ui.text("skysmapexposer.edit.saving_stopped_could_not", e.message ?: e.javaClass.simpleName)) }
                return@execute
            }
            Minecraft.getInstance().execute { saved(current, chunks, skipped, old, size) }
        }
    }

    private fun saved(current: Saving, chunks: Int, skipped: Int, old: Int, size: Long) {
        if (size < 0) {
            tell(SharedTerrain.nothingSaved(old, Ui.text("skysmapexposer.edit.nothing_your_map_there")))
            return
        }
        notice = Ui.text("skysmapexposer.edit.saved_terrain_chunks", chunks, current.file.fileName, SharedTerrain.size(size))
        noticeUntil = System.currentTimeMillis() + NOTICE_MILLIS
        Log.info("Saved the terrain of {} chunks ({} regions, {} bytes, {} old-season chunks left out) to {}", chunks, current.regions.get(), size, old, current.file)
        val skippedNote = if (skipped > 0) Ui.text("skysmapexposer.edit.regions_xaero_did_not", skipped) else ""
        Minecraft.getInstance().player?.sendSystemMessage(SharedTerrain.savedMessage(chunks, current.file, size, old, skippedNote))
    }

    // ---- adding ----

    /**
     * Adds opened file [id] to your map; with [unexploredOnly], only into chunks you have never
     * mapped. Returns what to tell the player, or null when it has asked in chat instead.
     *
     * A file writes into the cave layer it was saved from. If the world map shows another layer of
     * that dimension, the import would work but show nothing there, so unless [confirmed] this asks
     * first.
     */
    fun add(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean = false): String? {
        val shown = XaeroWriter.shown().first
        if (!confirmed && shown != null && shown.dimensionId == file.dimensionId && shown.layer != file.layer) {
            val name = Ui.dimensionName(file.dimensionId) ?: file.dimensionId
            val command = "/mapexposer shared $id ${if (unexploredOnly) "blank" else "all"} confirm"
            Minecraft.getInstance().player?.sendSystemMessage(
                Component.translatable("skysmapexposer.edit.layer_mismatch", SharedTerrain.layerName(file.layer), name, SharedTerrain.layerName(shown.layer), SharedTerrain.layerName(file.layer))
                    .append(ChatButton.of(Ui.text("skysmapexposer.edit.add_anyway"), command, Ui.text("skysmapexposer.edit.adds", SharedTerrain.layerName(file.layer))))
            )
            return null
        }
        val unreadable = AtomicInteger()
        val ahead = ReadAhead(file, unreadable)
        val regions = file.entries.mapIndexed { index, entry -> Triple(entry.regionX, entry.regionZ) { ahead.get(index) } }
        return BlueMapDownload.startShared(regions, file.dimensionId, file.layer, file.from, unexploredOnly) {
            val count = unreadable.get()
            if (count == 0) "" else Ui.plural("skysmapexposer.edit.unreadable_regions", count)
        }
    }

    /**
     * Reads [file]'s regions on [worker], a few ahead of the one being written, so that the
     * client thread only ever picks up a region that is ready. Used on the client thread only.
     */
    private class ReadAhead(val file: SharedTerrain.Opened, val unreadable: AtomicInteger) {
        private val reads = HashMap<Int, Future<XaeroWriter.Pixels>>()

        /** Region [index], or null while it is still being read. */
        fun get(index: Int): XaeroWriter.Pixels? {
            for (i in index..minOf(index + AHEAD, file.entries.lastIndex)) {
                reads.getOrPut(i) { worker.submit(Callable { region(file, file.entries[i], unreadable) }) }
            }
            val read = reads.getValue(index)
            if (!read.isDone) return null
            reads.remove(index)
            return read.get()
        }
    }

    /** One region of [file], read when it is about to be written; nothing if it cannot be read, counted in [unreadable]. */
    private fun region(file: SharedTerrain.Opened, entry: SharedTerrain.Entry, unreadable: AtomicInteger): XaeroWriter.Pixels = try {
        TerrainFormat.SharedRegion(SharedTerrain.region(file, entry))
    } catch (e: Exception) {
        Log.error("Could not read region ${entry.regionX}_${entry.regionZ} of ${file.path}; left it out", e)
        unreadable.incrementAndGet()
        TerrainFormat.SharedRegion(SharedTerrain.Region(entry.regionX, entry.regionZ))
    }

    /** Leaving the server: a half-saved file is no use, and files opened there were for its map. */
    fun forget() {
        saving?.let(::abandon)
    }
}
