package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.NotedFolder
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.terrain.DhGround
import com.skystormer.skysmapexposer.terrain.DhInLine
import com.skystormer.skysmapexposer.terrain.FarWorlds
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.skystormer.skysmapexposer.terrain.VoxyInLine
import com.skystormer.skysmapexposer.terrain.SyncIndex
import com.skystormer.skysmapexposer.terrain.SyncRecords
import com.skystormer.skysmapexposer.terrain.seenByYou
import net.minecraft.world.level.ChunkPos
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What is known of a server's chunks, by dimension: where you were, and whose ground is where. They belong to
 * the server's [folder], not to a [Session]: one that is started again on the same server (its settings saved,
 * `reload`) takes them over as they are, so nothing noted is lost, and a fill or a download that goes on
 * from before still notes into what is used now. Kept on every multiplayer server, with a BlueMap or without
 * ([current]), so setting one up later finds them there.
 *
 * A server can have several worlds with the same dimensions. [worlds] has the dimensions that are in another one than the
 * main one, and which ([Worlds.others]): those have files of their own, beside the main world's, whose names are as they always were. It never changes in
 * one of these, so whoever holds one goes on noting for the world it began in.
 */
class ServerRecords(val folder: Path, val worlds: Map<String, String> = emptyMap()) {

    /** What [dimension] is called in the names of files kept for the world this is about: just the dimension in the main one. */
    fun key(dimension: String): String = keyOf(dimension, worlds[dimension])

    /** Saves only, so leaving waits for nothing else ([close]). */
    val io: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer IO"))

    /** When you last had each chunk loaded. */
    val visits = VisitLog(folder, io, named = ::key)

    /** When a download last wrote a guessed biome into each chunk ([com.skystormer.skysmapexposer.biomes.DownloadedGuesses]). */
    val guessedBiomes = VisitLog(folder, io, "guessed-biomes", named = ::key)

    /** When BlueMap was last written into each chunk of your map ([com.skystormer.skysmapexposer.download.DownloadedGround]). */
    val downloadedGround = VisitLog(folder, io, "downloaded-ground", startFrom = guessedBiomes, named = ::key)

    /**
     * The minute the game last let go of a chunk with a download's land on your map that your map never drew itself
     * ([leftUndrawn]). You were there, but nothing of what you saw is on the map.
     */
    val neverDrawn = VisitLog(folder, io, "never-drawn", named = ::key)
    val voxySyncIndex = SyncIndex(folder, io, named = ::key)

    /** Chunks synced from BlueMap on top of ground you explored, so later updates keep what is under it. */
    val keptGround = VisitLog(folder, io, "voxy-kept", named = ::key)

    /** When the server last sent each chunk for Voxy itself ([com.skystormer.skysmapexposer.terrain.ServerSideChunks]). */
    val servedGround = VisitLog(folder, io, "voxy-served", named = ::key)

    /**
     * The second the server's copy of each chunk is from, for Voxy and for Distant Horizons, which don't keep it
     * themselves. Negative for a chunk of nothing but air. 1 for a chunk that was given but maybe not taken in.
     */
    val voxyServed = VisitLog(folder, io, "voxy-served-time", named = ::key)
    val dhServed = VisitLog(folder, io, "dh-served-time", named = ::key)

    /** Which of the server's worlds the records above are about, for each chunk. */
    private val voxyWorldLog = VisitLog(folder, io, "voxy-world", named = ::key)
    private val dhWorldLog = VisitLog(folder, io, "dh-world", named = ::key)
    val voxyWorlds = FarWorlds(voxyWorldLog)
    val dhWorlds = FarWorlds(dhWorldLog)

    /**
     * The land from the server on your map ([com.skystormer.skysmapexposer.serverdata.ServerGround]): the second the server's
     * copy of each chunk is from, negative if its biomes are not sure, and the minute it was written there.
     */
    val mapServed = VisitLog(folder, io, "map-served-time", named = ::key)
    val mapServedAt = VisitLog(folder, io, "map-served", named = ::key)

    /**
     * The server's chunks kept for the layers of a dimension with a ceiling ([com.skystormer.skysmapexposer.serverdata.LayerLand]):
     * the second each copy is from, negative once it was deleted to stay under the limit, and the minute it came.
     */
    val layerLand = VisitLog(folder, io, "layer-land-time")
    val layerLandAt = VisitLog(folder, io, "layer-land")

    /**
     * The land on your map that neither you nor a download put there: the minute it came. From a friend's map file it is
     * positive where they had been there themselves, which counts like land you were in ([com.skystormer.skysmapexposer.backups.VisitedLand]),
     * and negative where not, or where the file doesn't say. [LAND_SHOWN] where Bobby showed your map land from BlueMap, and
     * [LAND_BEFORE] where your map had land of its own before Bobby showed it the server's.
     */
    val givenLand = VisitLog(folder, io, "given-land", named = ::key)
    val worldMapSyncIndex = SyncIndex(folder, io, prefix = "worldmap-sync", named = ::key)

    /**
     * For each map: the minute land that is not yours was last written into each of its chunks. The other records are for
     * the whole server. But Xaero's World Map and JourneyMap are different maps, and a server can have several worlds with a
     * map each. Land downloaded into one of them says nothing about what another has there. By [mapKey].
     */
    private val written = ConcurrentHashMap<String, VisitLog>()

    /** The one of [written] for the map whose region files are in [map]. */
    fun writtenIn(map: Path): VisitLog = writtenIn(map, mapKey(map))

    internal fun writtenIn(map: Path, key: String): VisitLog = written.computeIfAbsent(key) {
        // It was named by the full path at first.
        val before = fullKey(map).takeIf { it != key }?.let { VisitLog(folder, io, "land-in-$it") }
        VisitLog(folder, io, "land-in-$key", startFrom = before)
    }

    private val since = ConcurrentHashMap<String, Int>()

    /**
     * The minute the map with its region files in [map] was first seen here, if it was empty then: what the records say from
     * before is about another map, as before you changed from Xaero's to JourneyMap, or in another of a network's worlds. 0
     * for one that had land already, or where that can't be told.
     */
    fun sinceOf(map: Path): Int = since.computeIfAbsent(mapKey(map)) { key ->
        val file = folder.resolve(MAPS)
        synchronized(since) {
            try {
                val known = SafeFiles.readProperties(file)
                known.getProperty(key)?.toIntOrNull() ?: (if (hasRegions(map)) 0 else Clock.nowMinutes()).also {
                    known.setProperty(key, it.toString())
                    SafeFiles.writeProperties(file, known, "When each map of this server was first seen, empty; 0: it had land already")
                }
            } catch (e: Exception) {
                Log.warn("Could not tell since when there is a map in {}: {}", map, e.toString())
                0
            }
        }
    }

    private fun hasRegions(map: Path): Boolean =
        Files.isDirectory(map) && Files.newDirectoryStream(map, "*.{zip,png}").use { it.iterator().hasNext() }

    val flatRecord = FlatRecord(folder, io, named = ::key)
    val bobbyFlat = FlatRecord(folder, io, "bobby-flat", ::key)
    val dhFlat = FlatRecord(folder, io, "dh-flat", ::key)

    /** As [voxySyncIndex], for Bobby and Distant Horizons. */
    val bobbySyncIndex = SyncIndex(folder, io, "bobby-sync", ::key)
    val dhSyncIndex = SyncIndex(folder, io, "dh-sync", ::key)

    /** What live sync keeps for far terrain mod [name], as it is called in the settings. */
    fun syncOf(name: String): SyncRecords = when (name) {
        "Voxy" -> SyncRecords(voxySyncIndex, flatRecord)
        "Bobby" -> SyncRecords(bobbySyncIndex, bobbyFlat)
        else -> SyncRecords(dhSyncIndex, dhFlat)
    }

    /** The same for your map, but only where it has land from the server. */
    val mapFlat = FlatRecord(folder, io, "map-flat", ::key)

    /** The chunks this mod gave Distant Horizons. */
    val dhGround = DhGround(folder, io, ::key)

    /** Those it may not have taken in yet. */
    val dhInLine = DhInLine()

    /** Those with files for each world. The others go by the map they are about, which each world has its own of. */
    private val byWorld: List<WorldRecord>
        get() = whose.filter { it !== layerLand && it !== layerLandAt && it !in written.values }.filterIsInstance<WorldRecord>() + listOf(flatRecord, bobbyFlat, dhFlat, mapFlat, dhGround)

    /**
     * Another world of [dimension] that you were in before worlds were told apart: what was noted there is among the main
     * world's. So its own start as a copy of those, or land you explored in it would count as nobody's. Before any of these is
     * read, with the main world's all saved. What is there already stays, unless the last time was [cutShort]. Whether all of it could be copied; if not, these are not to be used.
     */
    fun startFromMain(dimension: String, cutShort: Boolean = false): Boolean {
        made.clear()
        if (dimension !in worlds) return true
        return try {
            // Those of the main world must all be in their files, or some would be older than others.
            if (!allSaved(folder)) throw java.io.IOException("the main world's are still being saved")
            val pairs = byWorld.flatMap { it.filesOf(dimension) } + JourneyMapImportedBiomes.filesFor(folder, dimension, key(dimension))
            for ((from, to) in pairs) {
                if (Files.notExists(from)) {
                    // Of the start that was cut short: what the main world has saved whole since would be read with it.
                    if (cutShort) Files.deleteIfExists(to)
                    continue
                }
                if (Files.exists(to) && !cutShort) continue
                SafeFiles.copyWhole(from, to) { java.io.IOException("${from.fileName} was cut short") }
                made.add(to)
            }
            true
        } catch (e: Exception) {
            Log.warn("Could not start the notes of another world of {}: {}", dimension, e.toString())
            dropStart()
            false
        }
    }

    /** What the last [startFromMain] copied. */
    private val made = ArrayList<Path>()

    /** The copies [startFromMain] just made are its own from now on. */
    fun keepStart() = made.clear()

    /** Takes the copies [startFromMain] just made away again, before anything of them is read. */
    fun dropStart() {
        made.forEach { runCatching { Files.deleteIfExists(it) } }
        made.clear()
    }

    /** The game has the server's own chunk there, just [arrived] or about to go: you are there, and it is nobody else's ground now. */
    fun sawReal(dimension: String, chunkX: Int, chunkZ: Int, minute: Int, arrived: Boolean) {
        visits.record(dimension, chunkX, chunkZ, minute)
        // Your map has the game's own biomes there now: no longer a download's guess, so off the record.
        if (arrived) guessedBiomes.forget(dimension, chunkX, chunkZ)
        voxySyncIndex.remove(dimension, chunkX, chunkZ)
        bobbySyncIndex.remove(dimension, chunkX, chunkZ)
        dhSyncIndex.remove(dimension, chunkX, chunkZ)
        worldMapSyncIndex.remove(dimension, chunkX, chunkZ)
        downloadedGround.forget(dimension, chunkX, chunkZ)
        neverDrawn.forget(dimension, chunkX, chunkZ)
        givenLand.forget(dimension, chunkX, chunkZ)
        dhGround.forget(dimension, chunkX, chunkZ)
        // These can be big, and the first look at one reads it from disk. The game must not wait for that.
        later {
            mapServed.forget(dimension, chunkX, chunkZ)
            mapServedAt.forget(dimension, chunkX, chunkZ)
        }
    }

    /** What was known of a chunk before the game got the real one ([sawReal]). */
    class BeforeReal internal constructor(internal val downloaded: Int, internal val guessed: Int, internal val wasThere: Boolean, internal val changes: Int)

    /** Counts the times land was taken off the map or put back: what was noted of a chunk before that may be wrong since. */
    private val changes = AtomicInteger()

    /** Land was taken off the map, or put back. */
    fun landChanged() {
        changes.incrementAndGet()
    }

    /** To be kept until the game lets go of the chunk. Asked right before [sawReal]. */
    fun beforeReal(dimension: String, chunkX: Int, chunkZ: Int) = BeforeReal(
        downloadedGround.lastSeen(dimension, chunkX, chunkZ), guessedBiomes.lastSeen(dimension, chunkX, chunkZ),
        visits.lastSeen(dimension, chunkX, chunkZ) != 0 && neverDrawn.lastSeen(dimension, chunkX, chunkZ) == 0, changes.get(),
    )

    /**
     * The game lets go of a chunk your map never drew. The maps leave out those at the edge of what the game has, and those
     * it has for a moment only. If a download wrote it, before or while the game had it, its land is still what your map
     * shows, so it stays BlueMap's there and the server's may go over it. It counts as visited all the same. [before] is
     * from when the chunk came. [seen] is [sawReal], which is done in here.
     */
    fun leftUndrawn(dimension: String, chunkX: Int, chunkZ: Int, minute: Int, before: BeforeReal, seen: () -> Unit) {
        val now = downloadedGround.lastSeen(dimension, chunkX, chunkZ)
        val downloaded = if (now != 0 || before.changes != changes.get()) now else before.downloaded
        seen()
        if (downloaded == 0) return
        if (before.guessed != 0 && before.changes == changes.get() && guessedBiomes.lastSeen(dimension, chunkX, chunkZ) == 0) guessedBiomes.note(dimension, chunkX, chunkZ, before.guessed)
        // Where you had been before that, what the download went over was yours: no undo takes anything off there.
        if (!before.wasThere) neverDrawn.note(dimension, chunkX, chunkZ, minute)
        downloadedGround.note(dimension, chunkX, chunkZ, downloaded)
    }

    /** Your map drew the chunk after all, late. */
    fun drawnLate(dimension: String, chunkX: Int, chunkZ: Int) {
        neverDrawn.forget(dimension, chunkX, chunkZ)
        downloadedGround.forget(dimension, chunkX, chunkZ)
        guessedBiomes.forget(dimension, chunkX, chunkZ)
    }

    /** Whether Voxy may hold ground you saw yourself at the chunk, given its sync record [synced] ([seenByYou]). */
    fun mayHoldSeen(dimension: String, chunkX: Int, chunkZ: Int, synced: Int): Boolean = seenByYou(
        synced, visits.lastSeen(dimension, chunkX, chunkZ), keptGround.lastSeen(dimension, chunkX, chunkZ), servedGround.lastSeen(dimension, chunkX, chunkZ),
    )

    /** What Voxy still had in its queue is lost as you leave: those chunks are looked at again next time ([VoxyInLine]). */
    fun doubtInLine() {
        val lost = VoxyInLine.game.leave().filter { voxySyncIndex.doubt(it.dimension, it.chunkX, it.chunkZ, it.record) }
        for (chunk in lost) {
            val x = chunk.chunkX * 16
            val z = chunk.chunkZ * 16
            flatRecord.lookAgain(chunk.dimension, x..x + 15, z..z + 15, System.currentTimeMillis())
        }
        if (lost.isNotEmpty()) Log.info("{} chunks given to Voxy may not have been taken in: looked at again next time", lost.size)
    }

    /** The same for Distant Horizons ([DhInLine]), as these notes are closed. */
    fun doubtDhInLine() {
        val lost = dhInLine.leave().entries.sumOf { (dimension, chunks) -> chunks.count { (pos, chunk) -> doubtDh(dimension, pos, chunk) } }
        if (lost > 0) Log.info("{} chunks given to Distant Horizons may not have been taken in: looked at again next time", lost)
    }

    /** Distant Horizons may never have taken in what it was [given] at [pos]: looked at again. */
    internal fun doubtDh(dimension: String, pos: ChunkPos, given: DhInLine.Given): Boolean {
        if (!dhSyncIndex.doubt(dimension, pos.x(), pos.z(), given.record)) return false
        dhFlat.lookAgain(dimension, pos.minBlockX..pos.maxBlockX, pos.minBlockZ..pos.maxBlockZ, given.at)
        return true
    }

    /**
     * The records that say whose land is where. First those that say a chunk may be yours, then those that say it is not.
     * Taken from the last to the first and written from the first to the last ([saveTogether]).
     */
    private val whose: List<SavedRecord>
        get() = listOf(visits, givenLand, keptGround, guessedBiomes, servedGround, voxyServed, dhServed, mapServed, mapServedAt, downloadedGround, neverDrawn, voxySyncIndex, bobbySyncIndex, dhSyncIndex, worldMapSyncIndex, voxyWorldLog, dhWorldLog, layerLand, layerLandAt) + written.values

    /**
     * Saves what is new in them, every 20 seconds and on changing dimension. Else a crash could leave land you just visited on your map, and a
     * record from before that says it is BlueMap's. Costs the client thread nothing.
     */
    fun saveNew() = later { whose.reversed().map { it.takeNew() }.reversed().forEach { one -> one.forEach { it() } } }

    /**
     * Saves [records] so that the game closing at any moment never leaves one that says land is not yours without the one
     * before it that says it is. They can be big: the server may send a million chunks. So this is not done on the client thread.
     */
    private fun saveTogether(records: List<SavedRecord>) = later { records.reversed().map { it.takeAll() }.reversed().forEach { one -> one.forEach { it() } } }

    /** Both records together, the kept ground first: without it the index alone would call explored ground BlueMap's. */
    fun saveVoxySync() = saveTogether(listOf(keptGround, servedGround, voxyServed, voxySyncIndex, voxyWorldLog))

    /** What live sync knows of Bobby and Distant Horizons. */
    fun saveOthers() {
        saveTogether(listOf(bobbySyncIndex, dhSyncIndex))
        dhGround.save()
        saveTogether(listOf(dhServed, dhWorldLog))
        bobbyFlat.save()
        dhFlat.save()
    }

    private fun later(what: () -> Unit) {
        try {
            io.execute(what)
        } catch (_: RejectedExecutionException) {
            // You left, and everything was saved just before that.
        }
    }

    /** What live sync knows of your map. */
    fun saveMapSync() {
        worldMapSyncIndex.save()
        mapFlat.save()
    }

    fun save() {
        saveTogether(whose)
        mapFlat.save()
        flatRecord.save()
        saveOthers()
    }

    /**
     * Saves what a download or a friend's map being written as you left noted once these were closed
     * ([close]), on this thread, not the client's: [io] takes nothing more. Before that, leaving saves it.
     */
    fun saveLate() {
        if (!io.isShutdown || !io.awaitTermination(SAVE_WAIT_S, TimeUnit.SECONDS)) return
        (listOf(givenLand, guessedBiomes, mapServed, mapServedAt, downloadedGround, neverDrawn, worldMapSyncIndex) + written.values).forEach { it.takeAll().forEach { write -> write() } }
    }

    /**
     * Something is still being written that [saveLate] is to save once these are closed: opening them anew waits for that
     * too ([allSaved]), or it would be written over with what they were. To be called once it is done. Client thread.
     */
    fun expectLate(): () -> Unit {
        val done = CountDownLatch(1)
        saving += Saving(folder) { done.await(minOf(it, SAVE_WAIT_S), TimeUnit.SECONDS) }
        return done::countDown
    }

    /** You left a server with no BlueMap, or its settings changed ([restarting]), with [handOver] still on it. A [Session] sees to this itself. */
    internal fun end(restarting: Boolean, handOver: Boolean) {
        if (!restarting) Log.guarded("Could not note what Voxy had not taken in yet") { doubtInLine() }
        if (!handOver) Log.guarded("Could not note what Distant Horizons had not taken in yet") { doubtDhInLine() }
        Log.guarded("Could not save this server's records") { save() }
        if (handOver) handOver() else close()
    }

    /** For the next session on this server: every save so far is in its file, and live sync checks the map afresh. */
    fun handOver() {
        listOf(flatRecord, bobbyFlat, dhFlat, mapFlat).forEach { it.checkedAt.clear() }
        try {
            io.submit {}.get(SAVE_WAIT_S, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            tooSlow()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Takes no more saves, and waits a moment for those under way: they run on a daemon thread, which the game quitting would stop part way. */
    fun close() {
        saving += Saving(folder) { io.awaitTermination(it, TimeUnit.SECONDS) }
        io.shutdown() // not Now: let the last saves finish
        try {
            if (!io.awaitTermination(SAVE_WAIT_S, TimeUnit.SECONDS)) tooSlow()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun tooSlow() = Log.warn("The last saves of {} did not finish in {} s", folder.fileName, SAVE_WAIT_S)

    companion object {
        /** Those of the server you are on, whether or not it has a BlueMap; null in single player without one and outside a world. */
        @Volatile var current: ServerRecords? = null
            internal set

        /** Saves to [folder] still under way of records that were closed: [ended] waits for them up to so many seconds, and says whether they are done. */
        private class Saving(val folder: Path, val ended: (seconds: Long) -> Boolean)

        /** Client thread. */
        private val saving = ArrayList<Saving>()

        /** Whether all that was closed is in its files in [folder], waited for up to [seconds]. */
        internal fun allSaved(folder: Path, seconds: Long = SAVE_WAIT_S): Boolean {
            saving.removeAll { it.ended(0L) }
            return saving.filter { it.folder == folder }.all { it.ended(seconds) }
        }

        private const val MAPS = "maps-since.properties"

        /** In [givenLand]: there was land on your map already that nothing says whose it is, so it counts as yours. */
        const val LAND_BEFORE = 1

        /** In [givenLand]: BlueMap's land that Bobby showed your map. */
        const val LAND_SHOWN = -1

        /** Whether a value of [givenLand] says the land is a friend's. */
        fun isFriends(given: Int): Boolean = given != 0 && given != LAND_BEFORE && given != LAND_SHOWN

        /** [key] for [world] of [dimension], null for the main one. */
        internal fun keyOf(dimension: String, world: String?): String = if (world == null) dimension else "$dimension@${shortName(world)}"

        /** Asked for every chunk that is written. */
        private val keys = ConcurrentHashMap<Path, String>()

        /** A short name for the map with its region files in [map]. The same in a copy of the game folder, whose records are copied too. */
        internal fun mapKey(map: Path): String = keys[map] ?: NotedFolder.game().let { game -> mapKey(map, game).also { if (game != null) keys[map] = it } }

        internal fun mapKey(map: Path, game: Path?): String =
            game?.let { MapHome.below(map, it) }?.let { shortName("in the game folder: " + it.joinToString("/")) } ?: fullKey(map)

        private fun fullKey(map: Path): String = shortName(map.toAbsolutePath().normalize().toString())

        internal fun shortName(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

        /** How long leaving or starting again waits for the last saves. */
        private const val SAVE_WAIT_S = 2L
    }
}
