package com.skystormer.skysmapexposer.backups

import com.google.gson.JsonObject
import net.minecraft.client.Minecraft
import java.nio.file.Files
import java.nio.file.Path

/**
 * A map's folder as the notes beside the copies have it. People copy whole game folders, and the full path in a copied
 * note still leads to the first one. So a note also has the path from the game folder on ([IN_GAME]), which is what counts.
 */
internal object NotedFolder {

    /** The full path. Versions up to 1.12.3 know only this one, and take a note without it for a damaged one. */
    private const val FULL = "folder"
    private const val IN_GAME = "inGame"

    /** The game folder you are playing in; null in tests, where there is no game. */
    fun game(): Path? = try {
        val minecraft: Minecraft? = Minecraft.getInstance()
        minecraft?.gameDirectory?.toPath()
    } catch (e: Throwable) {
        null
    }

    fun write(json: JsonObject, folder: Path, game: Path? = game()) {
        json.addProperty(FULL, folder.toAbsolutePath().toString())
        val below = game?.let { MapHome.below(folder, it) } ?: return
        json.addProperty(IN_GAME, below.joinToString("/"))
    }

    /** The full path as it was written, only to be read, never to be written by. */
    fun written(json: JsonObject): String = json.get(FULL).asString

    /** The folder [json] is about, in this game folder ([game]) if the note says where in it. [MapHome.find] says whether it may be written to. */
    fun read(json: JsonObject, game: Path? = game()): Path {
        val below = json.get(IN_GAME)?.asString
        if (game != null && below != null) MapHome.pathOf(below)?.let { return game.resolve(it) }
        return Path.of(written(json))
    }
}

/**
 * Where the map mod keeps the map you are playing with: the only place an undo, redo or restore may write to, whatever the
 * note of a copy says. [data] is the map mod's own folder as it uses it right now, for all servers, which it may be set
 * to have anywhere. [marker] is how the path to it usually ends. [dimensionFolder] is its folder of a dimension on the
 * server you are on, null if that can't be told yet.
 *
 * With [otherWorlds] the folder just above the dimension's may be another one: JourneyMap has one there for each world
 * of a server with several.
 */
class MapHome(private val data: Path, private val marker: String, private val otherWorlds: Boolean = false, private val dimensionFolder: (String) -> Path?) {

    /** [folder] is null if the copy's map is not in here. [gone]: it was, but its folder is not there any more. */
    class Found(val folder: Path?, val gone: Boolean = false)

    /**
     * The folder in here that a copy of [dimension] came from. That is [noted] if the map mod uses it. If not, the note is
     * from another game folder, this one was copied or moved from there, and the same folder is looked for in here:
     * by what comes after the map mod's own folder in [written], the full path in the note.
     */
    fun find(dimension: String, noted: Path, written: String = noted.toString()): Found {
        val own = dimensionFolder(dimension)
        val ownBelow = own?.let { below(it, data) ?: return Found(null) }
        var gone = false
        for (below in listOfNotNull(below(noted, data), afterMarker(written))) {
            if (ownBelow != null && !isOf(ownBelow, below)) continue
            // As the map mod itself writes it, which it is compared with later.
            val folder = if (ownBelow != null && below.startsWith(ownBelow)) own.resolve(ownBelow.relativize(below)) else data.resolve(below)
            if (Files.isDirectory(folder)) return Found(folder)
            gone = true
        }
        return Found(null, gone)
    }

    /** Whether [below] is in the dimension's folder [own], both from [data] on. */
    private fun isOf(own: Path, below: Path): Boolean {
        if (below.nameCount <= own.nameCount) return false
        val world = own.nameCount - 2
        return (0 until own.nameCount).all { below.getName(it) == own.getName(it) || otherWorlds && it == world }
    }

    /** What comes after [marker] in [path]. Worked out on the text: it may be from another system. */
    private fun afterMarker(path: String): Path? {
        val text = path.replace('\\', '/')
        val at = text.lastIndexOf("/$marker/", ignoreCase = true)
        return if (at < 0) null else pathOf(text.substring(at + marker.length + 2))
    }

    companion object {
        /** The path from [folder] down to [path], or null if it is not in there. By their names, or else by where links and drive letters lead. */
        internal fun below(path: Path, folder: Path): Path? {
            fun from(path: Path, folder: Path) = if (path != folder && path.startsWith(folder)) folder.relativize(path) else null
            return from(plain(path), plain(folder)) ?: from(real(path), real(folder))
        }

        /** [text] with `/` as a path that leads down from somewhere, or null if it is anything else. */
        internal fun pathOf(text: String): Path? {
            val names = text.split('/')
            if (names.any { it.isBlank() || it == "." || it == ".." || ':' in it }) return null
            return runCatching { Path.of(names.first(), *names.drop(1).toTypedArray()) }.getOrNull()?.takeIf { !it.isAbsolute }
        }

        private fun plain(path: Path): Path = path.toAbsolutePath().normalize()

        /** Where [path] really is, with the case the drive has it in. As far as it exists. */
        private fun real(path: Path): Path {
            val plain = plain(path)
            var there: Path? = plain
            while (there != null) {
                val found = runCatching { there!!.toRealPath() }.getOrNull()
                if (found != null) return found.resolve(there.relativize(plain)).normalize()
                there = there.parent
            }
            return plain
        }
    }
}
