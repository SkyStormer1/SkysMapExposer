package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import java.nio.file.Path
import java.util.BitSet
import kotlin.math.abs

/**
 * Which chunks of your map came whole from BlueMap: written by a download or by live sync, and not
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

    /** Notes that a download filled part of [chunks], where the map had nothing. What is there is not land you were in. Any thread. */
    fun notePart(records: ServerRecords, dimension: String, chunks: Collection<Pair<Int, Int>>, map: Path) {
        val now = Clock.nowMinutes()
        val written = records.writtenIn(map)
        for ((x, z) in chunks) {
            if (records.givenLand.lastSeen(dimension, x, z) == 0) records.givenLand.note(dimension, x, z, -now)
            written.note(dimension, x, z, now)
        }
    }

    /** Takes [chunks] of [dimension] off every record of being BlueMap's: a friend's map was written there, or they were cleared. [map] has its region files. Any thread. */
    fun clear(records: ServerRecords, dimension: String, chunks: Collection<Pair<Int, Int>>, map: Path) {
        val written = records.writtenIn(map)
        for ((chunkX, chunkZ) in chunks) {
            records.downloadedGround.forget(dimension, chunkX, chunkZ)
            records.worldMapSyncIndex.remove(dimension, chunkX, chunkZ)
            ServerGround.forget(records, dimension, chunkX, chunkZ)
            records.givenLand.forget(dimension, chunkX, chunkZ)
            written.forget(dimension, chunkX, chunkZ)
        }
    }

    fun isBlueMaps(session: Session, dimension: String, chunkX: Int, chunkZ: Int): Boolean =
        session.downloadedGround.lastSeen(dimension, chunkX, chunkZ) != 0

    /**
     * [regions] of [dimension], on the map with its region files in [map], were put back from a copy made at [copiedAt] (milliseconds; null: not
     * known): what was written since is gone from them, so what is there may be yours again. Returns the chunks (x, z)
     * whose guessed biomes went with that. Any thread.
     */
    fun restored(records: ServerRecords, dimension: String, regions: Collection<Pair<Int, Int>>, copiedAt: Long?, map: Path): List<Pair<Int, Int>> {
        val written = records.writtenIn(map)
        val guesses = ArrayList<Pair<Int, Int>>()
        restored(records.downloadedGround, records.worldMapSyncIndex, dimension, regions, copiedAt) { x, z, since ->
            if (records.mapServedAt.lastSeen(dimension, x, z) >= since) ServerGround.forget(records, dimension, x, z)
            if (abs(records.givenLand.lastSeen(dimension, x, z)) >= since) records.givenLand.forget(dimension, x, z)
            if (written.lastSeen(dimension, x, z) >= since) written.forget(dimension, x, z)
            // It would call the real biome that is back a guess, and what you saw as old as that guess.
            if (records.guessedBiomes.lastSeen(dimension, x, z).let { it != 0 && it >= since }) {
                records.guessedBiomes.forget(dimension, x, z)
                guesses += x to z
            }
        }
        return guesses
    }

    internal fun restored(
        ground: VisitLog, synced: VoxySyncIndex, dimension: String, regions: Collection<Pair<Int, Int>>, copiedAt: Long?,
        servers: (chunkX: Int, chunkZ: Int, since: Int) -> Unit = { _, _, _ -> },
    ) {
        val since = copiedAt?.let(Clock::minutesOf) ?: 0
        for ((regionX, regionZ) in regions) for (i in 0 until 1024) {
            val chunkX = regionX * 32 + (i and 31)
            val chunkZ = regionZ * 32 + (i shr 5)
            synced.remove(dimension, chunkX, chunkZ)
            if (ground.lastSeen(dimension, chunkX, chunkZ) >= since) ground.forget(dimension, chunkX, chunkZ)
            servers(chunkX, chunkZ, since)
        }
    }
}
