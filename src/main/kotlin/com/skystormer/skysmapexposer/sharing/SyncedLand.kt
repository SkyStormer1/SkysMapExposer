package com.skystormer.skysmapexposer.sharing

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.plain
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.function.Consumer

/**
 * For Sky's Map Sync: shared under [KEY] in Fabric's object share, a `Consumer<Map<String, Object>>` that is told of friends'
 * land it wrote into your map, or took off it again, so that land does not count as yours. For one region of the surface:
 * - `dimension` (String), and `x` and `z` (Integer), the region
 * - `map` (String): the folder the map mod has that dimension of that world in; JourneyMap's day map is in it
 * - `chunks` (BitSet, `z * 32 + x`)
 * - `there` (Boolean): whether it went in, or was put back; false if it was taken off
 *
 * What else is in there is left alone. Any thread. Map Sync catches what this throws, and logs it once. Keep the key and the shape the same in both mods.
 */
object SyncedLand {
    private const val KEY = "skysmapexposer:friends_land"

    /** One region's land, as it was told. */
    internal class Told(val dimension: String, val map: Path, val rx: Int, val rz: Int, val chunks: BitSet, val there: Boolean)

    fun register() {
        FabricLoader.getInstance().objectShare.put(KEY, Consumer<Map<String, Any>> { take(read(it)) })
    }

    internal fun read(told: Map<String, Any>) = Told(
        told["dimension"] as String, Path.of(told["map"] as String), (told["x"] as Number).toInt(), (told["z"] as Number).toInt(),
        (told["chunks"] as BitSet).clone() as BitSet, told["there"] as Boolean,
    )

    private fun take(told: Told) {
        val records = ServerRecords.current ?: return
        Minecraft.getInstance().execute {
            // You left, or are in another world or on another server: these notes are not for that map any more.
            if (records !== ServerRecords.current || Worlds.waiting) return@execute
            Log.guarded("Could not note a friend's land from Map Sync") { mapOf(told)?.let { note(records, told, it) } }
        }
    }

    /** The folder with the region files of the map it is about, if that is one of the world you are in, whose notes are in use, else null. Client thread. */
    private fun mapOf(told: Told): Path? {
        val folder = if (MapMods.xaeroWorldMap) told.map else told.map.resolve("day")
        return MapMods.adapter?.home()?.find(told.dimension, folder)?.folder?.takeIf { it.plain() == folder.plain() && Files.isDirectory(it) && Worlds.isHere(told.dimension, it) }
    }

    /**
     * Notes it for the map with its region files in [map]. Map Sync can't tell whether your friend was there, so it does not
     * count as explored. Taken off again, only what still counts as a friend's is forgotten: what is there now is what was
     * there before, which is best taken for yours.
     */
    internal fun note(records: ServerRecords, told: Told, map: Path) {
        val chunks = InRegion.chunks(told.rx, told.rz, told.chunks.get(0, InRegion.CHUNKS))
        if (told.there) return DownloadedGround.noteFriends(records, told.dimension, told.rx, told.rz, chunks, BitSet(), map)
        val written = records.writtenIn(map)
        val friends = chunks.filter { (x, z) -> written.lastSeen(told.dimension, x, z) != 0 && ServerRecords.isFriends(records.givenLand.lastSeen(told.dimension, x, z)) }
        DownloadedGround.clear(records, told.dimension, friends, map)
    }
}
