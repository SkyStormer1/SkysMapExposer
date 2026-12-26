package com.skystormer.skysmapexposer.terrain

//? if <26.4 {
import com.skystormer.skysmapexposer.biomes.BiomeZoom
//?}
import com.skystormer.skysmapexposer.overlay.VisitLog
import net.minecraft.client.multiplayer.ClientLevel

/**
 * Which world the records of Voxy's or Distant Horizons' land are about. A server can have several worlds with the same
 * dimensions behind one address, and the records are for the address. So [log] has the world each chunk was last written
 * in. In another world the records say nothing about what is there, so it may be land you explored.
 *
 * Chunks written before this was kept count as of the first world seen since: nearly every server has only the one.
 */
class FarWorlds(private val log: VisitLog) {

    /** Whether the records of the chunk are about [world] ([idOf]). */
    fun isAbout(dimension: String, chunkX: Int, chunkZ: Int, world: Int): Boolean {
        if (world == UNKNOWN) return false
        val first = first(dimension, world)
        val written = log.lastSeen(dimension, chunkX, chunkZ)
        return if (written == 0) first == world else written == world
    }

    /** This mod or the server wrote the chunk in [world], and that is what its records are about now. */
    fun note(dimension: String, chunkX: Int, chunkZ: Int, world: Int) {
        first(dimension, world)
        log.note(dimension, chunkX, chunkZ, world)
    }

    @Synchronized
    private fun first(dimension: String, world: Int): Int {
        val first = log.lastSeen(dimension, NOWHERE, NOWHERE)
        if (first != 0 || world == UNKNOWN) return first
        log.note(dimension, NOWHERE, NOWHERE, world)
        return world
    }

    companion object {
        /** It can't be told which world it is. Never the same as any, itself included. */
        const val UNKNOWN = 1

        /** The first world seen is noted at a chunk no world reaches. */
        private const val NOWHERE = Int.MAX_VALUE

        /** Whether the far terrain mods can tell worlds with different seeds apart in this Minecraft version. */
        //? if >=26.4 {
        /*const val APART = false
        *///?} else {
        const val APART = true
        //?}

        /** The server sends a number for each of its worlds, made from the world's seed. Voxy tells them apart by it too. */
        //? if >=26.4 {
        /*// 26.4 is not sent it any more, so all its worlds count as one.
        @Suppress("UNUSED_PARAMETER")
        fun idOf(level: ClientLevel): Int = idOf(0L)
        *///?} else {
        fun idOf(level: ClientLevel): Int = BiomeZoom.seedOf(level)?.let(::idOf) ?: UNKNOWN
        //?}

        internal fun idOf(seed: Long): Int = seed.hashCode().let { if (it == 0 || it == UNKNOWN) 2 else it }
    }
}
