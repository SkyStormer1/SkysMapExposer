package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.ServerRecords
import java.nio.file.Path
import java.util.BitSet
import kotlin.math.abs

/**
 * Which chunks of a region of your map are land you were in, and so worth a copy. The map does not say whose a chunk is,
 * so it comes from this mod's records. Chunks are numbered `z * 32 + x` in their region.
 */
class VisitedLand(
    /** You were there, or a friend was who gave you the land. */
    val yours: BitSet,
    /** Nothing says whose it is. It may be from before this mod was installed, so it counts as yours if there is land. */
    val notKnown: BitSet,
    /** The minute each chunk of [yours] was last visited, 0 for the rest. */
    private val minutes: IntArray = IntArray(CHUNKS),
    /** What the records said at that moment, to go beside the region's copy. Null where they can't be trusted to be about this map. */
    val then: RecordsThen? = null,
) {
    /** Every chunk that counts as yours, given which chunks the map has [land] in (null: can't be told, so all of them). */
    fun counted(land: BitSet?): BitSet = (notKnown.clone() as BitSet).apply {
        if (land != null) and(land)
        or(yours)
    }

    /** Whether the region needs a copy before it is changed. */
    fun worthCopying(land: BitSet?): Boolean = !yours.isEmpty || !counted(land).isEmpty

    fun minute(chunk: Int): Int = minutes[chunk]

    companion object {
        const val CHUNKS = 1024

        /**
         * Region ([rx], [rz]) of [dimension] on the map with its region files in [map], by [records]. Without records nothing
         * is known. Land only counts as someone else's if it was written into this very map ([ServerRecords.writtenIn]):
         * records from before that was kept, or about another map, don't say what this one has. [sure] is false where the
         * records can't be trusted to be about this map: they don't say which cave layer a chunk was written into. Any
         * thread but the client's, as the first look at a record reads it from disk.
         */
        fun of(records: ServerRecords?, dimension: String, rx: Int, rz: Int, map: Path, sure: Boolean = true): VisitedLand {
            val written = records?.writtenIn(map)
            val yours = BitSet(CHUNKS)
            val notKnown = BitSet(CHUNKS)
            val minutes = IntArray(CHUNKS)
            for (i in 0 until CHUNKS) {
                val x = InRegion.x(rx, i)
                val z = InRegion.z(rz, i)
                val visited = records?.visits?.lastSeen(dimension, x, z) ?: 0
                val given = records?.givenLand?.lastSeen(dimension, x, z) ?: 0
                when {
                    visited != 0 || given > 0 -> {
                        yours.set(i)
                        minutes[i] = maxOf(visited, given)
                    }
                    records == null || !sure || written?.lastSeen(dimension, x, z) == 0 || !isOthers(records, dimension, x, z) -> notKnown.set(i)
                }
            }
            return VisitedLand(yours, notKnown, minutes, if (records != null && sure) RecordsThen.of(records, dimension, rx, rz, map) else null)
        }

        /** Whether a record says the land came from BlueMap, the server or a friend who had not been there either. */
        private fun isOthers(records: ServerRecords, dimension: String, x: Int, z: Int): Boolean =
            records.givenLand.lastSeen(dimension, x, z) < 0 || records.downloadedGround.lastSeen(dimension, x, z) != 0 ||
                records.mapServed.lastSeen(dimension, x, z) != 0 || records.worldMapSyncIndex.get(dimension, x, z) > 0

        /**
         * The chunks of a region written since [minute] that an undo may take off your map: a record says they came from a
         * download, the server or a friend, and you were not there. Never one you visited, nor one nothing is known of.
         * Only those written into the map in [map]. Null for any of the server's: that is for a region that had no file
         * then, so whatever is there now came since.
         */
        fun writtenSince(records: ServerRecords, dimension: String, rx: Int, rz: Int, map: Path?, minute: Int): BitSet {
            val found = BitSet(CHUNKS)
            val written = map?.let(records::writtenIn)
            for (i in 0 until CHUNKS) {
                val x = InRegion.x(rx, i)
                val z = InRegion.z(rz, i)
                if (mayTakeOff(records, dimension, x, z) && (written?.lastSeen(dimension, x, z) ?: writtenAt(records, dimension, x, z)) >= minute) found.set(i)
            }
            return found
        }

        /**
         * Whether an undo may take chunk ([x], [z]) off your map: you were never there, or only so that your map never drew
         * it and still shows a download ([ServerRecords.neverDrawn]). And it is not land from before this mod.
         */
        fun mayTakeOff(records: ServerRecords, dimension: String, x: Int, z: Int): Boolean =
            (records.visits.lastSeen(dimension, x, z) == 0 || (records.neverDrawn.lastSeen(dimension, x, z) != 0 && records.downloadedGround.lastSeen(dimension, x, z) != 0)) && records.givenLand.lastSeen(dimension, x, z) != ServerRecords.LAND_BEFORE

        /**
         * How many of [regions] have land from a friend's map that is not copied before something goes over it, as your friend
         * had not explored it or the file doesn't say. Not those copied for other land in them. Only chunks that [goes] are
         * looked at. [map] has the map's region files; null if not known.
         */
        fun friendsNotCopied(
            records: ServerRecords?, dimension: String, regions: Collection<Pair<Int, Int>>, map: Path?, sure: Boolean, goes: (x: Int, z: Int) -> Boolean = { _, _ -> true },
        ): Int {
            if (records == null || !sure) return 0
            val written = map?.let(records::writtenIn)
            val there = records.givenLand.regionsWith(dimension) { x, z, given ->
                given < 0 && ServerRecords.isFriends(given) && written?.lastSeen(dimension, x, z) != 0 && goes(x, z)
            }
            if (there.isEmpty()) return 0
            return regions.toSet().count { it in there && (map == null || of(records, dimension, it.first, it.second, map).yours.isEmpty) }
        }

        /** Whether region ([rx], [rz]) has a chunk an undo must leave alone ([mayTakeOff]). */
        fun hasYourOwn(records: ServerRecords, dimension: String, rx: Int, rz: Int): Boolean =
            (0 until CHUNKS).any { !mayTakeOff(records, dimension, InRegion.x(rx, it), InRegion.z(rz, it)) }

        /** Whether you were in region ([rx], [rz]) at [minute] or after, on whichever layer. */
        fun visitedSince(records: ServerRecords, dimension: String, rx: Int, rz: Int, minute: Int): Boolean =
            (0 until CHUNKS).any { records.visits.lastSeen(dimension, InRegion.x(rx, it), InRegion.z(rz, it)) >= minute }

        private fun writtenAt(records: ServerRecords, dimension: String, x: Int, z: Int): Int = maxOf(
            records.downloadedGround.lastSeen(dimension, x, z),
            records.mapServedAt.lastSeen(dimension, x, z),
            abs(records.givenLand.lastSeen(dimension, x, z)),
        )

        /**
         * Whether chunk ([x], [z]) goes into a map file as land you explored: if you were ever there, whatever was written
         * over it since, as for your own copies. Else not if it came from BlueMap, the server or another friend. Land from
         * before this mod was installed does: one copy too many is better than one too few.
         */
        fun exploredForFile(records: ServerRecords?, dimension: String, x: Int, z: Int): Boolean =
            records == null || records.visits.lastSeen(dimension, x, z) != 0 || (records.givenLand.lastSeen(dimension, x, z) == 0 && !isOthers(records, dimension, x, z))
    }
}
