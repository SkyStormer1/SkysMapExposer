package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session
import net.minecraft.client.Minecraft
import java.util.UUID

/** What every map shows as pins: BlueMap's markers and players, and pings, by the settings. */
object MapPins {

    /**
     * The player the last Go to was for ([com.skystormer.skysmapexposer.MapAdapter.goTo]). Their head on
     * the full-screen map has a moving rainbow outline ([PinDrawing.rainbow]) until you leave the map,
     * so they stand out from everyone around them.
     */
    var goneTo: UUID? = null

    /** BlueMap's outlines for [dimension], if they are shown; null if none. */
    fun outlinesFor(dimension: String?): List<Markers.Outline>? {
        if (dimension == null || !Config.showOutlines) return null
        val session = Session.current ?: return null
        val map = session.server.markersFor(dimension) ?: return null
        return session.markers.of(map)?.outlines
    }

    /**
     * Whether the map draws a head for the player [uuid] in [dimension] ([minimap] or the world map),
     * so the map's own radar should leave them off: one icon per player, never two. Players BlueMap
     * and Map Sync do not list (or with players switched off there) keep the radar's own.
     */
    @JvmStatic
    fun drawsPlayer(dimension: String?, minimap: Boolean, uuid: UUID): Boolean {
        if (!Config.showPlayers || minimap && Config.minimapPlayers != Config.MinimapPlayers.ALWAYS) return false
        pinsFor(dimension)
        return byDimension[(dimension ?: return false) to true]?.playerIds?.contains(uuid) == true
    }

    /**
     * The markers and players BlueMap has for [dimension], in that dimension's own coordinates;
     * the players only [withPlayers]. BlueMap is asked for them every second meanwhile, so a map
     * asks for them only while it shows them: the full-screen map open, a minimap showing heads.
     *
     * Asked for every frame, so the list is kept and only rebuilt when what it is made from
     * changes. Markers and players are each replaced by a new list when read again, so comparing
     * them by identity is enough; another dimension or a switch turned off gives another list or none.
     */
    fun pinsFor(dimension: String?, withPlayers: Boolean = true): List<Markers.Pin> {
        if (dimension == null) return emptyList()
        val session = Session.current
        // Pings need no BlueMap, so a server without one still gets them.
        val map = session?.server?.markersFor(dimension)
        val snapshot = if (map != null && Config.showMarkers) session.markers.of(map) else null
        // BlueMap's players where it has them; elsewhere friends from Sky's Map Sync.
        val players = if (!Config.showPlayers || !withPlayers) null
            else MapSyncPlayers.orBlueMap(session, dimension).takeIf { it.isNotEmpty() }
        val pings = PlayerPings.pinsIn(dimension)
        val me = Minecraft.getInstance().player?.uuid
        val key = dimension to withPlayers
        val previous = byDimension[key]
        if (previous != null && snapshot === previous.snapshot && players === previous.players &&
            pings === previous.pings && me == previous.me
        ) return previous.pins
        val built = ArrayList<Markers.Pin>()
        snapshot?.let { built.addAll(it.points) }
        players?.filterTo(built) { it.uuid != me }
        built.addAll(pings)
        val playerIds = built.mapNotNullTo(HashSet()) { (it as? Markers.Player)?.uuid }
        byDimension[key] = CachedPins(snapshot, players, pings, me, built, playerIds)
        return built
    }

    private class CachedPins(
        val snapshot: Markers.Snapshot?,
        val players: List<Markers.Player>?,
        val pings: List<Markers.Ping>,
        val me: UUID?,
        val pins: List<Markers.Pin>,
        val playerIds: Set<UUID>,
    )

    /** By dimension, and whether with players: a map without them does not undo the one with them each frame. */
    private val byDimension = HashMap<Pair<String, Boolean>, CachedPins>()

    fun forget() {
        byDimension.clear()
        goneTo = null
        PlayerMotion.forget()
    }
}
