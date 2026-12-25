package com.skystormer.skysmapexposer.download.journeymap

import java.nio.file.Files
import java.nio.file.Path

/**
 * What [JourneyMapOtherMaps] keeps of a region's chunks (`z * 32 + x`): for each a [JourneyMapDrawnMaps] byte, and
 * the [JourneyMapLights] stamp its night was drawn with (0: with no lamps, or not drawn). In the file
 * all the first come before all the second; one from before there were stamps has the first alone.
 */
internal class JourneyMapDrawnRecord(val maps: ByteArray = ByteArray(CHUNKS), val stamps: ByteArray = ByteArray(CHUNKS)) {

    /** Those of [wanted] to draw chunk [i] on, whose lamps are now at [stamp]: not drawn yet, or of land or lamps that changed since. */
    fun toDraw(i: Int, wanted: Int, stamp: Int): Int {
        val changed = if (JourneyMapDrawnMaps.isDrawn(maps[i], JourneyMapDrawnMaps.NIGHT) && stamps[i].toInt() != stamp) JourneyMapDrawnMaps.NIGHT else 0
        return JourneyMapDrawnMaps.toDraw(maps[i], wanted) or (changed and wanted)
    }

    /** Chunk [i] was drawn on [map], its lamps at [stamp]. */
    fun drawn(i: Int, map: Int, stamp: Int) {
        maps[i] = JourneyMapDrawnMaps.drawn(maps[i], map)
        if (map == JourneyMapDrawnMaps.NIGHT) stamps[i] = stamp.toByte()
    }

    /** Whether anything of this mod's is on chunk [i]. */
    fun isAny(i: Int): Boolean = maps[i].toInt() != 0

    /** Nothing of this mod's is on chunk [i] any more. */
    fun clear(i: Int) {
        maps[i] = 0
        stamps[i] = 0
    }

    /** Chunk [i]'s land was written again ([JourneyMapDrawnMaps.outdated]). */
    fun outdate(i: Int) {
        maps[i] = JourneyMapDrawnMaps.outdated(maps[i])
    }

    /** Chunk [i], [before] and as it is now, when the world was left before its picture was saved ([JourneyMapDrawnMaps.unsure]). */
    fun unsure(i: Int, before: JourneyMapDrawnRecord) {
        val relit = stamps[i] != before.stamps[i]
        maps[i] = JourneyMapDrawnMaps.unsure(before.maps[i], maps[i])
        if (relit) outdate(i)
    }

    fun copy() = JourneyMapDrawnRecord(maps.copyOf(), stamps.copyOf())

    fun isSame(other: JourneyMapDrawnRecord): Boolean = maps.contentEquals(other.maps) && stamps.contentEquals(other.stamps)

    fun isEmpty(): Boolean = maps.all { it.toInt() == 0 }

    fun bytes(): ByteArray = maps + stamps

    companion object {
        private const val CHUNKS = 32 * 32

        /** As kept in [file]; nothing drawn where there is none or it does not read. */
        fun read(file: Path): JourneyMapDrawnRecord = try {
            if (Files.isRegularFile(file)) of(Files.readAllBytes(file)) else JourneyMapDrawnRecord()
        } catch (e: Exception) {
            JourneyMapDrawnRecord()
        }

        fun of(bytes: ByteArray): JourneyMapDrawnRecord = when (bytes.size) {
            CHUNKS -> JourneyMapDrawnRecord(bytes)
            2 * CHUNKS -> JourneyMapDrawnRecord(bytes.copyOf(CHUNKS), bytes.copyOfRange(CHUNKS, 2 * CHUNKS))
            else -> JourneyMapDrawnRecord()
        }
    }
}
