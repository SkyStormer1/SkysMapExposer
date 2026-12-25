package com.skystormer.skysmapexposer.sharing

import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Ui
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * A terrain file being saved ([SharedTerrain]), the same on every map: the checks before it starts
 * ([save]), the file ([write], [end], [fail]), how it goes above the hotbar ([tick]) and on the
 * map's status line ([status]), Stop saving ([cancel]) and the line it ends with. Each map only
 * reads its own regions, packs them and hands them over. One save at a time.
 */
class TerrainSave private constructor(private val regions: Int, private val file: Path, private val part: Path, private val out: DataOutputStream) {

    /** Regions gone through so far, written or not, of [regions]: set by the map as it reads them. */
    @Volatile var done = 0

    /** Set once it has ended: saved, stopped, failed, or left with the world. */
    @Volatile var ended = false
        private set

    private var chunks = 0

    /**
     * Writes region ([regionX], [regionZ]), [count] chunks packed as [batch], into the file; throws
     * once the save has ended or the drive is nearly full. One thread at a time.
     */
    @Synchronized
    fun write(regionX: Int, regionZ: Int, count: Int, batch: ByteArray) {
        if (ended) throw IOException("stopped")
        if (SharedTerrain.nearlyFull()) throw IOException(Ui.text("skysmapexposer.edit.drive_nearly_full"))
        SharedTerrain.writeRegion(out, regionX, regionZ, count, batch)
        chunks += count
    }

    /**
     * Every region written: the file kept and said in chat, with the [oldLeftOut] old-season chunks
     * the [notLoaded] regions Xaero did not load and the [unread] chunks JourneyMap has but that could not be
     * read, all left out; or, with nothing in it, dropped and said why. Nothing once it has ended.
     */
    fun end(oldLeftOut: Int, notLoaded: Int = 0, unread: Int = 0) {
        val size = try {
            close(keep = true) ?: return
        } catch (e: Exception) {
            Log.error("Could not save terrain to $part", e)
            return stopped(e.said)
        }
        if (size < 0) return tell(SharedTerrain.nothingSaved(oldLeftOut, notLoaded) + SharedTerrain.unreadNote(unread))
        Log.info("Saved the terrain of {} chunks ({} bytes, {} old-season chunks left out) to {}", chunks, size, oldLeftOut, file)
        notice(Ui.plural("skysmapexposer.edit.saved_terrain_chunks", chunks, file.fileName, SharedTerrain.size(size)))
        Ui.tell(SharedTerrain.savedMessage(chunks, file, size, oldLeftOut, SharedTerrain.notLoadedNote(notLoaded) + SharedTerrain.unreadNote(unread)))
    }

    /** Stopped part way for [why]: nothing of it is kept. Nothing once it has ended. */
    fun fail(why: String) {
        close(keep = false) ?: return
        stopped(why)
    }

    /** [fail] for an error, in full in the log. */
    fun fail(e: Throwable) {
        if (ended) return
        Log.error("Could not save terrain to $part", e)
        fail(e.said)
    }

    private fun stopped(why: String) {
        Log.info("Saving terrain to {} stopped: {}", file, why)
        tell(Ui.text("skysmapexposer.edit.saving_stopped", why))
    }

    /** Ends it, once: the file kept ([keep], and anything in it), its size; else dropped, -1. Null if it had ended. */
    @Synchronized
    private fun close(keep: Boolean): Long? {
        if (ended) return null
        ended = true
        if (current === this) current = null
        var kept = false
        try {
            out.close()
            if (!keep || chunks == 0) return -1L
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING)
            kept = true
            return Files.size(file)
        } catch (e: Exception) {
            if (keep) throw e
            return -1L
        } finally {
            if (!kept) runCatching { Files.deleteIfExists(part) }
        }
    }

    private fun progress() = Ui.text("skysmapexposer.shared.region", minOf(done + 1, regions), regions)

    /**
     * What a map will save: the chunks of [area] ([SharedTerrain.fileArea]) in [regions] regions,
     * and how it starts reading them ([read]) once the file is begun.
     */
    class Plan(val dimensionId: String, val layer: Int, val area: ShareFormat.Area, val regions: Int, val read: (TerrainSave) -> Unit)

    companion object {
        @Volatile
        private var current: TerrainSave? = null

        /** Whether a file is being saved, for the menus' Stop saving. */
        val busy: Boolean get() = current != null

        /**
         * Starts saving what [plan] gives (or says why there is nothing), the same on every map: not
         * while another file is being saved, nor without room on the drive for it; anything over
         * [SharedTerrain.WARN_SIDE] chunks a side comes back as a warning to confirm, unless
         * [confirmed]. Client thread.
         */
        fun save(confirmed: Boolean, plan: () -> Pair<Plan?, String?>): SharedTerrain.Answer {
            if (current != null) return SharedTerrain.Answer(Ui.text("skysmapexposer.edit.map_already_being_saved"))
            val (what, why) = plan()
            what ?: return SharedTerrain.Answer(why!!)
            val area = what.area
            SharedTerrain.noRoom(what.regions)?.let { return SharedTerrain.Answer(it) }
            if (!confirmed) SharedTerrain.bigWarning(area.width, area.height, what.regions)?.let { return SharedTerrain.Answer(it, confirm = true) }
            val save = try {
                val (file, part) = SharedTerrain.newFile(what.dimensionId, area)
                val out = DataOutputStream(BufferedOutputStream(Files.newOutputStream(part)))
                try {
                    SharedTerrain.startFile(out, ChatShare.me(), what.dimensionId, what.layer, area)
                } catch (e: Exception) {
                    out.close()
                    Files.deleteIfExists(part)
                    throw e
                }
                TerrainSave(what.regions, file, part, out)
            } catch (e: Exception) {
                return couldNotStart(e)
            }
            current = save
            Log.info("Saving the terrain of {} regions (cave layer {}) to {}", what.regions, what.layer, save.file)
            try {
                what.read(save)
            } catch (e: Exception) {
                // Not left busy with its .part file open: dropped, as if it had never started.
                save.close(keep = false)
                return couldNotStart(e)
            }
            return SharedTerrain.Answer(Ui.text("skysmapexposer.edit.saving_terrain_chunks_file", area.width, area.height))
        }

        private fun couldNotStart(e: Exception): SharedTerrain.Answer {
            Log.error("Could not start saving terrain to a file", e)
            return SharedTerrain.Answer(Ui.text("skysmapexposer.edit.could_not_save_shared", e.said))
        }

        /** Stop saving, from the menu or `terrain cancel`: nothing of the file is kept. The one line to say. */
        fun cancel(): String {
            val save = current ?: return Ui.text("skysmapexposer.menu.no_terrain_file_being")
            save.close(keep = false)
            Log.info("Saving terrain to {} cancelled", save.file)
            return Ui.text("skysmapexposer.menu.stopped_saving_terrain_file").also(::notice)
        }

        /** Leaving a world: a half-saved file is no use. */
        fun forget() {
            current?.close(keep = false)
            notice = null
        }

        /** The last thing said about a save, on the map's status line until [noticeUntil]. */
        @Volatile private var notice: String? = null
        @Volatile private var noticeUntil = 0L

        private fun notice(line: String) {
            notice = line
            noticeUntil = System.currentTimeMillis() + NOTICE_MILLIS
        }

        /** Says [message] in chat and, for a while, on the map's status line. Any thread. */
        fun tell(message: String) {
            notice(message)
            Ui.tell(message)
        }

        /** The map's status line: how the save goes, else what was last said of one, for a while. */
        fun status(): String? {
            current?.let { return Ui.text("skysmapexposer.edit.saving_terrain_file_right", it.progress()) }
            return notice?.takeIf { System.currentTimeMillis() < noticeUntil }
        }

        private var ticks = 0

        /** Each client tick: how the save goes, above the hotbar every 2 s. */
        fun tick() {
            val save = current ?: return
            if (++ticks % 40 == 0) Ui.progress(Ui.text("skysmapexposer.edit.saving_terrain", save.progress()))
        }

        private const val NOTICE_MILLIS = 10_000L
    }
}
