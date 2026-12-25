package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.overlay.XaeroUnshowableRegions
import com.skystormer.skysmapexposer.tiles.Eviction
import com.skystormer.skysmapexposer.tiles.FramePacer
import com.skystormer.skysmapexposer.tiles.TileCache
import com.skystormer.skysmapexposer.tiles.TileFile
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.tiles.TileStore
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrainPlan
import com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.BitSet
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

/** BlueMap tiles in memory and on disk: bad replies, empty tiles, and what is let go of when. */
class TileCacheTest {

    /** Runs everything at once on the calling thread, so a load is finished when [TileStore.get] returns. */
    private class Direct : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() {}
        override fun shutdownNow() = mutableListOf<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    /** Never runs anything: what it is given stays on its way. */
    private class Never : AbstractExecutorService() {
        override fun execute(command: Runnable) {}
        override fun shutdown() {}
        override fun shutdownNow() = mutableListOf<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private class Deferred : AbstractExecutorService() {
        private val waiting = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { waiting.add(command) }
        fun runNext() { waiting.remove().run() }
        override fun shutdown() {}
        override fun shutdownNow() = waiting.toMutableList()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    /** With an [etag], a request that sends it back is answered 304. */
    private class Reply(val status: Int, val body: ByteArray = ByteArray(0), val etag: String? = null)

    private lateinit var server: HttpServer
    private val replies = HashMap<String, Reply>()
    private val tileRequests = AtomicInteger()
    private var checkMinutes = 0
    private var hardHours = 0
    private val plainRequests = AtomicInteger()
    private val revalidationRequests = AtomicInteger()
    private val onNextTileRequest = AtomicReference<(() -> Unit)?>()

    private val key = TileStore.Key("world", 1, 0, 0)
    private val tilePath = "/" + BlueMap.tilePath("world", 1, 0, 0)
    private val settingsPath = "/maps/world/settings.json"

    @BeforeEach
    fun start() {
        checkMinutes = Config.tileCheckMinutes
        hardHours = Config.fullDownloadHours
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val asked = exchange.requestHeaders.getFirst("If-None-Match")
            if (path == tilePath) {
                tileRequests.incrementAndGet()
                if (asked == null) plainRequests.incrementAndGet()
                if (exchange.requestHeaders.getFirst("Cache-Control") == "no-cache") revalidationRequests.incrementAndGet()
                onNextTileRequest.getAndSet(null)?.invoke()
            }
            val reply = synchronized(replies) { replies[path] } ?: Reply(404)
            if (reply.etag != null && asked == reply.etag) {
                exchange.sendResponseHeaders(304, -1)
                exchange.close()
                return@createContext
            }
            reply.etag?.let { exchange.responseHeaders.add("ETag", it) }
            exchange.sendResponseHeaders(reply.status, if (reply.body.isEmpty()) -1 else reply.body.size.toLong())
            if (reply.body.isNotEmpty()) exchange.responseBody.use { it.write(reply.body) }
            exchange.close()
        }
        server.start()
        serve(settingsPath, Reply(200, """{"lowres":{"tileSize":[4,4],"lodFactor":5,"lodCount":3}}""".toByteArray()))
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        Config.tileCheckMinutes = checkMinutes
        Config.fullDownloadHours = hardHours
    }

    private fun serve(path: String, reply: Reply) = synchronized(replies) { replies[path] = reply }

    private fun blueMap() = BlueMap("http://127.0.0.1:${server.address.port}/")

    /** A BlueMap tile 4 blocks a side: 5 × 10 pixels, colours over heights. */
    private fun png(colour: Int = 0xFF336699.toInt()): ByteArray {
        val image = BufferedImage(5, 10, BufferedImage.TYPE_INT_ARGB)
        for (z in 0 until 5) for (x in 0 until 5) image.setRGB(x, z, colour)
        for (z in 5 until 10) for (x in 0 until 5) image.setRGB(x, z, 0xFF000040.toInt())
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun picture(folder: Path) = folder.resolve("world/1/0_0.smet")

    /** A tile 4 blocks a side on ground rising 3 blocks a block southwards, its first row at world row [row]. */
    private fun sloped(row: Int): ByteArray {
        val image = BufferedImage(5, 10, BufferedImage.TYPE_INT_ARGB)
        for (z in 0 until 5) for (x in 0 until 5) {
            image.setRGB(x, z, 0xFF336699.toInt())
            image.setRGB(x, 5 + z, (0xFF shl 24) or (64 + (row + z) * 3))
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun `a tile lit before the one north of it arrived is lit again when it does, and an older cache file is fetched again`(@TempDir folder: Path) {
        val south = key.copy(z = 1)
        serve("/" + BlueMap.tilePath("world", 1, 0, 1), Reply(200, sloped(4)))
        serve(tilePath, Reply(200, sloped(0)))
        val store = TileStore(blueMap(), folder, Direct())
        store.get(south, 1, 4)
        val southFile = folder.resolve("world/1/0_1.smet")
        assertEquals(TileFile.NO_NEIGHBOURS, TileFile.header(southFile).lit)
        val alone = TileFile.pixels(southFile, 1)!!

        store.get(key, 1, 4)
        assertEquals(listOf(TileFile.header(picture(folder)).hash, "", ""), TileFile.header(southFile).lit)
        val relit = TileFile.pixels(southFile, 1)!!
        assertTrue((0 until 4).all { alone[it] != relit[it] }, "its first row lit as the slope it is on")
        for (i in 4 until 16) assertEquals(alone[i], relit[i], "the rest as it was")
        val requests = tileRequests.get()
        store.get(south, 1, 4)
        assertEquals(requests, tileRequests.get(), "lit again from the file, not fetched again")

        // A file from before the edges were lit: fetched again and made anew.
        val older = folder.resolve("world/1/2_0.smet")
        java.io.DataOutputStream(Files.newOutputStream(older)).use { it.writeInt(TileFile.MAGIC); it.writeInt(TileFile.VERSION - 1) }
        serve("/" + BlueMap.tilePath("world", 1, 2, 0), Reply(200, png()))
        assertEquals(TileStore.State.READY, store.get(key.copy(x = 2), 1, 4).state)
        assertEquals(TileFile.VERSION, java.io.DataInputStream(Files.newInputStream(older)).use { it.readInt(); it.readInt() })
    }

    @Test
    fun `a junk 200 reply is not cached, and a later good one loads`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, "<html>Cloudflare says hello</html>".toByteArray()))
        val first = TileStore(blueMap(), folder, Direct()).get(key, 1, 4)
        assertEquals(TileStore.State.FAILED, first.state)
        assertFalse(Files.exists(picture(folder)))

        serve(tilePath, Reply(200, png()))
        val second = TileStore(blueMap(), folder, Direct()).get(key, 1, 4)
        assertEquals(TileStore.State.READY, second.state)
        assertTrue(Files.exists(picture(folder)))
    }

    @Test
    fun `a saved picture that no longer reads is fetched again`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        TileStore(blueMap(), folder, Direct()).get(key, 1, 4)
        Files.writeString(picture(folder), "half a file")
        val requests = tileRequests.get()
        val tile = TileStore(blueMap(), folder, Direct()).get(key, 1, 4)
        assertEquals(TileStore.State.READY, tile.state)
        assertEquals(requests + 1, tileRequests.get())
        assertTrue(Files.size(picture(folder)) > 20)
    }

    @Test
    fun `a failed texture read preserves the current tile and even unchanged server bytes repair it`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)
        val before = tile.contentVersion
        val present = tile.present
        Files.writeString(picture(folder), "damaged cached picture")
        store.requestFactor(tile, 1)

        assertEquals(TileStore.State.READY, tile.state)
        assertEquals(before, tile.contentVersion)
        assertEquals(present, tile.present)
        assertTrue(store.checkDespiteIndex(key, 0))

        // This is the same PNG and the old hash still matches, but the file needs rebuilding.
        store.refreshForPreparation(key, 1, 4) { false }
        store.requestFactor(tile, 1)
        assertTrue(store.hasUploadWaiting(tile, 1))
        assertEquals(0L, tile.failedAt)
    }

    @Test
    fun `preparation keeps the previous index while a temporarily empty response is unconfirmed`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)
        serve(tilePath, Reply(204))
        assertEquals(tile.present, store.refreshForPreparation(key, 1, 4) { false })
        assertEquals(TileStore.State.READY, tile.state)
    }

    @Test
    fun `a tile BlueMap empties loses its picture on the second check, and is then left alone`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        Config.tileCheckMinutes = 0
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)
        assertEquals(TileStore.State.READY, tile.state)

        serve(tilePath, Reply(204))
        Thread.sleep(5)
        store.get(key, 1, 4) // first "empty": the picture stays
        assertEquals(TileStore.State.READY, tile.state)
        assertTrue(Files.exists(picture(folder)))
        Thread.sleep(5)
        store.get(key, 1, 4) // second: it goes
        assertEquals(TileStore.State.EMPTY, tile.state)
        assertFalse(Files.exists(picture(folder)))

        Config.tileCheckMinutes = 15
        val requests = tileRequests.get()
        repeat(20) { store.get(key, 1, 4) }
        assertEquals(requests, tileRequests.get(), "an empty tile is asked about every frame")
    }

    @Test
    fun `a 404 is only believed while the map's settings load`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        Config.tileCheckMinutes = 0
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)

        // BlueMap down behind a proxy: every tile 404, and its settings too.
        serve(tilePath, Reply(404))
        serve(settingsPath, Reply(502))
        repeat(3) { Thread.sleep(5); store.get(key, 1, 4) }
        assertEquals(TileStore.State.READY, tile.state)
        assertTrue(Files.exists(picture(folder)))

        // A real 404 with BlueMap up: empty, from a fresh load.
        val fresh = TileStore(blueMap(), folder.resolve("other"), Direct())
        serve(settingsPath, Reply(200, """{"lowres":{"tileSize":[4,4],"lodFactor":5,"lodCount":3}}""".toByteArray()))
        assertEquals(TileStore.State.EMPTY, fresh.get(key, 1, 4).state)
    }

    @Test
    fun `a failed check still counts as checked`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        Config.tileCheckMinutes = 1
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)
        tile.checkedAt = 0 // due for a check
        serve(tilePath, Reply(500))
        store.get(key, 1, 4)
        val requests = tileRequests.get()
        repeat(20) { store.get(key, 1, 4) }
        assertEquals(requests, tileRequests.get())
        assertEquals(TileStore.State.READY, tile.state)
    }

    @Test
    fun `a 304 downloads nothing and keeps the tile, and a changed tile is rebuilt`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png(), etag = "\"one\""))
        Config.tileCheckMinutes = 0
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)
        val built = Files.readAllBytes(picture(folder))
        val plain = plainRequests.get()
        repeat(3) { store.get(key, 1, 4) }
        assertEquals(plain, plainRequests.get(), "a check downloaded the tile")
        assertEquals(TileStore.State.READY, tile.state)
        assertTrue(built.contentEquals(Files.readAllBytes(picture(folder))))

        // Used as an index ([TileIndex]): what it said of the finer tiles goes with its old picture.
        tile.finerPresence = ByteArray(1) { 1 }
        serve(tilePath, Reply(200, png(0xFF993366.toInt()), etag = "\"two\""))
        store.get(key, 1, 4)
        assertFalse(built.contentEquals(Files.readAllBytes(picture(folder))), "the change was not taken")
        assertNull(tile.finerPresence, "an index tile kept answers read off its old picture")
        // Flat ground at height 64 (0x40), lit as Xaero lights it.
        val lit = TilePixels.xaeroLight(64, 64, 64)
        val expected = listOf(0x99, 0x33, 0x66).map { (it * lit).toInt().coerceAtMost(255) }.let { (r, g, b) -> (r shl 16) or (g shl 8) or b }
        assertEquals(expected, TileFile.pixels(picture(folder), 1)!![0] and 0xFFFFFF)
    }

    @Test
    fun `the hard refresh downloads even when checks say unchanged`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png(), etag = "\"one\""))
        Config.tileCheckMinutes = 0
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)
        val plain = plainRequests.get()
        tile.hardAt = System.currentTimeMillis() - (Config.fullDownloadHours * 3_600_000L * (1 + TileStore.Schedule.SPREAD)).toLong() - 1
        store.get(key, 1, 4)
        assertEquals(plain + 1, plainRequests.get())
        // The refresh button: whole downloads again, as they are drawn, for tiles already in memory.
        store.refreshVisible(System.currentTimeMillis() + 1)
        val view = store.visibleRefresh(true, "world") { 0..0 to 0..0 }!!
        store.get(key, 1, 4, mayCheck = false, refreshBefore = view.cutoff(key))
        assertEquals(plain + 2, plainRequests.get())
        assertEquals(1, revalidationRequests.get())
        val panned = store.visibleRefresh(true, "world") { 1..1 to 1..1 }!!
        assertEquals(0L, panned.cutoff(key.copy(x = 1, z = 1)))
    }

    @Test
    fun `live events are lazy, coalesce, and survive a request already under way`(@TempDir folder: Path) {
        Config.tileCheckMinutes = 60
        Config.fullDownloadHours = 0
        val store = TileStore(blueMap(), folder, Direct())
        // Live downloads of one tile are spaced out; that is tested on its own (AuditFollowUpTest).
        store.liveRepeatMs = 0
        serve(tilePath, Reply(200, png(), etag = "\"first\""))
        val tile = store.get(key, 1, 4)
        val version = tile.contentVersion
        repeat(5) { store.invalidate(key) }
        assertTrue(store.isRevalidating(key, 0))
        assertEquals(1, tileRequests.get(), "invalidations downloaded an unseen tile")

        serve(tilePath, Reply(200, png(0xFF993366.toInt()), etag = "\"first\""))
        onNextTileRequest.set { store.invalidate(key) }
        store.get(key, 1, 4, mayCheck = false)
        assertEquals(1, revalidationRequests.get())
        assertTrue(tile.contentVersion > version, "the old validator hid the changed bytes")
        val changedVersion = tile.contentVersion
        assertTrue(store.checkDespiteIndex(key, 0), "the coarse index can still be catching up")
        assertTrue(store.isRevalidating(key, 0), "the event arriving in flight should still be pending")

        repeat(5) { store.get(key, 1, 4, mayCheck = false) }
        assertEquals(2, revalidationRequests.get(), "the event arriving in flight was lost or replayed")
        assertEquals(changedVersion, tile.contentVersion, "unchanged bytes should leave the drawing alone")
        assertTrue(store.checkDespiteIndex(key, 0), "the fine tile disappeared before the index was updated")
        assertFalse(store.isRevalidating(key, 0), "revalidation should be clear once completed")
    }

    @Test
    fun `whole map refresh updates RAM and still knows empty tiles from disk`(@TempDir folder: Path) {
        Config.tileCheckMinutes = 60
        Config.fullDownloadHours = 0
        val store = TileStore(blueMap(), folder, Direct())
        serve(tilePath, Reply(200, png()))
        val tile = store.get(key, 1, 4)
        val before = tile.contentVersion
        val empty = key.copy(x = -3, z = 6)
        val emptyPath = "/" + BlueMap.tilePath(empty.map, empty.lod, empty.x, empty.z)
        serve(emptyPath, Reply(204))
        store.prepare(empty, 1, 4)
        val coarse = key.copy(lod = 2)
        val coarsePath = "/" + BlueMap.tilePath(coarse.map, coarse.lod, coarse.x, coarse.z)
        serve(coarsePath, Reply(200, png()))
        val index = store.get(coarse, 5, 4)

        val indexBefore = index.contentVersion
        assertEquals(setOf(key, coarse, empty), store.knownKeys("world", 3) { false })
        serve(tilePath, Reply(200, png(0xFF993366.toInt())))
        serve(coarsePath, Reply(200, png(0xFF993366.toInt())))
        serve(emptyPath, Reply(200, png()))
        assertNull(store.refreshForPreparation(key, 1, 4) { true }, "a cancelled job fetched again")
        assertEquals(before, tile.contentVersion)
        store.refreshForPreparation(key, 1, 4) { false }
        val image = store.refreshForPreparation(coarse, 5, 4) { false }
        store.refreshForPreparation(empty, 1, 4) { false }

        assertTrue(tile.contentVersion > before)
        assertTrue(index.contentVersion > indexBefore)
        assertEquals(TilePixels.presence(png(0xFF993366.toInt()), 4), image, "the index scan can reuse the same response")
        assertEquals(TileStore.State.READY, store.get(empty, 1, 4).state)

        // Uncached empty coarse tiles scanned during discovery must not create empty .meta files,
        // and stray filenames without coordinates must be ignored by knownKeys.
        val uncachedEmpty = TileStore.Key("world", 3, 9, -9)
        serve("/" + BlueMap.tilePath(uncachedEmpty.map, uncachedEmpty.lod, uncachedEmpty.x, uncachedEmpty.z), Reply(204))
        assertNull(store.refreshForPreparation(uncachedEmpty, 25, 4, cacheEmpty = false) { false })
        val stray = folder.resolve("world/1/12.meta")
        Files.createDirectories(stray.parent)
        Files.writeString(stray, "empty=true\n")
        assertEquals(setOf(key, coarse, empty), store.knownKeys("world", 3) { false })
    }

    @Test
    fun `changed bytes invalidate both prepared Xaero pixels and the JourneyMap picture`(@TempDir folder: Path) {
        val workers = Deferred()
        val store = TileStore(blueMap(), folder, workers)
        serve(tilePath, Reply(200, png()))
        val tile = store.get(key, 1, 4)
        workers.runNext()
        val wanted = BitSet().apply { set(0) }
        val sources = JourneyMapTerrainPlan.Sources(0, 0, 1, 1, arrayOf(tile), booleanArrayOf(false))
        val made = JourneyMapTerrainPlan.Made(wanted, 1, sources.versions)
        store.requestFactor(tile, 1)

        serve(tilePath, Reply(200, png(0xFF993366.toInt())))
        store.refreshForPreparation(key, 1, 4) { false }
        workers.runNext()
        assertFalse(store.hasUploadWaiting(tile, 1), "an earlier texture task published after the picture changed")
        assertFalse(sources.current())
        val updated = JourneyMapTerrainPlan.Sources(0, 0, 1, 1, arrayOf(tile), booleanArrayOf(false))
        assertFalse(made.matches(JourneyMapTerrainPlan.Made(wanted, 1, updated.versions)))
        store.requestFactor(tile, 1)
        workers.runNext()
        assertTrue(store.hasUploadWaiting(tile, 1))
    }

    @Test
    fun `zoomed far out, tiles on screen are not asked about`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        Config.tileCheckMinutes = 0
        val store = TileStore(blueMap(), folder, Direct())
        store.get(key, 1, 4)
        val requests = tileRequests.get()
        repeat(5) { store.get(key, 1, 4, mayCheck = false) }
        assertEquals(requests, tileRequests.get())
    }

    @Test
    fun `empty tiles are checked again and show what BlueMap renders later`(@TempDir folder: Path) {
        serve(tilePath, Reply(204))
        Config.tileCheckMinutes = 0
        val store = TileStore(blueMap(), folder, Direct())
        val tile = store.get(key, 1, 4)
        assertEquals(TileStore.State.EMPTY, tile.state)
        serve(tilePath, Reply(200, png()))
        store.get(key, 1, 4)
        assertEquals(TileStore.State.READY, tile.state)
        assertTrue(Files.exists(picture(folder)))
    }

    @Test
    fun `the tile file reads back every size, and a damaged one is fetched again`(@TempDir folder: Path) {
        val colours = IntArray(101 * 101) { i -> if (i % 7 == 0) 0 else TilePixels.OPAQUE or ((i * 2654435761L).toInt() and 0xFFFFFF) }
        colours[5] = TilePixels.OPAQUE // black, which must not turn into "nothing"
        val factors = TilePixels.factorsFor(100)
        val file = folder.resolve("t.smet")
        Files.write(file, TileFile.encode("abc", colours, 101, 100, factors))
        assertEquals("abc", TileFile.header(file).hash)
        assertEquals(TilePixels.presence(colours), TileFile.presence(file).second)
        for (factor in factors) {
            val expected = TilePixels.shrink(colours, 101, 100, factor).map { if (it == TilePixels.OPAQUE) TilePixels.OPAQUE or 1 else it }
            assertEquals(expected, TileFile.pixels(file, factor)!!.toList(), "1:$factor")
        }
        // Another version, or cut short: refused, so the store deletes it and downloads again.
        val bytes = Files.readAllBytes(file)
        bytes[7] = 9
        Files.write(file, bytes)
        assertTrue(runCatching { TileFile.header(file) }.isFailure)
        Files.write(file, Files.readAllBytes(file).copyOf(200).also { it[7] = 1 })
        assertTrue(runCatching { TileFile.pixels(file, 1) }.isFailure)

        serve(tilePath, Reply(200, png()))
        TileStore(blueMap(), folder.resolve("store"), Direct()).get(key, 1, 4)
        Files.write(picture(folder.resolve("store")), bytes)
        val requests = tileRequests.get()
        val tile = TileStore(blueMap(), folder.resolve("store"), Direct()).get(key, 1, 4)
        assertEquals(TileStore.State.READY, tile.state)
        assertEquals(requests + 1, tileRequests.get())
    }

    @Test
    fun `an old PNG cache is converted without downloading it again`(@TempDir folder: Path) {
        val old = folder.resolve("world/1/0_0.png")
        Files.createDirectories(old.parent)
        Files.write(old, png())
        Files.writeString(folder.resolve("world/1/0_0.meta"), "fetched=${System.currentTimeMillis()}\nsince=1234\nhash=old\n")
        val tile = TileStore(blueMap(), folder, Direct()).get(key, 1, 4)
        assertEquals(TileStore.State.READY, tile.state)
        assertEquals(1234, tile.contentMinute)
        assertEquals(0, tileRequests.get())
        assertFalse(Files.exists(old))
        assertEquals("old", TileFile.header(picture(folder)).hash)
    }

    @Test
    fun `trim keeps tiles drawn in the last five minutes and any still on their way`(@TempDir folder: Path) {
        serve(tilePath, Reply(200, png()))
        val store = TileStore(blueMap(), folder, Direct())
        store.get(key, 1, 4)
        val now = System.currentTimeMillis()
        store.trim(Long.MAX_VALUE, now + 4 * 60_000L)
        assertEquals(1, store.size)
        store.trim(Long.MAX_VALUE, now + 6 * 60_000L)
        assertEquals(0, store.size)

        val waiting = TileStore(blueMap(), folder, Never())
        waiting.get(key, 1, 4)
        waiting.trim(0, now + 60 * 60_000L)
        assertEquals(1, waiting.size)
    }

    @Test
    fun `the budget counts real bytes and keeps tiles on screen`() {
        assertEquals(500L * 500 * 4, TileStore.textureBytes(500))
        val now = 1_000_000L
        val mb = 1_000_000L
        val entries = listOf(
            Eviction.Entry("idle", mb, now - Eviction.IDLE_MS - 1, busy = false),
            Eviction.Entry("old", 4 * mb, now - 60_000, busy = false),
            Eviction.Entry("older", 4 * mb, now - 120_000, busy = false),
            Eviction.Entry("loading", 4 * mb, now - 120_000, busy = true),
            Eviction.Entry("on screen", 4 * mb, now, busy = false),
        )
        val result = Eviction.choose(entries, now, budget = 9 * mb)
        assertEquals(listOf("idle", "older", "old"), result.drop)
        assertEquals(8 * mb, result.kept)
        assertFalse(result.inViewOverBudget)
    }

    @Test
    fun `tiles on screen over the budget are drawn coarser, not dropped`() {
        val now = 1_000_000L
        val entries = (1..10).map { Eviction.Entry(it, 1_000_000L, now, busy = false) }
        val result = Eviction.choose(entries, now, budget = 4_000_000L)
        assertTrue(result.drop.isEmpty())
        assertTrue(result.inViewOverBudget)
        assertEquals(1, Eviction.coarser(0, result.inViewOverBudget, result.kept, 4_000_000L))
        assertEquals(0, Eviction.coarser(1, false, 1_000_000L, 4_000_000L))
        assertEquals(2, XaeroTerrainPlan.coarser(500, 1, 1))
        assertEquals(5, XaeroTerrainPlan.coarser(500, 2, 2))
        assertEquals(100, XaeroTerrainPlan.coarser(500, 50, 3))
        assertEquals(4, XaeroTerrainPlan.coarser(500, 4, 0))
    }

    @Test
    fun `the blocks BlueMap leaves unset at its edge are not drawn, so they are not black`() {
        // A 32-block tile, all wanted; BlueMap has nothing in the two westmost columns of chunk 1.
        val missing = { x: Int, z: Int -> x in 16..17 && z in 0..15 }
        val mask = XaeroTerrainPlan.rectanglesOf(0, 0, 32, 0, 0, { _, _ -> true }) { x, z -> !missing(x, z) }
        val drawn = HashSet<Pair<Int, Int>>()
        for (i in 0 until mask.count) {
            val r = mask.rectangles
            for (x in r[i * 4].toInt() until r[i * 4 + 2].toInt()) for (z in r[i * 4 + 1].toInt() until r[i * 4 + 3].toInt()) {
                assertTrue(drawn.add(x to z), "drawn twice at $x, $z")
            }
        }
        for (x in 0 until 32) for (z in 0 until 32) assertEquals(!missing(x, z), (x to z) in drawn, "block $x, $z")
        // Whole chunks are still one rectangle per run: three whole chunks, then 16 rows of the partial one.
        assertEquals(1 + 1 + 16, mask.count)
    }

    @Test
    fun `slow frames pause background work, fast ones bring it back`() {
        var clock = 1L
        var frame = 40_000_000L // each frame takes 40 ms to work out
        val pacer = FramePacer(frameTime = { frame }, clock = { clock }, freeHeap = { 0.5 })
        repeat(60) { clock += 50_000_000L; pacer.tick() } // 3 s of ticks
        assertTrue(pacer.slow && pacer.paused)
        frame = 5_000_000L
        repeat(60) { clock += 50_000_000L; pacer.tick() }
        assertFalse(pacer.paused)
    }

    @Test
    fun `a game held to a low frame rate is not busy`() {
        // 30 fps from a frame limit (or the game slowing itself while you are away): 33 ms between
        // frames, but each takes only 4 ms to work out, and that is what is measured.
        var clock = 1L
        val pacer = FramePacer(frameTime = { 4_000_000L }, clock = { clock }, freeHeap = { 0.5 })
        repeat(100) { clock += 50_000_000L; pacer.tick() }
        assertFalse(pacer.slow)
    }

    @Test
    fun `a map frame uploads and builds masks until its time is up, at least one of each`() {
        var clock = 0L
        // Each upload or mask takes 1.5 ms: three fit in the world map's 4 ms.
        val world = FrameBudget(clock = { clock })
        var uploads = 0
        while (world.upload()) { uploads++; clock += 1_500_000L }
        assertEquals(3, uploads)
        clock = 0L
        val worldMasks = FrameBudget(clock = { clock })
        var masks = 0
        while (worldMasks.mask()) { masks++; clock += 1_500_000L }
        assertEquals(3, masks)

        // However slow, one of each still goes in, so a struggling game still fills in.
        clock = 0L
        val slow = FrameBudget(FrameBudget.MINIMAP_SLICE_NS, clock = { clock })
        assertTrue(slow.upload()); clock += 50_000_000L
        assertFalse(slow.upload())
        assertTrue(slow.mask())
        assertFalse(slow.mask())

        // Quick ones stop at the most allowed, however much time is left.
        val quick = FrameBudget(maxUploads = 4, maxMasks = 2, clock = { 0L })
        assertEquals(4, generateSequence { quick.upload().takeIf { it } }.count())
        assertEquals(2, generateSequence { quick.mask().takeIf { it } }.count())
    }

    @Test
    fun `over its cap, the tile cache lets go of the tiles asked about longest ago, each tile's files together`(@TempDir folder: Path) {
        val base = folder.resolve("world/1")
        Files.createDirectories(base)
        // Ten tiles of 1,000 bytes each (picture and note), tile 0 the oldest.
        for (i in 0 until 10) {
            for ((ext, size) in listOf("smet" to 900, "meta" to 100)) {
                val file = base.resolve("${i}_0.$ext")
                Files.write(file, ByteArray(size))
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_000_000L + i * 1000L))
            }
        }
        assertEquals(0, TileCache.cap(folder, 20_000), "under the cap, nothing goes")
        val dropped = TileCache.cap(folder, 6_000)
        // Down to under nine tenths of 6,000 bytes: five tiles left.
        assertEquals(5, dropped)
        for (i in 0 until 5) assertFalse(Files.exists(base.resolve("${i}_0.smet")) || Files.exists(base.resolve("${i}_0.meta")), "old tile $i gone whole")
        for (i in 5 until 10) assertTrue(Files.exists(base.resolve("${i}_0.smet")) && Files.exists(base.resolve("${i}_0.meta")), "newer tile $i kept")
        // One written just now stays, however far over: a worker may be part way through it.
        Files.write(base.resolve("9_9.smet"), ByteArray(50_000))
        TileCache.cap(folder, 6_000)
        assertTrue(Files.exists(base.resolve("9_9.smet")))
    }

    @Test
    fun `JourneyMap's finished pictures go up a few a tick, within the frame budget`() {
        var done = 0
        repeat(20) { PictureUploads.add { done++ } }
        PictureUploads.tick(FrameBudget(maxUploads = 8, clock = { 0L }))
        assertEquals(8, done, "at most eight in one tick")
        var clock = 0L
        // Each takes 3 ms: two fit in the 4 ms of a tick.
        PictureUploads.tick(FrameBudget(clock = { clock.also { clock += 3_000_000L } }))
        assertEquals(10, done)
        repeat(5) { PictureUploads.tick() }
        assertEquals(20, done, "the rest go up over the next ticks")
    }

    @Test
    fun `little Java heap halves the budget and pauses background work`() {
        var clock = 1L
        val pacer = FramePacer(frameTime = { 5_000_000L }, clock = { clock }, freeHeap = { 0.1 })
        repeat(40) { clock += 50_000_000L; pacer.tick() }
        assertTrue(pacer.heapLow && pacer.paused)
        assertEquals(Config.textureBudgetMb * 1024L * 1024L / 2, pacer.budgetBytes())
    }

    @Test
    fun `a region whose file is there but which Xaero never loads is covered, one still loading is not`(@TempDir folder: Path) {
        val regions = XaeroUnshowableRegions(null, Direct())
        var now = 0L
        repeat(20) { regions.observe(folder, 1, 2, 500, XaeroUnshowableRegions.Seen.NOT_SHOWN, now); now += 1000 }
        assertFalse(regions.covers(folder, 1, 2, 500), "covered while it may only be loading")
        repeat(15) { regions.observe(folder, 1, 2, 500, XaeroUnshowableRegions.Seen.NOT_SHOWN, now); now += 1000 }
        assertTrue(regions.covers(folder, 1, 2, 500))
        assertEquals(1, regions.count)

        // Never tried: left alone however long it is on screen.
        repeat(60) { regions.observe(folder, 3, 3, 500, XaeroUnshowableRegions.Seen.NOTHING, now); now += 1000 }
        assertFalse(regions.covers(folder, 3, 3, 500))
        // Off screen in between: the wait starts again.
        regions.observe(folder, 4, 4, 500, XaeroUnshowableRegions.Seen.NOT_SHOWN, now)
        regions.observe(folder, 4, 4, 500, XaeroUnshowableRegions.Seen.NOT_SHOWN, now + 60_000)
        assertFalse(regions.covers(folder, 4, 4, 500))
    }

    @Test
    fun `once the region file changes it is asked about again`(@TempDir folder: Path) {
        val file = folder.resolve("unshowable.json")
        val regions = XaeroUnshowableRegions(file, Direct())
        var now = 0L
        repeat(35) { regions.observe(folder, 1, 2, 500, XaeroUnshowableRegions.Seen.NOT_SHOWN, now); now += 1000 }
        assertTrue(regions.covers(folder, 1, 2, 500))
        regions.save()
        assertTrue(XaeroUnshowableRegions(file, Direct()).covers(folder, 1, 2, 500), "not kept on disk")

        assertFalse(regions.covers(folder, 1, 2, 600)) // Xaero saved the region again
        regions.observe(folder, 1, 2, 600, XaeroUnshowableRegions.Seen.SHOWN, now)
        assertEquals(0, regions.count)
    }
}
