package com.skystormer.skysmapexposer

import net.minecraft.client.Minecraft
import java.util.UUID

/**
 * Where a player's head is drawn on the maps ([Markers.Player], from BlueMap or Sky's Map Sync).
 *
 * - **Near you**, while the game has the player loaded in the dimension shown, from the game's own
 *   position for them, smoothed between ticks: the same place, as fast, as the minimap's radar.
 * - **Further away**, from the positions BlueMap or Map Sync report every couple of seconds, kept
 *   moving the way they were going between reports ([HeadTrack]).
 *
 * Each player has a track per dimension shown, so changing dimension starts afresh rather than
 * gliding across the map. A head asked for again within the same frame (Xaero asks for x, y and z
 * apart, and the world map and minimap both ask) is answered from the last answer.
 *
 * Client thread only.
 */
object PlayerMotion {

    private data class Key(val uuid: UUID, val dimension: String?)

    private class Entry(val track: HeadTrack) {
        var usedAt = 0L
        var askedWith: Markers.Player? = null
        var askedPartial = Float.NaN
        var askedAt = 0L
        var answer = DOUBLE_ZERO
    }

    private val entries = HashMap<Key, Entry>()
    private var prunedAt = 0L

    /** How late BlueMap's reports are, and Map Sync's: learned while a reported player is also loaded. */
    private val blueMapLag = HeadTrack.Lag(BLUEMAP_LAG_S)
    private val mapSyncLag = HeadTrack.Lag(MAP_SYNC_LAG_S)

    /** Where to draw [player] in [dimension] now, as x, y, z. [partialTicks] as the map passes it. Do not change the array. */
    fun position(player: Markers.Player, dimension: String?, partialTicks: Float): DoubleArray {
        val now = System.nanoTime()
        prune(now)
        val entry = entries.getOrPut(Key(player.uuid, dimension)) {
            val lag = if (player.map != null) blueMapLag else mapSyncLag
            Entry(HeadTrack(player.x, player.y, player.z, now - (lag.seconds * 1e9).toLong(), lag))
        }
        if (player === entry.askedWith && partialTicks == entry.askedPartial && now - entry.askedAt < SAME_FRAME_NS) return entry.answer
        entry.usedAt = now
        val track = entry.track
        val loaded = loaded(player.uuid, dimension)
        // Out of range now: the track hears so before the report, or a report that came while the
        // map was closed would be taken as one of a live player (only teaching the lag), and the head
        // would carry on from where they left range, then slide when the next report came.
        if (loaded == null) track.outOfRange(now)
        track.reported(player, player.x, player.y, player.z, now)
        val answer = if (loaded != null) {
            val at = loaded.getPosition(partialTicks)
            track.live(at.x, at.y, at.z, now)
        } else {
            track.at(now, loaded = false)
        }
        entry.askedWith = player
        entry.askedPartial = partialTicks
        entry.askedAt = now
        entry.answer = answer
        return answer
    }

    /** The player as the game has them, if loaded in [dimension]; never you. */
    private fun loaded(uuid: UUID, dimension: String?) = Minecraft.getInstance().let { client ->
        val level = client.level ?: return@let null
        if (dimension == null || MapExposerClient.dimensionOf(level) != dimension) return@let null
        level.getPlayerByUUID(uuid)?.takeIf { it !== client.player }
    }

    /** Tracks not asked about for a minute are let go: the player left, or is not shown anywhere. */
    private fun prune(now: Long) {
        if (now - prunedAt < PRUNE_EVERY_NS) return
        prunedAt = now
        entries.values.removeIf { now - it.usedAt > PRUNE_EVERY_NS }
    }

    /** Leaving a world: another server's lag is its own. */
    fun forget() {
        entries.clear()
        blueMapLag.reset()
        mapSyncLag.reset()
    }

    private val DOUBLE_ZERO = DoubleArray(3)
    /** Asked again within this long with the same report and partial tick: the same frame. */
    private const val SAME_FRAME_NS = 2_000_000L
    private const val PRUNE_EVERY_NS = 60_000_000_000L
    /** Until learned, a guess: BlueMap's players are read every 2 s ([Markers.PLAYER_REFRESH_MS]). */
    private const val BLUEMAP_LAG_S = 1.0
    /** Map Sync's positions come through its room as they are sent. */
    private const val MAP_SYNC_LAG_S = 0.5
}
