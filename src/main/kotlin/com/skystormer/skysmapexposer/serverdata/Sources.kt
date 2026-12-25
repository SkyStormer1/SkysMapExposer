package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Session

/**
 * Where everything comes from right now, for the settings. Worked out once a second on the client thread, so reading [now]
 * costs nothing, on any thread.
 */
object Sources {
    /** [key] is the text to show. */
    enum class From(val key: String) {
        NONE("skysmapexposer.source.none"),
        BLUEMAP("skysmapexposer.source.bluemap"),
        SERVER("skysmapexposer.source.server"),

        /** The server near you, as far as it sends, and BlueMap for the rest. */
        BOTH("skysmapexposer.source.both"),
    }

    /**
     * [whyNotServer] is the text for why the server's land is not in use, or null if it is. [whyNotMap] is the same for
     * your map alone, where the server's land is in use otherwise. [noPlayers]: the server was asked for players, and sends none. [onServer] is false when you are in no world at all.
     */
    class Now(
        val terrain: From, val map: From, val biomes: From, val players: From,
        val whyNotServer: String?, val whyNotMap: String? = null, val onServer: Boolean = true,
        val noPlayers: Boolean = false,
    )

    private val NOTHING = Now(From.NONE, From.NONE, From.NONE, From.NONE, null, onServer = false)

    @Volatile
    var now: Now = NOTHING
        private set

    internal fun look(dimension: String?) {
        if (dimension == null) return forget()
        val session = Session.current
        val blueMap = session?.server?.mapFor(dimension)?.let { !session.missingMaps.missing(it) } == true
        val mods = ServerData.range?.mods.orEmpty()
        val onMap = MapLand.NAME in mods
        now = Now(
            terrain = from(server = mods.any { it != MapLand.NAME }, blueMap && FillTarget.chosen().isNotEmpty()),
            map = from(onMap, blueMap && MapMods.any),
            biomes = from(onMap, blueMap && MapMods.any && Config.guessBiomes),
            players = if (Config.showPlayers) from(FarPlayers.fromServer, session?.server?.markersFor(dimension) != null) else From.NONE,
            whyNotServer = ServerData.whyNot(),
            whyNotMap = if (onMap) null else ServerData.whyNotOnMap(),
            noPlayers = FarPlayers.silent(),
        )
    }

    internal fun from(server: Boolean, blueMap: Boolean): From = when {
        server && blueMap -> From.BOTH
        server -> From.SERVER
        blueMap -> From.BLUEMAP
        else -> From.NONE
    }

    internal fun forget() {
        now = NOTHING
    }
}
