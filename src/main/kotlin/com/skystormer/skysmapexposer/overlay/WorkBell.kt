package com.skystormer.skysmapexposer.overlay

/**
 * Lets threads that take work off a list sleep while there is none. The list is searched outside the
 * lock: searching thousands of 3D tiles inside it kept the game waiting to add one, for up to a second.
 */
internal class WorkBell<T : Any> {
    // A Java object, which Kotlin's Any is not: it is waited on.
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()

    /** How often it rang; changed under [lock]. */
    private var rings = 0L
    private var closed = false

    /** There is something new on the list. Never waits for a search. Any thread. */
    fun ring() = synchronized(lock) {
        rings++
        lock.notifyAll()
    }

    /** No more work: every [next] returns null, also those asleep. */
    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    /** What [find] finds on the list, asked again at each [ring], and every second; null once closed. */
    fun next(find: () -> T?): T? {
        while (true) {
            val heard = synchronized(lock) { if (closed) return null else rings }
            find()?.let { return it }
            synchronized(lock) {
                // Rung during the search: what was added may have been missed, so searched again at once.
                if (!closed && rings == heard) lock.wait(CHECK_MS)
            }
        }
    }

    private companion object {
        const val CHECK_MS = 1_000L
    }
}
