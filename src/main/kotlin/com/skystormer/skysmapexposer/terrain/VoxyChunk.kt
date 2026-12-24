package com.skystormer.skysmapexposer.terrain

import net.minecraft.world.level.ChunkPos

/** What may be done with BlueMap's version of a chunk in Voxy, and what was known of it when that was planned: its sync record ([VoxySyncIndex]) and when you last saw it, or 0. */
internal class VoxyChunk(val pos: ChunkPos, val action: VoxySyncPolicy.ChunkAction, val synced: Int, val seenMs: Long) {

    /** The highest section written there before, to be cleared if the new version is lower; null if nothing was. */
    fun oldMaxSectionY(minSectionY: Int): Int? = if (synced > 0) minSectionY + VoxySyncIndex.maxSectionOffsetOf(synced) else null
}
