package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.backups.RecordsThen
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import java.nio.file.Path
import java.util.BitSet
import kotlin.math.abs

/**
 * Which chunks of your map have nothing but BlueMap's land: written by a download or by live sync, and not
 * loaded by you since. Live sync may write over these ([WorldMapSyncPolicy]); ground with no record
 * is yours or came from a friend, and stays as it is.
 *
 * Kept apart from the record of guessed biomes ([com.skystormer.skysmapexposer.biomes.DownloadedGuesses]),
 * which cannot answer this: filling Bobby notes its chunks there too, whether or not your map
 * already has ground of your own in them. But it is all there is of downloads made before this
 * record was kept, so this one starts from it, once for each dimension: a few chunks Bobby was
 * filled with before then may be taken for BlueMap's. Kept beside your visits, in the same form
 * ([Session.downloadedGround]); a chunk comes off once you load it.
 */
object DownloadedGround {

    /** Notes that [chunks] (x, z) of [dimension] are now BlueMap's on the map with its region files in [map]. Any thread. */
    fun note(session: Session, dimension: String, chunks: Collection<Pair<Int, Int>>, map: Path?) {
        val now = Clock.nowMinutes()
        val written = map?.let(session.records::writtenIn)
        for ((chunkX, chunkZ) in chunks) {
            session.downloadedGround.record(dimension, chunkX, chunkZ, now)
            session.records.givenLand.forget(dimension, chunkX, chunkZ)
            ServerGround.forget(session.records, dimension, chunkX, chunkZ)
            written?.note(dimension, chunkX, chunkZ, now)
        }
    }

    /**
     * [chunks] of [dimension] on the map in [map] came from a friend's map file. Those in [explored] (`z * 32 + x` in region [rx], [rz]) your
     * friend had been to, which counts like land you were in ([ServerRecords.givenLand]). Any thread.
     */
    fun noteFriends(records: ServerRecords, dimension: String, rx: Int, rz: Int, chunks: Collection<Pair<Int, Int>>, explored: BitSet, map: Path) {
        clear(records, dimension, chunks, map)
        val now = Clock.nowMinutes()
        val written = records.writtenIn(map)
        for ((x, z) in chunks) {
            records.givenLand.note(dimension, x, z, if (explored[(z - rz * 32) * 32 + x - rx * 32]) now else -now)
            written.note(dimension, x, z, now)
        }
    }

    /** Takes [chunks] of [dimension] off every record of being BlueMap's: a friend's map was written there, or they were cleared. [map] has its region files. Any thread. */
    fun clear(records: ServerRecords, dimension: String, chunks: Collection<Pair<Int, Int>>, map: Path) {
        val written = records.writtenIn(map)
        records.landChanged()
        for ((chunkX, chunkZ) in chunks) {
            records.downloadedGround.forget(dimension, chunkX, chunkZ)
            records.neverDrawn.forget(dimension, chunkX, chunkZ)
            records.worldMapSyncIndex.remove(dimension, chunkX, chunkZ)
            ServerGround.forget(records, dimension, chunkX, chunkZ)
            records.givenLand.forget(dimension, chunkX, chunkZ)
            written.forget(dimension, chunkX, chunkZ)
        }
    }

    /** The chunks of region ([rx], [rz]) that [goes] were cleared: no friend's land is there any more. Client thread. */
    fun friendsCleared(records: ServerRecords, dimension: String, rx: Int, rz: Int, goes: (Int, Int) -> Boolean) {
        for (i in 0 until 1024) {
            val x = InRegion.x(rx, i)
            val z = InRegion.z(rz, i)
            if (ServerRecords.isFriends(records.givenLand.lastSeen(dimension, x, z)) && goes(x, z)) records.givenLand.forget(dimension, x, z)
        }
    }

    fun isBlueMaps(session: Session, dimension: String, chunkX: Int, chunkZ: Int): Boolean =
        session.downloadedGround.lastSeen(dimension, chunkX, chunkZ) != 0 || isEdge(session.records, dimension, chunkX, chunkZ)

    /**
     * Whether the chunk is at the edge of a download into JourneyMap, which older versions wrote a part of without a note
     * here. They did note its biomes as guessed. So do a friend's file and Bobby, so that alone says nothing: a chunk
     * beside it has to be BlueMap's from the same minutes, or the server's now where only BlueMap's could make way for it.
     * If that is wrong after all, no record says the land is not yours, so it is copied before anything goes over it.
     */
    fun isEdge(records: ServerRecords, dimension: String, x: Int, z: Int): Boolean {
        val guessed = records.guessedBiomes.lastSeen(dimension, x, z)
        if (guessed == 0 || records.visits.lastSeen(dimension, x, z) != 0 || records.givenLand.lastSeen(dimension, x, z) != 0) return false
        if (ServerGround.isServers(records, dimension, x, z)) return false
        fun near(minute: Int) = minute != 0 && abs(minute - guessed) <= SAME_DOWNLOAD
        for (dz in -1..1) for (dx in -1..1) {
            if (dx == 0 && dz == 0) continue
            if (near(records.downloadedGround.lastSeen(dimension, x + dx, z + dz))) return true
            val served = abs(records.mapServed.lastSeen(dimension, x + dx, z + dz).toLong())
            // From before the download, so it did not go over a friend's land, which only makes way for something newer.
            if (served > 1L && served <= guessed * 60L - 60L && near(records.guessedBiomes.lastSeen(dimension, x + dx, z + dz))) return true
        }
        return false
    }

    /** How many minutes apart a download writes two chunks beside each other, at most. */
    private const val SAME_DOWNLOAD = 5

    /**
     * [regions] of [dimension], on the map with its region files in [map], were put back from a copy made at [copiedAt] (milliseconds; null: not
     * known): what was written since is gone from them, so what is there may be yours again. Where the copy came with what the
     * records said then ([then], by region), they say that again: after a redo the land is the download's as it was before
     * the undo. Not for a chunk you were at since. Any thread.
     */
    fun restored(
        records: ServerRecords, dimension: String, regions: Collection<Pair<Int, Int>>, copiedAt: Long?, map: Path, then: Map<Pair<Int, Int>, RecordsThen> = emptyMap(),
    ): Guesses {
        val written = records.writtenIn(map)
        val guesses = ArrayList<Pair<Int, Int>>()
        val back = ArrayList<Pair<Int, Int>>()
        records.landChanged()
        restored(records.downloadedGround, records.worldMapSyncIndex, dimension, regions, copiedAt) { x, z, since ->
            val was = then[(x shr 5) to (z shr 5)]
            val chunk = InRegion.index(x, z)
            if (was != null && !was.visitedSince(records, dimension, x, z, chunk)) {
                val guessed = records.guessedBiomes.lastSeen(dimension, x, z) != 0
                if (guessed && !was.wasGuessed(chunk)) guesses += x to z
                if (!guessed && was.wasGuessed(chunk)) back += x to z
                was.putBack(records, dimension, x, z, chunk, map)
                return@restored
            }
            records.neverDrawn.forget(dimension, x, z)
            if (records.mapServedAt.lastSeen(dimension, x, z) >= since) ServerGround.forget(records, dimension, x, z)
            val given = records.givenLand.lastSeen(dimension, x, z)
            // What Bobby showed has no minute there, only here.
            if ((if (given == ServerRecords.LAND_SHOWN) written.lastSeen(dimension, x, z) else abs(given)) >= since) records.givenLand.forget(dimension, x, z)
            if (written.lastSeen(dimension, x, z) >= since) written.forget(dimension, x, z)
            // It would call the real biome that is back a guess, and what you saw as old as that guess.
            if (records.guessedBiomes.lastSeen(dimension, x, z).let { it != 0 && it >= since }) {
                records.guessedBiomes.forget(dimension, x, z)
                guesses += x to z
            }
        }
        return Guesses(guesses, back)
    }

    /** What [restored] came to, told afterwards from what the records of each region said right before it ([before]) and say now. Any thread. */
    fun guessesSince(records: ServerRecords, dimension: String, before: Map<Pair<Int, Int>, RecordsThen>): Guesses {
        val gone = ArrayList<Pair<Int, Int>>()
        val back = ArrayList<Pair<Int, Int>>()
        for ((region, was) in before) for (i in 0 until 1024) {
            val x = InRegion.x(region.first, i)
            val z = InRegion.z(region.second, i)
            val guessed = records.guessedBiomes.lastSeen(dimension, x, z) != 0
            if (was.wasGuessed(i) && !guessed) gone += x to z
            if (!was.wasGuessed(i) && guessed) back += x to z
        }
        return Guesses(gone, back)
    }

    /** The chunks (x, z) whose guessed biomes went off the map with what a restore took back, and those whose came [back] with it. */
    class Guesses(val gone: List<Pair<Int, Int>>, val back: List<Pair<Int, Int>>)

    internal fun restored(
        ground: VisitLog, synced: VoxySyncIndex, dimension: String, regions: Collection<Pair<Int, Int>>, copiedAt: Long?,
        servers: (chunkX: Int, chunkZ: Int, since: Int) -> Unit = { _, _, _ -> },
    ) {
        val since = copiedAt?.let(Clock::minutesOf) ?: 0
        for ((regionX, regionZ) in regions) for (i in 0 until 1024) {
            val chunkX = InRegion.x(regionX, i)
            val chunkZ = InRegion.z(regionZ, i)
            synced.remove(dimension, chunkX, chunkZ)
            if (ground.lastSeen(dimension, chunkX, chunkZ) >= since) ground.forget(dimension, chunkX, chunkZ)
            servers(chunkX, chunkZ, since)
        }
    }
}
