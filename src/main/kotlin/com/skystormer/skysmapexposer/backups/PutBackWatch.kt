package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.background
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

/**
 * Looks after regions just put back in a world you have left, the same for both maps: the map saves what it still held of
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
    /** The copy of what was there before, if the map needs it to tell your land from what was put back (JourneyMap). */
    val before: Path? = null,
    /** What goes with the files, for a map that keeps more than those (JourneyMap), is right too. Until then its note stays, for the next time you join. */
    @Volatile var restDone: Boolean = true,
    /** The note it was read from: another than [note], if that is from before each map had its own, or the game folder was moved. */
    private val from: Path? = null,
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

    /** The same, not begun yet, with the map's last save from [now] on. */
    fun asYouLeave(now: Long = System.currentTimeMillis()) = PutBackWatch(root, target, batch, entries, since, now + LAST_SAVE_MS, before, restDone, from)

    /** Stops it after the region it is at; [over] is set then. */
    fun stop() {
        stopped = true
    }

    /** What the map may have read wrong, and is to read again. */
    @Synchronized
    fun toReread(): List<String> = again.toList()

    /** Puts back each region saved over since, by [putBack]; whether all are right, as [isRight] tells. Not on the client thread. */
    @Synchronized
    fun pass(isRight: (String) -> Boolean = { Backups.isPutBack(batch, target.folder, it) }, putBack: (String) -> Unit): Boolean {
        var right = true
        entries.removeAll { entry ->
            if (stopped) return@removeAll false
            try {
                if (isRight(entry)) return@removeAll false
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

    /** The regions still looked after: not those changed since. */
    @Synchronized
    fun regions(): List<Pair<Int, Int>> = entries.mapNotNull { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) }

    /** Runs it on a thread of its own, as [pass]. */
    fun start(isRight: (String) -> Boolean = { Backups.isPutBack(batch, target.folder, it) }, putBack: (String) -> Unit) = background("SkysMapExposer undo watch") {
        try {
            val giveUpAt = System.currentTimeMillis() + LAST_SAVE_MS
            var rightSince = 0L
            while (!stopped) {
                val right = pass(isRight, putBack)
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
            if (restDone) forget(this)
            over = true
        }
    }

    /** Notes it in [root], for the next time you join. */
    fun write(game: Path? = NotedFolder.game()) {
        val json = JsonObject()
        json.addProperty("dimension", target.dimensionId)
        json.addProperty("layer", target.layer)
        NotedFolder.write(json, target.folder, game)
        json.addProperty("batch", batch.fileName.toString())
        before?.let { json.addProperty("before", it.fileName.toString()) }
        if (!restDone) json.addProperty("restDone", false)
        json.addProperty("since", since)
        json.addProperty("until", until)
        json.add("regions", JsonArray().also { entries.forEach(it::add) })
        SafeFiles.writeString(note, json.toString())
    }

    /** One for each map: another world of the server may have an undo of its own to finish. */
    private val note: Path get() = root.resolve("$NOTE-${ServerRecords.shortName(target.folder.toAbsolutePath().normalize().toString())}$END")

    companion object {
        private const val NOTE = "unfinished-undo"
        private const val END = ".json"

        /** The notes in [root], also one from before each map had its own. */
        private fun notesIn(root: Path): List<Path> =
            if (!Files.isDirectory(root)) emptyList() else Files.newDirectoryStream(root, "$NOTE*$END").use { it.sorted() }

        /** How long after you left the map may still be saving. */
        const val LAST_SAVE_MS = 60_000L
        private const val SETTLED_MS = 10_000L
        private const val LOOK_EVERY_MS = 1_000L

        /** Takes the note of [watch] away: all is as it was put back. */
        fun forget(watch: PutBackWatch) = Log.guarded("Could not take away the note of an undo") {
            Files.deleteIfExists(watch.note)
            watch.from?.let(Files::deleteIfExists)
        }

        /** The batches the undos that were not finished still need, by name. None for a note that can't be read. */
        fun batchesIn(root: Path): List<String> = notesIn(root).flatMap { file ->
            try {
                JsonParser.parseString(Files.readString(file)).asJsonObject.let { note -> listOf("batch", "before").mapNotNull { note.get(it)?.asString } }
            } catch (e: Exception) {
                emptyList()
            }
        }

        /**
         * The one the game closed on, in [root], of the map with region files ending [extension]; null if there is none, its note can't be
         * read, or its map is not in [home], the map you are playing with: then it is another game folder's to finish. Of several
         * the first whose map [isHere], as it is of the world you are in.
         */
        fun read(root: Path, extension: String, home: MapHome?, game: Path? = NotedFolder.game(), isHere: (Backups.Target) -> Boolean = { Worlds.isHere(it.dimensionId, it.folder) }): PutBackWatch? =
            notesIn(root).mapNotNull { readNote(it, root, extension, home, game) }.firstOrNull { isHere(it.target) }

        private fun readNote(file: Path, root: Path, extension: String, home: MapHome?, game: Path?): PutBackWatch? = try {
            run {
                val json = JsonParser.parseString(Files.readString(file)).asJsonObject
                val dimension = json.get("dimension").asString
                val folder = home?.find(dimension, NotedFolder.read(json, game), NotedFolder.written(json))?.folder
                val regions = json.getAsJsonArray("regions").map { it.asString }.filter { Backups.regionOf(it.removeSuffix(Backups.ABSENT)) != null }
                val batch = root.resolve(json.get("batch").asString)
                val before = json.get("before")?.asString?.let(root::resolve)
                // A name is one of ours or it is nothing, as for a copy asked for by name.
                if (listOfNotNull(batch, before).any { it.normalize().parent != root.normalize() }) null
                else if (regions.any { !it.removeSuffix(Backups.ABSENT).endsWith(extension) }) null
                else if (folder == null) null.also { Log.warn("The undo that was not finished is of {}, which is not the map you are playing with, so it is left alone", NotedFolder.written(json)) }
                else PutBackWatch(root, Backups.Target(dimension, json.get("layer").asInt, folder), batch, regions, json.get("since").asLong, json.get("until").asLong, before, json.get("restDone")?.asBoolean ?: true, file)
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
