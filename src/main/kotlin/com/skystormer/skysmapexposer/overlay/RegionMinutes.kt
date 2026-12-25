package com.skystormer.skysmapexposer.overlay

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor

/**
 * A minute for each of some regions, kept in [file] as JSON: when the region's own file was last written, as it was when
 * something was found out about it ([XaeroGapChecks], [XaeroUnshowableRegions]). Not kept on disk without a [file].
 * Client thread only; the writing is done on [io].
 */
internal class RegionMinutes(private val file: Path?, private val io: Executor) {

    private val minutes = HashMap<String, Int>()
    private var changed = false

    init {
        read()
    }

    val size: Int get() = minutes.size

    operator fun get(key: String): Int? = minutes[key]

    operator fun set(key: String, minute: Int) {
        if (minutes.put(key, minute) != minute) changed = true
    }

    fun remove(key: String) {
        if (minutes.remove(key) != null) changed = true
    }

    fun save() {
        val path = file ?: return
        if (!changed) return
        changed = false
        val json = JsonObject()
        for ((key, minute) in minutes) json.addProperty(key, minute)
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
            for ((key, value) in JsonParser.parseString(Files.readString(path)).asJsonObject.entrySet()) minutes[key] = value.asInt
        } catch (e: Exception) {
            Log.error("Could not read $path; starting afresh", e)
        }
    }

    companion object {
        /** Region ([x], [z]) of [of], as the files name it. */
        fun key(of: Any, x: Int, z: Int) = "$of|${x}_$z"
    }
}
