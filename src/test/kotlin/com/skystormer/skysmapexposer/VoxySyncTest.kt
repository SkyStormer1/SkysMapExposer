package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapPatchQueue
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.gui.CachedText
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.TransferTracker
import com.skystormer.skysmapexposer.terrain.SurfaceColumnMath
import com.skystormer.skysmapexposer.terrain.VoxyInLine
import com.skystormer.skysmapexposer.terrain.SyncChunk
import com.skystormer.skysmapexposer.terrain.SyncIndex
import com.skystormer.skysmapexposer.terrain.SyncPolicy
import com.skystormer.skysmapexposer.terrain.orderSurfacePiecesByTile
import com.sun.net.httpserver.HttpServer
import net.minecraft.world.level.ChunkPos
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import javax.imageio.ImageIO

class VoxySyncTest {

    private class Direct : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() {}
        override fun shutdownNow() = mutableListOf<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    @Test
    fun `a chunk still in the queue on leaving is in doubt, one taken in is not`() {
        val line = VoxyInLine()
        fun give(x: Int, sections: Int) {
            repeat(sections) { line.gaveSection() }
            line.gave("d", x, 0, 100 + x)
        }
        give(1, 5)
        give(2, 5)
        give(3, 5)
        line.look { 15 }
        line.look { 6 }
        assertEquals(listOf(2, 3), line.leave().map { it.chunkX })
        assertEquals(emptyList<Int>(), line.leave().map { it.chunkX })
        give(4, 5)
        // Voxy not running says nothing of what it took in.
        line.look { Int.MAX_VALUE }
        give(5, 5)
        // Three of its own wait behind these: only counts as later, never as sooner.
        line.look { 8 }
        assertEquals(listOf(4, 5), line.leave().map { it.chunkX })
        give(6, 5)
        line.look { 0 }
        assertEquals(0, line.leave().size)
        // Told once Voxy has it, and never for what was thrown away.
        val taken = ArrayList<Int>()
        for (x in 7..8) {
            line.gaveSection()
            line.gave("d", x, 0, 0) { taken += x }
        }
        line.look { 1 }
        line.leave()
        line.look { 0 }
        assertEquals(listOf(7), taken)
    }

    @Test
    fun `a record in doubt stays BlueMap ground with another hash, and only if nothing was noted since`() {
        val index = SyncIndex(java.nio.file.Files.createTempDirectory("doubt"), { it.run() })
        index.put("d", 1, 2, 0xABCDEF, 7, hires3d = true)
        val record = index.get("d", 1, 2)
        assertEquals(SyncIndex.pack(0xABCDEF, 7, true), record)
        assertTrue(index.doubt("d", 1, 2, record))
        val now = index.get("d", 1, 2)
        assertTrue(SyncIndex.isHires3d(now))
        assertEquals(7, SyncIndex.maxSectionOffsetOf(now))
        assertFalse(SyncIndex.hashOf(now) == 0xABCDEF)
        assertFalse(index.doubt("d", 1, 2, record))
        assertFalse(index.doubt("d", 9, 9, 0))
        assertEquals(1, index.count("d"))
    }

    @Test
    fun `SurfaceColumnMath creates thin shells on flat terrain and skirts cliffs without holes`() {
        assertEquals(62, SurfaceColumnMath.shellBottom(64, 64, 64, 64, 64, minY = -64))
        assertEquals(63, SurfaceColumnMath.shellBottom(80, 64, 80, 80, 80, minY = -64))
        assertEquals(-64, SurfaceColumnMath.shellBottom(-63, -63, -63, -63, -63, minY = -64))
        assertEquals(8..8, SurfaceColumnMath.occupiedSectionRange(minSectionY = -4, sectionCount = 24, minBlockY = 64, maxBlockY = 70))
        assertTrue(SurfaceColumnMath.occupiedSectionRange(-4, 24, 10, 5).isEmpty())
        assertEquals(78, SurfaceColumnMath.leafBottom(80, minY = -64))
    }

    @Test
    fun `SyncIndex persists synced chunk hashes, tracks 3D quality incrementally in O(1), and keeps external flags in memory only`(@TempDir folder: Path) {
        val index = SyncIndex(folder, Direct())
        index.put(Config.OVERWORLD, 3, -5, hash24 = 0x123456, maxSectionOffset = 9, hires3d = false)
        index.put(Config.OVERWORLD, 3, -4, hash24 = 0x654321, maxSectionOffset = 12, hires3d = true)
        index.markExternal(Config.OVERWORLD, 4, -5)
        assertEquals(2, index.count(Config.OVERWORLD))
        assertEquals(1, index.countHires3d(Config.OVERWORLD))
        assertTrue(index.isExternal(Config.OVERWORLD, 4, -5))

        // Quality upgrades, downgrades, and markExternal keep incremental hires3dCount exact.
        index.put(Config.OVERWORLD, 3, -5, hash24 = 0x123457, maxSectionOffset = 10, hires3d = true)
        assertEquals(2, index.countHires3d(Config.OVERWORLD))
        index.put(Config.OVERWORLD, 3, -4, hash24 = 0x654322, maxSectionOffset = 8, hires3d = false)
        assertEquals(1, index.countHires3d(Config.OVERWORLD))
        index.markExternal(Config.OVERWORLD, 3, -5)
        assertEquals(0, index.countHires3d(Config.OVERWORLD))
        assertEquals(1, index.count(Config.OVERWORLD))

        // Restore one surface and one 3D entry to verify persistence.
        index.put(Config.OVERWORLD, 3, -5, hash24 = 0x123456, maxSectionOffset = 9, hires3d = false)
        index.put(Config.OVERWORLD, 3, -4, hash24 = 0x654321, maxSectionOffset = 12, hires3d = true)
        val surfacePacked = index.get(Config.OVERWORLD, 3, -5)
        val hiresPacked = index.get(Config.OVERWORLD, 3, -4)
        assertEquals(0x123456, SyncIndex.hashOf(surfacePacked))
        assertEquals(9, SyncIndex.maxSectionOffsetOf(surfacePacked))
        assertFalse(SyncIndex.isHires3d(surfacePacked))
        assertEquals(0x654321, SyncIndex.hashOf(hiresPacked))
        assertEquals(12, SyncIndex.maxSectionOffsetOf(hiresPacked))
        assertTrue(SyncIndex.isHires3d(hiresPacked))
        index.save()

        val reloaded = SyncIndex(folder, Direct())
        assertEquals(2, reloaded.count(Config.OVERWORLD))
        assertEquals(1, reloaded.countHires3d(Config.OVERWORLD))
        assertEquals(surfacePacked, reloaded.get(Config.OVERWORLD, 3, -5))
        assertEquals(hiresPacked, reloaded.get(Config.OVERWORLD, 3, -4))
        assertFalse(reloaded.isExternal(Config.OVERWORLD, 4, -5), "external markers are not persisted across sessions")
    }

    @Test
    fun `combineHashes24 is deterministic and order-independent`() {
        // The hash of multiple contributing tiles must not depend on traversal order.
        val h1 = SyncIndex.combineHashes24(intArrayOf(0x112233, 0x445566, 0x778899))
        val h2 = SyncIndex.combineHashes24(intArrayOf(0x778899, 0x112233, 0x445566))
        val h3 = SyncIndex.combineHashes24(intArrayOf(0x445566, 0x778899, 0x112233))
        assertEquals(h1, h2)
        assertEquals(h2, h3)
        assertTrue(h1 != 0)
        assertTrue(h1 != SyncIndex.combineHashes24(intArrayOf(0x112233, 0x445566, 0x778898)))
    }

    @Test
    fun `ProgressBossBar chooses active forced jobs by priority and hides finished bars after timeout`() {
        val terrainActive = ProgressBossBar.Snapshot("Fill 42%", 0.42f, active = true, done = false, failed = false, endedAt = 0L)
        val prepActive = ProgressBossBar.Snapshot("Prep 10%", 0.1f, active = true, done = false, failed = false, endedAt = 0L)
        val chosenActive = ProgressBossBar.choose(terrainActive, null, prepActive, nowMs = 10_000L)
        assertEquals("Fill 42%", chosenActive?.title)
        assertEquals(ProgressBossBar.Tone.ACTIVE, chosenActive?.tone)

        val prepDone = ProgressBossBar.Snapshot("Map ready", 1f, active = false, done = true, failed = false, endedAt = 10_000L)
        assertEquals(ProgressBossBar.Tone.DONE, ProgressBossBar.choose(null, null, prepDone, nowMs = 12_000L)?.tone)
        assertNull(ProgressBossBar.choose(null, null, prepDone, nowMs = 20_000L))
    }

    @Test
    fun `chunkHash24 detects single pixel colour or height changes`() {
        fun tileWith(colour: Int, height: Int): BlueMapPicture.Tile {
            val size = 32
            val width = size + 1
            val image = BufferedImage(width, width * 2, BufferedImage.TYPE_INT_ARGB)
            for (z in 0 until width) for (x in 0 until width) {
                val c = if (x == 5 && z == 7) colour else 0xFF558844.toInt()
                val h = if (x == 5 && z == 7) height else 64
                image.setRGB(x, z, c)
                image.setRGB(x, width + z, (0xFF shl 24) or (h and 0xFFFF))
            }
            val png = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
            return BlueMapPicture.decode(0, 0, size, png)
        }

        val a = SyncIndex.chunkHash24(tileWith(0xFF558844.toInt(), 64), 0, 0)
        val same = SyncIndex.chunkHash24(tileWith(0xFF558844.toInt(), 64), 0, 0)
        val changedColor = SyncIndex.chunkHash24(tileWith(0xFFAA4422.toInt(), 64), 0, 0)
        val changedHeight = SyncIndex.chunkHash24(tileWith(0xFF558844.toInt(), 65), 0, 0)

        assertEquals(a, same)
        assertTrue(a != changedColor)
        assertTrue(a != changedHeight)
    }

    @Test
    fun `surface snapshot across a tile border is stable and requires every column before replacement`() {
        // BlueMap's common 500-block tiles cut through the chunk from x=496 to 511.
        fun tile(x: Int) = BlueMapPicture.Tile(x, 0, 500, IntArray(250_000) { 0xFF558844.toInt() }, ShortArray(250_000) { 64 }, ByteArray(250_000))
        val west = tile(0)
        val east = tile(1)
        val chunkX = 31
        assertTrue(SyncIndex.hasCompleteSurface(listOf(west, east), chunkX, 0))
        assertFalse(SyncIndex.hasCompleteSurface(listOf(west), chunkX, 0))
        val hash = SyncIndex.chunkHash24(listOf(west, east), chunkX, 0)
        assertEquals(hash, SyncIndex.chunkHash24(listOf(east, west), chunkX, 0))
        east.colour[0] = 0
        assertFalse(SyncIndex.hasCompleteSurface(listOf(west, east), chunkX, 0))
        assertTrue(hash != SyncIndex.chunkHash24(listOf(west, east), chunkX, 0))
    }

    @Test
    fun `external ownership removes the previous synced entry from disk`(@TempDir folder: Path) {
        val index = SyncIndex(folder, Direct())
        index.put(Config.OVERWORLD, 2, 3, 0x112233, 8, true)
        index.save()
        index.markExternal(Config.OVERWORLD, 2, 3)
        index.save()
        val reloaded = SyncIndex(folder, Direct())
        assertEquals(0, reloaded.get(Config.OVERWORLD, 2, 3))
        assertEquals(0, reloaded.countHires3d(Config.OVERWORLD))
    }

    @Test
    fun `ingest only records accepted chunks and abandons plans invalidated by a real visit`(@TempDir folder: Path) {
        val index = SyncIndex(folder, Direct())
        val visits = VisitLog(folder, Direct())
        val dimension = Config.OVERWORLD
        val chunk = BuiltChunk(ChunkPos(4, 5), -4, emptyArray(), emptyArray(), emptyArray(), 0, 7)
        assertFalse(index.ingestIfCurrent(visits, dimension, chunk, 0, 0, 123, false, { true }, { false }))
        assertEquals(0, index.get(dimension, 4, 5))
        assertTrue(index.ingestIfCurrent(visits, dimension, chunk, 0, 0, 123, false, { true }, { true }))
        val planned = index.get(dimension, 4, 5)
        assertEquals(123, SyncIndex.hashOf(planned))
        assertFalse(index.ingestIfCurrent(visits, dimension, chunk, 0, 0, 456, true, { true }, { error("stale plan was ingested") }))
        visits.record(dimension, 4, 5, Clock.nowMinutes())
        index.remove(dimension, 4, 5)
        assertFalse(index.ingestIfCurrent(visits, dimension, chunk, 0, 0, 456, true, { true }, { error("recent chunk was ingested") }))
        assertEquals(0, index.get(dimension, 4, 5))
    }

    @Test
    fun `DebounceQueue coalesces bursts and honors max wait`() {
        val queue = SyncIndex.DebounceQueue()
        queue.mark(1, 2, 1_000L)
        queue.mark(1, 2, 10_000L)
        assertNull(queue.pollReady(20_000L, debounceMs = 15_000L, maxWaitMs = 30_000L))
        assertEquals(1 to 2, queue.pollReady(25_000L, debounceMs = 15_000L, maxWaitMs = 30_000L))

        queue.mark(3, 4, 1_000L)
        queue.mark(3, 4, 28_000L)
        assertEquals(3 to 4, queue.pollReady(31_500L, debounceMs = 15_000L, maxWaitMs = 30_000L))
    }

    @Test
    fun `BlueMap fetchHires sends Accept-Encoding gzip, parses Last-Modified with clock skew, and handles 304`() {
        val acceptEncoding = AtomicReference<String?>()
        val ifModifiedSince = AtomicReference<String?>()
        val payload = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(byteArrayOf(1, 2, 3, 4)) }
        }.toByteArray()
        val serverNow = System.currentTimeMillis()
        val serverLastMod = serverNow - 120_000L

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/maps/world/tiles/0/x0/z0.prbm") { exchange ->
            acceptEncoding.set(exchange.requestHeaders.getFirst("Accept-Encoding"))
            val ims = exchange.requestHeaders.getFirst("If-Modified-Since")
            ifModifiedSince.set(ims)
            exchange.responseHeaders.set("Date", BlueMap.formatHttpDate(serverNow))
            exchange.responseHeaders.set("Last-Modified", BlueMap.formatHttpDate(serverLastMod))
            if (ims != null) {
                exchange.sendResponseHeaders(304, -1)
            } else {
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            exchange.close()
        }
        server.start()
        try {
            val blueMap = BlueMap("http://127.0.0.1:${server.address.port}/")
            try {
                val before = System.currentTimeMillis()
                val reply = blueMap.fetchHires("world", 0, 0) as BlueMap.TileReply.Image
                val after = System.currentTimeMillis()
                assertEquals("gzip", acceptEncoding.get())
                assertEquals(listOf<Byte>(1, 2, 3, 4), BlueMap.gunzipIfNeeded(reply.bytes, 1024).toList())
                assertTrue(reply.modifiedAtMs in (before - 125_000L)..(after - 115_000L))
                assertTrue(blueMap.serverClockOffsetMs != null)

                val conditional = blueMap.fetchHires("world", 0, 0, lastModified = BlueMap.formatHttpDate(serverLastMod))
                assertTrue(conditional is BlueMap.TileReply.NotModified)
                assertEquals(BlueMap.formatHttpDate(serverLastMod), ifModifiedSince.get())
            } finally {
                blueMap.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ProgressBossBar formats KB, MB, and GB transfers and calibrates estimates cleanly`() {
        assertEquals("0 KB / 0 KB", ProgressBossBar.formatTransfer(0L, 0L))
        assertEquals("512 KB / 900 KB", ProgressBossBar.formatTransfer(512L * 1024, 900L * 1024))
        assertEquals("12.5 MB / 50.0 MB", ProgressBossBar.formatTransfer(12_800L * 1024, 50L shl 20))
        assertEquals("0.50 GB / 1.50 GB", ProgressBossBar.formatTransfer(512L shl 20, 1536L shl 20))
        assertEquals("2.00 GB / 2.00 GB", ProgressBossBar.formatTransfer(2L shl 30, 1L shl 30))

        // By the seed until a tile came, then by what they took; those done with cost no more.
        assertEquals(2_000_000L, ProgressBossBar.estimateTotalBytes(0, 10, 0, 0L, 200_000L))
        assertEquals(1_000_000L, ProgressBossBar.estimateTotalBytes(5, 10, 0, 0L, 200_000L))
        assertEquals(1_750_000L, ProgressBossBar.estimateTotalBytes(5, 10, 2, 500_000L, 200_000L))
        assertEquals(500_000L, ProgressBossBar.estimateTotalBytes(10, 10, 2, 500_000L, 200_000L))
    }

    @Test
    fun `BlueMap parseModifiedAtMs normalizes server clock skew and VisitLog retains sub-minute precision`(@TempDir folder: Path) {
        val clientNow = 1_750_000_000_000L
        val skewedServerDate = BlueMap.formatHttpDate(clientNow + 3_600_000L)
        val skewedLastMod = BlueMap.formatHttpDate(clientNow + 3_540_000L)
        assertEquals(clientNow - 60_000L, BlueMap.parseModifiedAtMs(skewedLastMod, skewedServerDate, clientNow))
        assertEquals(BlueMap.parseHttpDate(skewedLastMod) ?: 0L, BlueMap.parseModifiedAtMs(skewedLastMod, null, clientNow))
        assertEquals(0L, BlueMap.parseModifiedAtMs(null, skewedServerDate, clientNow))

        val visits = VisitLog(folder, Direct())
        val exactMs = 1_750_000_035_000L
        visits.record(Config.OVERWORLD, 7, -9, Clock.minutesOf(exactMs), nowMs = exactMs)
        assertEquals(exactMs, visits.lastSeenMillis(Config.OVERWORLD, 7, -9))
        visits.save()

        val reloaded = VisitLog(folder, Direct())
        assertEquals(Clock.minutesOf(exactMs).toLong() * 60_000L, reloaded.lastSeenMillis(Config.OVERWORLD, 7, -9))
    }

    @Test
    fun `what was noted after the last save on leaving can still be saved`(@TempDir folder: Path) {
        val shut = java.util.concurrent.Executor { throw java.util.concurrent.RejectedExecutionException() }
        val ground = VisitLog(folder, shut, "downloaded-ground")
        ground.record(Config.OVERWORLD, 1, 2, 77)
        ground.save(Direct())
        assertEquals(77, VisitLog(folder, shut, "downloaded-ground").lastSeen(Config.OVERWORLD, 1, 2))
        SyncIndex(folder, Direct()).also { it.put(Config.OVERWORLD, 3, 4, hash24 = 5, maxSectionOffset = 1) }.save()
        val index = SyncIndex(folder, shut)
        index.remove(Config.OVERWORLD, 3, 4)
        index.save(Direct())
        assertEquals(0, SyncIndex(folder, shut).count(Config.OVERWORLD))
    }

    @Test
    fun `SyncPolicy prioritizes recent self voxels, refuses missing Last-Modified over visited chunks, and handles upgrades and downgrades`() {
        val now = 10_000_000L
        val recentVisit = now - 30_000L
        val oldVisit = now - 600_000L
        val surfacePacked = SyncIndex.pack(hash24 = 0x112233, maxSectionOffset = 8, hires3d = false)
        val hiresPacked = SyncIndex.pack(hash24 = 0x445566, maxSectionOffset = 10, hires3d = true)

        assertEquals(
            SyncPolicy.ChunkAction.SKIP,
            SyncPolicy.planChunk(true, emptyInVoxy = true, syncedPacked = 0, visitSeenMs = 0L, coverBeforeMs = 0L, targetHires3d = true, allowQualityDowngrade = false, isLiveSse = true, checkContentHash = true, nowMs = now),
        )
        assertEquals(
            SyncPolicy.ChunkAction.SKIP,
            SyncPolicy.planChunk(false, emptyInVoxy = false, syncedPacked = 0, visitSeenMs = recentVisit, coverBeforeMs = 0L, targetHires3d = true, allowQualityDowngrade = false, isLiveSse = true, checkContentHash = false, nowMs = now),
        )

        val planOld = SyncPolicy.planChunk(false, emptyInVoxy = false, syncedPacked = 0, visitSeenMs = oldVisit, coverBeforeMs = 0L, targetHires3d = false, allowQualityDowngrade = true, isLiveSse = false, checkContentHash = false, nowMs = now)
        assertEquals(SyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER, planOld)
        assertFalse(
            SyncPolicy.shouldApplyTile(planOld, 0, targetHires3d = false, visitSeenMs = oldVisit, tileModifiedMs = oldVisit + 30_000L, tileHash24 = 0x1, isLiveSse = false, nowMs = now),
        )
        // A missing Last-Modified must NOT fabricate nowMs to overwrite player-visited chunks, even for live SSE.
        assertFalse(
            SyncPolicy.shouldApplyTile(planOld, 0, targetHires3d = false, visitSeenMs = oldVisit, tileModifiedMs = 0L, tileHash24 = 0x1, isLiveSse = true, nowMs = now),
        )
        assertTrue(
            SyncPolicy.shouldApplyTile(planOld, 0, targetHires3d = false, visitSeenMs = oldVisit, tileModifiedMs = oldVisit + SyncPolicy.SELF_VOXEL_GRACE_MS + 1_000L, tileHash24 = 0x1, isLiveSse = false, nowMs = now),
        )

        val upgrade = SyncPolicy.planChunk(false, emptyInVoxy = false, syncedPacked = surfacePacked, visitSeenMs = 0L, coverBeforeMs = 0L, targetHires3d = true, allowQualityDowngrade = false, isLiveSse = false, checkContentHash = false, nowMs = now)
        assertEquals(SyncPolicy.ChunkAction.REPLACE, upgrade)
        assertTrue(SyncPolicy.shouldApplyTile(upgrade, surfacePacked, targetHires3d = true, visitSeenMs = 0L, tileModifiedMs = 0L, tileHash24 = 0x112233, isLiveSse = false, nowMs = now))

        val downgrade = SyncPolicy.planChunk(false, emptyInVoxy = false, syncedPacked = hiresPacked, visitSeenMs = 0L, coverBeforeMs = 0L, targetHires3d = false, allowQualityDowngrade = true, isLiveSse = false, checkContentHash = false, nowMs = now)
        assertEquals(SyncPolicy.ChunkAction.REPLACE, downgrade)
        assertTrue(SyncPolicy.shouldApplyTile(downgrade, hiresPacked, targetHires3d = false, visitSeenMs = 0L, tileModifiedMs = 0L, tileHash24 = 0x445566, isLiveSse = false, nowMs = now))

        assertEquals(
            SyncPolicy.ChunkAction.SKIP,
            SyncPolicy.planChunk(false, emptyInVoxy = false, syncedPacked = hiresPacked, visitSeenMs = 0L, coverBeforeMs = 0L, targetHires3d = false, allowQualityDowngrade = false, isLiveSse = true, checkContentHash = false, nowMs = now),
        )

        assertNull(SyncPolicy.ifModifiedSinceHeader(oldVisit, null))
        assertTrue(SyncPolicy.ifModifiedSinceHeader(oldVisit, 0L) != null)
    }

    private val minute = 60_000L

    /** Whether live sync writes a tile over ground you explored, having been there at minute 100. */
    private fun writes(modified: Long = 0L, changedAfter: Long = 0L, now: Long = 200L, live: Boolean = false): Boolean {
        val visit = 100 * minute
        val action = SyncPolicy.planChunk(false, emptyInVoxy = false, syncedPacked = 0, visitSeenMs = visit, coverBeforeMs = 0L, targetHires3d = true, allowQualityDowngrade = false, isLiveSse = live, checkContentHash = true, nowMs = now * minute)
        return SyncPolicy.shouldApplyTile(action, 0, targetHires3d = true, visitSeenMs = visit, tileModifiedMs = modified * minute, tileHash24 = 1, isLiveSse = live, changedAfterMs = changedAfter * minute, nowMs = now * minute)
    }

    @Test
    fun `a tile with a date goes by its date`() {
        assertTrue(writes(modified = 103))
        assertFalse(writes(modified = 101))
        assertFalse(writes(modified = 90))
    }

    @Test
    fun `a tile without a date needs BlueMap to have drawn it since you were there`() {
        assertTrue(writes(changedAfter = 150, live = true), "told of after the visit")
        assertFalse(writes(changedAfter = 99, live = true), "told of before the visit, written late")
        assertTrue(writes(changedAfter = 100), "as recorded when you left, not now")
        assertFalse(writes(changedAfter = 95), "you were there after it was last as recorded")
        assertFalse(writes(), "nothing remembered to compare with")
        assertFalse(writes(live = true))
        // Tiles over one chunk: an old date on one says nothing against the news of the other.
        assertTrue(writes(modified = 90, changedAfter = 150))
        assertFalse(writes(modified = 90, changedAfter = 99))
    }

    @Test
    fun `BlueMap drawing what was saved before you left is waited out, and the tile looked at again after`() {
        val visit = 100 * minute
        assertFalse(writes(changedAfter = 101, now = 101, live = true))
        assertFalse(writes(changedAfter = 101, now = 109, live = true))
        assertTrue(writes(changedAfter = 101, now = 110, live = true))
        assertEquals(110 * minute, SyncPolicy.lookAgainAt(visit, 101 * minute, 101 * minute))
        assertEquals(0L, SyncPolicy.lookAgainAt(visit, 101 * minute, 110 * minute))
        assertEquals(0L, SyncPolicy.lookAgainAt(visit, 99 * minute, 101 * minute))
        assertEquals(0L, SyncPolicy.lookAgainAt(0L, 99 * minute, 101 * minute))
    }

    @Test
    fun `trying a tile again keeps when BlueMap told of it, and only news makes it newer`() {
        val queue = SyncIndex.DebounceQueue()
        queue.mark(1, 2, 1_000L)
        queue.mark(1, 2, 3_000L)
        assertEquals(1 to 2, queue.pollReady(20_000L, 10_000L, 25_000L))
        assertEquals(3_000L, queue.polledSaidAt)
        queue.again(1, 2, saidAt = 3_000L, atMs = 600_000L)
        assertNull(queue.pollReady(500_000L, 10_000L, 25_000L))
        assertEquals(1 to 2, queue.pollReady(610_000L, 10_000L, 25_000L))
        assertEquals(3_000L, queue.polledSaidAt)
        queue.mark(1, 2, 700_000L)
        queue.again(1, 2, saidAt = 3_000L, atMs = 700_000L)
        assertEquals(1 to 2, queue.pollReady(710_000L, 10_000L, 25_000L))
        assertEquals(700_000L, queue.polledSaidAt)
    }

    @Test
    fun `TransferTracker waits for every piece before completing shared tiles and reaching 100 percent`() {
        val tile = 0 to 0
        val pieces = listOf(setOf(tile), setOf(tile), setOf(tile), setOf(tile))
        val tracker = TransferTracker(
            hiresPieceTiles = emptyList(),
            surfacePieceTiles = pieces,
            seedHiresAvg = 200_000L,
            seedSurfaceAvg = 64_000L,
        )
        assertEquals(1, tracker.totalTiles)
        assertEquals(0, tracker.doneTiles)
        assertEquals(0f, tracker.progress)
        assertEquals(64_000L, tracker.estimatedTotalBytes)

        tracker.surface.record(tile, 48_000L)
        assertEquals(0, tracker.doneTiles)
        assertEquals(48_000L, tracker.downloadedBytes)
        assertEquals(48_000L, tracker.estimatedTotalBytes)
        assertEquals(0f, tracker.progress)

        tracker.surface.finishPiece(pieces[0])
        assertEquals(0, tracker.doneTiles)
        assertEquals(0.25f, tracker.progress, 0.0001f)

        tracker.surface.finishPiece(pieces[1])
        tracker.surface.finishPiece(pieces[2])
        assertEquals(0, tracker.doneTiles)
        assertEquals(0.75f, tracker.progress, 0.0001f)

        tracker.surface.finishPiece(pieces[3])
        assertEquals(1, tracker.doneTiles)
        assertEquals(1f, tracker.progress, 0.0001f)
        assertEquals(48_000L, tracker.estimatedTotalBytes)
    }

    @Test
    fun `TransferTracker tracks hybrid 3D and surface pieces monotonically without double-counting fetched tiles`() {
        val h0 = 0 to 0
        val h1 = 1 to 0
        val s0 = 10 to 0
        val tracker = TransferTracker(
            hiresPieceTiles = listOf(setOf(h0), setOf(h0, h1)),
            surfacePieceTiles = listOf(setOf(s0), setOf(s0)),
            seedHiresAvg = 200_000L,
            seedSurfaceAvg = 50_000L,
        )
        assertEquals(3, tracker.totalTiles)
        assertEquals(450_000L, tracker.estimatedTotalBytes)

        tracker.hires.record(h0, 150_000L)
        assertEquals(350_000L, tracker.estimatedTotalBytes)
        tracker.hires.finishPiece(setOf(h0))
        assertEquals(0, tracker.doneTiles)
        assertEquals(0.25f, tracker.progress, 0.0001f)
        assertEquals(350_000L, tracker.estimatedTotalBytes)

        tracker.hires.record(h1, 250_000L)
        tracker.hires.finishPiece(setOf(h0, h1))
        assertEquals(2, tracker.doneTiles)
        assertEquals(0.5f, tracker.progress, 0.0001f)
        assertEquals(450_000L, tracker.estimatedTotalBytes)

        tracker.surface.record(s0, 30_000L)
        tracker.surface.finishPiece(setOf(s0))
        assertEquals(2, tracker.doneTiles)
        assertEquals(0.75f, tracker.progress, 0.0001f)

        tracker.surface.finishPiece(setOf(s0))
        assertEquals(3, tracker.doneTiles)
        assertEquals(1f, tracker.progress, 0.0001f)
        assertEquals(430_000L, tracker.downloadedBytes)
        assertEquals(430_000L, tracker.estimatedTotalBytes)
    }

    @Test
    fun `orderSurfacePiecesByTile visits every piece once and keeps each surface tile contiguous`() {
        val tileSize = 512
        val pieces = ArrayList<Pair<Int, Int>>()
        for (bx in -8..7) for (bz in -8..7) pieces += bx to bz

        val ordered = orderSurfacePiecesByTile(pieces, tileSize, centreChunkX = 0, centreChunkZ = 0)
        assertEquals(pieces.size, ordered.size)
        assertEquals(pieces.toSet(), ordered.toSet())

        val seenTiles = HashSet<Pair<Int, Int>>()
        var currentTile: Pair<Int, Int>? = null
        for ((bx, bz) in ordered) {
            val tx = Math.floorDiv(bx * 64 + 32, tileSize)
            val tz = Math.floorDiv(bz * 64 + 32, tileSize)
            val tile = tx to tz
            if (tile != currentTile) {
                assertTrue(seenTiles.add(tile), "Tile $tile appeared non-contiguously in surface piece order")
                currentTile = tile
            }
        }
    }

    @Test
    fun `SyncIndex save ignores RejectedExecutionException when session IO executor is shut down`(@TempDir folder: Path) {
        val executor = Executors.newSingleThreadExecutor()
        val index = SyncIndex(folder, executor)
        index.put(Config.OVERWORLD, 1, 2, 0x123456, 10, hires3d = true)
        executor.shutdownNow()
        index.save()
    }

    @Test
    fun `VisitLog save survives a closed session and keeps what it could not write`(@TempDir folder: Path) {
        var open = false
        val visits = VisitLog(folder, { if (open) it.run() else throw java.util.concurrent.RejectedExecutionException() })
        visits.record("minecraft:overworld", 1, 2, 30)
        visits.record("minecraft:the_nether", 3, 4, 40)
        visits.save()
        open = true
        visits.save()
        val reloaded = VisitLog(folder, Direct())
        assertEquals(30, reloaded.lastSeen("minecraft:overworld", 1, 2))
        assertEquals(40, reloaded.lastSeen("minecraft:the_nether", 3, 4))
    }

    @Test
    fun `live 3D changes still waiting are known when the job ends, with when BlueMap told of them`() {
        val queue = SyncIndex.DebounceQueue()
        queue.mark(1, 1, 1_000L)
        queue.mark(2, 2, 2_000L)
        assertEquals(1 to 1, queue.pollReady(11_000L, 10_000L, 25_000L))
        // Held for ten minutes: still the news of then.
        queue.again(1, 1, queue.polledSaidAt, 600_000L)
        assertEquals(mapOf((2 to 2) to 2_000L, (1 to 1) to 1_000L), queue.waiting())
        assertTrue(queue.contains(1 to 1))
        assertFalse(queue.contains(3 to 3))
    }

    @Test
    fun `WorldMapSyncPolicy protects recent visits, leaves explored ground alone, and gates external chunks`() {
        val now = 10_000_000L
        val recentVisit = now - 30_000L
        val oldVisit = now - 600_000L
        val syncedPacked = SyncIndex.pack(hash24 = 0xABCDEF, maxSectionOffset = 0, hires3d = false)

        assertEquals(
            WorldMapSyncPolicy.ChunkAction.SKIP,
            WorldMapSyncPolicy.planChunk(true, syncedPacked = 0, isExternal = false, isBlueMaps = false, visitSeenMs = 0L, coverBeforeMs = 0L, preferBlueMap = true, isLiveSse = true, checkContentHash = true, nowMs = now),
        )
        assertEquals(
            WorldMapSyncPolicy.ChunkAction.SKIP,
            WorldMapSyncPolicy.planChunk(false, syncedPacked = 0, isExternal = false, isBlueMaps = false, visitSeenMs = recentVisit, coverBeforeMs = 0L, preferBlueMap = true, isLiveSse = true, checkContentHash = false, nowMs = now),
        )

        // Ground you explored stays, whatever BlueMap says of its age.
        for (live in listOf(false, true)) assertEquals(
            WorldMapSyncPolicy.ChunkAction.FILL_EMPTY,
            WorldMapSyncPolicy.planChunk(false, syncedPacked = 0, isExternal = false, isBlueMaps = false, visitSeenMs = oldVisit, coverBeforeMs = 0L, preferBlueMap = false, isLiveSse = live, checkContentHash = false, nowMs = now),
        )

        assertEquals(
            WorldMapSyncPolicy.ChunkAction.REPLACE,
            WorldMapSyncPolicy.planChunk(false, syncedPacked = 0, isExternal = false, isBlueMaps = false, visitSeenMs = oldVisit, coverBeforeMs = 0L, preferBlueMap = true, isLiveSse = false, checkContentHash = false, nowMs = now),
        )
        assertEquals(
            WorldMapSyncPolicy.ChunkAction.REPLACE,
            WorldMapSyncPolicy.planChunk(false, syncedPacked = 0, isExternal = true, isBlueMaps = false, visitSeenMs = 1_000L, coverBeforeMs = 2_000L, preferBlueMap = false, isLiveSse = false, checkContentHash = false, nowMs = now),
        )

        val syncedAction = WorldMapSyncPolicy.planChunk(false, syncedPacked = syncedPacked, isExternal = false, isBlueMaps = false, visitSeenMs = 0L, coverBeforeMs = 0L, preferBlueMap = false, isLiveSse = true, checkContentHash = false, nowMs = now)
        assertEquals(WorldMapSyncPolicy.ChunkAction.REPLACE, syncedAction)
        assertNull(WorldMapSyncPolicy.resolveWrite(syncedAction, syncedPacked, tileHash24 = 0xABCDEF))
        assertEquals(
            WorldMapSyncPolicy.WriteMode.REPLACE,
            WorldMapSyncPolicy.resolveWrite(syncedAction, syncedPacked, tileHash24 = 0x111111),
        )

        assertEquals(
            WorldMapSyncPolicy.ChunkAction.SKIP,
            WorldMapSyncPolicy.planChunk(false, syncedPacked = 0, isExternal = true, isBlueMaps = false, visitSeenMs = 0L, coverBeforeMs = 0L, preferBlueMap = false, isLiveSse = false, checkContentHash = false, nowMs = now),
        )
        val extLive = WorldMapSyncPolicy.planChunk(false, syncedPacked = 0, isExternal = true, isBlueMaps = false, visitSeenMs = 0L, coverBeforeMs = 0L, preferBlueMap = false, isLiveSse = true, checkContentHash = false, nowMs = now)
        assertEquals(WorldMapSyncPolicy.ChunkAction.FILL_EMPTY, extLive)
        assertEquals(WorldMapSyncPolicy.WriteMode.FILL_EMPTY, WorldMapSyncPolicy.resolveWrite(extLive, 0, tileHash24 = 0x2))
    }

    @Test
    fun `WorldMapPatchQueue coalesces same-region patches, preserves replace over fillEmpty, and copies 1px N-W border`() {
        fun makePatch(cx: Int, cz: Int, colour: Int, height: Short, replaceChunk: Boolean, hash: Int): WorldMapLivePatch {
            val picture = BlueMapPicture.RegionPicture(0, 0)
            val x0 = cx * 16
            val z0 = cz * 16
            for (z in maxOf(0, z0 - 1) until z0 + 16) {
                for (x in maxOf(0, x0 - 1) until x0 + 16) {
                    val i = z * BlueMapPicture.REGION + x
                    picture.colour[i] = colour
                    picture.height[i] = height
                }
            }
            val fillEmpty = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
            val replace = BitSet(WorldMapLivePatch.CHUNKS_PER_REGION)
            val hashes = IntArray(WorldMapLivePatch.CHUNKS_PER_REGION)
            val idx = cz * 32 + cx
            if (replaceChunk) replace.set(idx) else fillEmpty.set(idx)
            hashes[idx] = hash
            return WorldMapLivePatch(null, Config.OVERWORLD, 0, 0, picture, fillEmpty, replace, hashes)
        }

        val queue = WorldMapPatchQueue(maxQueued = 2)
        val first = makePatch(cx = 1, cz = 1, colour = 0xFF112233.toInt(), height = 64, replaceChunk = false, hash = 0x101010)
        val second = makePatch(cx = 1, cz = 1, colour = 0xFF445566.toInt(), height = 70, replaceChunk = true, hash = 0x202020)
        val third = makePatch(cx = 5, cz = 4, colour = 0xFF778899.toInt(), height = 80, replaceChunk = false, hash = 0x303030)

        queue.enqueue(first)
        queue.enqueue(second)
        queue.enqueue(third)
        assertEquals(1, queue.size())
        assertFalse(queue.isFull())

        val otherRegion = WorldMapLivePatch(
            null, Config.OVERWORLD, 1, 0, BlueMapPicture.RegionPicture(1, 0),
            BitSet(WorldMapLivePatch.CHUNKS_PER_REGION), BitSet(WorldMapLivePatch.CHUNKS_PER_REGION), IntArray(WorldMapLivePatch.CHUNKS_PER_REGION),
        )
        queue.enqueue(otherRegion)
        assertTrue(queue.isFull())

        val merged = queue.poll()!!
        val idx1 = 1 * 32 + 1
        val idx3 = 4 * 32 + 5
        assertFalse(merged.fillEmpty.get(idx1))
        assertTrue(merged.replace.get(idx1))
        assertEquals(0x202020, merged.hashes[idx1])
        assertTrue(merged.fillEmpty.get(idx3))
        assertEquals(0x303030, merged.hashes[idx3])
        assertEquals(0xFF445566.toInt(), merged.picture.colour[16 * BlueMapPicture.REGION + 16])
        assertEquals(70.toShort(), merged.picture.height[16 * BlueMapPicture.REGION + 16])
        assertEquals(0xFF112233.toInt(), merged.picture.colour[15 * BlueMapPicture.REGION + 15])
        assertEquals(0xFF778899.toInt(), merged.picture.colour[(4 * 16 - 1) * BlueMapPicture.REGION + 5 * 16])
        assertEquals(0xFF778899.toInt(), merged.picture.colour[(4 * 16) * BlueMapPicture.REGION + (5 * 16 - 1)])
        assertEquals(listOf(0 * 8 + 0, 1 * 8 + 1), merged.targetTileChunks().toList())
    }

    @Test
    fun `SyncIndex with worldmap-sync prefix persists separately from voxy-sync`(@TempDir folder: Path) {
        val voxyIndex = SyncIndex(folder, Direct(), prefix = "voxy-sync")
        val wmIndex = SyncIndex(folder, Direct(), prefix = "worldmap-sync")
        voxyIndex.put(Config.OVERWORLD, 2, 3, hash24 = 0x111111, maxSectionOffset = 8, hires3d = true)
        wmIndex.put(Config.OVERWORLD, 2, 3, hash24 = 0x222222, maxSectionOffset = 0, hires3d = false)
        voxyIndex.save()
        wmIndex.save()

        val reloadedVoxy = SyncIndex(folder, Direct(), prefix = "voxy-sync")
        val reloadedWm = SyncIndex(folder, Direct(), prefix = "worldmap-sync")
        assertEquals(0x111111, SyncIndex.hashOf(reloadedVoxy.get(Config.OVERWORLD, 2, 3)))
        assertTrue(SyncIndex.isHires3d(reloadedVoxy.get(Config.OVERWORLD, 2, 3)))
        assertEquals(0x222222, SyncIndex.hashOf(reloadedWm.get(Config.OVERWORLD, 2, 3)))
        assertFalse(SyncIndex.isHires3d(reloadedWm.get(Config.OVERWORLD, 2, 3)))
    }

    @Test
    fun `SyncIndex count stays exact across transitions, reload, and repeated queries in O(1)`(@TempDir folder: Path) {
        val index = SyncIndex(folder, Direct())
        assertEquals(0, index.count(Config.OVERWORLD))
        assertEquals(0, index.countHires3d(Config.OVERWORLD))

        // Unknown / external removals and marks do not underflow or increment counts.
        index.remove(Config.OVERWORLD, 0, 0)
        index.markExternal(Config.OVERWORLD, 0, 0)
        assertEquals(0, index.count(Config.OVERWORLD))
        index.markExternal(Config.OVERWORLD, 0, 0)
        index.remove(Config.OVERWORLD, 0, 0)
        assertEquals(0, index.count(Config.OVERWORLD))

        // Overwriting EXTERNAL with a synced entry increments count.
        index.markExternal(Config.OVERWORLD, 1, 0)
        index.put(Config.OVERWORLD, 1, 0, hash24 = 1, maxSectionOffset = 4, hires3d = false)
        assertEquals(1, index.count(Config.OVERWORLD))
        assertEquals(0, index.countHires3d(Config.OVERWORLD))

        // Overwriting same quality, upgrading to 3D, and downgrading keep count unchanged.
        index.put(Config.OVERWORLD, 1, 0, hash24 = 2, maxSectionOffset = 4, hires3d = false)
        assertEquals(1, index.count(Config.OVERWORLD))
        index.put(Config.OVERWORLD, 1, 0, hash24 = 3, maxSectionOffset = 8, hires3d = true)
        assertEquals(1, index.count(Config.OVERWORLD))
        assertEquals(1, index.countHires3d(Config.OVERWORLD))
        index.put(Config.OVERWORLD, 1, 0, hash24 = 4, maxSectionOffset = 5, hires3d = false)
        assertEquals(1, index.count(Config.OVERWORLD))
        assertEquals(0, index.countHires3d(Config.OVERWORLD))

        // markExternal and remove on synced entries decrement both counts accurately.
        index.put(Config.OVERWORLD, 2, 0, hash24 = 5, maxSectionOffset = 9, hires3d = true)
        index.put(Config.OVERWORLD, 3, 0, hash24 = 6, maxSectionOffset = 9, hires3d = true)
        assertEquals(3, index.count(Config.OVERWORLD))
        assertEquals(2, index.countHires3d(Config.OVERWORLD))

        index.markExternal(Config.OVERWORLD, 2, 0)
        assertEquals(2, index.count(Config.OVERWORLD))
        assertEquals(1, index.countHires3d(Config.OVERWORLD))
        index.remove(Config.OVERWORLD, 3, 0)
        assertEquals(1, index.count(Config.OVERWORLD))
        assertEquals(0, index.countHires3d(Config.OVERWORLD))

        // Reload initializes both counts from disk.
        index.put(Config.OVERWORLD, 4, 0, hash24 = 7, maxSectionOffset = 10, hires3d = true)
        index.save()
        val reloaded = SyncIndex(folder, Direct())
        assertEquals(2, reloaded.count(Config.OVERWORLD))
        assertEquals(1, reloaded.countHires3d(Config.OVERWORLD))

        // Bulk O(1) check: 50,000 entries queried 5,000 times must stay exact and fast.
        val large = SyncIndex(folder.resolve("large"), Direct())
        for (i in 0 until 50_000) {
            large.put(Config.OVERWORLD, i, 0, hash24 = i and 0xFFFFFF, maxSectionOffset = 1, hires3d = false)
        }
        val startedNs = System.nanoTime()
        var sum = 0L
        repeat(5_000) { sum += large.count(Config.OVERWORLD) }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        assertEquals(50_000L * 5_000L, sum)
        assertTrue(elapsedMs < 1_000L, "Expected O(1) count queries to finish in <1000ms, took ${elapsedMs}ms")
    }

    @Test
    fun `DebounceQueue size tracks marks, coalescing, polling, and clear`() {
        val queue = SyncIndex.DebounceQueue()
        assertEquals(0, queue.size())
        queue.mark(1, 2, 1_000L)
        assertEquals(1, queue.size())
        queue.mark(1, 2, 2_000L)
        assertEquals(1, queue.size())
        queue.mark(3, 4, 2_000L)
        assertEquals(2, queue.size())
        assertEquals(1 to 2, queue.pollReady(20_000L, debounceMs = 10_000L, maxWaitMs = 30_000L))
        assertEquals(1, queue.size())
        assertNull(queue.pollReady(2_500L, debounceMs = 10_000L, maxWaitMs = 30_000L))
        assertEquals(1, queue.size())
        queue.clear()
        assertEquals(0, queue.size())

        // Put back to be tried again: it waits like any other.
        queue.mark(1, 1, nowMs = 0L)
        assertEquals(1 to 1, queue.pollReady(nowMs = 60_000L, debounceMs = 1_000L, maxWaitMs = 1_000L))
        assertEquals(0, queue.size())
        queue.again(1, 1, saidAt = 0L, atMs = 70_000L)
        assertEquals(1, queue.size())
    }

    @Test
    fun `CachedText caches within TTL including empty strings and handles negative clocks`() {
        var nowNs = -1_000_000_000L
        var calls = 0
        val replies = ArrayDeque(listOf("", "first", "second"))
        val cached = CachedText(
            read = {
                calls++
                replies.removeFirst()
            },
            ttlNs = 50_000_000L,
            clock = { nowNs },
        )

        assertEquals("", cached.get())
        assertEquals(1, calls)
        nowNs += 49_999_999L
        assertEquals("", cached.get())
        assertEquals(1, calls)

        nowNs += 1L
        assertEquals("first", cached.get())
        assertEquals(2, calls)
        nowNs += 10_000_000L
        assertEquals("first", cached.get())
        assertEquals(2, calls)

        nowNs += 40_000_000L
        assertEquals("second", cached.get())
        assertEquals(3, calls)
    }

    @Test
    fun `ground counts as new as your visit, or as what the server sent and what BlueMap can be behind`() {
        val grace = SyncPolicy.UNDATED_GRACE_MS
        assertEquals(0L, SyncPolicy.seenOrSent(0L, 0L))
        assertEquals(5_000L, SyncPolicy.seenOrSent(5_000L, 0L))
        assertEquals(1_000L + grace, SyncPolicy.seenOrSent(5_000L, 1_000L))
        assertEquals(2 * grace, SyncPolicy.seenOrSent(2 * grace, 1_000L))
    }

    @Test
    fun `only ground you explored that is due asks for tiles downloaded since`() {
        val grace = SyncPolicy.UNDATED_GRACE_MS
        val now = 10 * grace
        fun chunk(x: Int, action: SyncPolicy.ChunkAction, seen: Long) = SyncChunk(ChunkPos(x, 0), action, 0, seen)
        val newer = SyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER
        assertEquals(0L, SyncPolicy.downloadedFrom(emptyList(), now) { now })
        val planned = listOf(
            chunk(0, newer, grace), chunk(1, newer, 2 * grace),
            // Land not explored, land never seen, and land seen too short a time ago.
            chunk(2, SyncPolicy.ChunkAction.FILL_EMPTY, 5 * grace), chunk(3, newer, 0L), chunk(4, newer, now - 1),
        )
        assertEquals(3 * grace, SyncPolicy.downloadedFrom(planned, now) { now })
        // BlueMap is not known to have drawn any of it since.
        assertEquals(0L, SyncPolicy.downloadedFrom(planned, now) { 0L })
    }

    @Test
    fun `what is looked at while a copy is put back is out of date`(@TempDir folder: Path) {
        val index = SyncIndex(folder, Runnable::run)
        var during = -1
        index.rewrite { during = index.rewrites }
        assertEquals(0, during)
        assertEquals(1, index.rewrites)
        runCatching { index.rewrite { error("could not be written") } }
        assertEquals(2, index.rewrites, "some of it may have been written")
    }
}
