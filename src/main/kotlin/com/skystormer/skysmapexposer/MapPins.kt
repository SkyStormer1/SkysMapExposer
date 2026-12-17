package com.skystormer.skysmapexposer

import net.minecraft.client.Minecraft

/** What every map shows as pins: BlueMap's markers and players, and pings, by the settings. */
object MapPins {

    /** BlueMap's outlines for [dimension], if they are shown; null if none. */
    fun outlinesFor(dimension: String?): List<Markers.Outline>? {
        if (dimension == null || !Config.showOutlines) return null
        val session = Session.current ?: return null
        val map = session.server.markersFor(dimension) ?: return null
        return session.markers.of(map)?.outlines
    }

    @JvmStatic
    fun mirrorsPlayers(dimension: String?, minimap: Boolean): Boolean =
        Config.showPlayers && (!minimap || Config.minimapPlayers == Config.MinimapPlayers.ALWAYS) &&
            dimension?.let { Session.current?.server?.markersFor(it) }?.let(BlueMap::isMapId) == true

    /**
     * The markers and players BlueMap has for [dimension], in that dimension's own coordinates.
     *
     * Asked for every frame, so the list is kept and only rebuilt when what it is made from
     * changes. Markers and players are each replaced by a new list when read again, so comparing
     * them by identity is enough; another dimension or a switch turned off gives another list or none.
     */
    fun pinsFor(dimension: String?): List<Markers.Pin> {
        if (dimension == null) return emptyList()
        val session = Session.current
        // Pings need no BlueMap, so a server without one still gets them.
        val map = session?.server?.markersFor(dimension)
        val snapshot = if (map != null && Config.showMarkers) session.markers.of(map) else null
        // BlueMap's players where it has them; elsewhere friends from Sky's Map Sync.
        val players = if (!Config.showPlayers) null
            else MapSyncPlayers.orBlueMap(session, dimension).takeIf { it.isNotEmpty() }
        val pings = PlayerPings.pinsIn(dimension)
        val me = Minecraft.getInstance().player?.uuid
        val previous = byDimension[dimension]
        if (previous != null && snapshot === previous.snapshot && players === previous.players &&
            pings === previous.pings && me == previous.me
        ) return previous.pins
        val built = ArrayList<Markers.Pin>()
        snapshot?.let { built.addAll(it.points) }
        players?.filterTo(built) { it.uuid != me }
        built.addAll(pings)
        byDimension[dimension] = CachedPins(snapshot, players, pings, me, built)
        return built
    }

    private class CachedPins(
        val snapshot: Markers.Snapshot?,
        val players: List<Markers.Player>?,
        val pings: List<Markers.Ping>,
        val me: java.util.UUID?,
        val pins: List<Markers.Pin>,
    )

    private val byDimension = HashMap<String, CachedPins>()

    fun forget() = byDimension.clear()
}
