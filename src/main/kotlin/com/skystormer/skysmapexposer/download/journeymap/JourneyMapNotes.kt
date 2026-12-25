package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.ServerRecords
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Where this mod's notes on a map of JourneyMap's are kept, in its folder for the server: what it drew ([JourneyMapOtherMaps])
 * and the lamps ([JourneyMapLights]). Apart for each map: a network's worlds behind one address have a map each, with the
 * same dimensions.
 */
internal object JourneyMapNotes {
    private val ready = ConcurrentHashMap.newKeySet<Path>()

    /** The folder in [parent] for [dimension] of the map with its day pictures in [day]. Any thread. */
    fun folder(parent: Path, dimension: String, day: Path): Path {
        val name = SafeFiles.name(dimension)
        val own = parent.resolve("$name ${ServerRecords.mapKey(day)}")
        if (own !in ready) synchronized(ready) { if (ready.add(own)) takeOver(parent.resolve(name), own) }
        return own
    }

    /** Before, all of a server's maps had one: it goes to the first that is used, which on most servers is the only one. */
    private fun takeOver(before: Path, own: Path) {
        if (!Files.isDirectory(before) || Files.exists(own)) return
        try {
            Files.move(before, own)
        } catch (e: Exception) {
            Log.warn("Could not move the notes in {} to {}: {}", before, own.fileName, e.toString())
        }
    }
}
