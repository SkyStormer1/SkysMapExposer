package com.skystormer.skysmapexposer.biomes

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Session

/**
 * Which chunks a download of BlueMap wrote a guessed biome into ([BiomeGuide], or a stand-in where
 * there was no guess), or a shared map file wrote its own into, which nothing here has confirmed
 * yet, so both maps can say "(guessed)" there ([OverlayBiomes.marked]).
 *
 * A download has to write a biome into each block it adds: Xaero and JourneyMap shade grass,
 * leaves and water by it. Once written, the map names that biome as its own, with nothing to tell
 * a guess from one you saw. So each download or shared file notes, chunk by chunk, the minute it wrote them
 * there, in the session's record of them ([Session.guessedBiomes]), kept beside the record of your
 * visits ([Session.visits]) and in the same form. A chunk's biome stops being a guess once you load
 * that chunk later than it was written (the chunk then comes off the record, see
 * [com.skystormer.skysmapexposer.MapExposerClient]).
 */
object DownloadedGuesses {

    /** Notes that a download or a shared map file just wrote biomes into [chunks] (x, z) of [dimension] on [session]'s server. Any thread. */
    fun note(session: Session, dimension: String, chunks: Collection<Pair<Int, Int>>) {
        val now = Clock.nowMinutes()
        for ((chunkX, chunkZ) in chunks) session.guessedBiomes.record(dimension, chunkX, chunkZ, now)
    }

    /**
     * Whether the biome your map has at block ([x], [z]) of [dimension] is a download's guess or a
     * shared file's: one was written into its chunk and you have not loaded that chunk since. Any thread.
     */
    fun isGuess(dimension: String, x: Int, z: Int): Boolean {
        val session = Session.current ?: return false
        val written = session.guessedBiomes.lastSeen(dimension, x shr 4, z shr 4)
        return unconfirmed(written, session.visits.lastSeen(dimension, x shr 4, z shr 4))
    }

    /** Whether a chunk whose biomes were [written] then (0 for never) and that you last loaded at [seen], in [Clock] minutes, still waits for you. */
    fun unconfirmed(written: Int, seen: Int): Boolean = written != 0 && seen <= written
}
