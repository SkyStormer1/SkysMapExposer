package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.packXZ
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * What BlueMap's flat tiles looked like when the 3D ground Voxy has under them was last known to be up to
 * date, as one hash for each square of [CELL] blocks. Live sync's check ([VoxyLiveSync]) compares the
 * flat tiles with this and downloads 3D tiles only where they differ: BlueMap's own web server sends a
 * tile whole each time, never "unchanged", and there are hundreds of 3D tiles under each flat one.
 *
 * A square's hash is always from before its 3D tiles were downloaded, so a change in between is looked
 * at once too often, never missed. A change that cannot be seen from above is not found this way; those
 * come with BlueMap's live updates. [UNKNOWN] squares count as changed.
 */
class FlatRecord(private val folder: Path, private val io: Executor) {

    private val byDimension = HashMap<String, Long2ObjectOpenHashMap<IntArray>>()
    private val changed = HashSet<String>()

    /** When live sync last checked each dimension, this session. */
    val checkedAt = ConcurrentHashMap<String, Long>()

    /** Whether flat tile ([tileX], [tileZ]), of [size] blocks a side, is on record. */
    @Synchronized
    fun has(dimension: String, tileX: Int, tileZ: Int, size: Int): Boolean = stored(dimension, tileX, tileZ, cells(size)) != null

    /** Puts a flat tile on record; the squares [had] says Voxy already has 3D ground in stay [UNKNOWN], as that may be older. */
    @Synchronized
    fun start(dimension: String, tileX: Int, tileZ: Int, hashes: IntArray, had: (Int) -> Boolean) {
        if (stored(dimension, tileX, tileZ, hashes.size) != null) return
        tilesIn(dimension).put(packXZ(tileX, tileZ), IntArray(hashes.size) { if (had(it)) UNKNOWN else hashes[it] })
        changed.add(dimension)
    }

    /** The squares of a flat tile that are not as recorded, given its [hashes] now. */
    @Synchronized
    fun differing(dimension: String, tileX: Int, tileZ: Int, hashes: IntArray): List<Int> {
        val old = stored(dimension, tileX, tileZ, hashes.size) ?: return hashes.indices.toList()
        return hashes.indices.filter { old[it] != hashes[it] }
    }

    /** Square [cell] of [cells] in a flat tile is up to date with a flat tile whose hash there is [hash]. */
    @Synchronized
    fun set(dimension: String, tileX: Int, tileZ: Int, cells: Int, cell: Int, hash: Int) {
        val tile = stored(dimension, tileX, tileZ, cells) ?: IntArray(cells).also { tilesIn(dimension).put(packXZ(tileX, tileZ), it) }
        if (tile[cell] == hash) return
        tile[cell] = hash
        changed.add(dimension)
    }

    @Synchronized
    fun save() {
        for (dimension in changed) {
            val copy = tilesIn(dimension).long2ObjectEntrySet().map { it.longKey to it.value.clone() }
            val path = fileFor(dimension)
            try {
                io.execute { write(path, copy) }
            } catch (_: RejectedExecutionException) {
                break
            }
        }
        changed.clear()
    }

    /** The tile's hashes, or null when it is not on record or was recorded for another tile size. */
    private fun stored(dimension: String, tileX: Int, tileZ: Int, cells: Int): IntArray? =
        tilesIn(dimension).get(packXZ(tileX, tileZ))?.takeIf { it.size == cells }

    private fun tilesIn(dimension: String) = byDimension.getOrPut(dimension) { read(fileFor(dimension)) }

    private fun fileFor(dimension: String): Path = SafeFiles.recordFile(folder, "voxy-flat", dimension)

    private fun read(path: Path): Long2ObjectOpenHashMap<IntArray> {
        val tiles = Long2ObjectOpenHashMap<IntArray>()
        SafeFiles.readRecord(path, MAGIC, "Voxy flat tile") { input ->
            repeat(input.readInt()) {
                val key = input.readLong()
                val cells = input.readInt()
                check(cells in 1..MAX_CELLS) { "bad size $cells" }
                tiles.put(key, IntArray(cells) { input.readInt() })
            }
        }
        return tiles
    }

    private fun write(path: Path, tiles: List<Pair<Long, IntArray>>) = SafeFiles.writeRecord(path, MAGIC) { output ->
        output.writeInt(tiles.size)
        for ((key, hashes) in tiles) {
            output.writeLong(key)
            output.writeInt(hashes.size)
            hashes.forEach(output::writeInt)
        }
    }

    companion object {
        /** Blocks along a square's side: about a 3D tile. */
        const val CELL = 32
        const val UNKNOWN = 0
        private const val MAGIC = 0x56464C31 // "VFL1"
        private const val MAX_CELLS = 1 shl 16

        private fun side(size: Int): Int = (size + CELL - 1) / CELL

        /** How many squares a flat tile of [size] blocks has; those at its far edges may be cut short. */
        fun cells(size: Int): Int = side(size) * side(size)

        /** The world blocks (x, then z) square [cell] of flat tile ([tileX], [tileZ]) covers. */
        fun blocks(tileX: Int, tileZ: Int, size: Int, cell: Int): Pair<IntRange, IntRange> {
            val x = cell % side(size) * CELL
            val z = cell / side(size) * CELL
            return (tileX * size + x until tileX * size + minOf(x + CELL, size)) to
                (tileZ * size + z until tileZ * size + minOf(z + CELL, size))
        }

        /** Each square's hash of [tile]'s colours, heights and light; never [UNKNOWN]. */
        fun hashes(tile: BlueMapPicture.Tile): IntArray {
            val side = side(tile.size)
            val hashes = IntArray(side * side) { 0x811C9DC5.toInt() }
            for (z in 0 until tile.size) for (x in 0 until tile.size) {
                val i = z * tile.size + x
                val cell = z / CELL * side + x / CELL
                var hash = hashes[cell]
                hash = (hash xor tile.colour[i]) * 0x01000193
                hash = (hash xor tile.height[i].toInt()) * 0x01000193
                hashes[cell] = (hash xor tile.light[i].toInt()) * 0x01000193
            }
            for (i in hashes.indices) if (hashes[i] == UNKNOWN) hashes[i] = 1
            return hashes
        }

        /** The 3D tiles over the blocks [x], [z]. */
        fun hiresOver(x: IntRange, z: IntRange, layout: BlueMap.HiresLayout): List<Pair<Int, Int>> = buildList {
            for (tx in layout.tileX(x.first)..layout.tileX(x.last)) for (tz in layout.tileZ(z.first)..layout.tileZ(z.last)) add(tx to tz)
        }

        /**
         * Whether live sync should check all its ground again, [sinceMs] after it last finished (or
         * started). After [missed] live updates, though not more often than [MISSED_WAIT_MS]. Else once,
         * for what changed while you were away, and then again and again only while BlueMap is not
         * [listening], as it otherwise says itself what changed, and once live sync has [caughtUp].
         */
        fun checkDue(sinceMs: Long, missed: Boolean, caughtUp: Boolean, checkedOnce: Boolean, listening: Boolean): Boolean =
            (missed && sinceMs >= MISSED_WAIT_MS) || (sinceMs >= CHECK_WAIT_MS && (!checkedOnce || (caughtUp && !listening)))

        /**
         * When live sync starting at [now] counts its last check from: [checkedAt] this session, else so
         * that the first is due in [FIRST_WAIT_MS], when BlueMap's live updates are normally connected.
         */
        fun countFrom(now: Long, checkedAt: Long?): Long = maxOf(checkedAt ?: 0L, now - CHECK_WAIT_MS + FIRST_WAIT_MS)

        const val MISSED_WAIT_MS = 5 * 60_000L
        const val FIRST_WAIT_MS = 10_000L
        const val CHECK_WAIT_MS = 15 * 60_000L
    }
}
