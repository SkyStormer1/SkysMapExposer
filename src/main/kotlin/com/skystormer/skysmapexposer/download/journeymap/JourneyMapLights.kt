package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture.REGION
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook.Glow
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.Executors

/**
 * The block light of chunks downloaded in the Natural look, a file per region, for drawing their lamps
 * on the night map ([JourneyMapOtherMaps]): JourneyMap's day picture keeps none.
 */
internal object JourneyMapLights {

    /** [stamps]: per chunk (`z * 32 + x`) what [stamp] tells, or, once dropped, [DROPPED] and the last one it had, so that no two in a row are the same. */
    class Region(internal val stamps: ByteArray = ByteArray(CHUNKS), val light: ByteArray = ByteArray(REGION * REGION)) {

        /** 0 for a chunk not in the Natural look, else 1 to 15, another each time its night is to be drawn again. */
        fun stamp(chunk: Int): Int = stamps[chunk].toInt().let { if (it >= DROPPED) 0 else it }

        internal fun restamp(chunk: Int) { stamps[chunk] = ((stamps[chunk].toInt() and 15) % 15 + 1).toByte() }

        internal fun drop(chunk: Int) { stamps[chunk] = (DROPPED or stamp(chunk)).toByte() }
    }

    private val writer by lazy { Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer JourneyMap lights")) }

    /** Where those of [dimension] on the map with its day pictures in [day] are kept, under [server]'s folder. */
    fun folder(server: Path, dimension: String, day: Path): Path = JourneyMapNotes.folder(server.resolve("journeymap-lights"), dimension, day)

    /**
     * Region ([rx], [rz])'s [chunks] were written with block [light], or in another look when null: true
     * for one whose picture changed, false for one written as it already was. [redraw] is told each region
     * whose night is to be drawn again. What was there is kept in [backups] first, for an undo ([restore]),
     * unless that is null. Any thread.
     */
    fun note(folder: Path, rx: Int, rz: Int, chunks: Map<Int, Boolean>, light: ByteArray?, backups: Path?, redraw: (Int, Int) -> Unit) {
        if (chunks.isEmpty()) return
        writer.execute {
            try {
                // The land is written already: its lamps must match it, kept or not.
                if (backups != null) runCatching { keep(folder, backups, rx, rz, chunks.keys) }
                    .onFailure { Log.warn("Could not keep the lights of region {}, {} for an undo: {}", rx, rz, it.toString()) }
                for ((x, z) in put(folder, rx, rz, chunks, light)) redraw(x, z)
            } catch (e: Exception) {
                Log.warn("Could not keep the lights of region {}, {}: {}", rx, rz, e.toString())
            }
        }
    }

    /** The lamps of [chunks] (`z * 32 + x`) of region ([rx], [rz]) of [dimension], on the map with its day pictures in [day], go, with the land they stood on; kept in [backups] as by [note]. Any thread. */
    fun drop(server: Path, dimension: String, day: Path, rx: Int, rz: Int, chunks: BitSet, backups: Path?) =
        note(folder(server, dimension, day), rx, rz, chunks.stream().toArray().associateWith { true }, null, backups) { x, z -> JourneyMapOtherMaps.changed(dimension, x, z) }

    /**
     * After the copies of [regions] of [dimension], on the map with its day pictures in [day], in [from] were put back, those of before being in
     * [before]: the lamps as they were too ([putBack]). [empty] tells which of a region's chunks the
     * day map has nothing of now. Waits until it is done; not on the client thread.
     */
    fun restore(server: Path, dimension: String, day: Path, from: Path, before: Path, regions: Collection<Pair<Int, Int>>, empty: (Int, Int) -> BitSet) {
        writer.submit {
            for ((rx, rz) in regions) try {
                for ((x, z) in putBack(folder(server, dimension, day), from, before, rx, rz) { empty(rx, rz) }) JourneyMapOtherMaps.changed(dimension, x, z)
            } catch (e: Exception) {
                Log.warn("Could not put back the lights of region {}, {}: {}", rx, rz, e.toString())
            }
        }.get()
    }

    /**
     * Keeps [chunks] of region ([rx], [rz]) as they are now in [backups], but for those a job kept
     * there already: what was there first is what an undo brings back. A file as the region's own, in
     * which a chunk that had no lamps to keep is a dropped one, and one not kept has no stamp at all.
     */
    internal fun keep(folder: Path, backups: Path, rx: Int, rz: Int, chunks: Set<Int>) {
        val kept = toChange(backups.resolve(KEPT), rx, rz) ?: Region()
        val new = chunks.filter { kept.stamps[it].toInt() == 0 }
        if (new.isEmpty()) return
        val now = read(folder, rx, rz)
        for (chunk in new) {
            if (now == null || now.stamp(chunk) == 0) {
                kept.drop(chunk)
                continue
            }
            kept.stamps[chunk] = now.stamps[chunk]
            for (row in rows(chunk)) now.light.copyInto(kept.light, row, row, row + 16)
        }
        write(backups.resolve(KEPT), rx, rz, kept)
    }

    /**
     * Region ([rx], [rz])'s chunks kept in [from] ([keep]) as they were then, and none where the day map
     * has nothing now ([empty]), whatever a later job put there; what they replace is kept in [before],
     * for a redo. The regions to draw again, as [put].
     */
    internal fun putBack(folder: Path, from: Path, before: Path, rx: Int, rz: Int, empty: () -> BitSet): Set<Pair<Int, Int>> {
        val kept = read(from.resolve(KEPT), rx, rz)
        val now = read(folder, rx, rz)
        if (kept == null && now == null) return emptySet()
        val nothing = empty()
        val lit = (0 until CHUNKS).filter { kept != null && kept.stamp(it) != 0 && !nothing[it] }
        val dark = (0 until CHUNKS).filter { now != null && now.stamp(it) != 0 && (nothing[it] || kept != null && kept.stamps[it] >= DROPPED) }
        keep(folder, before, rx, rz, (lit + dark).toSet())
        val gone = put(folder, rx, rz, dark.associateWith { true }, null)
        return if (kept == null || lit.isEmpty()) gone else gone + put(folder, rx, rz, lit.associateWith { true }, kept.light)
    }

    /** What [note] does; the regions to draw again: this one, and any whose chunks its lamps newly reach or no longer do. */
    internal fun put(folder: Path, rx: Int, rz: Int, chunks: Map<Int, Boolean>, light: ByteArray?): Set<Pair<Int, Int>> {
        val had = toChange(folder, rx, rz)
        if (had == null && light == null) return emptySet()
        val region = had ?: Region()
        val redrawn = LinkedHashSet<Pair<Int, Int>>()
        val relit = ArrayList<Int>()
        // Drawn again already for their own sake; one left as it was may still have a new lamp beside it.
        val done = HashSet<Int>()
        for ((chunk, changed) in chunks) {
            val sameLight = rows(chunk).all { row -> (row until row + 16).all { region.light[it] == (light?.get(it) ?: 0) } }
            if (!sameLight) {
                relit += chunk
                for (row in rows(chunk)) if (light == null) region.light.fill(0, row, row + 16) else light.copyInto(region.light, row, row, row + 16)
            }
            if (light == null) {
                if (region.stamp(chunk) == 0) continue
                region.drop(chunk)
            } else {
                if (!changed && sameLight && region.stamp(chunk) != 0) continue
                region.restamp(chunk)
            }
            done += chunk
            redrawn += rx to rz
        }
        if (redrawn.isEmpty() && relit.isEmpty()) return emptySet()
        // Chunks already there that the changed lamps shine into, in this region and the ones beside it.
        val near = HashMap<Pair<Int, Int>, MutableSet<Int>>()
        for (chunk in relit) for (dz in -NEAR..NEAR) for (dx in -NEAR..NEAR) {
            val x = (chunk and 31) + dx
            val z = (chunk shr 5) + dz
            near.getOrPut(rx + (x shr 5) to rz + (z shr 5)) { HashSet() } += InRegion.index(x, z)
        }
        for ((at, reached) in near) {
            val here = at == rx to rz
            val other = (if (here) region else toChange(folder, at.first, at.second)) ?: continue
            val again = reached.filter { other.stamp(it) != 0 && !(here && it in done) }
            if (again.isEmpty()) continue
            again.forEach(other::restamp)
            redrawn += at
            if (!here) write(folder, at.first, at.second, other)
        }
        write(folder, rx, rz, region)
        return redrawn
    }

    /** Where each of a chunk's 16 rows starts in its region's [Region.light]. */
    private fun rows(chunk: Int) = List(16) { z -> ((chunk shr 5) * 16 + z) * REGION + (chunk and 31) * 16 }

    private fun write(folder: Path, rx: Int, rz: Int, region: Region) = SafeFiles.writeGzip(file(folder, rx, rz)) {
        it.writeByte(VERSION)
        it.write(region.stamps)
        it.write(region.light)
    }

    /** Region ([rx], [rz])'s, or null if it has none or its file is damaged. */
    fun read(folder: Path, rx: Int, rz: Int): Region? {
        val file = file(folder, rx, rz)
        if (!Files.isRegularFile(file)) return null
        return try {
            SafeFiles.gzipIn(file).use { input ->
                check(input.readByte().toInt() == VERSION) { "unknown version" }
                Region().also {
                    input.readFully(it.stamps)
                    input.readFully(it.light)
                    for (i in it.stamps.indices) it.stamps[i] = it.stamps[i].toInt().coerceIn(0, DROPPED + 15).toByte()
                    for (i in it.light.indices) it.light[i] = it.light[i].toInt().coerceIn(0, 15).toByte()
                }
            }
        } catch (e: Exception) {
            Log.warn("Could not read {}: {}", file.fileName, e.toString())
            null
        }
    }

    /** As [read], for one to be written over: a file that can't be read is not an empty one, so it is kept aside first ([SafeFiles.keepAside]), and nothing is written if that fails. */
    private fun toChange(folder: Path, rx: Int, rz: Int): Region? = read(folder, rx, rz) ?: null.also {
        val file = file(folder, rx, rz)
        if (Files.isRegularFile(file)) Log.warn("Kept what could not be read in {}", SafeFiles.keepAside(file).fileName)
    }

    /** The lamplight over region ([rx], [rz]), with its neighbours' lamps near the edge. */
    fun glow(folder: Path, rx: Int, rz: Int, here: Region): Glow {
        val wide = ByteArray(Glow.SIZE * Glow.SIZE)
        for (dz in -1..1) for (dx in -1..1) {
            val region = (if (dx == 0 && dz == 0) here else read(folder, rx + dx, rz + dz)) ?: continue
            val left = Glow.REACH + dx * REGION
            val top = Glow.REACH + dz * REGION
            val x0 = maxOf(0, -left)
            val x1 = minOf(REGION, Glow.SIZE - left)
            for (z in maxOf(0, -top) until minOf(REGION, Glow.SIZE - top)) {
                region.light.copyInto(wide, (top + z) * Glow.SIZE + left + x0, z * REGION + x0, z * REGION + x1)
            }
        }
        return Glow(wide)
    }

    private fun file(folder: Path, rx: Int, rz: Int): Path = folder.resolve("$rx,$rz.lights")

    private const val CHUNKS = 32 * 32
    private const val VERSION = 1
    private const val DROPPED = 16
    /** The folder beside a job's copies with the lamps it wrote over or took away. */
    private const val KEPT = "journeymap-lights"
    /** How many chunks away a lamp still shows ([Glow.REACH]). */
    private const val NEAR = (Glow.REACH + 15) / 16
}
