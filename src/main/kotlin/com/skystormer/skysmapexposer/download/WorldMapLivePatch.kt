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
        REPLACE_IF_TILE_NEWER,
    }

    enum class WriteMode {
        FILL_EMPTY,
        REPLACE,
    }

    fun planChunk(
        isLoadedNow: Boolean,
        syncedPacked: Int,
        isExternal: Boolean,
        visitSeenMs: Long,
        coverBeforeMs: Long,
        preferBlueMap: Boolean,
        isLiveSse: Boolean,
        checkContentHash: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): ChunkAction {
        if (isLoadedNow) return ChunkAction.SKIP
        if (syncedPacked > 0) return if (isLiveSse || checkContentHash) ChunkAction.REPLACE else ChunkAction.SKIP
        if (coverBeforeMs > 0L && (visitSeenMs == 0L || visitSeenMs < coverBeforeMs)) return ChunkAction.REPLACE
        if (visitSeenMs > 0L) {
            if (nowMs - visitSeenMs <= VoxySyncPolicy.SELF_VOXEL_GRACE_MS) return ChunkAction.SKIP
            return if (preferBlueMap) ChunkAction.REPLACE else ChunkAction.REPLACE_IF_TILE_NEWER
        }
        if (preferBlueMap) return ChunkAction.REPLACE
        if (isExternal) return if (isLiveSse) ChunkAction.REPLACE_IF_TILE_NEWER else ChunkAction.SKIP
        return if (isLiveSse) ChunkAction.REPLACE_IF_TILE_NEWER else ChunkAction.FILL_EMPTY
    }

    /**
     * Post-fetch resolution for a single worldmap chunk. Never fabricates `nowMs` over
     * player-visited chunks (`visitSeenMs > 0L`) when `Last-Modified` is absent (`review-1.11.md` P2 #8).
     */
    fun resolveWrite(
        action: ChunkAction,
        syncedPacked: Int,
        visitSeenMs: Long,
        tileModifiedMs: Long,
        tileHash24: Int,
        isLiveSse: Boolean,
        @Suppress("UNUSED_PARAMETER") nowMs: Long = System.currentTimeMillis(),
    ): WriteMode? = when (action) {
        ChunkAction.SKIP -> null
        ChunkAction.FILL_EMPTY -> WriteMode.FILL_EMPTY
        ChunkAction.REPLACE -> {
            if (syncedPacked > 0 && VoxySyncIndex.hashOf(syncedPacked) == tileHash24) null
            else WriteMode.REPLACE
        }
        ChunkAction.REPLACE_IF_TILE_NEWER -> {
            when {
                tileModifiedMs > 0L -> when {
                    visitSeenMs <= 0L -> WriteMode.REPLACE
                    tileModifiedMs > visitSeenMs + VoxySyncPolicy.SELF_VOXEL_GRACE_MS -> WriteMode.REPLACE
                    else -> null
                }
                visitSeenMs > 0L -> null
                isLiveSse -> WriteMode.REPLACE
                else -> WriteMode.FILL_EMPTY
            }
        }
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
) {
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
