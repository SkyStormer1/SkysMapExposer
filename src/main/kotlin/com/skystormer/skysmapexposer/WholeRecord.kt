package com.skystormer.skysmapexposer

import java.io.DataOutputStream
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * A record for one server that is always saved as a whole, a file for each dimension: `<prefix>-<dimension>.bin` in [folder],
 * begun with [magic]. [named] is as in a [ChunkRecord], which saves what is new in between as well. Every use is under this object's own lock.
 */
abstract class WholeRecord(
    private val folder: Path, private val io: Executor, private val prefix: String, private val magic: Int,
    private val named: (dimension: String) -> String = { it },
) : WorldRecord {

    /** Dimensions that are not in their file as they are now. */
    protected val changed = HashSet<String>()

    /** What writes down [dimension] as it is now: called later, on another thread, so it has a copy. */
    protected abstract fun writerOf(dimension: String): (DataOutputStream) -> Unit

    /** Writes every dimension that has changed, off this thread. What cannot be written now is still to be. */
    @Synchronized
    fun save() {
        for (dimension in changed.toList()) {
            val writer = writerOf(dimension)
            val path = fileFor(dimension)
            changed.remove(dimension)
            try {
                io.execute { if (!SafeFiles.writeRecord(path, magic, writer)) synchronized(this) { changed.add(dimension) } } // a full drive: still to be written
            } catch (_: RejectedExecutionException) {
                changed.add(dimension)
                return // the session has ended: still to be written, if by another thread
            }
        }
    }

    protected fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, prefix, named(dimension))

    override fun filesOf(dimension: String): List<Pair<Path, Path>> = listOf(SafeFiles.recordFile(folder, prefix, dimension) to fileFor(dimension))
}
