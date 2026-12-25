package com.skystormer.skysmapexposer.serverdata

import kotlin.math.abs

/**
 * Where the server's land goes into your mods now: [reach] chunks around you, for each of [mods]. BlueMap leaves those
 * chunks alone. It never changes, a new one is made instead, so any thread can use it.
 */
class ServerRange(val dimension: String, val x: Int, val z: Int, val reach: Int, val mods: Set<String>) {

    fun covers(mod: String, dimension: String, chunkX: Int, chunkZ: Int): Boolean =
        dimension == this.dimension && mod in mods && abs(chunkX.toLong() - x) <= reach && abs(chunkZ.toLong() - z) <= reach

    /** Whether all chunks from ([x0], [z0]) to ([x1], [z1]) are in it. */
    fun coversAll(mod: String, dimension: String, x0: Int, z0: Int, x1: Int, z1: Int): Boolean =
        covers(mod, dimension, x0, z0) && covers(mod, dimension, x1, z1)

    fun coversSome(mod: String, dimension: String, x0: Int, z0: Int, x1: Int, z1: Int): Boolean =
        covers(mod, dimension, x.coerceIn(x0, x1), z.coerceIn(z0, z1))

    companion object {
        /** BlueMap starts this many chunks before the server's land ends, so there is no gap while you move. */
        const val OVERLAP = 4

        /** The range now, for a server that sends [distance] chunks. The same object as [before] if nothing changed. */
        fun of(before: ServerRange?, dimension: String, x: Int, z: Int, distance: Int, mods: Set<String>): ServerRange? {
            val reach = distance - OVERLAP
            if (reach < 0 || mods.isEmpty()) return null
            if (before != null && before.x == x && before.z == z && before.reach == reach && before.dimension == dimension && before.mods == mods) return before
            return ServerRange(dimension, x, z, reach, mods)
        }

        /** Whether the server stopped sending something it sent [before] in the same dimension. Walking on is not that. */
        fun shrank(before: ServerRange?, now: ServerRange?): Boolean = when {
            before == null -> false
            now == null -> true
            else -> now.dimension == before.dimension && (now.reach < before.reach || !now.mods.containsAll(before.mods))
        }
    }
}

/** Notices when the server no longer answers what it is asked. It may have been switched off without a word. Client thread. */
internal class Quiet {
    /** When it was asked the question that is still open, or null. */
    private var askedAt: Long? = null

    fun asked(now: Long) {
        if (askedAt == null) askedAt = now
    }

    /** Something came, or nothing is asked any more. */
    fun heard() {
        askedAt = null
    }

    fun isQuiet(now: Long): Boolean = askedAt.let { it != null && now - it >= QUIET_MS }

    companion object {
        /** Long, as a busy server may take its time. */
        const val QUIET_MS = 60_000L
    }
}
