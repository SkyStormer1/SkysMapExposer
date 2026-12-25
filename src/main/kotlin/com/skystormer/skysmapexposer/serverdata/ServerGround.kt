package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.overlay.CoverDates
import java.nio.file.Path
import kotlin.math.abs

/**
 * Which chunks of your map are land the server sent, and what may be written over what. The map itself does not say where
 * a chunk is from, so it comes from this mod's records. For each chunk the server sent they keep the minute it was written
 * ([ServerRecords.mapServedAt]) and the second the server's copy is from ([ServerRecords.mapServed]). Both go away once you
 * load the chunk yourself, or something else is written there. Any thread.
 */
object ServerGround {

    /** What the records say about a chunk. Everything but [served] is in minutes, and 0 means never. */
    class Known(
        /** BlueMap's land is there, written by this mod. */
        val blueMaps: Boolean,
        /** When you were there, unless that was before your "Cover map before" date. */
        val visited: Int,
        /** You were not in every chunk around it. The maps leave such a chunk empty even though you had it loaded. */
        val atTheEdge: Boolean,
        /** When a biome that is not known for sure was last written there: by BlueMap, or from a friend's file. */
        val guessed: Int,
        /** Your map was seen to have land there, and nothing says whose. */
        val mapped: Boolean,
        /** The second the server's copy on your map is from. */
        val served: Long,
    )

    /**
     * On the map with its region files in [map], null for any. The server's land counts only where it was written into that
     * one, and your visits only from when there was that one ([ServerRecords.sinceOf]): else a second map, or another world
     * of a network, would stay black there.
     */
    private fun known(records: ServerRecords, dimension: String, x: Int, z: Int, map: Path?): Known {
        fun visited(cx: Int, cz: Int) = records.visits.lastSeen(dimension, cx, cz)
        val synced = records.worldMapSyncIndex
        val visited = visited(x, z)
        val season = Session.current?.takeIf { it.records === records }?.let { CoverDates.coverBefore(it, dimension) } ?: 0
        val from = maxOf(season, map?.let(records::sinceOf) ?: 0)
        val isHere = map == null || records.writtenIn(map).lastSeen(dimension, x, z) != 0
        val guessed = records.guessedBiomes.lastSeen(dimension, x, z)
        return Known(
            blueMaps = records.downloadedGround.lastSeen(dimension, x, z) != 0 || synced.get(dimension, x, z) > 0 ||
                (visited == 0 && guessed != 0 && MapSkip.drewBlueMaps(dimension, x, z)) || DownloadedGround.isEdge(records, dimension, x, z),
            visited = if (visited < from) 0 else visited,
            atTheEdge = visited != 0 && (-1..1).any { dz -> (-1..1).any { dx -> visited(x + dx, z + dz) == 0 } },
            guessed = guessed,
            mapped = synced.isExternal(dimension, x, z),
            served = if (isHere) abs(records.mapServed.lastSeen(dimension, x, z).toLong()) else 0L,
        )
    }

    /** What your map has at a chunk, for asking the server. Nothing, where the map may be empty: only opening it can tell. */
    fun held(records: ServerRecords, dimension: String, x: Int, z: Int, map: Path? = null): Held = held(known(records, dimension, x, z, map))

    internal fun held(known: Known): Held = when {
        known.blueMaps -> Held(Origin.BLUEMAP, 0L)
        known.served != 0L -> Held(Origin.SERVER, known.served)
        known.visited != 0 && !(known.atTheEdge && !known.mapped) -> Held(Origin.SEEN, before(known.visited))
        known.mapped -> if (known.guessed != 0) Held(Origin.SEEN, before(known.guessed)) else Held.UNKNOWN
        else -> Held.NOTHING
    }

    /** Whether a copy from second [time] may go over what your map has there. If not, it may still fill an empty chunk. */
    fun mayReplace(records: ServerRecords, dimension: String, x: Int, z: Int, time: Long, map: Path? = null): Boolean = mayReplace(known(records, dimension, x, z, map), time)

    internal fun mayReplace(known: Known, time: Long): Boolean = when {
        known.blueMaps -> true
        known.served != 0L -> !Rules.isOlder(time, known.served)
        // Yours: only something newer.
        known.visited != 0 -> time > before(known.visited)
        // From a friend's file, which has no dates, so the minute you added it has to do.
        known.guessed != 0 -> time > before(known.guessed)
        else -> false
    }

    /** What the records say about a chunk on one cave layer, in minutes, 0 for never. */
    class OnLayer(
        /** When land that is not yours was last written there: the server's, or BlueMap's ([ServerRecords.writtenIn]). */
        val written: Int,
        /** When you were at the chunk, at whatever height. */
        val visited: Int,
    ) {
        /** Nothing of yours is there: you were not at the chunk after that land was written. */
        val isOthers: Boolean get() = written != 0 && written > visited
    }

    /**
     * The other records are for the whole chunk, so on a cave layer they can't say whose land is there. What was written into
     * the layer's own folder can. Land nothing is known of there is left alone.
     */
    fun onLayer(records: ServerRecords, dimension: String, x: Int, z: Int, map: Path) =
        OnLayer(records.writtenIn(map).lastSeen(dimension, x, z), records.visits.lastSeen(dimension, x, z))

    /** [mayReplace] for a cave layer. */
    internal fun mayReplace(there: OnLayer, time: Long): Boolean = there.isOthers || (there.visited != 0 && time > before(there.visited))

    /** Whether the layer has the server's copy that came at minute [cameAt] already, so it does not have to be drawn again. */
    internal fun isDrawn(there: OnLayer, cameAt: Int): Boolean = there.isOthers && there.written >= cameAt

    /** The second a minute began, and a minute early because clocks differ. */
    private fun before(minute: Int): Long = minute * 60L - 60L

    fun isServers(records: ServerRecords, dimension: String, x: Int, z: Int): Boolean = records.mapServed.lastSeen(dimension, x, z) != 0

    /**
     * The server's copy from second [time] is on your map now, the one with its region files in [map]. [biomesKnown] is false if it has a biome this version of the
     * game does not know, or if the map may still name an older one. It is then marked "(guessed)" ([isGuess]).
     */
    fun note(records: ServerRecords, dimension: String, x: Int, z: Int, time: Long, biomesKnown: Boolean, map: Path?, now: Int = Clock.nowMinutes()) {
        records.mapServed.note(dimension, x, z, time.toInt().coerceAtLeast(1) * if (biomesKnown) 1 else -1)
        records.mapServedAt.note(dimension, x, z, now)
        records.downloadedGround.forget(dimension, x, z)
        records.givenLand.forget(dimension, x, z)
        records.worldMapSyncIndex.remove(dimension, x, z)
        noteWritten(records, dimension, x, z, map, now)
        // From this same minute, but it was there first ([isGuess]).
        if (records.guessedBiomes.lastSeen(dimension, x, z) >= now) records.guessedBiomes.note(dimension, x, z, now - 1)
    }

    /**
     * The map was offered a chunk of the server's that Bobby shows, and draws it by itself, or not. Without a note its land
     * would count as nobody's from then on. So it counts as the server's, but as old as can be, and with biomes that are
     * not sure: the server is still asked for it, and what comes is written over it. [map] has the map's region files, or is
     * null if that can't be told just now: then the land counts as yours when it comes to copies.
     */
    fun noteOffered(records: ServerRecords, dimension: String, x: Int, z: Int, map: Path?, now: Int = Clock.nowMinutes()) {
        val known = known(records, dimension, x, z, map)
        if (known.blueMaps || known.served != 0L) return
        // Your map had land there that nothing says whose it is. It still counts as yours, or it could be lost without a copy.
        if (known.mapped && known.guessed == 0 && records.givenLand.lastSeen(dimension, x, z) == 0) records.givenLand.note(dimension, x, z, ServerRecords.LAND_BEFORE)
        records.mapServed.note(dimension, x, z, -1)
        records.mapServedAt.note(dimension, x, z, now)
        records.worldMapSyncIndex.remove(dimension, x, z)
        noteWritten(records, dimension, x, z, map, now)
    }

    private fun noteWritten(records: ServerRecords, dimension: String, x: Int, z: Int, map: Path?, now: Int) {
        if (map != null) records.writtenIn(map).note(dimension, x, z, now)
    }

    /**
     * The same for a chunk of BlueMap's that Bobby shows. Only where nothing is known of the land your map has there, or
     * it could be yours.
     */
    fun noteBlueMapOffered(records: ServerRecords, dimension: String, x: Int, z: Int, map: Path?, now: Int = Clock.nowMinutes()) {
        val known = known(records, dimension, x, z, map)
        if (known.blueMaps || known.served != 0L || known.mapped || records.visits.lastSeen(dimension, x, z) != 0) return
        if (records.givenLand.lastSeen(dimension, x, z) != 0) return
        records.givenLand.note(dimension, x, z, ServerRecords.LAND_SHOWN)
        noteWritten(records, dimension, x, z, map, now)
    }

    /** Something else is there now. */
    fun forget(records: ServerRecords, dimension: String, x: Int, z: Int) {
        records.mapServed.forget(dimension, x, z)
        records.mapServedAt.forget(dimension, x, z)
    }

    /**
     * Whether the biome your map has at a chunk is a guess. [written] is the minute a guess was last written there (0: never),
     * which is kept: after an undo that guess is on your map again. The server's real biomes count over it as long as they
     * are there. [seen] is when you were there.
     */
    fun isGuess(written: Int, seen: Int, served: Int, servedAt: Int): Boolean = when {
        served < 0 -> true
        written == 0 || seen > written -> false
        else -> served == 0 || servedAt <= written
    }
}
