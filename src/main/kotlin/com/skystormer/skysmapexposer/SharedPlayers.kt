package com.skystormer.skysmapexposer

import net.fabricmc.loader.api.FabricLoader
import java.util.function.Function

/**
 * Who Map Exposer is showing from BlueMap right now, for other mods (Sky's Group Sync) so they
 * neither ask BlueMap again nor draw the same player twice.
 *
 * Shared under [KEY] in Fabric's object share as a `Function<String, List<String>?>`: given a
 * dimension id (`minecraft:the_end`), the lower-case names of the players BlueMap reports there,
 * you included, or null when Map Exposer is not showing BlueMap's players there (no BlueMap map
 * for it, the Players switch off, or nothing read in the last few seconds). Client thread.
 *
 * Also shared, under [MAPS_KEY], a `Function<String, Boolean>`: whether this server's BlueMap maps
 * that dimension, as set in Map Exposer's settings, whether or not players are being read. There,
 * BlueMap decides who is seen: a player it does not list is hidden on purpose, and Group Sync shows
 * and sends nothing for them. Keep the keys and the shapes the same in both mods.
 */
object SharedPlayers {
    const val KEY = "skysmapexposer:bluemap_players"
    const val MAPS_KEY = "skysmapexposer:bluemap_maps"
    private const val FRESH_MS = 15_000L

    fun register() {
        // Never throws into the other mod: anything going wrong reads as "not showing" / "not mapped".
        FabricLoader.getInstance().objectShare.put(KEY, Function<String, List<String>?> { dimension -> runCatching { shown(dimension) }.getOrNull() })
        FabricLoader.getInstance().objectShare.put(MAPS_KEY, Function<String, Boolean> { dimension -> runCatching { maps(dimension) }.getOrDefault(false) })
    }

    private fun maps(dimension: String): Boolean = Session.current?.server?.markersFor(dimension) != null

    private fun shown(dimension: String): List<String>? {
        if (!Config.showPlayers) return null
        val session = Session.current ?: return null
        val map = session.server?.markersFor(dimension) ?: return null
        return session.markers.freshPlayers(map, FRESH_MS)?.map { it.label.lowercase() }
    }
}
