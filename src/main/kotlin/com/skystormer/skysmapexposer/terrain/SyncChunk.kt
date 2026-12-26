package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import net.minecraft.world.level.ChunkPos

/** What may be done with BlueMap's version of a chunk in Voxy, and what was known of it when that was planned: its sync record ([SyncIndex]) and when you last saw it, or 0. */
internal class SyncChunk(val pos: ChunkPos, val action: SyncPolicy.ChunkAction, val synced: Int, val seenMs: Long) {

    /** The highest section written there before, to be cleared if the new version is lower; null if nothing was. */
    fun oldMaxSectionY(minSectionY: Int): Int? = if (synced > 0) minSectionY + SyncIndex.maxSectionOffsetOf(synced) else null

    /**
     * What the 3D tiles over it add up to, if it is to be written from them; null to leave it as it is. [tile] has those
     * that could be had. For [live] and [changedAfterMs] see [SyncPolicy.shouldApplyTile].
     */
    fun hashFrom3d(layout: BlueMap.HiresLayout, nowMs: Long, live: Boolean = false, changedAfterMs: Long = 0L, tile: (Pair<Int, Int>) -> Tile3d?): Int? {
        val over = layout.tilesOver(pos)
        val present = over.mapNotNull(tile)
        // With one of its 3D tiles missing, a chunk that is there would get a hole.
        if (present.isEmpty() || (action != SyncPolicy.ChunkAction.FILL_EMPTY && present.size != over.size)) return null
        val hash = SyncIndex.combineHashes24(present.map { it.hash24 }.toIntArray())
        return hash.takeIf { applies(true, hash, present.maxOf { it.modifiedAtMs }, live, changedAfterMs, nowMs) }
    }

    /** The same from the flat [tiles] over it, last changed at [modifiedAtMs]. */
    fun hashFromFlat(tiles: List<BlueMapPicture.Tile>, modifiedAtMs: Long, nowMs: Long, live: Boolean = false, changedAfterMs: Long = 0L): Int? {
        if (action != SyncPolicy.ChunkAction.FILL_EMPTY && !SyncIndex.hasCompleteSurface(tiles, pos.x(), pos.z())) return null
        val hash = SyncIndex.chunkHash24(tiles, pos.x(), pos.z())
        return hash.takeIf { applies(false, hash, modifiedAtMs, live, changedAfterMs, nowMs) }
    }

    private fun applies(hires3d: Boolean, hash: Int, modifiedAtMs: Long, live: Boolean, changedAfterMs: Long, nowMs: Long): Boolean = SyncPolicy.shouldApplyTile(
        action = action,
        syncedPacked = synced,
        targetHires3d = hires3d,
        visitSeenMs = seenMs,
        tileModifiedMs = modifiedAtMs,
        tileHash24 = hash,
        isLiveSse = live,
        changedAfterMs = changedAfterMs,
        nowMs = nowMs,
    )

    companion object {
        /**
         * What may be done with chunk [pos], given its sync record [synced] and whether Voxy has nothing there ([SyncPolicy.planChunk]).
         * Not asked for chunks you have loaded: those are nobody's but the game's.
         */
        fun plan(
            session: Session, dimension: String, pos: ChunkPos, synced: Int, emptyInVoxy: Boolean, hires3d: Boolean, downgrade: Boolean, nowMs: Long,
            live: Boolean = false, checkContent: Boolean = false,
        ): SyncChunk {
            val seenMs = session.seenInVoxyMillis(dimension, pos.x(), pos.z())
            val action = SyncPolicy.planChunk(
                isLoadedNow = false,
                emptyInVoxy = emptyInVoxy,
                syncedPacked = synced,
                visitSeenMs = seenMs,
                coverBeforeMs = session.server.coverBefore[dimension] ?: 0L,
                targetHires3d = hires3d,
                allowQualityDowngrade = downgrade,
                isLiveSse = live,
                checkContentHash = checkContent,
                nowMs = nowMs,
            )
            return SyncChunk(pos, action, synced, seenMs)
        }
    }
}

/** A 3D tile as read: its hash, and when BlueMap last changed it, or 0. */
internal interface Tile3d {
    val hash24: Int
    val modifiedAtMs: Long
}
