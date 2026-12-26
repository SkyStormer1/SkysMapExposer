package com.skystormer.skysmapexposer

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/** A record that is saved in two ways: the whole file now and then, and in between only what is new ([RecordJournal]). */
interface SavedRecord {
    /** Takes what is new and gives back what writes it down. Quick, but the writing itself is for a thread that may wait. */
    fun takeNew(): List<() -> Unit>

    /** The same for the whole record, wherever it changed. */
    fun takeAll(): List<() -> Unit>
}

/** A record with files of its own for each world of a dimension. */
interface WorldRecord {
    /** Its files for the main world of [dimension], and those for the world it is used for now, in the order they are to be copied. */
    fun filesOf(dimension: String): List<Pair<Path, Path>>
}

/**
 * What changed in a record since its file was last written as a whole. It goes to the end of a small file beside it
 * (`.new`), which is cheap enough to do every few seconds, so a crash loses next to nothing. Read back, those changes are
 * made again on top of the whole file. Writing the whole file takes the small one away.
 *
 * Changes are added in blocks with a checksum. One cut short by a crash is left out, and the next goes in its place.
 *
 * Who owns it holds its own lock for [changed], [take] and [giveBack]. [add] and [done] only come from the thread that saves.
 */
class RecordJournal(private val fileFor: (dimension: String) -> Path) {

    private val fresh = HashMap<String, Long2IntOpenHashMap>()

    /** How far each file is good. */
    private val ends = ConcurrentHashMap<String, Long>()

    /** The record now has [value] at [key], 0 for nothing. */
    fun changed(dimension: String, key: Long, value: Int) {
        fresh.getOrPut(dimension) { Long2IntOpenHashMap() }.put(key, value)
    }

    fun dimensions(): List<String> = fresh.keys.toList()

    /** What changed in [dimension] and is not in the file yet. It is up to the caller now. */
    fun take(dimension: String): Long2IntOpenHashMap? = fresh.remove(dimension)

    /** [entries] of [take] could not be written, so they are still to be. */
    fun giveBack(dimension: String, entries: Long2IntOpenHashMap) {
        val now = fresh.getOrPut(dimension) { Long2IntOpenHashMap() }
        for (entry in entries.long2IntEntrySet()) now.putIfAbsent(entry.longKey, entry.intValue)
    }

    /** Adds [entries] to the file. Whether that worked. */
    fun add(dimension: String, entries: Long2IntOpenHashMap): Boolean = try {
        val bytes = ByteArrayOutputStream(entries.size * ENTRY + 8)
        DataOutputStream(bytes).use { out ->
            out.writeInt(entries.size)
            val each = entries.long2IntEntrySet().fastIterator()
            while (each.hasNext()) {
                val entry = each.next()
                out.writeLong(entry.longKey)
                out.writeInt(entry.intValue)
            }
            out.writeInt(crc(bytes.toByteArray()))
        }
        val file = pathOf(dimension)
        Files.createDirectories(file.parent)
        FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val end = minOf(ends[dimension] ?: 0L, channel.size())
            channel.truncate(end)
            channel.position(end)
            val block = ByteBuffer.wrap(bytes.toByteArray())
            while (block.hasRemaining()) channel.write(block)
            ends[dimension] = channel.position()
        }
        true
    } catch (e: Exception) {
        Log.warn("Could not save what is new in {} yet: {}", pathOf(dimension).fileName, e.toString())
        false
    }

    /** The whole file is written, with everything that is in this one. */
    fun done(dimension: String) {
        try {
            Files.deleteIfExists(pathOf(dimension))
            ends.remove(dimension)
        } catch (e: Exception) {
            // It says nothing the whole file does not, and what is new goes after it.
            Log.warn("Could not take {} away yet: {}", pathOf(dimension).fileName, e.toString())
        }
    }

    /** Tells [change] of everything in the file, oldest first. Whether there was anything. */
    fun read(dimension: String, change: (key: Long, value: Int) -> Unit): Boolean {
        val file = pathOf(dimension)
        if (Files.notExists(file)) return false
        var end = 0L
        try {
            DataInputStream(SafeFiles.whenFree { Files.newInputStream(file) }.buffered()).use { input ->
                val size = Files.size(file)
                while (true) {
                    val count = input.readInt()
                    val length = count.toLong() * ENTRY
                    if (count <= 0 || length > size - end) break
                    val block = input.readNBytes(length.toInt())
                    if (block.size.toLong() != length || input.readInt() != crc(ByteBuffer.allocate(4).putInt(count).array(), block)) break
                    val entries = ByteBuffer.wrap(block)
                    repeat(count) { change(entries.getLong(), entries.getInt()) }
                    end += length + 8
                }
            }
        } catch (_: EOFException) {
            // The end, or a block cut short.
        } catch (e: Exception) {
            Log.warn("Could not read all of {}: {}", file.fileName, e.toString())
        }
        ends[dimension] = end
        return end > 0
    }

    private fun pathOf(dimension: String): Path = beside(fileFor(dimension))

    companion object {
        /** The small file beside the whole one in [file]. */
        internal fun beside(file: Path): Path = file.resolveSibling("${file.fileName}.new")

        /** The bytes of one change. */
        private const val ENTRY = 12
    }
}
