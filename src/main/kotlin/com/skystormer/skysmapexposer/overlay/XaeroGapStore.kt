package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.chunkKey
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * The chunks Xaero was last seen to have nothing for, per record (a dimension's surface, or one of
 * its cave layers: [com.skystormer.skysmapexposer.Session.xaeroGapsIn]), for one server, kept on disk.
 *
 * Xaero can only say whether it has mapped a chunk while it has that part of the map open, which
 * it does around you and when you zoom in, but not when you zoom out. So what it said is kept, and
 * kept across sessions, or the unmapped ring at the edge of where you have been would show black
 * again after rejoining.
 *
 * Only touched from the client thread.
 */
class XaeroGapStore(private val folder: Path, private val io: Executor) {

    private val byRecord = HashMap<String, LongOpenHashSet>()

    /** What each record held when last read or written, so an unchanged one is not written again. */
    private val saved = HashMap<String, LongOpenHashSet>()

    /** Records that could not be written, as on a full drive: written again at the next save, changed or not. */
    private val notWritten: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        // Before each cave layer had its own, cave gaps went into the dimension's one record, now the
        // surface's: those old mixed ones are dropped and learned again, not taken for the surface's.
        // All at once, off the client thread, so no record pays for it on every read.
        runCatching {
            io.execute {
                try {
                    if (Files.isDirectory(folder)) {
                        Files.newDirectoryStream(folder, "$OLD_PREFIX-*.bin").use { old -> old.forEach(Files::deleteIfExists) }
                    }
                } catch (e: Exception) {
                    Log.warn("Could not delete the old gap records in {}: {}", folder, e.toString())
                }
            }
        }
    }

    fun gapsIn(record: String): LongOpenHashSet = byRecord.getOrPut(record) {
        read(fileFor(record)).also { saved[record] = LongOpenHashSet(it) }
    }

    /** Takes in what is known of a whole region of [record]: [empty] has the chunks (`z * 32 + x`) nothing is mapped in, all others are mapped. */
    fun learnRegion(record: String, regionX: Int, regionZ: Int, empty: BitSet) {
        val gaps = gapsIn(record)
        for (i in 0 until 1024) {
            val key = chunkKey(InRegion.x(regionX, i), InRegion.z(regionZ, i))
            if (empty.get(i)) gaps.add(key) else gaps.remove(key)
        }
    }

    /** Writes every record changed since it was read or last written, off the client thread. */
    fun save() {
        for ((record, gaps) in byRecord) {
            if (gaps == saved[record] && !notWritten.remove(record)) continue
            val copy = LongOpenHashSet(gaps)
            saved[record] = copy
            val path = fileFor(record)
            io.execute { if (!write(path, copy)) notWritten.add(record) }
        }
    }

    private fun fileFor(record: String): Path = SafeFiles.recordFile(folder, PREFIX, record)

    private fun read(path: Path): LongOpenHashSet {
        val gaps = LongOpenHashSet()
        SafeFiles.readRecord(path, MAGIC, "gap") { input -> repeat(input.readInt()) { gaps.add(input.readLong()) } }
        return gaps
    }

    private fun write(path: Path, gaps: LongOpenHashSet) = SafeFiles.writeRecord(path, MAGIC) { output ->
        output.writeInt(gaps.size)
        val each = gaps.iterator()
        while (each.hasNext()) output.writeLong(each.nextLong())
    }

    private companion object {
        const val MAGIC = 0x534D4731 // "SMG1"
        const val PREFIX = "layer-gaps"
        /** Records from before each layer had its own, deleted when the store is made. */
        const val OLD_PREFIX = "gaps"
    }
}
