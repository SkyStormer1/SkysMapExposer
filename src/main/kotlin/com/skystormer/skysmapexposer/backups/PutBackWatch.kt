package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.background
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

/**
 * Looks after regions just put back in a world you have left: the map saves what it still held of
 * them as you go, over the files put back. Each that was saved over is put back once more
 * ([pass]), until all have been right for a while. Noted in the backups folder ([write]), so that if
 * the game closes first, it is finished when you join again ([read]).
 *
 * Only a file written between [since], when the undo began, and [until] is the map's last save: any
 * other may have land you explored after the undo, and is left alone.
 */
internal class PutBackWatch(
    val root: Path,
    val target: Backups.Target,
    val batch: Path,
    entries: Collection<String>,
    val since: Long,
    @Volatile private var until: Long,
) {
    private val entries = ArrayList(entries)

    /** Those put back once more since you left, or since you came back ([cameBack]), and those not right yet: the map may have read them as they were. */
    private val again = LinkedHashSet<String>()

    @Volatile private var stopped = false

    /** Looked at all of them at least once since you left, or came back. */
    @Volatile var looked = false
        private set

    /** Done, one way or the other: nothing more is written by it. */
    @Volatile var over = false
        private set

    /** Gave up on some that did not come out right. */
    @Volatile var gaveUp = false
        private set

    /** You are back: what is saved from now on ([now]) is new. */
    @Synchronized
    fun cameBack(now: Long = System.currentTimeMillis()) {
        until = minOf(until, now)
        again.clear()
        looked = false
    }

    /** Stops it after the region it is at; [over] is set then. */
    fun stop() {
        stopped = true
    }

    /** What the map may have read wrong, and is to read again. */
    @Synchronized
    fun toReread(): List<String> = again.toList()

    /** Puts back each region saved over since, by [putBack]; whether all are right. Not on the client thread. */
    @Synchronized
    fun pass(putBack: (String) -> Unit): Boolean {
        var right = true
        entries.removeAll { entry ->
            if (stopped) return@removeAll false
            try {
                if (Backups.isPutBack(batch, target.folder, entry)) return@removeAll false
                if (!savedAsYouLeft(entry)) {
                    Log.info("{} was changed after it was put back, so it is left as it is", entry)
                    again.remove(entry)
                    return@removeAll true
                }
                right = false
                again.add(entry)
                putBack(entry)
            } catch (e: Exception) {
                right = false
                again.add(entry)
                Log.warn("Could not put {} back once more yet: {}", entry, e.toString())
            }
            false
        }
        if (!stopped) looked = true
        return right
    }

    /** Whether [entry]'s file is one the map wrote as you left. One that is gone can't be told: left alone. */
    private fun savedAsYouLeft(entry: String): Boolean {
        val date = Backups.dateOf(target.folder.resolve(entry.removeSuffix(Backups.ABSENT))) ?: return false
        return date in since..until
    }

    /** Runs it on a thread of its own, putting back by [putBack]. */
    fun start(putBack: (String) -> Unit) = background("SkysMapExposer undo watch") {
        try {
            val giveUpAt = System.currentTimeMillis() + LAST_SAVE_MS
            var rightSince = 0L
            while (!stopped) {
                val right = pass(putBack)
                val now = System.currentTimeMillis()
                if (!right) rightSince = 0L else if (rightSince == 0L) rightSince = now
                if (right && now - rightSince >= SETTLED_MS) break
                if (now > giveUpAt) {
                    gaveUp = !right
                    break
                }
                Thread.sleep(LOOK_EVERY_MS)
            }
        } finally {
            Log.guarded("Could not take away the note of an undo") { Files.deleteIfExists(root.resolve(NOTE)) }
            over = true
        }
    }

    /** Notes it in [root], for the next time you join. */
    fun write() {
        val json = JsonObject()
        json.addProperty("dimension", target.dimensionId)
        json.addProperty("layer", target.layer)
        json.addProperty("folder", target.folder.toAbsolutePath().toString())
        json.addProperty("batch", batch.fileName.toString())
        json.addProperty("since", since)
        json.addProperty("until", until)
        json.add("regions", JsonArray().also { entries.forEach(it::add) })
        SafeFiles.writeString(root.resolve(NOTE), json.toString())
    }

    companion object {
        private const val NOTE = "unfinished-undo.json"

        /** How long after you left the map may still be saving. */
        const val LAST_SAVE_MS = 60_000L
        private const val SETTLED_MS = 10_000L
        private const val LOOK_EVERY_MS = 1_000L

        /** The batch an undo that was not finished still puts back from, by name. Null if there is none, or its note can't be read. */
        fun batchIn(root: Path): String? = try {
            val file = root.resolve(NOTE)
            if (Files.notExists(file)) null else JsonParser.parseString(Files.readString(file)).asJsonObject.get("batch").asString
        } catch (e: Exception) {
            null
        }

        /** The one the game closed on, in [root]; null if there is none, or its note can't be read. */
        fun read(root: Path): PutBackWatch? = try {
            val file = root.resolve(NOTE)
            if (Files.notExists(file)) null
            else {
                val json = JsonParser.parseString(Files.readString(file)).asJsonObject
                val target = Backups.Target(json.get("dimension").asString, json.get("layer").asInt, Path.of(json.get("folder").asString))
                val regions = json.getAsJsonArray("regions").map { it.asString }.filter { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) != null }
                val batch = root.resolve(json.get("batch").asString)
                // A name is one of ours or it is nothing, as for a copy asked for by name.
                if (batch.normalize().parent != root.normalize()) null
                else PutBackWatch(root, target, batch, regions, json.get("since").asLong, json.get("until").asLong)
            }
        } catch (e: Exception) {
            Log.warn("Could not read the note of an undo that was not finished: {}", e.toString())
            null
        }
    }
}

/** The land around you: chunks up to [radius] from chunk ([x], [z]). */
internal data class View(val x: Int, val z: Int, val radius: Int) {
    /** The regions with a chunk in this view that was not in [before]: where you may have explored since. */
    fun regionsBeyond(before: View?): Set<Pair<Int, Int>> {
        val found = HashSet<Pair<Int, Int>>()
        for (cx in x - radius..x + radius) for (cz in z - radius..z + radius) {
            if (before != null && cx in before.x - before.radius..before.x + before.radius && cz in before.z - before.radius..before.z + before.radius) continue
            found += (cx shr 5) to (cz shr 5)
        }
        return found
    }
}
