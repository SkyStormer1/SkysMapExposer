package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * Work that reaches into JourneyMap's own classes: [working] until those turn out not to be as expected, and then nothing
 * more is tried until the game is restarted. Any other error, as a file in use or a full drive, may be over the next time.
 */
internal class JourneyMapTrouble(
    /** What is not done any more once it stopped, for the log. */
    private val without: String,
    /** What was not done this once. */
    private val skipped: String,
) {
    @Volatile
    var working = true
        private set

    private val told = AtomicInteger()

    /** An error [doing] something. */
    fun met(doing: String, e: Throwable) {
        if (isJourneyMaps(e)) stop(doing, e)
        else if (told.incrementAndGet() <= MOST_TOLD) Log.warn("$skipped ({}): {}", doing, e.toString())
    }

    fun stop(doing: String, e: Throwable) {
        if (!working) return
        working = false
        Log.warn("$without ({}): {}", doing, e.toString())
    }

    companion object {
        /** So many errors go in the log, not one for each region of a big download. */
        private const val MOST_TOLD = 20

        /** Whether [e] says that JourneyMap's classes are not what this mod was made for. */
        fun isJourneyMaps(e: Throwable): Boolean = e is LinkageError || e is ReflectiveOperationException || e is ClassCastException
    }
}
