package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.pins.MapSyncPlayers
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.serverdata.lss.FarPlayerWire
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.minecraft.client.multiplayer.ClientLevel

/**
 * The players to show, whoever says where they are. A player the server sends is shown where the server has them. That is
 * only people in your dimension, and only within the server's range. Everyone else comes from BlueMap, or from Sky's Map
 * Sync ([MapSyncPlayers]). Client thread.
 */
object FarPlayers {
    private val tracker = FarPlayerTracker()
    private var inUse = false
    private var here: String? = null
    private var told: FarPlayerWire.Prefs? = null
    private var saidBad = false

    /** What [players] last put together for a dimension, and from what. */
    private class Merged(val server: List<Markers.Player>, val others: List<Markers.Player>, val all: List<Markers.Player>)

    private val merged = HashMap<String, Merged>()

    /** Since when an answer is waited for, in this dimension. */
    private var waitingSince = 0L

    /** Whether the server's players are in use now: it told us of players, or that there are none, in this dimension. */
    val fromServer: Boolean get() = inUse && here != null && tracker.heardIn == here

    /** Whether the server had time enough to send players here, and did not. */
    fun silent(now: Long = millis()): Boolean = inUse && !fromServer && now - waitingSince >= ANSWERS_WITHIN_MS

    /** Everyone to show in [dimension]. The same list until someone moves, comes or goes. */
    fun players(session: Session?, dimension: String): List<Markers.Player> {
        // Always asked, so that BlueMap's positions are fresh when the server stops sending someone.
        val others = MapSyncPlayers.orBlueMap(session, dimension)
        if (!inUse) return others
        val at = tracker.dimension
        if (at == null || at != here) return others
        val server = tracker.players(millis())
        if (server.isEmpty()) return others
        merged[dimension]?.let { if (it.server === server && it.others === others) return it.all }
        return merge(server, others, sameDimension = dimension == at).also { merged[dimension] = Merged(server, others, it) }
    }

    /**
     * [others] with [server]'s players in place of the same ones there. For another dimension than the server's
     * ([sameDimension] false) they are only left out: BlueMap is a little behind, and may still have them there.
     */
    internal fun merge(server: List<Markers.Player>, others: List<Markers.Player>, sameDimension: Boolean): List<Markers.Player> {
        val sent = server.mapTo(HashSet()) { it.uuid }
        val rest = others.filter { it.uuid !in sent }
        return if (sameDimension) server + rest else rest
    }

    internal fun roster(body: ByteArray) = read { tracker.onRoster(FarPlayerWire.decodeRoster(body), millis(), here) }

    internal fun updates(body: ByteArray) = read { tracker.onUpdates(FarPlayerWire.decodeUpdates(body), millis()) }

    private inline fun read(message: () -> Unit) {
        if (!inUse) return
        try {
            message()
        } catch (e: RuntimeException) {
            if (!saidBad) Log.warn("A message about players from the server can't be read, and is skipped: {}", e.toString())
            saidBad = true
        }
    }

    /**
     * Every tick. [wanted]: the server's players may be shown. [canTell]: the server listens to what we want.
     * [other]: the other mod does the talking, and has the players.
     */
    internal fun tick(level: ClientLevel, wanted: Boolean, canTell: Boolean, other: Boolean) {
        look(MapExposerClient.dimensionOf(level), wanted, millis())
        if (other) {
            if (wanted) OtherPlayers.read(tracker, millis(), here)
            return
        }
        if (!canTell) return
        val prefs = prefs(wanted, Config.serverData, Config.shareMyPosition, told != null) ?: return
        if (prefs == told || !ClientPlayNetworking.canSend(Protocol.FarPrefs.TYPE)) return
        told = prefs
        ClientPlayNetworking.send(Protocol.FarPrefs(FarPlayerWire.encodePrefs(prefs)))
    }

    /** Takes in where you are, and whether the server's players are [wanted]. */
    internal fun look(dimension: String, wanted: Boolean, now: Long) {
        if (wanted != inUse) {
            inUse = wanted
            waitingSince = now
            // Switched on again, the server sends everyone again. From the other mod they are simply read again.
            tracker.clear()
            OtherPlayers.again()
            merged.clear()
        }
        if (dimension != here) waitingSince = now
        here = dimension
        val at = tracker.dimension
        if (at != null && at != here) tracker.forgetPlayers()
    }

    /**
     * What to tell the server, or null for nothing. It can't be asked for players without also being told whether you share
     * your own position ([Config.shareMyPosition]). With server data off we say nothing at all, and the server treats you
     * like anyone without a mod. Once told, it is also told of changes.
     */
    internal fun prefs(wanted: Boolean, serverData: Boolean, share: Boolean, toldBefore: Boolean): FarPlayerWire.Prefs? =
        if (serverData || toldBefore) FarPlayerWire.Prefs(wanted, 0, 0, share, 0) else null

    /** The server is greeted again, so it has forgotten what we told it. */
    internal fun greeted() {
        told = null
        waitingSince = millis()
    }

    fun left() {
        tracker.clear()
        merged.clear()
        OtherPlayers.again()
        inUse = false
        here = null
        told = null
        saidBad = false
    }

    /** As long as the server has to answer anything else. */
    internal const val ANSWERS_WITHIN_MS = 10_000L

    private fun millis() = System.nanoTime() / 1_000_000L
}
