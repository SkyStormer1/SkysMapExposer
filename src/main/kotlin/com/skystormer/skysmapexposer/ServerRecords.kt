package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.terrain.DhGround
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What is known of a server's chunks, by dimension: where you were, and whose ground is where. They belong to
 * the server's [folder], not to a [Session]: one that is started again on the same server (its settings saved,
 * `reload`) takes them over as they are, so nothing noted is lost, and a fill or a download that goes on
 * from before still notes into what is used now.
 */
class ServerRecords(val folder: Path) {

    /** Saves only, so leaving waits for nothing else ([close]). */
    val io: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer IO"))

    /** When you last had each chunk loaded. */
    val visits = VisitLog(folder, io)

    /** When a download last wrote a guessed biome into each chunk ([com.skystormer.skysmapexposer.biomes.DownloadedGuesses]). */
    val guessedBiomes = VisitLog(folder, io, "guessed-biomes")

    /** When BlueMap was last written into each chunk of your map ([com.skystormer.skysmapexposer.download.DownloadedGround]). */
    val downloadedGround = VisitLog(folder, io, "downloaded-ground", startFrom = guessedBiomes)
    val voxySyncIndex = VoxySyncIndex(folder, io)

    /** Chunks synced from BlueMap on top of ground you explored, so later updates keep what is under it. */
    val keptGround = VisitLog(folder, io, "voxy-kept")

    /** When the server last sent each chunk for Voxy itself ([com.skystormer.skysmapexposer.terrain.ServerSideChunks]). */
    val servedGround = VisitLog(folder, io, "voxy-served")
    val worldMapSyncIndex = VoxySyncIndex(folder, io, prefix = "worldmap-sync")
    val flatRecord = FlatRecord(folder, io)
    val bobbyFlat = FlatRecord(folder, io, "bobby-flat")
    val dhFlat = FlatRecord(folder, io, "dh-flat")

    /** The chunks this mod gave Distant Horizons. */
    val dhGround = DhGround(folder, io)

    /** Both records together, the kept ground first: without it the index alone would call explored ground BlueMap's. */
    fun saveVoxySync() {
        keptGround.save()
        servedGround.save()
        voxySyncIndex.save()
    }

    /** What live sync knows of the ground this mod filled in Bobby and Distant Horizons. */
    fun saveCopies() {
        dhGround.save()
        bobbyFlat.save()
        dhFlat.save()
    }

    fun save() {
        visits.save()
        guessedBiomes.save()
        downloadedGround.save()
        saveVoxySync()
        worldMapSyncIndex.save()
        flatRecord.save()
        saveCopies()
    }

    /**
     * Saves what a download or a friend's map being written as you left noted once these were closed
     * ([close]), on this thread, not the client's: [io] takes nothing more. Before that, leaving saves it.
     */
    fun saveLate() {
        if (!io.isShutdown || !io.awaitTermination(SAVE_WAIT_S, TimeUnit.SECONDS)) return
        guessedBiomes.save(Runnable::run)
        downloadedGround.save(Runnable::run)
        worldMapSyncIndex.save(Runnable::run)
    }

    /** For the next session on this server: every save so far is in its file, and live sync checks the map afresh. */
    fun handOver() {
        listOf(flatRecord, bobbyFlat, dhFlat).forEach { it.checkedAt.clear() }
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
        io.shutdown() // not Now: let the last saves finish
        try {
            if (!io.awaitTermination(SAVE_WAIT_S, TimeUnit.SECONDS)) tooSlow()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun tooSlow() = Log.warn("The last saves of {} did not finish in {} s", folder.fileName, SAVE_WAIT_S)

    private companion object {
        /** How long leaving or starting again waits for the last saves. */
        const val SAVE_WAIT_S = 2L
    }
}
