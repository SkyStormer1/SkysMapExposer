package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.XaeroGapStore
import com.skystormer.skysmapexposer.overlay.VisitLog
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.StringWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Writing a file so that the game crashing or being killed, or a full disk, part-way through never
 * leaves it half written: the new contents go to a file beside it, which is then moved over it in
 * one step, so the file is the old one or the whole new one. Not a promise across a power cut,
 * when the system may not have put the new contents on the disk yet: nothing here waits for that,
 * which would slow every tile written. A temporary file left by a write that was killed is
 * cleared away ([clearLeftovers]) only where many writes go: in a server's folder (not below it)
 * when its session starts, in the tile cache as it is tidied, and shared-terrain downloads.
 * Elsewhere (beside the settings, the menu layout, backups) one that is left stays, harmless.
 */
object SafeFiles {

    private val UNSAFE = Regex("[^A-Za-z0-9_-]")

    /**
     * A copy of [path], a file that could not be fully read, beside it as `<name>.broken-<time>`,
     * before anything saves over it, so nothing a player set up is lost without a copy. Throws if it
     * cannot be copied: then nothing may save over the file. If there is such a copy already, of the
     * file just as it is, that one will do: a broken file read at every start is not copied each time.
     */
    fun keepAside(path: Path): Path {
        copiesAside(path).firstOrNull { copy -> runCatching { Files.mismatch(path, copy) == -1L }.getOrDefault(false) }?.let { return it }
        val copy = path.resolveSibling("${path.fileName}.broken-${LocalDateTime.now().format(BROKEN_STAMP)}")
        Files.copy(path, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        return copy
    }

    private val BROKEN_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")

    /** [text] as part of a file name: anything but letters, digits, `_` and `-` becomes `_`. */
    fun name(text: String): String = text.replace(UNSAFE, "_")

    private val NOT_IN_NAMES = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

    /**
     * [text] as a file name for people to read, spaces, accents and all: only what a file name
     * cannot hold on any system (Windows' `\ / : * ? " < > |` and control characters) becomes `_`.
     */
    fun readableName(text: String): String = text.replace(NOT_IN_NAMES, "_")

    private val RECORD_UNSAFE = Regex("[^a-zA-Z0-9._-]")

    /**
     * One dimension's record file in [folder], `<prefix>-<dimension>.bin` ([VisitLog], [XaeroGapStore]).
     * Unlike [name] it keeps dots, as the files already saved do.
     */
    fun recordFile(folder: Path, prefix: String, dimension: String): Path =
        folder.resolve("$prefix-" + dimension.replace(RECORD_UNSAFE, "_") + ".bin")

    fun write(path: Path, bytes: ByteArray) = replace(path) { Files.write(it, bytes) }

    /**
     * Copies [from] to [to] the same way, so [to] is either the old or the whole new one, keeping
     * [from]'s date, and checked to be the whole file before it takes [to]'s place:
     * a copy cut short (the game killed, the drive full) is never left looking like the real one.
     */
    fun copyWhole(from: Path, to: Path, cutShort: () -> IOException) = replace(to) {
        Files.copy(from, it, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        if (Files.size(it) != Files.size(from)) throw cutShort()
    }

    /** [path] made anew by [fill] writing a file beside it, then moved over it; deleted if that fails. */
    private fun replace(path: Path, fill: (Path) -> Unit) {
        Files.createDirectories(path.parent)
        // A temporary file of its own for every write, so two writes of the same file at once
        // (a tile loaded twice) never write into each other's.
        val temporary = Files.createTempFile(path.parent, path.fileName.toString() + ".", ".tmp")
        try {
            fill(temporary)
            // On Windows a file someone is reading just then cannot be replaced: tried again a few
            // times, a little apart, before giving up.
            var tries = 0
            while (true) {
                try {
                    moveOver(temporary, path)
                    break
                } catch (e: java.nio.file.AccessDeniedException) {
                    if (++tries >= MOVE_TRIES) throw e
                    Thread.sleep(MOVE_PAUSE_MS * tries)
                }
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun moveOver(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * Deletes the temporary files ([replace], or others named by [glob]) a killed write left in
     * [folder] (not below it): those a minute old or more ([settled]), so a write going on just now
     * (the last saves of a session being replaced) keeps its own.
     */
    fun clearLeftovers(folder: Path, glob: String = "*.tmp") {
        if (!Files.isDirectory(folder)) return
        try {
            Files.newDirectoryStream(folder, glob).use { files ->
                files.forEach { if (settled(Files.getLastModifiedTime(it).toMillis())) Files.deleteIfExists(it) }
            }
        } catch (e: Exception) {
            Log.warn("Could not clear away the unfinished files in {}: {}", folder, e.toString())
        }
    }

    /**
     * Whether a file last written at [modifiedMillis] is a minute old or more: no write going on just
     * now is still at it, so it may be deleted ([clearLeftovers], the tile cache's tidying).
     */
    fun settled(modifiedMillis: Long, now: Long = System.currentTimeMillis()): Boolean = modifiedMillis < now - LEFTOVER_AGE_MS

    private const val LEFTOVER_AGE_MS = 60_000L
    private const val MOVE_TRIES = 4
    private const val MOVE_PAUSE_MS = 25L

    fun writeString(path: Path, text: String) = write(path, text.toByteArray(Charsets.UTF_8))

    /**
     * Deletes [folder] and everything in it; nothing if it is not there. Blocking. With [skipFailures]
     * a file that will not go is left and the rest still deleted, rather than stopping there.
     */
    fun deleteTree(folder: Path, skipFailures: Boolean = false) {
        if (Files.notExists(folder)) return
        Files.walk(folder).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { if (skipFailures) runCatching { Files.deleteIfExists(it) } else Files.deleteIfExists(it) }
        }
    }

    /** [properties] as a properties file, with [comment] at the top if there is one. */
    fun writeProperties(path: Path, properties: Properties, comment: String? = null) =
        writeString(path, StringWriter().also { properties.store(it, comment) }.toString())

    /** What [writeProperties] wrote, as it wrote it; nothing if there is no such file. */
    fun readProperties(path: Path): Properties = Properties().also { if (Files.exists(path)) whenFree { Files.newBufferedReader(path) }.use(it::load) }

    /**
     * Reads a small record file of this mod's ([writeRecord]): [magic], a format number, then what
     * [body] reads. A missing file reads as nothing. One that does not read is not nothing: it is logged,
     * read no further, and kept aside ([keepAside]) before the [what] record that starts afresh is saved over it.
     */
    fun readRecord(path: Path, magic: Int, what: String, body: (DataInputStream) -> Unit) {
        if (Files.notExists(path)) return
        try {
            gzipIn(path).use { input ->
                check(input.readInt() == magic) { Ui.text("skysmapexposer.core.not_file", what) }
                input.readInt() // format version, 1 so far
                body(input)
            }
        } catch (e: Exception) {
            Log.error("Could not read $path; starting that dimension's $what record afresh", e)
            notKept.add(path)
            keepUnread(path)
        }
    }

    /** Files that did not read and have no copy yet: nothing is written over them. */
    private val notKept: MutableSet<Path> = ConcurrentHashMap.newKeySet()

    /** Copies [path] aside if it did not read, unless a copy just like it is there; false if that cannot be done now. */
    private fun keepUnread(path: Path): Boolean {
        if (path !in notKept || Files.notExists(path)) return true.also { notKept.remove(path) }
        try {
            if (!hasCopyAside(path)) Log.warn("Kept what could not be read in {}", keepAside(path))
            notKept.remove(path)
            return true
        } catch (e: Exception) {
            Log.warn("Could not copy {} aside, so nothing is saved over it yet: {}", path, e.toString())
            return false
        }
    }

    /** Whether [path] as it is now was kept aside before: one that never changes is read again on every join. */
    private fun hasCopyAside(path: Path): Boolean =
        copiesAside(path).any { Files.size(it) == Files.size(path) && Files.getLastModifiedTime(it) == Files.getLastModifiedTime(path) }

    /** Every copy of [path] made by [keepAside]. */
    private fun copiesAside(path: Path): List<Path> =
        Files.newDirectoryStream(path.toAbsolutePath().parent) { it.fileName.toString().startsWith("${path.fileName}.broken-") }.use { it.toList() }

    /** What the packed file [path] holds, opened [whenFree]. Closed again if it is not one: Windows would let nobody write over it. */
    fun gzipIn(path: Path): DataInputStream {
        val file = whenFree { Files.newInputStream(path) }
        try {
            return DataInputStream(BufferedInputStream(GZIPInputStream(file)))
        } catch (e: Throwable) {
            file.close()
            throw e
        }
    }

    /** [open], tried again a few times, a little apart: on Windows a file another program has open for a moment can't be read. */
    fun <T> whenFree(open: () -> T): T {
        var tries = 0
        while (true) {
            try {
                return open()
            } catch (e: java.nio.file.NoSuchFileException) {
                throw e
            } catch (e: java.nio.file.FileSystemException) {
                if (++tries >= MOVE_TRIES) throw e
                Thread.sleep(MOVE_PAUSE_MS * tries)
            }
        }
    }

    /** Writes a record file for [readRecord]: [magic], format 1, then what [body] writes; a failure is logged. Whether it worked. */
    fun writeRecord(path: Path, magic: Int, body: (DataOutputStream) -> Unit): Boolean {
        if (!keepUnread(path)) return false
        try {
            writeGzip(path) { output ->
                output.writeInt(magic)
                output.writeInt(1)
                body(output)
            }
            return true
        } catch (e: Exception) {
            Log.error("Could not save $path", e)
            return false
        }
    }

    /** A gzipped file of whatever [content] writes. */
    fun writeGzip(path: Path, content: (DataOutputStream) -> Unit) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(bytes)).use(content)
        write(path, bytes.toByteArray())
    }
}

/** This path written out whole, for telling whether two are the same. */
fun Path.plain(): Path = toAbsolutePath().normalize()

/** Whether [a] is folder [b]; not if there is none. */
fun isSameFolder(a: Path?, b: Path): Boolean = a != null && a.plain() == b.plain()

/** How big this file is, 0 if there is none. */
fun Path.sizeOrZero(): Long = if (Files.isRegularFile(this)) Files.size(this) else 0L
