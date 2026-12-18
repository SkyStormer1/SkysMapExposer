package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.Ui
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The tile cache on disk (`skysmapexposer/<server>/tiles`): no size cap, tidied on joining, and
 * measured or cleared for the settings. All of it is file walking, so it runs off the client thread.
 */
object TileCache {

    /** @property tiles tiles with a picture on disk. */
    class Size(val bytes: Long, val tiles: Int) {
        override fun toString() = Ui.text("skysmapexposer.core.cache_size", megabytes(bytes), tiles)
    }

    /** Leftover `.tmp` files deleted (from a game closed part way through a write); and its size. */
    fun tidy(folder: Path): Size = measure(folder, dropTemporary = true)

    /** How much [folder] holds; with [dropTemporary], leftover `.tmp` files are deleted rather than counted. */
    fun measure(folder: Path, dropTemporary: Boolean = false): Size {
        var bytes = 0L
        var tiles = 0
        walk(folder) { file, size ->
            val name = file.fileName.toString()
            if (dropTemporary && name.endsWith(".tmp")) {
                Files.deleteIfExists(file)
                return@walk
            }
            bytes += size
            if (name.endsWith(".smet") || name.endsWith(".png")) tiles++
        }
        return Size(bytes, tiles)
    }

    /**
     * Keeps [folder] within [capBytes]: when it holds more, the tiles changed longest ago go (each
     * tile's files together) until it is under nine tenths of it, so it is not trimmed again at
     * once. How many tiles went. A tile that went is simply downloaded again if it is wanted.
     */
    fun cap(folder: Path, capBytes: Long): Int {
        class Group(var bytes: Long = 0, var at: Long = 0, val files: MutableList<Path> = ArrayList(2))
        val groups = HashMap<Path, Group>()
        var total = 0L
        if (!Files.isDirectory(folder)) return 0
        Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = file.fileName.toString()
                val stem = file.resolveSibling(name.substringBeforeLast('.'))
                val group = groups.getOrPut(stem) { Group() }
                group.bytes += attrs.size()
                group.at = maxOf(group.at, attrs.lastModifiedTime().toMillis())
                group.files.add(file)
                total += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        if (total <= capBytes) return 0
        var dropped = 0
        for (group in groups.values.sortedBy { it.at }) {
            if (total < capBytes / 10 * 9) break
            group.files.forEach { runCatching { Files.deleteIfExists(it) } }
            total -= group.bytes
            dropped++
        }
        return dropped
    }

    /** Every server's tile cache under [root] (`skysmapexposer/`) together. */
    fun measureAll(root: Path): Size {
        if (!Files.isDirectory(root)) return Size(0, 0)
        var bytes = 0L
        var tiles = 0
        Files.newDirectoryStream(root).use { servers ->
            for (server in servers) {
                val size = measure(server.resolve("tiles"))
                bytes += size.bytes
                tiles += size.tiles
            }
        }
        return Size(bytes, tiles)
    }

    /** Deletes [folder] and everything in it. */
    @Throws(IOException::class)
    fun clear(folder: Path) {
        if (!Files.exists(folder)) return
        Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun megabytes(bytes: Long): String =
        if (bytes >= 1L shl 30) "%.1f GB".format(bytes / (1024.0 * 1024 * 1024)) else "%,d MB".format(bytes / (1024 * 1024))

    private fun walk(folder: Path, each: (Path, Long) -> Unit) {
        if (!Files.isDirectory(folder)) return
        Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                each(file, attrs.size())
                return FileVisitResult.CONTINUE
            }

            // A file deleted or locked while walking is passed over.
            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
    }
}
