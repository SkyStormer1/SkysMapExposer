package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.levelKey
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.storage.RegionFile
import net.minecraft.world.level.chunk.storage.RegionStorageInfo
import java.io.DataInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * The server's chunks of a dimension with a ceiling, kept on disk. A map has a layer there for every 16 blocks of height,
 * and only the one you look at is drawn. The server sends each chunk once, so for the other layers it is read back from
 * here ([MapLand]). Nothing else would do: asking the server again means the same land over and over, and not everyone
 * has Bobby.
 *
 * The files are the game's own region files, with the same tag in them that Bobby gets ([SavedChunk]). How new each copy
 * is stands in the records ([ServerRecords.layerLand]). Over [limit] bytes the land furthest from you is deleted, and
 * stays on the layers it was drawn on. Back there, it is asked for again, for the layers it was not. Not for the client thread, except where it says so.
 */
internal class LayerLand(
    dimension: String,
    /** Which map it is for ([ServerRecords.mapKey]): a server can have several worlds with the same dimensions. */
    val map: String,
    private val records: ServerRecords,
    private val chunks: SavedChunk,
    private val limit: Long = LIMIT,
) {
    private val level = levelKey(dimension)
    private val name = "$dimension $map"
    private val folder = records.folder.resolve(FOLDER).resolve(SafeFiles.name(name))
    private val puts = AtomicInteger()

    @Volatile private var closed = false

    /**
     * The second the copy of a chunk is from, or 0 if there is none. A deleted one still counts, or it would be sent again each
     * time you join; but not where you are ([near]), or the layers it was never drawn on would stay black there for good.
     */
    fun time(x: Int, z: Int, near: Pair<Int, Int>? = null): Long {
        val noted = records.layerLand.lastSeen(name, x, z)
        val gone = if (noted < 0) near != null && isNear(x shr 5, z shr 5, near) else !has(x, z)
        return if (gone) 0L else abs(noted.toLong())
    }

    /** Whether region ([regionX], [regionZ]) is one of those around chunk [near], which are never deleted: else land would come and go for ever. */
    private fun isNear(regionX: Int, regionZ: Int, near: Pair<Int, Int>): Boolean = regionsBetween(regionX, regionZ, near) <= NEAR_REGIONS

    private fun regionsBetween(regionX: Int, regionZ: Int, near: Pair<Int, Int>): Int = maxOf(abs(regionX - (near.first shr 5)), abs(regionZ - (near.second shr 5)))

    /** The minute the copy of a chunk came, or 0. */
    fun cameAt(x: Int, z: Int): Int = records.layerLandAt.lastSeen(name, x, z)

    /** Every chunk there is a copy of. Any thread. */
    fun forEach(what: (x: Int, z: Int, time: Long) -> Unit) = records.layerLand.forEach(name) { x, z, time -> if (time > 0) what(x, z, time.toLong()) }

    private fun has(x: Int, z: Int): Boolean = synchronized(OPEN) { !closed && open(x shr 5, z shr 5, make = false)?.hasChunk(ChunkPos(x, z)) == true }

    /** Keeps a chunk from second [time]. [near] is where you are, as (x, z) of a chunk. */
    fun put(x: Int, z: Int, time: Long, sections: Array<Section>, near: Pair<Int, Int>) {
        val pos = ChunkPos(x, z)
        val tag = chunks.write(pos, sections) { root ->
            SavedChunk.noteServer(root, time, overSeen = false)
            // The game has no way to save these, and would name a wrong biome.
            if (sections.any { it.unknownBiomes != 0L }) root.putLongArray(UNKNOWN, LongArray(sections.size) { sections[it].unknownBiomes })
        }
        synchronized(OPEN) {
            if (closed) return
            checkNotNull(open(x shr 5, z shr 5, make = true)).getChunkDataOutputStream(pos).use { NbtIo.write(tag, it) }
        }
        // One that came again counts from the next minute, or a layer drawn in this same minute would seem to have it.
        val now = Clock.nowMinutes() + if (records.layerLand.lastSeen(name, x, z) != 0) 1 else 0
        records.layerLandAt.note(name, x, z, now)
        records.layerLand.note(name, x, z, time.toInt().coerceAtLeast(1))
        if (puts.incrementAndGet() % LOOK_EVERY == 0) makeRoom(near)
    }

    /** The chunk, every section from the bottom up. Null if there is none, or none this version of the game can read: it is then forgotten, so the server is asked for it again. */
    fun read(x: Int, z: Int): Array<Section>? {
        val stream: DataInputStream = synchronized(OPEN) {
            if (closed) null else open(x shr 5, z shr 5, make = false)?.getChunkDataInputStream(ChunkPos(x, z))
        } ?: return null
        val tag: CompoundTag? = try {
            stream.use { NbtIo.read(it) }
        } catch (_: IOException) {
            null
        }
        val sections = tag?.let(chunks::read)
        if (sections == null) {
            records.layerLand.forget(name, x, z)
            return null
        }
        val unknown = tag.getLongArray(UNKNOWN).orElse(null)?.takeIf { it.size == sections.size } ?: return sections
        return Array(sections.size) { i -> sections[i].let { Section(it.y, it.blocks, it.blockLight, it.skyLight, unknown[i]) } }
    }

    /** Deletes the land furthest from [near] while there is more than fits. */
    private fun makeRoom(near: Pair<Int, Int>) = synchronized(OPEN) {
        if (closed) return@synchronized
        val files = Files.list(folder).use { all -> all.toList() }.mapNotNull { file -> regionOf(file)?.let { Triple(it, file, Files.size(file)) } }
        var used = files.sumOf { it.third }
        if (used <= limit) return@synchronized
        for ((region, file, size) in files.sortedByDescending { (at) -> regionsBetween(at.first, at.second, near) }) {
            if (used <= limit / 10 * 9 || isNear(region.first, region.second, near)) break
            OPEN.remove(file)?.close()
            Files.deleteIfExists(file)
            used -= size
            for (i in 0 until 1024) {
                val (x, z) = InRegion.x(region.first, i) to InRegion.z(region.second, i)
                val time = records.layerLand.lastSeen(name, x, z)
                if (time > 0) records.layerLand.note(name, x, z, -time)
            }
        }
        Log.info("The land kept for the layers of {} was more than {} MB, so the furthest was deleted", level.identifier(), limit shr 20)
    }

    private fun regionOf(file: Path): Pair<Int, Int>? = NAME.matchEntire(file.fileName.toString())?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

    /** Only under the lock of [OPEN]. Null if there is no such file, unless one is to be [make]. */
    private fun open(regionX: Int, regionZ: Int, make: Boolean): RegionFile? {
        val file = folder.resolve("r.$regionX.$regionZ.mca")
        OPEN[file]?.let { return it }
        if (!make && Files.notExists(file)) return null
        Files.createDirectories(folder)
        if (OPEN.size >= MOST_OPEN) OPEN.entries.first().let {
            OPEN.remove(it.key)
            it.value.close()
        }
        return RegionFile(RegionStorageInfo("skysmapexposer", level, "layers"), file, folder, false).also { OPEN[file] = it }
    }

    /** Nothing is read or kept any more. Any thread, and quick; [closeFiles] does the rest. */
    fun close() {
        closed = true
    }

    /** After [close]. It can take a moment, as the files are written out. */
    fun closeFiles() = synchronized(OPEN) {
        for (file in OPEN.keys.filter { it.parent == folder }) Log.guarded("Could not close a file of kept land") { OPEN.remove(file)?.close() }
    }

    companion object {
        /** The most it takes for each dimension. A chunk of the Nether is about 6 KB, so this is some 40,000: about 100 chunks to each side of you. */
        const val LIMIT = 256L shl 20

        /** How many regions to each side of yours are kept whatever they take: about 150 MB of the Nether. */
        private const val NEAR_REGIONS = 2
        private const val FOLDER = "layer-land"
        private const val UNKNOWN = "skysmapexposer_unknown_biomes"
        private const val LOOK_EVERY = 256
        private const val MOST_OPEN = 64
        private val NAME = Regex("r\\.(-?\\d+)\\.(-?\\d+)\\.mca")

        /** The open files of every dimension, the one used longest ago first. Shared, so one file is never open twice while you go back and forth. */
        private val OPEN = LinkedHashMap<Path, RegionFile>(MOST_OPEN, 0.75f, true)
    }
}
