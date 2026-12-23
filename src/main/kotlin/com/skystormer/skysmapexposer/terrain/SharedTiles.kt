package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.lruMap
import java.util.concurrent.CompletableFuture

/**
 * Tiles being fetched and read, or lately read (the last [keep]), so pieces side by side share
 * them. A tile that failed is asked for again by the next piece, not shared as a hole. One thread.
 */
internal class SharedTiles<T>(keep: Int) {
    private val tiles = lruMap<Long, CompletableFuture<T>>(keep)

    /** Tile [key] as being fetched or read, else as [fetch] starts fetching it. */
    fun get(key: Long, fetch: () -> CompletableFuture<T>): CompletableFuture<T> =
        tiles[key]?.takeUnless { it.isCompletedExceptionally } ?: fetch().also { tiles[key] = it }

    /** Tile [key] as being fetched or read, if it still is, without starting anything or marking it used. */
    fun peek(key: Long): CompletableFuture<T>? = tiles.entries.firstOrNull { it.key == key }?.value

    /** Lets go of every tile that is not still being fetched. */
    fun release() {
        tiles.values.removeIf { it.isDone }
    }
}
