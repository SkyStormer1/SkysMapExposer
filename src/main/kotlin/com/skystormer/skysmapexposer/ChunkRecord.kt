package com.skystormer.skysmapexposer

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * A number for each chunk of a dimension, 0 for none, for one server, kept on disk: the whole of it in `<prefix>-<dimension>.bin`
 * in [folder], begun with [magic], and what is new in between beside that ([RecordJournal]). [what] it is a record of is for the log.
 * [named] is what a dimension is called in the file's name, where it has more than one world ([ServerRecords.key]).
 *
 * Players have these files, so what is written into them may not change.
 *
 * Every use is under this object's own lock, which others may hold as well to do several things in one go.
 */
abstract class ChunkRecord(
    private val folder: Path, private val io: Executor, private val prefix: String, private val magic: Int, private val what: String,
    private val named: (dimension: String) -> String = { it },
) : SavedRecord, WorldRecord {

    private val byDimension = HashMap<String, Long2IntOpenHashMap>()
    private val changed = HashSet<String>()
    private val journal = RecordJournal(::fileFor)

    /** The numbers of [dimension], by [chunkKey], read from its files the first time. The caller holds the lock, and tells of each change ([changed]). */
    protected fun valuesIn(dimension: String): Long2IntOpenHashMap = byDimension.getOrPut(dimension) {
        val file = fileFor(dimension)
        // Saved even if empty, so it is never started again.
        val started = (if (Files.exists(file)) null else startOf(dimension))?.also { changed.add(dimension) }
        val values = started ?: read(file)
        // The game closed before these were in the whole file.
        if (journal.read(dimension) { key, value -> if (value == 0) values.remove(key) else values.put(key, value) }) changed.add(dimension)
        wasRead(dimension, values)
        values
    }

    /** What a dimension with no file of its own yet starts with, or null for nothing. */
    protected open fun startOf(dimension: String): Long2IntOpenHashMap? = null

    /** The [values] of [dimension] have just been read. */
    protected open fun wasRead(dimension: String, values: Long2IntOpenHashMap) {}

    /** Whether [value] goes into the whole file; else it is only known until the game closes. */
    protected open fun isSaved(value: Int): Boolean = true

    /** The chunk [key] of [dimension] now has [value], 0 for none: still to be saved. */
    protected fun changed(dimension: String, key: Long, value: Int) {
        changed.add(dimension)
        journal.changed(dimension, key, value)
    }

    /** What is new since the last save, to be written down by whoever saves. */
    @Synchronized
    override fun takeNew(): List<() -> Unit> = journal.dimensions().map { dimension ->
        val new = checkNotNull(journal.take(dimension));
        { if (!journal.add(dimension, new)) synchronized(this) { journal.giveBack(dimension, new) } }
    }

    @Synchronized
    override fun takeAll(): List<() -> Unit> = changed.toList().map { dimension ->
        changed.remove(dimension)
        val new = journal.take(dimension)
        val copy = Long2IntOpenHashMap(valuesIn(dimension));
        {
            // What is new first. If the game closes before the small file is gone, it still ends with how things are now.
            val added = new == null || journal.add(dimension, new)
            if (write(fileFor(dimension), copy)) journal.done(dimension)
            else synchronized(this) {
                changed.add(dimension)
                if (!added) journal.giveBack(dimension, checkNotNull(new))
            }
        }
    }

    /**
     * Writes every dimension that has changed, [by] a thread that is not the client's. What cannot be
     * written now is still to be.
     */
    fun save(by: Executor = io) {
        if (synchronized(this) { changed.isEmpty() }) return
        try {
            by.execute { takeAll().forEach { it() } }
        } catch (_: RejectedExecutionException) {
            // The session has ended: still to be written, if by another thread.
        }
    }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, prefix, named(dimension))

    override fun filesOf(dimension: String): List<Pair<Path, Path>> =
        (SafeFiles.recordFile(folder, prefix, dimension) to fileFor(dimension)).let { (main, own) -> listOf(RecordJournal.beside(main) to RecordJournal.beside(own), main to own) }

    private fun read(path: Path): Long2IntOpenHashMap {
        val values = Long2IntOpenHashMap()
        SafeFiles.readRecord(path, magic, what) { input -> repeat(input.readInt()) { values.put(input.readLong(), input.readInt()) } }
        return values
    }

    private fun write(path: Path, values: Long2IntOpenHashMap) = SafeFiles.writeRecord(path, magic) { output ->
        output.writeInt(values.values.intStream().filter(::isSaved).count().toInt())
        val entries = values.long2IntEntrySet().fastIterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (!isSaved(entry.intValue)) continue
            output.writeLong(entry.longKey)
            output.writeInt(entry.intValue)
        }
    }
}
