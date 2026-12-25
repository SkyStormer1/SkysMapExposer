package com.skystormer.skysmapexposer.download.xaero

/** Has [begin] start on a few of [regions] before they are asked for, in their order. A region asked for again is begun anew. */
internal class LookAhead<T>(regions: Collection<Pair<Int, Int>>, private val ahead: Int, private val begin: (Int, Int) -> T) {
    private val left = ArrayDeque(regions)
    private val begun = HashMap<Pair<Int, Int>, T>()

    /** What was begun for region ([x], [z]). */
    fun take(x: Int, z: Int): T {
        while (left.isNotEmpty() && begun.size < ahead) left.removeFirst().let { begun[it] = begin(it.first, it.second) }
        return begun.remove(x to z) ?: begin(x, z)
    }
}
