package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapExposerClient
import net.minecraft.client.Minecraft
import java.util.UUID

/**
 * Where a player's head is drawn on the maps, and over a locked player in the world
 * ([PlayerBeacon]) ([Markers.Player], from the server, BlueMap or Sky's Map Sync).
 *
 * - **Near you**, while the game has the player loaded in the dimension shown, from the game's own
 *   position for them, smoothed between ticks: the same place, as fast, as the minimap's radar.
 * - **Further away**, from the positions the server, BlueMap ([BLUEMAP_EVERY_MS]) or Map Sync report, kept
 *   moving the way they were going between reports ([HeadTrack]).
 *
 * With [Config.HeadMotion.NONE] none of that is done: near you the game's own position, further away
 * each reported one exactly as it came.
 *
 * Each player has a track per dimension shown, so changing dimension starts afresh rather than
 * gliding across the map. A head asked for again within the same frame (Xaero asks for x, y and z
 * apart, and the world map and minimap both ask) is answered from the last answer.
 *
 * Client thread only.
 */
object PlayerMotion {

    private data class Key(val uuid: UUID, val dimension: String?)

    internal class Entry {
        /** Null while nothing is smoothed, so switching that on starts afresh. */
        var track: HeadTrack? = null
        var usedAt = 0L
        var askedWith: Markers.Player? = null
        var askedPartial = Float.NaN
        var askedAt = 0L
        var answer = DOUBLE_ZERO
    }

    private val entries = HashMap<Key, Entry>()
    private var prunedAt = 0L

    /** How late the reports of the server, BlueMap and Map Sync are: learned while a reported player is also loaded. */
    private val serverLag = HeadTrack.Lag(SERVER_LAG_S)
    private val blueMapLag = HeadTrack.Lag(BLUEMAP_LAG_S)
    private val mapSyncLag = HeadTrack.Lag(MAP_SYNC_LAG_S)

    /** Where to draw [player] in [dimension] now, as x, y, z. [partialTicks] as the map passes it. Do not change the array. */
    fun position(player: Markers.Player, dimension: String?, partialTicks: Float): DoubleArray {
        val now = System.nanoTime()
        prune(now)
        val entry = entries.getOrPut(Key(player.uuid, dimension)) { Entry() }
        if (player === entry.askedWith && partialTicks == entry.askedPartial && now - entry.askedAt < SAME_FRAME_NS) return entry.answer
        entry.usedAt = now
        val loadedAt = loaded(player.uuid, dimension)?.getPosition(partialTicks)?.let { doubleArrayOf(it.x, it.y, it.z) }
        val answer = moved(entry, player, loadedAt, now, Config.headMotion)
        entry.askedWith = player
        entry.askedPartial = partialTicks
        entry.askedAt = now
        entry.answer = answer
        return answer
    }

    /** Where [player] is drawn; [loadedAt] is the game's own position for them, if it has them. */
    internal fun moved(entry: Entry, player: Markers.Player, loadedAt: DoubleArray?, now: Long, motion: Config.HeadMotion): DoubleArray {
        if (motion == Config.HeadMotion.NONE) {
            entry.track = null
            return loadedAt ?: doubleArrayOf(player.x, player.y, player.z)
        }
        val lag = when {
            player.fromServer -> serverLag
            player.map != null -> blueMapLag
            else -> mapSyncLag
        }
        val exact = motion == Config.HeadMotion.EXACT
        val track = entry.track ?: HeadTrack(player.x, player.y, player.z, now - (lag.seconds * 1e9).toLong(), lag, exact).also { entry.track = it }
        track.lag = lag
        track.setExact(exact, now)
        return track.update(player, player.x, player.y, player.z, loadedAt, now)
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
        serverLag.reset()
        blueMapLag.reset()
        mapSyncLag.reset()
    }

    private val DOUBLE_ZERO = DoubleArray(3)
    /** Asked again within this long with the same report and partial tick: the same frame. */
    private const val SAME_FRAME_NS = 2_000_000L
    private const val PRUNE_EVERY_NS = 60_000_000_000L
    /** How often BlueMap is asked for its players while something shows them ([Markers.players]), as its own web map asks. */
    const val BLUEMAP_EVERY_MS = 1_000L
    /** Until learned, a guess: about one asking ([BLUEMAP_EVERY_MS]), as BlueMap's list is already a little old when it is read. */
    private const val BLUEMAP_LAG_S = BLUEMAP_EVERY_MS / 1000.0
    /** The server sends where players are right now. */
    private const val SERVER_LAG_S = 0.1
    /** Map Sync's positions come through its room as they are sent. */
    private const val MAP_SYNC_LAG_S = 0.5
}
