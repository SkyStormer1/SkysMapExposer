package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.network.chat.Component
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps each server's folder of copies under the size you set. The oldest copies go first, a whole batch at a time, once
 * nothing is being written into a map or put back. Nothing is too important to go, not even the newest undo, except a
 * batch in use ([hold]). Copies from before there was a limit only go once you said so in chat ([agree]).
 */
object BackupLimit {

    /** The sizes the slider goes through, in MB. 0 is no limit. */
    val STEPS = listOf(100, 250, 500, 1024, 2048, 3072, 5120, 7680, 10240, 15360, 20480, 0)

    /** The limit in bytes, or null for none. */
    val bytes: Long? get() = Config.backupLimitMb.takeIf { it > 0 }?.let { it * MB }

    /** Whether copies of [size] bytes are more than the limit by themselves. */
    fun isOver(size: Long, limit: Long? = bytes): Boolean = limit != null && size > limit

    // ---- batches in use ----

    private val held = HashMap<Path, Int>()

    /** Keeps [batch] from being deleted until it is let go of as often as it was held ([letGo]). */
    @Synchronized
    fun hold(batch: Path) {
        held.merge(plain(batch), 1, Int::plus)
    }

    @Synchronized
    fun letGo(batch: Path) {
        held.computeIfPresent(plain(batch)) { _, times -> (times - 1).takeIf { it > 0 } }
    }

    /**
     * The bytes of the batches in [root] that are in use, and so can't make room for others: above all what live sync copied
     * since you joined. Without those in [except]. Not on the client thread.
     */
    fun heldBytes(root: Path, except: Collection<Path> = emptyList()): Long {
        val here = plain(root)
        val left = except.mapTo(HashSet(), ::plain)
        val inUse = synchronized(this) { held.keys.filterTo(HashSet()) { it.parent == here } }
        PutBackWatch.batchIn(root)?.let { inUse.add(here.resolve(it)) }
        return inUse.filter { it !in left }.sumOf(::sizeOf)
    }

    /** How many bytes of new copies fit in [root] without one of them having to go right away, or null if there is no limit. As [heldBytes]. */
    fun room(root: Path, limit: Long? = bytes, except: Collection<Path> = emptyList()): Long? =
        limit?.let { (it - heldBytes(root, except)).coerceAtLeast(0L) }

    /**
     * Takes [batch] out of the folder by renaming it, unless it is in use, so nobody ever sees half of one. Where it is
     * now, to be deleted.
     */
    @Synchronized
    private fun claim(batch: Path): Path? {
        if (plain(batch) in held) return null
        val away = batch.resolveSibling(DELETING + batch.fileName)
        return try {
            Files.move(batch, away)
            away
        } catch (e: IOException) {
            Log.warn("Could not delete the copies in {} yet: {}", batch.fileName, e.toString())
            null
        }
    }

    private fun plain(path: Path) = path.toAbsolutePath().normalize()

    // ---- what is there, and what has to go ----

    /** One folder of copies. [old]: from before there was a limit. */
    class Batch(val name: String, val size: Long, val old: Boolean)

    /** What to delete, and what of the old copies would go too if you agree to it: how many, and how many bytes. */
    class Plan(val delete: List<String>, val askCount: Int, val askBytes: Long)

    /** The batches in [root]. A folder that is not one of this mod's is none, and is never touched. */
    internal fun batches(root: Path): List<Batch> = Backups.names(root).filter(BATCH::containsMatchIn).map { name ->
        val folder = root.resolve(name)
        Batch(name, sizeOf(folder), !Backups.Origin.knowsLimit(folder))
    }

    /**
     * What has to go of [batches], [total] bytes together, to come under [limit]. Those [inUse]
     * stay. Until you [agreed], old ones stay as well and don't count, so the new ones keep to the limit by themselves.
     */
    internal fun plan(batches: List<Batch>, total: Long, limit: Long?, inUse: Set<String>, agreed: Boolean): Plan {
        if (limit == null || total <= limit) return Plan(emptyList(), 0, 0L)
        fun oldestFirst(from: List<Batch>, size: Long): List<Batch> {
            var left = size
            return from.sortedBy { it.name }.filter { batch ->
                (left > limit && batch.name !in inUse).also { if (it) left -= batch.size }
            }
        }
        if (agreed) return Plan(oldestFirst(batches, total).map { it.name }, 0, 0L)
        val (old, new) = batches.partition { it.old }
        val asked = oldestFirst(batches, total).filter { it.old }
        return Plan(oldestFirst(new, total - old.sumOf { it.size }).map { it.name }, asked.size, asked.sumOf { it.size })
    }

    /** The bytes of every file in [folder]. One that goes away meanwhile counts for nothing. */
    internal fun sizeOf(folder: Path): Long = try {
        if (Files.notExists(folder)) 0L
        else Files.walk(folder).use { files -> files.mapToLong { f -> runCatching { if (Files.isRegularFile(f)) Files.size(f) else 0L }.getOrDefault(0L) }.sum() }
    } catch (e: Exception) {
        Log.warn("Could not look at the size of {}: {}", folder, e.toString())
        0L
    }

    /** What [tidy] did: what it deleted, and what it would have to ask you about. */
    internal class Tidied(val deleted: List<String>, val plan: Plan, val size: Long)

    /** Brings [root] under [limit]. Not on the client thread. */
    internal fun tidy(root: Path, limit: Long?): Tidied {
        // Taken out of the way before, but the game closed before they were deleted.
        if (Files.isDirectory(root)) {
            Files.newDirectoryStream(root, "$DELETING*").use { left -> left.forEach { SafeFiles.deleteTree(it, skipFailures = true) } }
        }
        val batches = batches(root)
        // Only this mod's own. Something else you keep in the folder must not push them out.
        val total = batches.sumOf { it.size }
        val inUse = synchronized(this) { batches.filterTo(ArrayList()) { plain(root.resolve(it.name)) in held }.mapTo(HashSet()) { it.name } }
        PutBackWatch.batchIn(root)?.let(inUse::add)
        val plan = plan(batches, total, limit, inUse, Files.exists(root.resolve(AGREED)))
        val sizes = batches.associate { it.name to it.size }
        val deleted = plan.delete.filter { name ->
            val away = claim(root.resolve(name)) ?: return@filter false
            runCatching { SafeFiles.deleteTree(away, skipFailures = true) }
            true
        }
        if (deleted.isNotEmpty()) Log.info("Deleted {} of the oldest copies of your map in {} to stay under {}", deleted.size, root, SharedTerrain.size(limit ?: 0L))
        return Tidied(deleted, plan, total - deleted.sumOf { sizes[it] ?: 0L })
    }

    // ---- in the game ----

    private val worker = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer backup limit"))
    private val working = AtomicBoolean()

    /** Copies were made, or the limit changed: looked at once nothing is being written ([tick]). */
    @Volatile private var wanted = false

    /** The folder looked at last, and its size then, for the settings. */
    @Volatile private var known: Pair<Path, Long>? = null

    /** Folders you were asked about since the game started. */
    private val askedAbout = HashSet<Path>()
    private var ticks = 0
    private var lookedAt = 0L

    /** Has the folder looked at again soon. Any thread, and quick. */
    fun look() {
        wanted = true
    }

    /** Client thread, every tick. */
    fun tick() {
        if (++ticks % LOOK_TICKS != 0 || !wanted || RegionJob.busy() != null || System.currentTimeMillis() - lookedAt < LOOK_EVERY_MS) return
        val root = Backups.backupRoot() ?: return
        if (!working.compareAndSet(false, true)) return
        wanted = false
        lookedAt = System.currentTimeMillis()
        val limit = bytes
        worker.execute {
            try {
                val undo = BackupCommands.newestBatches(root)
                val done = tidy(root, limit)
                known = root to done.size
                if (done.deleted.isNotEmpty()) BackupCommands.forgetGone(root)
                // Said, as Undo was offered for it a moment ago.
                if (limit != null && done.deleted.any { it in undo }) Ui.notice(Ui.text("skysmapexposer.backup.newest_deleted", SharedTerrain.size(limit)))
                if (limit != null && done.plan.askCount > 0 && askedAbout.add(root)) ask(done.plan, limit)
            } catch (e: Exception) {
                Log.warn("Could not keep the copies of your map under their limit: {}", e.toString())
            } finally {
                working.set(false)
            }
        }
    }

    private fun ask(plan: Plan, limit: Long) = Ui.notice(
        Component.literal(Ui.plural("skysmapexposer.backup.limit_ask", plan.askCount, SharedTerrain.size(limit), SharedTerrain.size(plan.askBytes)))
            .append(ChatButton.of(Ui.text("skysmapexposer.backup.limit_delete_button"), "/mapexposer backups limit yes", Ui.text("skysmapexposer.backup.limit_delete_tip")))
            .append("  ")
            .append(ChatButton.of(Ui.text("skysmapexposer.backup.limit_keep_button"), "/mapexposer backups limit none", Ui.text("skysmapexposer.backup.limit_keep_tip"))),
    )

    /** You said the old copies may go too, for the server you are on. What to tell you. */
    fun agree(): String {
        val root = Backups.backupRoot() ?: return Ui.text("skysmapexposer.common.no_copies_folder")
        try {
            Files.createDirectories(root)
            SafeFiles.writeString(root.resolve(AGREED), "")
        } catch (e: Exception) {
            Log.error("Could not note that old copies may be deleted", e)
            return Ui.text("skysmapexposer.chat.settings_save_failed")
        }
        look()
        return Ui.text("skysmapexposer.backup.limit_agreed")
    }

    /** You want to keep every copy: no limit from now on. What to tell you. */
    fun keepAll(): String {
        Config.backupLimitMb = 0
        return Ui.text(if (Config.trySave()) "skysmapexposer.backup.limit_none" else "skysmapexposer.chat.settings_save_failed")
    }

    /** One line for the settings: how much the copies of the server you are on take. Only what was counted before. */
    fun status(): String = known?.let { Ui.text("skysmapexposer.settings.backups_size", SharedTerrain.size(it.second)) } ?: Ui.text("skysmapexposer.settings.backups_not_counted")

    private const val MB = 1024L * 1024L
    private const val LOOK_TICKS = 20

    /** Live sync makes copies one at a time, and going through the folder takes a while. */
    private const val LOOK_EVERY_MS = 10_000L

    /** In the folder of copies once you agreed that old ones may go. */
    internal const val AGREED = "limit-agreed"
    private const val DELETING = ".deleting-"

    /** How the name of every batch begins ([Backups.STAMP]). */
    private val BATCH = Regex("""^\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}""")
}
