package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.ServerRecords
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream

/**
 * What this mod's records said about the land of one region when it was copied, kept beside the copy. Putting the copy back
 * brings back the land of that moment, and with this also whose it was: BlueMap's, the server's or a friend's
 * ([com.skystormer.skysmapexposer.download.DownloadedGround.restored]). A copy without it, from an older version or of a map
 * the records can't be trusted about ([Backups.isSure]), only has the records of what was written since forgotten. It is also kept beside the note of a region that was not copied
 * ([NotCopied]), to tell which land there was a friend's ([UndoPlan]).
 */
class RecordsThen private constructor(
    /** When, in milliseconds. */
    private val takenAt: Long,
    /** By [Kind], then by chunk (`z * 32 + x` in the region). */
    private val values: Array<IntArray>,
) {
    /** The records kept. Their order is that of the file: new ones go at the end. */
    private enum class Kind { VISITS, DOWNLOADED, GUESSED, GIVEN, SERVED, SERVED_AT, SYNCED, WRITTEN, NEVER_DRAWN }

    private fun value(kind: Kind, chunk: Int) = values[kind.ordinal][chunk]

    /** Whether you were at [chunk], which is ([x], [z]), after this was taken. What the records say of it since counts. */
    fun visitedSince(records: ServerRecords, dimension: String, x: Int, z: Int, chunk: Int): Boolean =
        records.visits.lastSeen(dimension, x, z) != value(Kind.VISITS, chunk) || records.visits.lastSeenMillis(dimension, x, z) > takenAt

    /** Whether [chunk] had a guessed biome. */
    fun wasGuessed(chunk: Int): Boolean = value(Kind.GUESSED, chunk) != 0

    /** What [ServerRecords.givenLand] said of [chunk]. */
    fun given(chunk: Int): Int = value(Kind.GIVEN, chunk)

    /** Makes [records] say of [chunk], which is ([x], [z]) on the map with its region files in [map], what they said then. Never of your visits. */
    fun putBack(records: ServerRecords, dimension: String, x: Int, z: Int, chunk: Int, map: Path) {
        // Those that say it may be yours first.
        records.givenLand.set(dimension, x, z, value(Kind.GIVEN, chunk))
        records.guessedBiomes.set(dimension, x, z, value(Kind.GUESSED, chunk))
        records.mapServed.set(dimension, x, z, value(Kind.SERVED, chunk))
        records.neverDrawn.set(dimension, x, z, value(Kind.NEVER_DRAWN, chunk))
        records.mapServedAt.set(dimension, x, z, value(Kind.SERVED_AT, chunk))
        records.downloadedGround.set(dimension, x, z, value(Kind.DOWNLOADED, chunk))
        records.worldMapSyncIndex.set(dimension, x, z, value(Kind.SYNCED, chunk))
        records.writtenIn(map).set(dimension, x, z, value(Kind.WRITTEN, chunk))
    }

    /** Keeps it in [batch] beside the copy of [region] (its file name). Without it an undo still works, so a failure is only logged. */
    fun write(batch: Path, region: String) {
        try {
            SafeFiles.writeGzip(batch.resolve(region + SUFFIX)) { out ->
                out.writeInt(FORMAT)
                out.writeLong(takenAt)
                out.writeInt(values.size)
                for (column in values) column.forEach(out::writeInt)
            }
        } catch (e: Exception) {
            Log.warn("Could not keep whose land region {} has: {}", region, e.toString())
        }
    }

    companion object {
        /** Beside a region's name in a batch. */
        const val SUFFIX = ".records"
        private const val FORMAT = 1

        /** What [records] say now of region ([rx], [rz]) of [dimension] on the map in [map]. */
        fun of(records: ServerRecords, dimension: String, rx: Int, rz: Int, map: Path, now: Long = System.currentTimeMillis()): RecordsThen {
            val written = records.writtenIn(map)
            val values = Array(Kind.entries.size) { IntArray(VisitedLand.CHUNKS) }
            for (i in 0 until VisitedLand.CHUNKS) {
                val x = rx * 32 + (i and 31)
                val z = rz * 32 + (i shr 5)
                for (kind in Kind.entries) values[kind.ordinal][i] = when (kind) {
                    Kind.VISITS -> records.visits.lastSeen(dimension, x, z)
                    Kind.DOWNLOADED -> records.downloadedGround.lastSeen(dimension, x, z)
                    Kind.GUESSED -> records.guessedBiomes.lastSeen(dimension, x, z)
                    Kind.GIVEN -> records.givenLand.lastSeen(dimension, x, z)
                    Kind.SERVED -> records.mapServed.lastSeen(dimension, x, z)
                    Kind.SERVED_AT -> records.mapServedAt.lastSeen(dimension, x, z)
                    // That the map has land of its own there is looked at again.
                    Kind.SYNCED -> records.worldMapSyncIndex.get(dimension, x, z).coerceAtLeast(0)
                    Kind.WRITTEN -> written.lastSeen(dimension, x, z)
                    Kind.NEVER_DRAWN -> records.neverDrawn.lastSeen(dimension, x, z)
                }
            }
            return RecordsThen(now, values)
        }

        /** What is kept in [batch] for [region], or null if there is nothing, or it can't be read. */
        fun read(batch: Path, region: String): RecordsThen? {
            val file = batch.resolve(region + SUFFIX)
            if (Files.notExists(file)) return null
            return try {
                DataInputStream(GZIPInputStream(Files.newInputStream(file)).buffered()).use { input ->
                    check(input.readInt() == FORMAT) { "another format" }
                    val takenAt = input.readLong()
                    check(input.readInt() == Kind.entries.size) { "other records" }
                    RecordsThen(takenAt, Array(Kind.entries.size) { IntArray(VisitedLand.CHUNKS) { input.readInt() } })
                }
            } catch (e: Exception) {
                Log.warn("Could not read whose land region {} had: {}", region, e.toString())
                null
            }
        }
    }
}
