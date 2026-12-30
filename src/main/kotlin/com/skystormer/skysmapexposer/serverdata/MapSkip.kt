package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.terrain.FarStores
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus
import java.nio.file.Path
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

    /** A chunk Bobby shows that is not as you saw it: the server's, or else BlueMap's; [yours] is one you did see, with something of BlueMap's in it. */
    private class Note(val servers: Boolean, val yours: Boolean) {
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
        val yours = SavedChunk.isOverSeen(tag)
        if (servers || yours || tag.getBooleanOr(SavedChunk.BLUEMAP, false)) notes[chunk] = Note(servers, yours)
    }

    /** Whether a map must not draw [chunk]. Asked for each chunk a map looks at, on its own threads. */
    @JvmStatic
    fun skips(chunk: Any?): Boolean {
        if (chunk !is LevelChunk || !MapExposerClient.isBobbyChunk(chunk)) return false
        if (hides(chunk)) return true
        val records = ServerRecords.current ?: return false
        val note = notes[chunk] ?: return false
        if (!note.offered) {
            val dimension = MapExposerClient.dimensionOf(chunk.level)
            val (x, z) = chunk.pos.x() to chunk.pos.z()
            note.offered = true
            val map = shown?.takeIf { it.level === chunk.level }?.folder
            if (note.servers) ServerGround.noteOffered(records, dimension, x, z, map)
            else {
                ServerGround.noteBlueMapOffered(records, dimension, x, z, map)
                blueMaps.add(dimension to Protocol.pack(x, z))
            }
        }
        return false
    }

    /** What [skips] answers, with nothing noted: for chunks that are only looked at beside the one to be drawn. */
    private fun hides(chunk: LevelChunk): Boolean {
        if (!MapExposerClient.isBobbyChunk(chunk)) return false
        // It is asked again later, when it is known which world this is.
        if (isAnothers(chunk)) return true
        val note = notes[chunk]
        if (!ServerData.onMaps && skips(bobbys = true, bobbyTells) { note?.servers == true }) return true
        val records = ServerRecords.current ?: return false
        if (note == null) return false
        // Far terrain takes up what BlueMap shows there, your map only if you let it (live sync's own setting for it).
        if (note.yours) return true
        // Your map has the server's land there already, which is better. Its real biomes would turn into guesses again.
        return !note.servers && ServerGround.isServers(records, MapExposerClient.dimensionOf(chunk.level), chunk.pos.x(), chunk.pos.z())
    }

    /**
     * Whether Bobby shows [chunk] from another of the server's worlds, or may do, as it can't tell them apart ([FarStores]).
     * One you saw in this world is left out too: your map drew it when you were there.
     */
    private fun isAnothers(chunk: LevelChunk): Boolean =
        MapExposerClient.isBobbyChunk(chunk) && (Worlds.waiting || isAnothers(FarStores.bobbyShows, notes[chunk] != null))

    internal fun isAnothers(shows: FarStores.Shown, ours: Boolean): Boolean = when (shows) {
        FarStores.Shown.THIS_ONES -> false
        FarStores.Shown.MIXED -> !ours
        FarStores.Shown.ANOTHERS -> true
    }

    /** Whether your map may have drawn BlueMap's land there by itself, because Bobby showed it. */
    internal fun drewBlueMaps(dimension: String, x: Int, z: Int): Boolean = (dimension to Protocol.pack(x, z)) in blueMaps

    /** A chunk the game got from the server, and whether your map drew it. */
    private class Real(val records: ServerRecords?, @Volatile var before: ServerRecords.BeforeReal?) {
        @Volatile var drawn = false

        /** The game let go of it, and it was noted as never drawn. */
        @Volatile var gone = false
    }

    private val reals: MutableMap<LevelChunk, Real> = Collections.synchronizedMap(WeakHashMap())

    /** The game got [chunk] from the server. Before that is noted. Client thread. */
    fun arrived(chunk: LevelChunk, records: ServerRecords) {
        val before = records.beforeReal(dimensionOf(chunk), chunk.pos.x(), chunk.pos.z())
        val known = reals[chunk]
        // Sent once more: what the first time took off the records is what counts.
        if (known?.before != null && known.records === records && !known.gone) return
        reals[chunk] = Real(records, before).also { it.drawn = known?.drawn == true }
    }

    /** The game lets go of [chunk], which [seen] notes. If your map never drew it, a download's land there stays BlueMap's. Client thread. */
    fun gone(chunk: LevelChunk, records: ServerRecords, seen: () -> Unit) {
        val real = reals[chunk]
        val before = real?.before
        // If we aren't told what the map draws, or didn't see the chunk come, it may have drawn it.
        if (!ServerData.mapsCanSkip || real == null || before == null || real.records !== records || real.gone) return seen()
        // Before it is asked: whichever comes later sees the other.
        real.gone = true
        if (real.drawn) return seen()
        records.leftUndrawn(dimensionOf(chunk), chunk.pos.x(), chunk.pos.z(), Clock.nowMinutes(), before, seen)
        if (real.drawn) records.drawnLate(dimensionOf(chunk), chunk.pos.x(), chunk.pos.z())
    }

    /**
     * A map is about to draw [chunk]. Xaero's World Map leaves one out as long as a chunk [around] it is missing. Asked for
     * each chunk a map looks at, on its own threads.
     */
    @JvmStatic
    fun drew(chunk: Any?, around: Boolean) {
        if (chunk !is LevelChunk || MapExposerClient.isBobbyChunk(chunk)) return
        val real = synchronized(reals) { reals.getOrPut(chunk) { Real(null, null) } }
        if (real.drawn) return
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        if (around && (-1..1).any { dz -> (-1..1).any { dx -> chunk.level.getChunk(x + dx, z + dz, ChunkStatus.FULL, false).let { it == null || it is LevelChunk && hides(it) } } }) return
        real.drawn = true
        if (real.gone) real.records?.drawnLate(dimensionOf(chunk), x, z)
    }

    private fun dimensionOf(chunk: LevelChunk) = MapExposerClient.dimensionOf(chunk.level)

    /** Which map draws [level] now, by the folder of its region files. */
    private class Shown(val level: Any, val folder: Path)

    @Volatile private var shown: Shown? = null
    private var ticks = 0

    /** Client thread, every tick: looks now and then which map is being drawn, for the notes made on the map's own threads. */
    fun tick(level: ClientLevel?) {
        if (shown != null && shown?.level !== level) shown = null
        if (++ticks % LOOK_TICKS != 0 || level == null) return
        shown = MapMods.adapter?.mappedFolder(MapExposerClient.dimensionOf(level))?.let { Shown(level, it) }
    }

    private const val LOOK_TICKS = 20

    fun left() {
        // The game may not say that it lets go of these. You were there until now, which is noted already.
        for ((chunk, real) in synchronized(reals) { reals.map { it.key to it.value } }) real.records?.let { gone(chunk, it) {} }
        reals.clear()
        blueMaps.clear()
        shown = null
    }

    /** If we can't tell where Bobby's chunks are from, none of them is drawn. */
    internal inline fun skips(bobbys: Boolean, bobbyTells: Boolean, servers: () -> Boolean): Boolean = bobbys && (!bobbyTells || servers())
}
