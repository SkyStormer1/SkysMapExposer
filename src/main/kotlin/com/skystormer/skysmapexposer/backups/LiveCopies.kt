package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.Backups.Origin
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.BitSet

/**
 * The copies made for live sync and the server's land, which change your map by themselves. A region is copied before
 * land you were in is written over, and not again as long as a copy from before has that land as it is now. That is
 * known from a note beside each copy ([Covers]), so it holds the next time you play too.
 *
 * Apart from a job's batch, so undoing a download never takes live sync's changes with it, nor the other way round.
 *
 * There is nobody to ask here. So once this session's copies would pass the limit ([BackupLimit]), land you were in is not
 * written over any more until you join again. Other land is.
 *
 * With all land to be backed up ([Config.backUpBefore]), a region is also copied before other land in it is changed, once
 * each time you play. With nothing to be backed up, land you were in still is: nobody is asked here.
 */
class LiveCopies(
    private val root: Path, private val limit: () -> Long? = { BackupLimit.bytes },
    private val all: () -> Boolean = { Config.backUpBefore == Config.BackUp.ALL }, private val full: () -> Unit = {},
) {

    /** What the copy of a region has: the chunks that counted as yours ([counted]), last visited in [visits], as they were in [minute]. */
    class Covers(val minute: Int, val counted: BitSet, private val visits: IntArray) {
        constructor(minute: Int, counted: BitSet, land: VisitedLand) : this(minute, counted, IntArray(VisitedLand.CHUNKS, land::minute))

        /**
         * Whether [chunk] is in the copy as it is now. One visited since, or in that same minute, may not be. Not told by
         * which came later: the clock of your computer may have been put back.
         */
        fun has(chunk: Int, land: VisitedLand): Boolean = counted[chunk] && land.minute(chunk).let { it == visits[chunk] && it != minute }

        fun text(): String {
            // A region was mostly visited in a few minutes, so written as runs: how many chunks, and the minute.
            val runs = StringBuilder()
            var start = 0
            for (i in 1..visits.size) if (i == visits.size || visits[i] != visits[start]) {
                runs.append(if (start == 0) "" else ",").append(i - start).append(':').append(visits[start])
                start = i
            }
            return "$minute ${Base64.getEncoder().encodeToString(counted.toByteArray())} $runs"
        }

        companion object {
            /** Null for a note that can't be read, so the region is copied again. */
            fun read(file: Path): Covers? = try {
                val (minute, bits, runs) = Files.readString(file).trimEnd('\n').split(" ")
                val visits = runs.split(",").flatMap { run -> run.split(":").let { (count, at) -> List(count.toInt()) { at.toInt() } } }.toIntArray()
                check(visits.size == VisitedLand.CHUNKS)
                Covers(minute.toInt(), BitSet.valueOf(Base64.getDecoder().decode(bits)), visits)
            } catch (e: Exception) {
                null
            }
        }
    }

    /** [now]: made since you joined. */
    private class Copy(val batch: Path, val covers: Covers, val now: Boolean)

    /** The newest copy of each region, by its file in the map. */
    private val copies = HashMap<Path, Copy>()

    /** The batch copies of a map go into now, by the map's folder. */
    private val batches = HashMap<Path, Path>()
    private var looked = false

    /** The bytes this session's copies take. */
    private var used = 0L
    private var saidFull = false

    /** Whether [before] may have anything to copy or to leave alone. Not on the client thread. */
    @Synchronized
    fun needed(origin: Origin, region: String, visited: VisitedLand, land: BitSet?, touched: BitSet): Boolean =
        wanted(visited, land).let { wanted ->
            !wanted.isEmpty && (lastCopy(plain(origin.folder.resolve(region)), region) == null || !uncovered(origin, region, visited, land, touched, wanted).isEmpty)
        }

    /** The chunks to be backed up: those that count as yours, or everything there is. */
    private fun wanted(visited: VisitedLand, land: BitSet?): BitSet = when {
        !all() -> visited.counted(land)
        land == null -> BitSet().apply { set(0, VisitedLand.CHUNKS) }
        else -> (land.clone() as BitSet).apply { or(visited.counted(land)) }
    }

    /** The chunks of [touched] that are [wanted], those that count as yours at first, and are in no copy as they are now. */
    private fun uncovered(origin: Origin, region: String, visited: VisitedLand, land: BitSet?, touched: BitSet, wanted: BitSet = visited.counted(land)): BitSet {
        val open = (wanted.clone() as BitSet).apply { and(touched) }
        val last = lastCopy(plain(origin.folder.resolve(region)), region) ?: return open
        val yours = visited.counted(land)
        // When other land was last changed is not known, so only a copy from this time counts.
        open.stream().toArray().forEach { if (last.covers.has(it, visited) && (yours[it] || last.now)) open.clear(it) }
        return open
    }

    /**
     * Called before chunks [touched] of [region] of [origin]'s map are written over. Copies the region with [copy] if that
     * is needed. The chunks that must be left alone after all, as there is no room for a copy of them: empty if all may be
     * written. [land] is where the map has any (null: not known). Throws if the copy fails. Not on the client thread.
     */
    @Synchronized
    fun before(
        origin: Origin, region: String, visited: VisitedLand, land: BitSet?, touched: BitSet, minute: Int,
        size: Long = sizeOf(origin.folder.resolve(region)), copy: (into: Path) -> Unit = { copyOnce(origin.folder, it, region) },
    ): BitSet {
        if (!needed(origin, region, visited, land, touched)) return BitSet()
        if (!take(size)) return uncovered(origin, region, visited, land, touched)
        val file = plain(origin.folder.resolve(region))
        val into = batchFor(origin, region)
        try {
            ready(into, origin)
            copy(into)
            visited.then?.write(into, region)
            // After the copy: without its note a copy only means one more is made.
            val covers = Covers(minute, wanted(visited, land), visited)
            SafeFiles.writeString(into.resolve(region + NOTE), covers.text())
            copies[file] = Copy(into, covers, now = true)
            BackupLimit.look()
        } catch (e: Exception) {
            used -= size
            throw e
        }
        return BitSet()
    }

    /** Counts [size] more bytes, unless this session's copies would then be more than the limit. */
    @Synchronized
    fun take(size: Long): Boolean {
        val limit = limit()
        if (limit != null && used + size > limit) {
            if (!saidFull) full()
            saidFull = true
            return false
        }
        used += size
        return true
    }

    /** The batch with the newest copy of [region] of map folder [folder], or null if there is none. */
    @Synchronized
    fun batchOf(folder: Path, region: String): Path? = lastCopy(plain(folder.resolve(region)), region)?.batch

    /** The batch a map's copies go into, or a new one if that already has a copy of [region]. */
    private fun batchFor(origin: Origin, region: String): Path {
        val folder = plain(origin.folder)
        batches[folder]?.takeIf { !Backups.hasFirstCopy(it, region) }?.let { return it }
        return newBatch(NAME + SafeFiles.name(Backups.label(origin.dimensionId, origin.layer))).also { batches[folder] = it }
    }

    /** The batch chunks of [dimension] from Bobby go into this time you play ([BobbyCopies]). [store] is Bobby's folder of the world you are in. */
    @Synchronized
    fun batchForBobby(dimension: String, store: Path?): Path =
        bobbys.getOrPut(dimension to store) { newBatch("$BOBBY${SafeFiles.name(dimension)}") }

    private val bobbys = HashMap<Pair<String, Path?>, Path>()

    private fun newBatch(rest: String): Path {
        val name = "${Backups.stamp(root)}$rest"
        var into = root.resolve(name)
        var n = 2
        while (Files.exists(into)) into = root.resolve("$name-${n++}")
        // Kept from the limit while you play ([close]): these copies are what lets the land under them be changed.
        BackupLimit.hold(into)
        holds.add(into)
        return into
    }

    /**
     * [regions] (file names) of map folder [folder] are put back as they were, so land that is there now may be in no copy
     * any more, though you were not there since. They are copied again before anything writes over it.
     */
    @Synchronized
    private fun forget(folder: Path, regions: Collection<String>) {
        for (region in regions) copies.remove(plain(folder.resolve(region)))
    }

    private val holds = ArrayList<Path>()

    @Synchronized
    private fun close() {
        holds.forEach(BackupLimit::letGo)
        holds.clear()
        BackupLimit.look()
    }

    private fun ready(batch: Path, origin: Origin) {
        if (Files.exists(batch.resolve(Backups.INFO))) return
        Files.createDirectories(batch)
        Origin(origin.dimensionId, origin.layer, origin.folder, origin.server).write(batch)
    }

    private fun lastCopy(file: Path, region: String): Copy? {
        if (!looked) lookBack()
        val copy = copies[file] ?: return null
        // Deleted to stay under the limit, or by hand.
        if (!Backups.hasFirstCopy(copy.batch, region)) return null.also { copies.remove(file) }
        return copy
    }

    /** The copies of the times you played before, the newest of each region. */
    private fun lookBack() {
        looked = true
        for (name in Backups.names(root).reversed()) {
            if (NAME !in name) continue
            val batch = root.resolve(name)
            val origin = Origin.read(batch) ?: continue
            try {
                Files.newDirectoryStream(batch, "*$NOTE").use { notes ->
                    for (note in notes) {
                        val region = note.fileName.toString().removeSuffix(NOTE)
                        copies[plain(origin.folder.resolve(region))] = Copy(batch, Covers.read(note) ?: continue, now = false)
                    }
                }
            } catch (e: Exception) {
                Log.warn("Could not look through the copies in {}: {}", name, e.toString())
            }
        }
    }

    private fun plain(path: Path) = path.toAbsolutePath().normalize()

    companion object {
        /** Beside a region's copy: what it [Covers]. */
        const val NOTE = ".land"
        private const val NAME = "-live-sync-"
        private const val BOBBY = "-bobby-"

        private var of: Any? = null
        private var current: LiveCopies? = null

        /** Who the live copies are for: the session, or the server's records where it has no BlueMap. Each starts copies of its own. */
        fun owner(): Any? = Session.current ?: ServerRecords.current

        /** The copies for [owner]; null with no server folder. */
        @Synchronized
        fun of(owner: Any): LiveCopies? {
            if (of === owner) return current
            val root = Backups.backupRoot() ?: return null
            current?.close()
            of = owner
            return LiveCopies(root) { Ui.notice(Ui.text("skysmapexposer.backup.live_full")) }.also { current = it }
        }

        /** You left. */
        @Synchronized
        fun forget() {
            current?.close()
            current = null
            of = null
        }

        /**
         * An undo, redo or restore is about to put [regions] (file names) of map folder [folder] back: the copies in [root]
         * no longer count as having what is there ([LiveCopies.forget]), now or the next time you play. The copies stay.
         */
        fun putBack(root: Path, folder: Path, regions: Collection<String>, live: LiveCopies? = synchronized(this) { current }) {
            val here = folder.toAbsolutePath().normalize()
            for (name in Backups.names(root)) {
                val batch = root.resolve(name)
                if (NAME !in name || Origin.read(batch)?.folder?.toAbsolutePath()?.normalize() != here) continue
                for (region in regions) Files.deleteIfExists(batch.resolve(region + NOTE))
            }
            live?.forget(folder, regions)
        }

        /** Copies [region] of folder [from] into [into] unless it is there already; throws [Backups.NoRoom] rather than fill the drive. */
        fun copyOnce(from: Path, into: Path, region: String) {
            if (Backups.hasFirstCopy(into, region)) return
            Backups.roomFor(into, from, listOf(region))?.let { throw Backups.NoRoom(it) }
            Backups.copyAside(from, into, region)
        }

        private fun sizeOf(file: Path): Long = if (Files.isRegularFile(file)) Files.size(file) else 0L
    }
}
