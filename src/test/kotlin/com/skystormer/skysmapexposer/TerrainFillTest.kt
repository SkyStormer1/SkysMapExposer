package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.SharedTiles
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.FillProgress
import com.skystormer.skysmapexposer.terrain.FillTarget
import net.minecraft.world.level.ChunkPos
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The terrain fill's bookkeeping: tiles skipped rather than ending it, and mods dropping out. */
class TerrainFillTest {

    /** A mod that takes chunks until [closed], then fails as Bobby does once its storage is shut. */
    private class Target(override val name: String) : FillTarget {
        var closed = false
        var taken = 0
        override fun wants(pos: ChunkPos): Boolean {
            if (closed) throw IllegalStateException("storage closed")
            return true
        }
        override fun accept(chunk: BuiltChunk, prepared: Any?) {
            if (closed) throw IllegalStateException("storage closed")
            taken++
        }
    }

    @Test
    fun `one unreadable tile is skipped and reported, and the fill goes on`() {
        val progress = FillProgress(listOf(Target("Voxy")), "Overworld")
        progress.batch(4, listOf("java.io.IOException: unexpected end of file"))
        progress.batch(4, emptyList())
        progress.batch(4, emptyList())
        progress.batch(4, emptyList())
        assertFalse(progress.hopeless)
        assertEquals(1, progress.unreadable)
        assertEquals(", 1 tile could not be read (see the log; run the fill again to try it)", progress.afterword())
    }

    @Test
    fun `when every tile of the first batches fails, the fill gives up`() {
        val progress = FillProgress(listOf(Target("Voxy")), "Overworld")
        repeat(FillProgress.EARLY_BATCHES - 1) { progress.batch(2, listOf("HTTP 500", "HTTP 500")) }
        assertFalse(progress.hopeless, "gave up before the first few batches were in")
        progress.batch(2, listOf("HTTP 500", "HTTP 500"))
        assertTrue(progress.hopeless)
        // Batches with nothing to download do not count either way.
        val quiet = FillProgress(listOf(Target("Voxy")), "Overworld")
        repeat(5) { quiet.batch(0, emptyList()) }
        assertFalse(quiet.hopeless)
    }

    @Test
    fun `going through a portal drops Bobby and Distant Horizons with a note, and Voxy carries on`() {
        val bobby = Target("Bobby")
        val voxy = Target("Voxy")
        val dh = Target("Distant Horizons")
        val progress = FillProgress(listOf(bobby, voxy, dh), "Overworld")
        val pos = ChunkPos(0, 0)
        for (t in progress.active.toList()) assertEquals(true, progress.use(t, "Overworld") { t.wants(pos) })

        bobby.closed = true
        dh.closed = true
        val wanting = progress.active.toList().filter { t -> progress.use(t, "Nether") { t.wants(pos) } == true }
        assertEquals(listOf(voxy), wanting)
        assertEquals(listOf(voxy), progress.active)
        assertEquals(listOf("Bobby: stopped when you left the Overworld", "Distant Horizons: stopped when you left the Overworld"), progress.notes)
        // A dropped mod is not asked again.
        assertEquals(null, progress.use(bobby, "Nether") { bobby.wants(pos) })
        assertTrue(progress.afterword().contains("Bobby: stopped when you left the Overworld"))
    }

    @Test
    fun `a fill tile that failed is fetched again by the next piece, not shared as a hole`() {
        val tiles = SharedTiles<String?>(8)
        var fetched = 0
        fun fetch(result: () -> String?) = { fetched++; java.util.concurrent.CompletableFuture.supplyAsync(result, Runnable::run) }
        // Read once, shared after: also a tile BlueMap has nothing for (null).
        assertEquals("tile", tiles.get(1L, fetch { "tile" }).join())
        assertEquals("tile", tiles.get(1L, fetch { "other" }).join())
        assertEquals(null, tiles.get(2L, fetch { null }).join())
        assertEquals(null, tiles.get(2L, fetch { "other" }).join())
        assertEquals(2, fetched)
        // Failed: the next piece asks for it again, and then shares the good one.
        assertTrue(tiles.get(3L, fetch { throw java.io.IOException("BlueMap down") }).isCompletedExceptionally)
        assertEquals("tile", tiles.get(3L, fetch { "tile" }).join())
        assertEquals("tile", tiles.get(3L, fetch { "other" }).join())
        assertEquals(4, fetched)
        // Still being fetched is shared, not asked for twice.
        val pending = java.util.concurrent.CompletableFuture<String?>()
        assertTrue(tiles.get(4L) { fetched++; pending } === tiles.get(4L) { fetched++; pending })
        assertEquals(5, fetched)
    }

    @Test
    fun `a tile still being fetched is never let go of for room, so it is not downloaded twice`() {
        val tiles = SharedTiles<Int>(2)
        val underWay = (1L..5L).associateWith { java.util.concurrent.CompletableFuture<Int>() }
        for ((key, tile) in underWay) tiles.get(key) { tile }
        for ((key, tile) in underWay) assertTrue(tiles.get(key) { throw AssertionError("asked for twice") } === tile)
        // Once they are in, only as many as it keeps stay.
        for (tile in underWay.values) tile.complete(1)
        tiles.get(6L) { java.util.concurrent.CompletableFuture.completedFuture(1) }
        assertEquals(listOf(5L, 6L), (1L..6L).filter { tiles.peek(it) != null })
    }

    @Test
    fun `SharedTiles evicts oldest completed entries past byte cap and keeps in-flight futures`() {
        val tiles = SharedTiles<Int>(keep = 16, maxBytes = 100L) { it.toLong() }
        val inFlight = java.util.concurrent.CompletableFuture<Int>()
        tiles.get(1L) { java.util.concurrent.CompletableFuture.completedFuture(40) }
        tiles.get(2L) { inFlight }
        tiles.get(3L) { java.util.concurrent.CompletableFuture.completedFuture(40) }
        tiles.get(4L) { java.util.concurrent.CompletableFuture.completedFuture(40) }
        // 40 + 40 + 40 = 120 > 100, so oldest completed (1L) is evicted while in-flight (2L) stays.
        assertEquals(null, tiles.peek(1L))
        assertTrue(tiles.peek(2L) === inFlight)
        assertEquals(40, tiles.peek(3L)?.join())
        assertEquals(40, tiles.peek(4L)?.join())

        tiles.remove(3L)
        assertEquals(null, tiles.peek(3L))
    }
}
