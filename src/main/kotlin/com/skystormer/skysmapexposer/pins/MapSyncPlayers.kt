package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.daemonThreads
import net.fabricmc.loader.api.FabricLoader
import java.util.UUID
import java.util.concurrent.Executors
import java.util.function.Supplier

/**
 * Friends' positions from Sky's Map Sync, for servers and dimensions where BlueMap shows no players:
 * drawn, listed and locked on to like BlueMap's players. Map Sync puts them in Fabric's object share
 * under [KEY] as a `Supplier<List<Map<String, Any>>>` (uuid, name, dimension, x, y, z), and reads
 * [DRAWS_KEY] to leave its own markers off the maps while this draws them.
 *
 * The supplier must hand back the same list object until the friends change, and a new one when
 * they do: a new list is what makes the players here new, which is how the maps' pins
 * ([MapPins]) know to rebuild and each head's track ([HeadTrack]) knows a report is new rather
 * than the last one again.
 */
object MapSyncPlayers {
    const val KEY = "skysmapsync:friends"
    const val DRAWS_KEY = "skysmapexposer:draws_map_sync_friends"

    fun register() {
        FabricLoader.getInstance().objectShare.put(DRAWS_KEY, Supplier { Config.showPlayers })
    }

    private var source: List<Map<String, Any>>? = null
    private var built: Map<String, List<Markers.Player>> = emptyMap()

    /** BlueMap's players in [dimension] where it lists any; elsewhere friends from Sky's Map Sync. */
    fun orBlueMap(session: Session?, dimension: String): List<Markers.Player> {
        val map = session?.server?.markersFor(dimension)
        return (if (map != null && BlueMap.isMapId(map)) session.markers.players(map) else null)?.takeIf { it.isNotEmpty() } ?: players(dimension)
    }

    /** Map Sync's friends in [dimension], as players; empty without Map Sync. Client thread. */
    fun players(dimension: String): List<Markers.Player> {
        @Suppress("UNCHECKED_CAST")
        val now = try {
            (FabricLoader.getInstance().objectShare.get(KEY) as? Supplier<List<Map<String, Any>>>)?.get()
        } catch (e: Exception) {
            null
        }
        if (now !== source) {
            source = now
            // Map Sync's list, read as it stands: anything odd in it (or it changing under us) leaves no one shown, never a crash while drawing.
            built = try { build(now) } catch (e: Exception) { emptyMap() }
        }
        return built[dimension].orEmpty()
    }

    private fun build(now: List<Map<String, Any>>?): Map<String, List<Markers.Player>> =
        now.orEmpty().mapNotNull { f ->
            val uuid = runCatching { UUID.fromString(f["uuid"] as String) }.getOrNull() ?: return@mapNotNull null
            val name = (f["name"] as? String)?.take(32) ?: return@mapNotNull null
            val at = f["dimension"] as? String ?: return@mapNotNull null
            val x = (f["x"] as? Number)?.toDouble() ?: return@mapNotNull null
            val y = (f["y"] as? Number)?.toDouble() ?: return@mapNotNull null
            val z = (f["z"] as? Number)?.toDouble() ?: return@mapNotNull null
            // As for BlueMap's players: nowhere real, or out past the world, is not drawn.
            if (!PinBounds.onMap(x) || !PinBounds.onMap(y) || !PinBounds.onMap(z)) return@mapNotNull null
            at to Markers.Player(uuid, name, x, y, z)
        }.groupBy({ it.first }, { it.second })

    /** Locks on friends, kept for servers with no BlueMap set up (where there is no [Session]). */
    val locks: Locks by lazy {
        Locks(FabricLoader.getInstance().configDir.resolve("skysmapexposer").resolve("map-sync-locks.json"),
            Executors.newSingleThreadExecutor(daemonThreads("Sky's Map Exposer locks", Thread.NORM_PRIORITY)))
    }
}
