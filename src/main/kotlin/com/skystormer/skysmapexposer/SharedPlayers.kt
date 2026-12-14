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
 * Keep the key and the shape the same in both mods.
 */
object SharedPlayers {
    const val KEY = "skysmapexposer:bluemap_players"
    private const val FRESH_MS = 15_000L

    fun register() {
        FabricLoader.getInstance().objectShare.put(KEY, Function<String, List<String>?> { dimension -> shown(dimension) })
    }

    private fun shown(dimension: String): List<String>? {
        if (!Config.showPlayers) return null
        val session = Session.current ?: return null
        val map = session.server?.markersFor(dimension) ?: return null
        return session.markers.freshPlayers(map, FRESH_MS)?.map { it.label.lowercase() }
    }
}
