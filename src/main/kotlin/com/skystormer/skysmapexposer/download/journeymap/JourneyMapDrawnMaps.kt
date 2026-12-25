package com.skystormer.skysmapexposer.download.journeymap

/**
 * What [JourneyMapOtherMaps] keeps of a chunk, in one byte: a bit for each of JourneyMap's maps it
 * drew the chunk on, and, four bits up, the same for those whose land was written again since, so
 * what is there is out of date.
 */
internal object JourneyMapDrawnMaps {

    /** The bit of JourneyMap's night map, which its lamps are drawn on too ([JourneyMapDrawnRecord]). */
    const val NIGHT = 1

    private const val OUTDATED = 4
    private const val MAPS = 0xF

    fun isDrawn(kept: Byte, map: Int): Boolean = kept.toInt() and map != 0

    fun isOutdated(kept: Byte, maps: Int): Boolean = (kept.toInt() shr OUTDATED) and maps != 0

    /** Those of [maps] to draw: not drawn yet, or out of date. */
    fun toDraw(kept: Byte, maps: Int): Int = maps and (kept.toInt() and (kept.toInt() shr OUTDATED).inv()).inv()

    /** [kept] once [map] is drawn. */
    fun drawn(kept: Byte, map: Int): Byte = ((kept.toInt() or map) and (map shl OUTDATED).inv()).toByte()

    /**
     * What to keep of a chunk that was [before] and is [now], when the world was left before its picture
     * was saved: whichever is in the file, it is this mod's and drawn (or wiped) again.
     */
    fun unsure(before: Byte, now: Byte): Byte = if (before == now) before else outdated((before.toInt() or now.toInt()).toByte())

    /** [kept] once the chunk's land is written again: whatever was drawn is out of date. */
    fun outdated(kept: Byte): Byte = (kept.toInt() and MAPS).let { it or (it shl OUTDATED) }.toByte()
}
