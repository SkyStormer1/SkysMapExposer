package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapPainter
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.EdgeFill
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class ServerGroundTest {

    // --- What may be written over what on your map ---

    private fun known(blueMaps: Boolean = false, visited: Int = 0, edge: Boolean = false, guessed: Int = 0, mapped: Boolean = false, served: Long = 0) =
        ServerGround.Known(blueMaps, visited, edge, guessed, mapped, served)

    @Test
    fun `land you explored is only updated by a newer copy`() {
        val yours = known(visited = 100)
        assertTrue(ServerGround.mayReplace(yours, 6001))
        assertFalse(ServerGround.mayReplace(yours, 5940), "a minute early, because clocks differ")
        assertEquals(Held(Origin.SEEN, 5940), ServerGround.held(yours))
    }

    @Test
    fun `land from BlueMap is replaced and older land from the server too`() {
        assertTrue(ServerGround.mayReplace(known(blueMaps = true, visited = 100), 1))
        assertEquals(Held(Origin.BLUEMAP, 0), ServerGround.held(known(blueMaps = true, visited = 100)))
        assertTrue(ServerGround.mayReplace(known(served = 500), 500))
        assertFalse(ServerGround.mayReplace(known(served = 500), 499))
        assertEquals(Held(Origin.SERVER, 500), ServerGround.held(known(served = 500)))
    }

    @Test
    fun `a friends land stays unless the servers copy is newer, and land nobody can tell about always stays`() {
        val friends = known(guessed = 100, mapped = true)
        assertFalse(ServerGround.mayReplace(friends, 5000))
        assertTrue(ServerGround.mayReplace(friends, 7000))
        assertEquals(Held(Origin.SEEN, 5940), ServerGround.held(friends), "so the server only sends something newer")
        assertFalse(ServerGround.mayReplace(known(mapped = true), Long.MAX_VALUE))
        assertEquals(Held.UNKNOWN, ServerGround.held(known(mapped = true)))
        assertFalse(ServerGround.mayReplace(known(), Long.MAX_VALUE), "with no record it only fills what is empty")
        assertEquals(Held.NOTHING, ServerGround.held(known()))
    }

    @Test
    fun `the rim of where you went is asked for, as maps leave it empty`() {
        assertEquals(Held.NOTHING, ServerGround.held(known(visited = 100, edge = true)))
        assertEquals(Origin.SEEN, ServerGround.held(known(visited = 100, edge = true, mapped = true)).origin, "not once it is seen to be mapped")
        assertFalse(ServerGround.mayReplace(known(visited = 100, edge = true), 10))
    }

    // --- The records ---

    private fun <T> withRecords(folder: Path, test: (ServerRecords) -> T): T {
        val records = ServerRecords(folder)
        return try {
            test(records)
        } finally {
            records.close()
        }
    }

    private val dim = "minecraft:overworld"

    @Test
    fun `land from the server is noted, survives a restart, and goes once you are there or something else is written`(@TempDir folder: Path) {
        withRecords(folder) { records ->
            records.downloadedGround.record(dim, 3, 4, 10)
            records.worldMapSyncIndex.put(dim, 3, 4, 77, 0)
            ServerGround.note(records, dim, 3, 4, 5000, biomesKnown = true, map = null)
            assertTrue(ServerGround.isServers(records, dim, 3, 4))
            assertEquals(0, records.downloadedGround.lastSeen(dim, 3, 4), "not BlueMap's any more")
            assertEquals(0, records.worldMapSyncIndex.get(dim, 3, 4))
            ServerGround.note(records, dim, 5, 5, 5000, biomesKnown = true, map = null)
            ServerGround.note(records, dim, 6, 6, 5000, biomesKnown = true, map = null)
            records.sawReal(dim, 5, 5, 200, arrived = true)
            DownloadedGround.clear(records, dim, listOf(6 to 6), folder)
            records.save()
        }
        withRecords(folder) { records ->
            assertTrue(ServerGround.isServers(records, dim, 3, 4))
            assertFalse(ServerGround.isServers(records, dim, 5, 5))
            assertFalse(ServerGround.isServers(records, dim, 6, 6))
            assertEquals(Held(Origin.SERVER, 5000), ServerGround.held(records, dim, 3, 4))
        }
    }

    @Test
    fun `BlueMap live sync only takes the servers land for something newer, and never over land you explored`() {
        fun plan(isServers: Boolean, live: Boolean = true, seen: Long = 0, prefer: Boolean = false) = WorldMapSyncPolicy.planChunk(
            isLoadedNow = false, syncedPacked = 5, isExternal = false, isBlueMaps = true, visitSeenMs = seen, coverBeforeMs = 0,
            preferBlueMap = prefer, isLiveSse = live, checkContentHash = false, isServers = isServers,
        )
        assertEquals(WorldMapSyncPolicy.ChunkAction.REPLACE_IF_NEWER, plan(isServers = true))
        assertEquals(WorldMapSyncPolicy.ChunkAction.SKIP, plan(isServers = true, live = false), "nothing says it changed")
        assertEquals(WorldMapSyncPolicy.ChunkAction.SKIP, plan(isServers = true, seen = 1000))
        assertEquals(WorldMapSyncPolicy.ChunkAction.REPLACE_IF_NEWER, plan(isServers = true, seen = 1000, prefer = true))
        assertEquals(WorldMapSyncPolicy.ChunkAction.REPLACE, plan(isServers = false))
    }

    @Test
    fun `land the map drew itself from what Bobby shows counts as the servers, until the server sends it`(@TempDir folder: Path) = withRecords(folder) { records ->
        records.worldMapSyncIndex.markExternal(dim, 1, 1)
        ServerGround.noteOffered(records, dim, 1, 1, map = null)
        assertEquals(Held(Origin.SERVER, 1), ServerGround.held(records, dim, 1, 1), "as old as can be, so it is sent")
        assertTrue(ServerGround.mayReplace(records, dim, 1, 1, 5000))
        assertTrue(records.mapServed.lastSeen(dim, 1, 1) < 0, "its biomes are not sure yet")
        ServerGround.note(records, dim, 1, 1, 5000, biomesKnown = true, map = null)
        ServerGround.noteOffered(records, dim, 1, 1, map = null)
        assertEquals(5000, records.mapServed.lastSeen(dim, 1, 1), "nothing better is lost")
        records.downloadedGround.record(dim, 2, 2, 10)
        ServerGround.noteOffered(records, dim, 2, 2, map = null)
        assertFalse(ServerGround.isServers(records, dim, 2, 2), "BlueMap's is replaced anyway")
    }

    @Test
    fun `the edge of an old download makes way for the server, a friends land and yours do not`(@TempDir folder: Path) = withRecords(folder) { records ->
        val minute = 29_967_708
        val older = minute * 60L - 5000
        // Else it starts as a copy of the guesses.
        records.downloadedGround.count(dim)
        fun mayGo(x: Int, z: Int = 0) = ServerGround.mayReplace(records, dim, x, z, older)
        records.guessedBiomes.record(dim, 0, 0, minute)
        assertFalse(mayGo(0), "a guess alone may be from a friend or Bobby")
        records.downloadedGround.record(dim, 1, 0, minute + 1)
        records.guessedBiomes.record(dim, 1, 0, minute + 1)
        assertTrue(mayGo(0))
        // Its neighbour made way already.
        ServerGround.note(records, dim, 1, 0, older, biomesKnown = true, map = null)
        assertTrue(mayGo(0))
        records.visits.record(dim, 0, 0, minute + 2)
        assertFalse(mayGo(0))

        // Beside a download, but from another time or a friend who was there.
        records.downloadedGround.record(dim, 11, 0, minute)
        records.guessedBiomes.record(dim, 10, 0, minute - 60)
        assertFalse(mayGo(10))
        records.guessedBiomes.record(dim, 12, 0, minute)
        records.givenLand.note(dim, 12, 0, minute)
        assertFalse(mayGo(12))
        // A friend's land beside what the server sent into nothing, newer than that land.
        records.guessedBiomes.record(dim, 20, 0, minute)
        records.guessedBiomes.record(dim, 21, 0, minute)
        ServerGround.note(records, dim, 21, 0, minute * 60L + 100, biomesKnown = true, map = null)
        assertFalse(mayGo(20))
    }

    @Test
    fun `only the edge of what is loaded is filled in, once you stand still, and not again once the map has it`() {
        val loaded = { x: Int, z: Int -> x in -8..8 && z in -8..8 }
        val ring = MapEdge.of(0, 0, 9, loaded)
        assertEquals(17 * 17 - 13 * 13, ring.size)
        assertTrue(Protocol.pack(-8, 8) in ring && Protocol.pack(7, 0) in ring)
        assertFalse(Protocol.pack(6, 6) in ring || Protocol.pack(9, 0) in ring)

        val edge = MapEdge()
        assertEquals(emptyList<Long>(), edge.next(ring, 0, 1000), "you may be moving")
        val first = edge.next(ring, 2000, 10)
        assertEquals(10, first.size)
        assertEquals(ring.size - 10, edge.next(ring, 4000, 1000).size)
        edge.done(first[0])
        assertEquals(ring.size - 1, edge.next(ring, 100_000, 1000).size, "the rest was not written, so once more")
        // You went away and came back.
        edge.next(emptySet(), 101_000, 1000)
        edge.next(ring, 102_000, 1000)
        assertEquals(ring.size, edge.next(ring, 103_000, 1000).size)
    }

    @Test
    fun `the edge is only filled in with a feature on that writes into your map`() {
        assertTrue(EdgeFill.mayFill(liveSync = true, serverLand = false, mapTakesLand = true, mapsAllowed = true), "a server with only a BlueMap")
        assertTrue(EdgeFill.mayFill(liveSync = false, serverLand = true, mapTakesLand = true, mapsAllowed = true))
        assertFalse(EdgeFill.mayFill(liveSync = false, serverLand = false, mapTakesLand = true, mapsAllowed = true), "nothing is on")
        assertFalse(EdgeFill.mayFill(liveSync = true, serverLand = true, mapTakesLand = false, mapsAllowed = true), "single player, or JourneyMap in the Nether")
        assertFalse(EdgeFill.mayFill(liveSync = true, serverLand = true, mapTakesLand = true, mapsAllowed = false), "you or the server said no")
    }

    // --- Guessed biomes ---

    @Test
    fun `the servers biomes take the guessed mark away, and an undo brings it back`(@TempDir folder: Path) = withRecords(folder) { records ->
        val now = Clock.nowMinutes()
        fun isGuess(x: Int) = ServerGround.isGuess(
            records.guessedBiomes.lastSeen(dim, x, 0), records.visits.lastSeen(dim, x, 0), records.mapServed.lastSeen(dim, x, 0), records.mapServedAt.lastSeen(dim, x, 0),
        )
        // Even if BlueMap wrote the chunk in this same minute.
        for (x in 0..2) records.guessedBiomes.record(dim, x, 0, if (x == 0) now else now - 50)
        assertTrue((0..2).all(::isGuess))
        ServerGround.note(records, dim, 0, 0, 5000, biomesKnown = true, map = null, now = now)
        ServerGround.note(records, dim, 1, 0, 5000, biomesKnown = true, map = null, now = now - 40)
        ServerGround.note(records, dim, 2, 0, 5000, biomesKnown = false, map = null, now = now)
        assertFalse(isGuess(0))
        assertFalse(isGuess(1))
        assertTrue(isGuess(2), "a biome this game does not know")

        // Put back from a copy made just before chunk 0 was written. Chunk 1 was written long before.
        DownloadedGround.restored(records, dim, listOf(0 to 0), now * 60_000L, folder)
        assertTrue(isGuess(0), "the old guess is on the map again")
        assertFalse(isGuess(1))
        assertFalse(ServerGround.isServers(records, dim, 0, 0))
        assertTrue(ServerGround.isServers(records, dim, 1, 0))
        records.sawReal(dim, 2, 0, now, arrived = true)
        records.io.submit {}.get(5, TimeUnit.SECONDS)
        assertFalse(isGuess(2), "you were there yourself")
    }

    @Test
    fun `a guess written over the servers land is a guess`() {
        assertTrue(ServerGround.isGuess(written = 20, seen = 0, served = 5000, servedAt = 10))
        assertTrue(ServerGround.isGuess(written = 20, seen = 0, served = 5000, servedAt = 20), "in doubt it stays marked")
        assertFalse(ServerGround.isGuess(written = 20, seen = 30, served = 0, servedAt = 0))
        assertFalse(ServerGround.isGuess(written = 0, seen = 0, served = 0, servedAt = 0))
    }

    // --- The line ---

    private fun MapQueue<String>.fill(x: Int, z: Int, count: Int, now: Long) = repeat(count) { add(x * 32 + (it and 31), z * 32 + (it shr 5), "$it", now) }

    @Test
    fun `a region is written once with everything that came for it, the nearest first`() {
        val queue = MapQueue<String>(10_000)
        queue.fill(5, 0, 10, now = 0)
        queue.fill(1, 0, 10, now = 1000)
        assertNull(queue.next(0, 0, 3000), "more may come")
        val near = queue.next(0, 0, 6000)!!
        assertEquals(1, near.regionX)
        assertEquals(10, near.count)
        assertEquals(5, queue.next(0, 0, 6000)!!.regionX)
        assertNull(queue.next(0, 0, 6000))
        assertEquals("3", queue.find(32 + 3, 0), "still known while it is being written")
        queue.done(near, 6500)
        assertNull(queue.find(32 + 3, 0))
        assertEquals(10, queue.size)

        queue.add(32, 0, "new", 7000)
        assertNull(queue.next(0, 0, 20_000), "it was only just written")
        assertNotNull(queue.next(0, 0, 6500 + MapQueue.REST_MS))
    }

    @Test
    fun `a region that never goes quiet is written all the same, and a whole one at once`() {
        val queue = MapQueue<String>(10_000)
        for (t in 0..30) queue.add(t, 0, "", t * 1000L)
        assertNotNull(queue.next(0, 0, 30_000))
        queue.fill(3, 3, 1024, now = 31_000)
        assertNotNull(queue.next(0, 0, 31_000))
    }

    @Test
    fun `what could not be written is tried again under what is newer, and given up in the end`() {
        val queue = MapQueue<String>(10_000)
        queue.fill(0, 0, 3, now = 0)
        val batch = queue.next(0, 0, 5000)!!
        queue.add(1, 0, "newer", 5500)
        queue.putBack(batch, 6000, failed = false)
        assertEquals(3, queue.size)
        var now = 10_000L
        val again = queue.next(0, 0, now)!!
        assertEquals(listOf("0", "newer", "2"), (0..2).map { again[it] })
        queue.putBack(again, now, failed = true)
        assertNull(queue.next(0, 0, now + 1000), "not at once")
        var tries = 1
        while (true) {
            now += 100_000
            queue.putBack(queue.next(0, 0, now) ?: break, now, failed = true)
            tries++
        }
        assertEquals(MapQueue.MAX_TRIES, tries)
        assertEquals(3, queue.takeDropped().size, "asked for again later")
        assertEquals(0, queue.size)
    }

    @Test
    fun `chunks left out of a region that was written come again`() {
        val queue = MapQueue<String>(10_000)
        queue.fill(0, 0, 3, now = 0)
        queue.done(queue.next(0, 0, 5000)!!, 5000, left = listOf(2))
        assertEquals(1, queue.size)
        val rest = queue.next(0, 0, 5000 + MapQueue.REST_MS + MapQueue.QUIET_MS)!!
        assertNull(rest[0])
        assertEquals("2", rest[2])
    }

    @Test
    fun `when there is no room nothing more comes in, and big regions make room`() {
        val queue = MapQueue<String>(400)
        queue.fill(0, 0, 200, now = 0)
        queue.fill(1, 0, 200, now = 0)
        assertTrue(queue.isFull)
        assertFalse(queue.add(999, 999, "", 10))
        assertTrue(queue.add(0, 0, "again", 10), "a newer copy of what is waiting takes no room")
        assertNotNull(queue.next(0, 0, 20))
        queue.clear()
        assertEquals(0, queue.size)
    }

    // --- JourneyMap's shading ---

    @Test
    fun `a chunk beside the servers land carries its edge on`() {
        val chunk = SharedTerrain.SharedChunk().also { for (i in 0 until 256) it.height[i] = i.toShort() }
        val region = SharedTerrain.Region(1, 1).also { it.chunks[0] = chunk }
        // The one to the west of it: every column has the height of the first block beside it.
        val west = JourneyMapPainter.carriedOn(region, 31, 32)
        for (x in 0 until 16) for (z in 0 until 16) assertEquals(z, west.height[x * 16 + z].toInt())
        val corner = JourneyMapPainter.carriedOn(region, 33, 33)
        assertEquals(255, corner.height[0].toInt())
    }
}
