package com.skystormer.skysmapexposer.backups

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import java.nio.file.Files
import java.nio.file.Path

/**
 * The note in the folder of copies that you confirmed an undo, or a [redo], of [what] on the map with region files ending
 * [map]. It is gone once the first region is back, so if it is still there when you join, you left before that.
 */
internal class UnfinishedUndo(val map: String, val what: String, val redo: Boolean) {

    fun write(root: Path) = Log.guarded("Could not note an undo that begins") {
        val json = JsonObject()
        json.addProperty("map", map)
        json.addProperty("what", what)
        json.addProperty("redo", redo)
        SafeFiles.writeString(root.resolve(NOTE), json.toString())
    }

    companion object {
        private const val NOTE = "undo-begun.json"

        fun forget(root: Path) = Log.guarded("Could not take away the note of an undo") { Files.deleteIfExists(root.resolve(NOTE)) }

        /** The one in [root]; null if there is none, or it can't be read. */
        fun read(root: Path): UnfinishedUndo? = try {
            val file = root.resolve(NOTE)
            if (Files.notExists(file)) null
            else JsonParser.parseString(Files.readString(file)).asJsonObject.let { UnfinishedUndo(it.get("map").asString, it.get("what").asString, it.get("redo").asBoolean) }
        } catch (e: Exception) {
            Log.warn("Could not read the note of an undo that was not done: {}", e.toString())
            null
        }
    }
}
