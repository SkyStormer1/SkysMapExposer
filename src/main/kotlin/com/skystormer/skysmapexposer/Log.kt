package com.skystormer.skysmapexposer

import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the mod writes to the log: jobs started and finished, and things that went wrong, each
 * once. Why nothing is drawn at a given moment is shown by `/mapexposer` instead of being written
 * every frame.
 */
object Log {

    private val LOGGER = LoggerFactory.getLogger("skysmapexposer")

    fun info(message: String, vararg arguments: Any?) = LOGGER.info(prefix(message), *arguments)

    fun warn(message: String, vararg arguments: Any?) = LOGGER.warn(prefix(message), *arguments)

    fun error(message: String, cause: Throwable) = LOGGER.error(prefix(message), cause)

    /** Runs [block], writing [failure] and the error to the log if it throws anything; nothing more is done about it. */
    inline fun guarded(failure: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            error(failure, e)
        }
    }

    private fun prefix(message: String) = "[Sky's Map Exposer] $message"
}

/** Warnings said once for each key, however often the same goes wrong. Safe from any thread. */
internal class Once<K : Any> {
    private val said = ConcurrentHashMap.newKeySet<K>()

    /** [Log.warn], if nothing was said for [key] yet. */
    fun warn(key: K, message: String, vararg arguments: Any?) {
        if (said.add(key)) Log.warn(message, *arguments)
    }
}

/** Warnings of which only the first [limit] are said, whatever they are about. Safe from any thread. */
internal class FirstFew(private val limit: Int) {
    private val count = AtomicInteger()

    /** [Log.warn], while fewer than [limit] were said. */
    fun warn(message: String, vararg arguments: Any?) {
        if (count.getAndIncrement() < limit) Log.warn(message, *arguments)
    }
}
