package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy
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
    ): ChunkAction = when {
        isLoadedNow -> ChunkAction.SKIP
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
        ChunkAction.REPLACE ->
            if (syncedPacked > 0 && VoxySyncIndex.hashOf(syncedPacked) == tileHash24) null else WriteMode.REPLACE
    }
}

/**
 * One region's worth of surface updates queued for the active worldmap writer (`XaeroLiveSync` or
 * `JourneyMapLiveSync`). Chunk bits use index `chunkInRegionZ * 32 + chunkInRegionX` (`0..1023`).
 */
class WorldMapLivePatch(
    val session: Session?,
    val dimension: String,
    val regionX: Int,
    val regionZ: Int,
    val picture: BlueMapPicture.RegionPicture,
    val fillEmpty: BitSet,
    val replace: BitSet,
    val hashes: IntArray,
    /**
     * BlueMap's ground of the chunks and those beside them, by chunk ([keepGround]): what JourneyMap
     * shades their edges by. Empty for a map that does not ask for it ([com.skystormer.skysmapexposer.MapAdapter.liveSyncWantsGround]).
     */
    val ground: MutableMap<Pair<Int, Int>, BlueMapPicture.Tile> = HashMap(),
) {
    /** [picture] as JourneyMap paints it, once painted; pixels it left out are see-through. */
    @Volatile var painted: IntArray? = null

    /** Records which chunks were written from BlueMap vs kept as existing player-explored terrain. */
    fun recordOutcome(synced: BitSet, external: BitSet) {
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
            if (isReplace) {
                replace.set(i)
                fillEmpty.clear(i)
            } else if (!replace.get(i)) {
                fillEmpty.set(i)
            }
        }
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
        else entries[key] = patch
    }

    @Synchronized
    fun poll(): WorldMapLivePatch? {
        val iter = entries.entries.iterator()
        if (!iter.hasNext()) return null
        val patch = iter.next().value
        iter.remove()
        return patch
    }

    @Synchronized
    fun isFull(): Boolean = entries.size >= maxQueued

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}
