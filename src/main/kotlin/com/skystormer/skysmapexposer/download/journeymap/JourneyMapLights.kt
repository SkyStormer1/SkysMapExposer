package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture.REGION
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.terrain.NaturalLook.Glow
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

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

    /** Where [dimension]'s are kept, under [server]'s folder. */
    fun folder(server: Path, dimension: String): Path = server.resolve("journeymap-lights").resolve(SafeFiles.name(dimension))

    /**
     * Region ([rx], [rz])'s [chunks] were written with block [light], or in another look when null: true
     * for one whose picture changed, false for one written as it already was. [redraw] is told each region
     * whose night is to be drawn again. Any thread.
     */
    fun note(folder: Path, rx: Int, rz: Int, chunks: Map<Int, Boolean>, light: ByteArray?, redraw: (Int, Int) -> Unit) {
        if (chunks.isEmpty()) return
        writer.execute {
            try {
                for ((x, z) in put(folder, rx, rz, chunks, light)) redraw(x, z)
            } catch (e: Exception) {
                Log.warn("Could not keep the lights of region {}, {}: {}", rx, rz, e.toString())
            }
        }
    }

    /** What [note] does; the regions to draw again: this one, and any whose chunks its lamps newly reach or no longer do. */
    internal fun put(folder: Path, rx: Int, rz: Int, chunks: Map<Int, Boolean>, light: ByteArray?): Set<Pair<Int, Int>> {
        val had = read(folder, rx, rz)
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
            near.getOrPut(rx + (x shr 5) to rz + (z shr 5)) { HashSet() } += (z and 31) * 32 + (x and 31)
        }
        for ((at, reached) in near) {
            val here = at == rx to rz
            val other = (if (here) region else read(folder, at.first, at.second)) ?: continue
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
            DataInputStream(GZIPInputStream(Files.newInputStream(file)).buffered()).use { input ->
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
    /** How many chunks away a lamp still shows ([Glow.REACH]). */
    private const val NEAR = (Glow.REACH + 15) / 16
}
