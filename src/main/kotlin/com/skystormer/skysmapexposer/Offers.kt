package com.skystormer.skysmapexposer

import java.util.concurrent.ThreadLocalRandom

/**
 * Things a line in chat offers, each under a number the line's button gives back when it is clicked.
 * Only the [keep] added most lately are kept, or with [byUse] those added or asked for most lately,
 * so a button from long ago finds nothing. Not thread safe.
 */
class Offers<T : Any>(private val keep: Int, byUse: Boolean = false) {

    private val offered = LinkedHashMap<Int, T>(16, 0.75f, byUse)

    /** Keeps [thing] as the newest, under [id], a random number unless it has one of its own already. Returns the number. */
    fun add(thing: T, id: Int = ThreadLocalRandom.current().nextInt(1 shl 30)): Int {
        offered.remove(id)
        offered[id] = thing
        offered.trimTo(keep, emptyList())
        return id
    }

    /** What was offered as [id], or null once it has been let go of. */
    operator fun get(id: Int): T? = offered[id]

    /** The number of the newest, if there is any. */
    val newest: Int? get() = offered.keys.lastOrNull()

    fun clear() = offered.clear()
}
