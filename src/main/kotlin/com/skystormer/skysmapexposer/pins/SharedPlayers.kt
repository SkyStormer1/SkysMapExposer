package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Session
import net.fabricmc.loader.api.FabricLoader
import java.util.function.Function

/**
 * For Sky's Map Sync: shared under [MAPS_KEY] in Fabric's object share, a `Function<String, Boolean>`
 * saying whether this server's BlueMap maps a dimension (`minecraft:the_end`), as set in Map
 * Exposer's settings, whether or not players are being read. There, BlueMap decides who is seen: a
 * player it does not list is hidden on purpose, and Map Sync shows and sends nothing for them. Not so
 * where BlueMap says it has no such map ([com.skystormer.skysmapexposer.bluemap.MissingMaps]). Keep
 * the key and the shape the same in both mods.
 */
object SharedPlayers {
    const val MAPS_KEY = "skysmapexposer:bluemap_maps"

    fun register() {
        // Never throws into the other mod: anything going wrong reads as "not mapped".
        FabricLoader.getInstance().objectShare.put(MAPS_KEY, Function<String, Boolean> { dimension -> runCatching { maps(dimension) }.getOrDefault(false) })
    }

    private fun maps(dimension: String): Boolean {
        val session = Session.current ?: return false
        val map = session.server.markersFor(dimension) ?: return false
        // One its BlueMap turns out not to have shows nobody, so it hides nobody either.
        return !session.missingMaps.hidesNobody(map)
    }
}
