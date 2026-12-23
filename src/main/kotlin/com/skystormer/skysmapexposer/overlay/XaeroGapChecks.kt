package com.skystormer.skysmapexposer.overlay

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor

/**
 * Which regions of your map have been looked at for chunks with nothing in them ([XaeroGapStore]), each
 * by the minute its file was last written: a file written since is looked at again. Without this a
 * region mapped only in part, and never opened since, shows black zoomed out, as nothing says which
 * of its chunks are empty. Kept on disk, so each region is opened for it once and not every session.
 * Client thread only.
 */
class XaeroGapChecks(private val file: Path?, private val io: Executor) {

    private val checked = HashMap<String, Int>()

    /** Regions that would not open this session, by the minute of the file: left until it changes, or next session. */
    private val gaveUp = HashMap<String, Int>()

    private var changed = false

    init {
        read()
    }

    private fun key(record: String, x: Int, z: Int) = "$record|${x}_$z"

    /** Whether region ([x], [z]) of [record], whose file was last written at [fileMinute] (0: no file), is still to be looked at. */
    fun needs(record: String, x: Int, z: Int, fileMinute: Int): Boolean {
        if (fileMinute == 0) return false
        val key = key(record, x, z)
        return checked[key] != fileMinute && gaveUp[key] != fileMinute
    }

    fun done(record: String, x: Int, z: Int, fileMinute: Int) {
        if (checked.put(key(record, x, z), fileMinute) != fileMinute) changed = true
    }

    fun giveUp(record: String, x: Int, z: Int, fileMinute: Int) {
        gaveUp[key(record, x, z)] = fileMinute
    }

    /**
     * Of the regions [xs] by [zs], the one nearest to block ([centreX], [centreZ]) still to be looked
     * at, or null when all have been. [minuteOf] gives the minute a region's file was last written.
     */
    fun nearest(record: String, xs: IntRange, zs: IntRange, centreX: Double, centreZ: Double, minuteOf: (Int, Int) -> Int): Pair<Int, Int>? {
        var best: Pair<Int, Int>? = null
        var bestDistance = Double.MAX_VALUE
        for (z in zs) for (x in xs) {
            val dx = x * 512 + 256 - centreX
            val dz = z * 512 + 256 - centreZ
            val distance = dx * dx + dz * dz
            if (distance >= bestDistance || !needs(record, x, z, minuteOf(x, z))) continue
            best = x to z
            bestDistance = distance
        }
        return best
    }

    fun save() {
        val path = file ?: return
        if (!changed) return
        changed = false
        val json = JsonObject()
        for ((key, minute) in checked) json.addProperty(key, minute)
        val text = json.toString()
        io.execute {
            try {
                SafeFiles.writeString(path, text)
            } catch (e: Exception) {
                Log.error("Could not save $path", e)
            }
        }
    }

    private fun read() {
        val path = file ?: return
        try {
            if (Files.notExists(path)) return
            for ((key, value) in JsonParser.parseString(Files.readString(path)).asJsonObject.entrySet()) checked[key] = value.asInt
        } catch (e: Exception) {
            Log.error("Could not read $path; starting afresh", e)
        }
    }
}
