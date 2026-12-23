package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.chunk.LevelChunk
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the server's land off your maps where it may not go there ([ServerData.onMaps]). Xaero's World Map and JourneyMap
 * draw every chunk the game has, and the ones Bobby shows are among them. Small hooks in both ask [skips] before they
 * draw one. Chunks the game itself got from the server are never skipped.
 *
 * Where the server's land may go on maps, the same hooks tell whose land the map draws there by itself.
 */
object MapSkip {

    /** A chunk Bobby shows that is not yours: the server's, or else BlueMap's. */
    private class Note(val servers: Boolean) {
        /** The map was offered it, and that is written down. */
        @Volatile var offered = false
    }

    /** Weak, so a chunk Bobby lets go of goes away here too. */
    private val notes: MutableMap<Any, Note> = Collections.synchronizedMap(WeakHashMap())

    /** Where the map was offered a chunk of BlueMap's by Bobby since you joined. Nothing else says that this land is on it. */
    private val blueMaps: MutableSet<Pair<String, Long>> = ConcurrentHashMap.newKeySet()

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
        if (chunk == null || tag == null) return
        val servers = SavedChunk.isServers(tag)
        if (servers || tag.getBooleanOr(SavedChunk.BLUEMAP, false)) notes[chunk] = Note(servers)
    }

    /** Whether a map must not draw [chunk]. Asked for each chunk a map looks at, on its own threads. */
    @JvmStatic
    fun skips(chunk: Any?): Boolean {
        if (chunk !is LevelChunk || !MapExposerClient.isBobbyChunk(chunk)) return false
        val note = notes[chunk]
        if (!ServerData.onMaps && skips(bobbys = true, bobbyTells) { note?.servers == true }) return true
        val records = ServerRecords.current ?: return false
        if (note == null) return false
        val dimension = chunk.level.dimension().identifier().toString()
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        // Your map has the server's land there already, which is better. Its real biomes would turn into guesses again.
        if (!note.servers && ServerGround.isServers(records, dimension, x, z)) return true
        if (!note.offered) {
            note.offered = true
            if (note.servers) ServerGround.noteOffered(records, dimension, x, z)
            else {
                ServerGround.noteBlueMapOffered(records, dimension, x, z)
                blueMaps.add(dimension to Protocol.pack(x, z))
            }
        }
        return false
    }

    /** Whether your map may have drawn BlueMap's land there by itself, because Bobby showed it. */
    internal fun drewBlueMaps(dimension: String, x: Int, z: Int): Boolean = (dimension to Protocol.pack(x, z)) in blueMaps

    fun left() = blueMaps.clear()

    /** If we can't tell where Bobby's chunks are from, none of them is drawn. */
    internal inline fun skips(bobbys: Boolean, bobbyTells: Boolean, servers: () -> Boolean): Boolean = bobbys && (!bobbyTells || servers())
}
