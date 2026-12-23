package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.chunk.LevelChunk
import java.util.Collections
import java.util.WeakHashMap

/**
 * Keeps the server's land off your maps where it may not go there ([ServerData.onMaps]). Xaero's World Map and JourneyMap
 * draw every chunk the game has, and the ones Bobby shows are among them. Small hooks in both ask [skips] before they
 * draw one. Chunks the game itself got from the server are never skipped.
 */
object MapSkip {

    /** Bobby's chunks that came from the server. Weak, so a chunk Bobby lets go of goes away here too. */
    private val servers: MutableSet<Any> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /** Whether [made] is told of every chunk Bobby shows. If not, we can't tell where a chunk of Bobby's is from. */
    @Volatile private var bobbyTells = false

    /** Once the game is up. Whether every installed map asks before it draws a chunk. */
    fun check(): Boolean {
        bobbyTells = MapMods.bobby && MapExposerClient.injected("de.johni0702.minecraft.bobby.ChunkSerializer", "noteServerLand")
        val xaero = !MapMods.xaeroWorldMap || MapExposerClient.injected("xaero.map.MapWriter", "leaveServerLand")
        val journeyMap = !MapMods.journeyMap || MapExposerClient.injected("journeymap.client.task.multi.BaseMapTask", "leaveServerLand")
        return xaero && journeyMap
    }

    /** Bobby made [chunk] from [tag]. Any thread. */
    @JvmStatic
    fun made(chunk: LevelChunk?, tag: CompoundTag?) {
        if (chunk != null && tag != null && SavedChunk.isServers(tag)) servers.add(chunk)
    }

    /** Whether a map must not draw [chunk]. Asked for each chunk a map looks at, on its own threads. */
    @JvmStatic
    fun skips(chunk: Any?): Boolean =
        chunk != null && !ServerData.onMaps && skips(MapExposerClient.isBobbyChunk(chunk), bobbyTells) { chunk in servers }

    /** If we can't tell where Bobby's chunks are from, none of them is drawn. */
    internal inline fun skips(bobbys: Boolean, bobbyTells: Boolean, servers: () -> Boolean): Boolean = bobbys && (!bobbyTells || servers())
}
