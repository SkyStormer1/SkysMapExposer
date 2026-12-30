package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.backups.BobbyCopies
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import com.skystormer.skysmapexposer.terrain.SyncIndex
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.concurrent.TimeUnit

/** Puts chunks of [BobbyCopies] back into Bobby. */
internal object BobbyPutBack {

    /**
     * Puts [chunks] back where Bobby still has the server's land. One you visited since is newer, and stays. How many went
     * back. [index] is live sync's record of Bobby: it stays, so only what BlueMap changes from now on goes in again. Not on the client thread.
     */
    fun putBack(level: ClientLevel, chunks: Map<Pair<Int, Int>, ByteArray>, index: SyncIndex): Int {
        val storage = BobbyTarget.create(level, PalettedContainerFactory.create(level.registryAccess())).getOrThrow().storage
        var back = 0
        for ((at, bytes) in chunks) {
            val pos = ChunkPos(at.first, at.second)
            try {
                val now = storage.read(pos).get(WAIT_S, TimeUnit.SECONDS).orElse(null)
                if (!mayPutBack(SavedChunk.held(now).origin)) continue
                val yours = BobbyCopies.tagOf(bytes)
                index.rewrite { storage.save(pos, yours) }
                back++
            } catch (e: Exception) {
                Log.warn("Could not put chunk {}, {} back into Bobby: {}", at.first, at.second, e.toString())
            }
        }
        storage.synchronize(true).get(WAIT_S, TimeUnit.SECONDS)
        return back
    }

    /** Whether what Bobby has now may be written over by the chunk from before. */
    internal fun mayPutBack(now: Origin): Boolean = now != Origin.SEEN && now != Origin.UNKNOWN

    private const val WAIT_S = 30L
}
