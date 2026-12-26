package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Ui
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The tile cache on disk (`skysmapexposer/<server>/tiles`): tidied on joining and kept within
 * `Config.tileCacheMb` ([cap]) then, and measured or cleared for the settings. All of it is file
 * walking, so it runs off the client thread, while tiles load: what was written in the last minute
 * is left alone ([SafeFiles.settled]).
 */
object TileCache {

    /** @property tiles tiles with a picture on disk. */
    class Size(val bytes: Long, val tiles: Int) {
        override fun toString() = Ui.plural("skysmapexposer.core.cache_size", tiles, megabytes(bytes))
    }

    /**
     * Leftover `.tmp` files deleted (from a game closed part way through a write, so a minute old or
     * more: a worker may be writing a newer one); and its size.
     */
    fun tidy(folder: Path): Size = measure(folder, dropTemporary = true)

    /** How much [folder] holds; with [dropTemporary], leftover `.tmp` files are deleted rather than counted. */
    fun measure(folder: Path, dropTemporary: Boolean = false): Size {
        var bytes = 0L
        var tiles = 0
        walk(folder) { file, attrs ->
            val name = file.fileName.toString()
            if (dropTemporary && name.endsWith(".tmp") && SafeFiles.settled(attrs.lastModifiedTime().toMillis())) {
                Files.deleteIfExists(file)
                return@walk
            }
            bytes += attrs.size()
            if (name.endsWith(".smet") || name.endsWith(".png")) tiles++
        }
        return Size(bytes, tiles)
    }

    /** Whether a cache of [bytes] is as big as [cap] leaves one of at most [capBytes]. */
    fun isFull(bytes: Long, capBytes: Long): Boolean = bytes >= capBytes / 10 * 9

    /**
     * Keeps [folder] within [capBytes]: when it holds more, the tiles asked about longest ago go
     * (each tile's files together; a check rewrites its `.meta` even when nothing changed) until it
     * is under nine tenths of it, so it is not trimmed again at once. A tile written in the last
     * minute stays, as a worker may be part way through it. How many tiles went. A tile that went
     * is simply downloaded again if it is wanted.
     */
    fun cap(folder: Path, capBytes: Long): Int = cap(listOf(folder), capBytes)

    /** The same for all of [folders] together, such as those of one server ([foldersOf]). */
    fun cap(folders: List<Path>, capBytes: Long): Int {
        class Group(var bytes: Long = 0, var at: Long = 0, val files: MutableList<Path> = ArrayList(2))
        val groups = HashMap<Path, Group>()
        var total = 0L
        for (folder in folders) walk(folder) { file, attrs ->
            val name = file.fileName.toString()
            val group = groups.getOrPut(file.resolveSibling(name.substringBeforeLast('.'))) { Group() }
            group.bytes += attrs.size()
            group.at = maxOf(group.at, attrs.lastModifiedTime().toMillis())
            group.files.add(file)
            total += attrs.size()
        }
        if (total <= capBytes) return 0
        var dropped = 0
        for (group in groups.values.sortedBy { it.at }) {
            if (total < capBytes / 10 * 9) break
            if (!SafeFiles.settled(group.at)) continue
            group.files.forEach { runCatching { Files.deleteIfExists(it) } }
            total -= group.bytes
            dropped++
        }
        return dropped
    }

    /** In a server's folder: a folder for each BlueMap of its other worlds, with a `tiles` of its own ([Session.blueMapFolder]). */
    const val BLUEMAPS = "bluemaps"

    /** Where the tiles of the server with its files in [server] are: of its own BlueMap, and of those of its other worlds. Nothing else is in there. */
    fun foldersOf(server: Path): List<Path> {
        val others = server.resolve(BLUEMAPS)
        val all = listOf(server) + if (Files.isDirectory(others)) Files.newDirectoryStream(others).use { it.toList() } else emptyList()
        return all.map { it.resolve("tiles") }
    }

    /** Every server's tile cache under [root] (`skysmapexposer/`) together. */
    fun measureAll(root: Path): Size {
        if (!Files.isDirectory(root)) return Size(0, 0)
        var bytes = 0L
        var tiles = 0
        Files.newDirectoryStream(root).use { servers ->
            for (server in servers) for (folder in foldersOf(server)) {
                val size = measure(folder)
                bytes += size.bytes
                tiles += size.tiles
            }
        }
        return Size(bytes, tiles)
    }

    /**
     * Deletes [folder] and everything in it. A folder something wrote into while this ran (a new
     * session, after a restart, already using the same cache) is left with what it holds: the rest
     * is still cleared, rather than the whole clear failing over one new tile.
     */
    @Throws(IOException::class)
    fun clear(folder: Path) {
        if (!Files.exists(folder)) return
        Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            // Gone between listing its folder and looking at it (a tile renamed into place or tidied
            // away by that new session; Linux and macOS look each one up): nothing left to delete.
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                if (exc is NoSuchFileException) return FileVisitResult.CONTINUE
                throw exc
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                try {
                    Files.deleteIfExists(dir)
                } catch (e: DirectoryNotEmptyException) {
                    // Written into while this ran: kept.
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun megabytes(bytes: Long): String =
        if (bytes >= 1L shl 30) "%.1f GB".format(bytes / (1024.0 * 1024 * 1024)) else "%,d MB".format(bytes / (1024 * 1024))

    private fun walk(folder: Path, each: (Path, BasicFileAttributes) -> Unit) {
        if (!Files.isDirectory(folder)) return
        Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                each(file, attrs)
                return FileVisitResult.CONTINUE
            }

            // A file deleted or locked while walking is passed over.
            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
    }
}
