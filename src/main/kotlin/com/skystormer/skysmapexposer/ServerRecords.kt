package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.VisitLog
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
    val worldMapSyncIndex = VoxySyncIndex(folder, io, prefix = "worldmap-sync")

    fun save() {
        visits.save()
        guessedBiomes.save()
        downloadedGround.save()
        voxySyncIndex.save()
        worldMapSyncIndex.save()
    }

    /** For the next session on this server: every save so far is in its file. */
    fun handOver() {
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
