package com.skystormer.skysmapexposer.journeymap

/**
 * Which regions JourneyMap let go of and may not have saved yet, by any key. It saves one some time after, on whatever
 * thread next tidies its cache. Until that is over the file is old, or not there yet. Client thread.
 */
internal class JourneyMapLetGo<K> {
    private var held: Set<K> = emptySet()

    /** Those it no longer holds, with when its cache was first tidied after that; 0 if it was not yet. */
    private val gone = HashMap<K, Long>()

    /** [now] is all that JourneyMap holds. To be told often enough that no region comes and goes unseen. */
    fun look(now: Set<K>) {
        (held - now).forEach { gone[it] = 0L }
        gone.keys.removeAll(now)
        held = now
    }

    /** Those it let go of since its cache was last tidied, or not long before. */
    fun waiting(): Set<K> = gone.keys.toSet()

    /**
     * Its cache was tidied at [now]: what it let go of before is saved, or another thread is at it since before now. That
     * is only known of [these], should the tidying have begun a while ago ([waiting]).
     */
    fun tidied(now: Long, these: Set<K> = waiting()) {
        gone.entries.removeIf { it.value != 0L && now - it.value !in 0..SAVED_WITHIN_MS }
        gone.replaceAll { region, at -> if (at == 0L && region in these) now else at }
    }

    /** Whether all that JourneyMap drew in [region] is in its file. Not while it holds it. */
    fun isSaved(region: K): Boolean = region !in held && region !in gone

    companion object {
        /** JourneyMap takes some hundredths of a second for a picture. */
        const val SAVED_WITHIN_MS = 2_000L
    }
}
