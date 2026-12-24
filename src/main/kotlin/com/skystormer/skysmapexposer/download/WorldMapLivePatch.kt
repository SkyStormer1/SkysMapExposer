package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.serverdata.MapLand
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.serverdata.SurfaceColumns
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy
import net.minecraft.client.multiplayer.ClientLevel
import java.nio.file.Path
import java.util.BitSet

/**
 * Pure decision rules for live worldmap syncing (Xaero's World Map & JourneyMap) from BlueMap.
 * Kept free of map-mod classes so it can be unit-tested directly without loading optional mods.
 */
object WorldMapSyncPolicy {

    enum class ChunkAction {
        SKIP,
        FILL_EMPTY,
        REPLACE,

        /** The server's land: only if BlueMap has drawn it anew since ([com.skystormer.skysmapexposer.serverdata.Rules.blueMapIsNewer]). */
        REPLACE_IF_NEWER,
    }

    enum class WriteMode {
        FILL_EMPTY,
        REPLACE,
    }

    /**
     * What live sync may do with a chunk. It writes over only what is BlueMap's already
     * ([syncedPacked] from live sync, [isBlueMaps] from a download too), what you last saw before
     * your "Cover map before" date ([coverBeforeMs]), and everything if you [preferBlueMap].
     * Anything else your map has is yours or a friend's, so only empty ground is filled; that goes
     * for ground with no date ([visitSeenMs] 0) too, since the mod cannot tell whose it is.
     */
    fun planChunk(
        isLoadedNow: Boolean,
        syncedPacked: Int,
        isExternal: Boolean,
        isBlueMaps: Boolean,
        visitSeenMs: Long,
        coverBeforeMs: Long,
        preferBlueMap: Boolean,
        isLiveSse: Boolean,
        checkContentHash: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        isServers: Boolean = false,
    ): ChunkAction = when {
        isLoadedNow -> ChunkAction.SKIP
        // The server's own land is better than anything BlueMap has, unless BlueMap's is newer. Where you were, the server's copy is over yours.
        isServers ->
            if ((isLiveSse || checkContentHash) && (visitSeenMs == 0L || visitSeenMs < coverBeforeMs || preferBlueMap)) ChunkAction.REPLACE_IF_NEWER
            else ChunkAction.SKIP
        syncedPacked > 0 -> if (isLiveSse || checkContentHash) ChunkAction.REPLACE else ChunkAction.SKIP
        visitSeenMs in 1 until coverBeforeMs -> ChunkAction.REPLACE
        visitSeenMs > 0L && nowMs - visitSeenMs <= VoxySyncPolicy.SELF_VOXEL_GRACE_MS -> ChunkAction.SKIP
        isBlueMaps || preferBlueMap -> ChunkAction.REPLACE
        // Known to be mapped already: looked at again only when BlueMap says it changed.
        isExternal && !isLiveSse -> ChunkAction.SKIP
        else -> ChunkAction.FILL_EMPTY
    }

    /** How to write a chunk once its tiles are here; null when it is as last written. */
    fun resolveWrite(action: ChunkAction, syncedPacked: Int, tileHash24: Int): WriteMode? = when (action) {
        ChunkAction.SKIP -> null
        ChunkAction.FILL_EMPTY -> WriteMode.FILL_EMPTY
        ChunkAction.REPLACE_IF_NEWER -> WriteMode.REPLACE
        ChunkAction.REPLACE ->
            if (syncedPacked > 0 && VoxySyncIndex.hashOf(syncedPacked) == tileHash24) null else WriteMode.REPLACE
    }
}

/**
 * One region's worth of new land for the live writer of the map in use (`XaeroLiveSync` or `JourneyMapLiveSync`),
 * wherever it comes from. Chunk bits use index `chunkInRegionZ * 32 + chunkInRegionX` (`0..1023`).
 */
abstract class LivePatch(
    val dimension: String,
    val regionX: Int,
    val regionZ: Int,
    /** Chunks to write only where your map has nothing. */
    val fillEmpty: BitSet,
    /** Chunks to write whatever your map has there. */
    val replace: BitSet,
) {
    /** The layer it goes on, in a dimension with a ceiling. Null for the surface of any other. */
    open val drawn: MapLayers.Drawn? get() = null

    /** The number of that layer ([MapLayers]). */
    val layer: Int get() = drawn?.layer ?: MapLayers.SURFACE

    /** The records of the server it is for. */
    abstract val records: ServerRecords?

    /** Whether you are still on the server it was made for. If not, it is thrown away. */
    abstract val isCurrent: Boolean

    /** Whether you still want it on your map. */
    abstract val switchedOn: Boolean

    /** How many of the 256 blocks of the chunk this has. */
    abstract fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int

    /** Its colour at a pixel of JourneyMap's picture, where [painted] has none. */
    abstract fun flatColour(px: Int, pz: Int): Int

    /** The region as JourneyMap paints it, once painted; pixels it left out are see-through. */
    @Volatile var painted: IntArray? = null

    /** The folder with the region files of the map it is being written into, once that is known. */
    @Volatile var map: Path? = null

    /** Whether the chunk must not be written after all. Asked right before writing, on the client thread. */
    abstract fun leaveAlone(level: ClientLevel?, chunkX: Int, chunkZ: Int): Boolean

    /** [chunks] (x, z) are on your map now, and those of [newBiomes] have a biome your map did not have. Client thread. */
    abstract fun wrote(chunks: Collection<Pair<Int, Int>>, newBiomes: Collection<Pair<Int, Int>>)

    /** The region is saved. [synced] is on your map now, and [external] was left alone because your map had land there. */
    abstract fun recordOutcome(synced: BitSet, external: BitSet)

    /** It could not be written now. It goes back in line, unless it [failed] too often. */
    abstract fun putBack(failed: Boolean)

    /** The chunks it may write over land in. [withEmpty]: also those it only fills, as land from an old season counts as none. */
    fun touched(withEmpty: Boolean): BitSet = (replace.clone() as BitSet).apply { if (withEmpty) or(fillEmpty) }

    /** Leaves [chunks] as they are on your map. Client thread. */
    fun leaveOut(chunks: BitSet) {
        replace.andNot(chunks)
        fillEmpty.andNot(chunks)
    }

    /** Sorted Xaero 64-block tile chunk indices (`0..63`, `tileChunkX * 8 + tileChunkZ`) touched by this patch. */
    fun targetTileChunks(): IntArray {
        var mask = 0L
        var i = fillEmpty.nextSetBit(0)
        while (i >= 0) {
            val tc = ((i and 31) shr 2) * 8 + ((i shr 5) shr 2)
            mask = mask or (1L shl tc)
            i = fillEmpty.nextSetBit(i + 1)
        }
        var j = replace.nextSetBit(0)
        while (j >= 0) {
            val tc = ((j and 31) shr 2) * 8 + ((j shr 5) shr 2)
            mask = mask or (1L shl tc)
            j = replace.nextSetBit(j + 1)
        }
        val out = IntArray(java.lang.Long.bitCount(mask))
        var k = 0
        for (tc in 0 until 64) {
            if ((mask and (1L shl tc)) != 0L) out[k++] = tc
        }
        return out
    }

    companion object {
        const val CHUNKS_PER_REGION = 1024

        /** How often a patch that can't be written is tried, and how long it waits after each time. */
        const val MAX_TRIES = 5
        const val TRY_AGAIN_MS = 5_000L
    }
}

/** A [LivePatch] of real blocks, by chunk ([columns]): the server's land ([MapLand]), or chunks the game has ([EdgeFill]). */
abstract class LandPatch(
    dimension: String, regionX: Int, regionZ: Int, columns: (Int) -> SharedTerrain.SharedChunk?,
) : LivePatch(dimension, regionX, regionZ, BitSet(CHUNKS_PER_REGION), BitSet(CHUNKS_PER_REGION)) {

    /** Its chunks as they go onto the map. */
    val land = SharedTerrain.Region(regionX, regionZ).also { for (index in 0 until CHUNKS_PER_REGION) it.chunks[index] = columns(index) }

    /** Its picture for JourneyMap, where JourneyMap can't paint it itself. */
    @Volatile var picture: IntArray? = null

    /**
     * The blocks of a chunk of this region, or of one beside it, where there is a layer to draw ([drawn]): its columns are not
     * known until [look]. Null if there are none. Off the client thread.
     */
    open fun sectionsAt(chunkX: Int, chunkZ: Int): Array<Section>? = null

    /** Works out what [drawn] shows of the chunk with number [index], which has [sections]. */
    fun look(index: Int, sections: Array<Section>) {
        land.chunks[index] = SurfaceColumns.of(sections, drawn)
    }

    /** [look] for every chunk that may be written. Off the client thread. */
    fun lookAtAll() = touched(withEmpty = true).stream().forEach { index ->
        sectionsAt(regionX * 32 + (index and 31), regionZ * 32 + (index shr 5))?.let { look(index, it) }
    }

    /** What is beside the region and also on its way. */
    abstract fun beside(chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk?

    override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int = if (land.chunks[chunkInRegionZ * 32 + chunkInRegionX] != null) 256 else 0

    override fun flatColour(px: Int, pz: Int): Int = picture?.get(pz * SIDE + px) ?: 0

    private companion object {
        /** The pixels along one side of a region. */
        const val SIDE = 512
    }
}

/** Whose patch a map's live writer takes next: the ring's ([EdgeFill]), the server's and BlueMap's by turns, so none waits for the others. */
internal class PatchTurns {
    private var turn = 0

    /** Null if there is none. [blueMaps] takes BlueMap's next one. Client thread. */
    fun next(blueMaps: () -> LivePatch?): LivePatch? {
        turn = (turn + 1) % 3
        return (0 until 3).firstNotNullOfOrNull {
            when ((turn + it) % 3) {
                0 -> EdgeFill.nextPatch()
                1 -> MapLand.current?.nextPatch()
                else -> blueMaps()
            }
        }
    }
}

/** A [LivePatch] of BlueMap's picture, from live sync. */
class WorldMapLivePatch(
    val session: Session?,
    dimension: String,
    regionX: Int,
    regionZ: Int,
    val picture: BlueMapPicture.RegionPicture,
    fillEmpty: BitSet,
    replace: BitSet,
    val hashes: IntArray,
    /**
     * BlueMap's ground of the chunks and those beside them, by chunk ([keepGround]): what JourneyMap
     * shades their edges by. Empty for a map that does not ask for it ([com.skystormer.skysmapexposer.MapAdapter.liveSyncWantsGround]).
     */
    val ground: MutableMap<Pair<Int, Int>, BlueMapPicture.Tile> = HashMap(),
    /** The server's chunks BlueMap has something newer for, by index, with the record of the server's copy that is older. */
    val overServer: MutableMap<Int, Int> = HashMap(),
) : LivePatch(dimension, regionX, regionZ, fillEmpty, replace) {
    override val records: ServerRecords? get() = session?.records
    override val isCurrent: Boolean get() = session === Session.current
    override val switchedOn: Boolean get() = Config.worldMapLiveSync

    /** The queue it came from ([putBack]). */
    internal var queue: WorldMapPatchQueue? = null
    internal var tries = 0
    internal var notBefore = 0L

    override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int = picture.countInChunk(chunkInRegionX, chunkInRegionZ)

    override fun flatColour(px: Int, pz: Int): Int = picture.shaded(px, pz)

    /** Your own chunk is there now, or was a moment ago, or the server's land came in the meantime. */
    override fun leaveAlone(level: ClientLevel?, chunkX: Int, chunkZ: Int): Boolean {
        if (level != null && level.dimension().identifier().toString() != dimension) return false
        if (level?.chunkSource?.hasChunk(chunkX, chunkZ) == true) return true
        val served = records?.mapServed?.lastSeen(dimension, chunkX, chunkZ) ?: 0
        if (served != 0 && overServer[(chunkZ and 31) * 32 + (chunkX and 31)] != served) return true
        val seen = session?.visits?.lastSeenMillis(dimension, chunkX, chunkZ) ?: 0L
        return seen > 0L && System.currentTimeMillis() - seen <= VoxySyncPolicy.SELF_VOXEL_GRACE_MS
    }

    /** A guessed biome written here is noted, as a download's is, so the map says "(guessed)". */
    override fun wrote(chunks: Collection<Pair<Int, Int>>, newBiomes: Collection<Pair<Int, Int>>) {
        val session = session ?: return
        DownloadedGround.note(session, dimension, chunks, map)
        DownloadedGuesses.note(session.records, dimension, newBiomes)
    }

    override fun putBack(failed: Boolean) {
        val queue = queue ?: return
        if (failed) {
            if (++tries >= MAX_TRIES) return
            notBefore = System.currentTimeMillis() + TRY_AGAIN_MS * tries
        }
        queue.putBack(this)
    }

    /** Records which chunks were written from BlueMap vs kept as existing player-explored terrain. */
    override fun recordOutcome(synced: BitSet, external: BitSet) {
        val index = session?.worldMapSyncIndex ?: return
        val baseCx = regionX * 32
        val baseCz = regionZ * 32
        var i = synced.nextSetBit(0)
        while (i >= 0) {
            index.put(dimension, baseCx + (i and 31), baseCz + (i shr 5), hashes[i], 0, hires3d = false)
            i = synced.nextSetBit(i + 1)
        }
        var j = external.nextSetBit(0)
        while (j >= 0) {
            if (!synced.get(j)) index.markExternal(dimension, baseCx + (j and 31), baseCz + (j shr 5))
            j = external.nextSetBit(j + 1)
        }
    }

    /** Coalesces [other] (for the same region) into this patch without losing replace flags or pixels. */
    fun mergeFrom(other: WorldMapLivePatch) {
        if (other.picture.guess != null) picture.guess = other.picture.guess
        ground += other.ground
        for (i in 0 until CHUNKS_PER_REGION) {
            val isReplace = other.replace.get(i)
            val isFill = other.fillEmpty.get(i)
            if (!isReplace && !isFill) continue
            picture.copyChunkFrom(other.picture, i and 31, i shr 5)
            hashes[i] = other.hashes[i]
            other.overServer[i]?.let { overServer[i] = it } ?: overServer.remove(i)
            if (isReplace) {
                replace.set(i)
                fillEmpty.clear(i)
            } else if (!replace.get(i)) {
                fillEmpty.set(i)
            }
        }
    }

    companion object {
        const val CHUNKS_PER_REGION = LivePatch.CHUNKS_PER_REGION

        /**
         * Adds chunk ([chunkX], [chunkZ]) of the world and those beside it to [ground], out of BlueMap's
         * tiles of [size] blocks ([tile]). One with a tile that cannot be had is left out, so that what is
         * missing from a chunk is what BlueMap has not drawn.
         */
        fun keepGround(ground: MutableMap<Pair<Int, Int>, BlueMapPicture.Tile>, chunkX: Int, chunkZ: Int, size: Int, tile: (Int, Int) -> BlueMapPicture.Tile?) {
            for (cz in chunkZ - 1..chunkZ + 1) for (cx in chunkX - 1..chunkX + 1) {
                if (cx to cz in ground) continue
                val x0 = cx * 16
                val z0 = cz * 16
                val over = BlueMapPicture.tilesOver(x0, z0, x0 + 15, z0 + 15, size)
                val tiles = over.mapNotNull { (x, z) -> tile(x, z) }
                if (tiles.size != over.size) continue
                val kept = BlueMapPicture.Tile(cx, cz, 16, IntArray(256), ShortArray(256), NO_LIGHT)
                for (from in tiles) for (z in maxOf(z0, from.originZ)..minOf(z0 + 15, from.originZ + from.size - 1)) {
                    for (x in maxOf(x0, from.originX)..minOf(x0 + 15, from.originX + from.size - 1)) {
                        val i = (z - from.originZ) * from.size + x - from.originX
                        kept.colour[(z - z0) * 16 + x - x0] = from.colour[i]
                        kept.height[(z - z0) * 16 + x - x0] = from.height[i]
                    }
                }
                ground[cx to cz] = kept
            }
        }

        /** Shading needs none. */
        private val NO_LIGHT = ByteArray(256)
    }
}

/** Thread-safe bounded FIFO queue of [WorldMapLivePatch]es, coalescing updates to the same region. */
class WorldMapPatchQueue(private val maxQueued: Int = 8) {

    private val entries = LinkedHashMap<Triple<String, Int, Int>, WorldMapLivePatch>()

    @Synchronized
    fun enqueue(patch: WorldMapLivePatch) {
        val key = Triple(patch.dimension, patch.regionX, patch.regionZ)
        val existing = entries[key]
        if (existing != null) existing.mergeFrom(patch)
        else entries[key] = patch.also { it.queue = this }
    }

    /** Back in line, last. What came for the same region in the meantime is newer, and goes over it. */
    @Synchronized
    fun putBack(patch: WorldMapLivePatch) {
        val key = Triple(patch.dimension, patch.regionX, patch.regionZ)
        entries.remove(key)?.let(patch::mergeFrom)
        entries[key] = patch.also { it.queue = this }
    }

    /** The next one in line that is not waiting to be tried again. */
    @Synchronized
    fun poll(now: Long = System.currentTimeMillis()): WorldMapLivePatch? {
        val patch = entries.values.firstOrNull { it.notBefore <= now } ?: return null
        entries.values.remove(patch)
        return patch
    }

    @Synchronized
    fun isFull(): Boolean = entries.size >= maxQueued

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}
