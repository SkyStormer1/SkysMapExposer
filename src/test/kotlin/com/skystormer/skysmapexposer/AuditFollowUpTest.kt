package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapDiscovery
import com.skystormer.skysmapexposer.tiles.TileIndex
import com.skystormer.skysmapexposer.tiles.TileStore
import com.skystormer.skysmapexposer.terrain.FailurePause
import com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan
import com.sun.net.httpserver.HttpServer
import net.fabricmc.loader.api.SemanticVersion
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/** The minor findings of the 1.11.0 beta 1 audit left after the first round of fixes. */
class AuditFollowUpTest {

    private class Direct : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() {}
        override fun shutdownNow() = mutableListOf<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private lateinit var server: HttpServer
    private val emptyPaths = HashSet<String>()
    private val revalidations = AtomicInteger()
    private var checkMinutes = 0
    private var hardHours = 0

    @BeforeEach
    fun start() {
        checkMinutes = Config.tileCheckMinutes
        hardHours = Config.fullDownloadHours
        Config.tileCheckMinutes = 60
        Config.fullDownloadHours = 0
        val picture = png()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            when {
                path.endsWith("settings.json") -> {
                    val body = """{"lowres":{"tileSize":[4,4],"lodFactor":5,"lodCount":3}}""".toByteArray()
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                synchronized(emptyPaths) { path in emptyPaths } -> exchange.sendResponseHeaders(204, -1)
                else -> {
                    if (exchange.requestHeaders.getFirst("Cache-Control") == "no-cache") revalidations.incrementAndGet()
                    exchange.sendResponseHeaders(200, picture.size.toLong())
                    exchange.responseBody.use { it.write(picture) }
                }
            }
            exchange.close()
        }
        server.start()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        Config.tileCheckMinutes = checkMinutes
        Config.fullDownloadHours = hardHours
    }

    private fun store(folder: Path) = TileStore(BlueMap("http://127.0.0.1:${server.address.port}/"), folder, Direct())

    private fun png(): ByteArray {
        val image = BufferedImage(5, 10, BufferedImage.TYPE_INT_ARGB)
        for (z in 0 until 5) for (x in 0 until 5) image.setRGB(x, z, 0xFF336699.toInt())
        for (z in 5 until 10) for (x in 0 until 5) image.setRGB(x, z, 0xFF000040.toInt())
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun `live updates download one tile again at most once in a while, and the last event is still taken`(@TempDir folder: Path) {
        val store = store(folder)
        val key = TileStore.Key("world", 1, 0, 0)
        val tile = store.get(key, 1, 4)
        assertEquals(TileStore.State.READY, tile.state)

        store.invalidate(key)
        store.get(key, 1, 4, mayCheck = false)
        assertEquals(1, revalidations.get())

        // BlueMap renders the same busy tile again and again.
        repeat(5) {
            store.invalidate(key)
            store.get(key, 1, 4, mayCheck = false)
        }
        assertEquals(1, revalidations.get(), "every event downloaded the tile again")
        assertTrue(store.isRevalidating(key, 0), "the held event was dropped")

        // Once the time is up, the event waiting is taken, once.
        tile.liveAt -= TileStore.LIVE_REPEAT_MS
        repeat(3) { store.get(key, 1, 4, mayCheck = false) }
        assertEquals(2, revalidations.get())
        assertFalse(store.isRevalidating(key, 0))
    }

    @Test
    fun `a burst of live updates starts only so many downloads a second`(@TempDir folder: Path) {
        val store = store(folder)
        val keys = (0 until 12).map { TileStore.Key("world", 1, it, 0) }
        keys.forEach { store.get(it, 1, 4) }
        keys.forEach(store::invalidate)
        val started = System.nanoTime()
        keys.forEach { store.get(it, 1, 4, mayCheck = false) }
        assumeTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(900), "too slow to stay within one second")
        assertEquals(8, revalidations.get())
        assertEquals(4, keys.count { store.isRevalidating(it, 0) }, "the rest should wait for the next second, not be dropped")
    }

    @Test
    fun `the index still lets through a tile with a live update when it says nothing is there`(@TempDir folder: Path) {
        val store = store(folder)
        val layout = BlueMap.MapLayout(4, 5, 3)
        synchronized(emptyPaths) { emptyPaths += "/" + BlueMap.tilePath("world", 3, 0, 0) }
        val index = TileIndex.Reader(store, layout, "world", null)
        assertEquals(false, index.says(1, 1))
        assertEquals(false, index.says(2, 1), "one index tile answers for all the finest tiles under it")

        store.invalidate(TileStore.Key("world", 1, 1, 1))
        val after = TileIndex.Reader(store, layout, "world", null)
        assertEquals(true, after.says(1, 1))
        assertEquals(false, after.says(2, 1))
    }

    @Test
    fun `a changed picture keeps the last one drawn until its texture is up`() {
        val old = TileStore.Mask(0, 1, FloatArray(4), 1, 0)
        val new = TileStore.Mask(0, 2, FloatArray(4), 1, 0)
        val textures = mapOf(1L to "old")
        fun pick(texture: String?, drawn: TileStore.Mask?) = XaeroTerrainPlan.withLastDrawn(new, texture, drawn) { textures[it] }

        // The new texture is not up yet: the old one is drawn with its own plan.
        val kept = pick(null, old)!!
        assertEquals("old", kept.first)
        assertSame(old, kept.second)
        // Up: the new one, with the new plan.
        val fresh = pick("new", old)!!
        assertEquals("new", fresh.first)
        assertSame(new, fresh.second)
        // Never drawn before, or the old texture gone too: nothing (the stand-in's turn).
        assertNull(pick(null, null))
        assertNull(XaeroTerrainPlan.withLastDrawn(new, null, old) { null })
        assertNull(XaeroTerrainPlan.withLastDrawn(new, null, new) { "same version" })
    }

    @Test
    fun `Detailed pauses after failures in a row and tries again later, less often while they go on`() {
        var now = 0L
        val pause = FailurePause(3, 30, 120) { now }
        repeat(2) { pause.failed() }
        assertTrue(pause.mayTry())
        pause.failed()
        assertFalse(pause.mayTry(), "three failures in a row should pause it")
        now = 29
        assertFalse(pause.mayTry())
        now = 30
        assertTrue(pause.mayTry(), "it should try again after the pause")
        pause.failed()
        assertFalse(pause.mayTry(), "one more failure pauses it again at once")
        now = 30 + 59
        assertFalse(pause.mayTry(), "the second pause is twice as long")
        now = 30 + 60
        assertTrue(pause.mayTry())
        pause.failed()
        now += 120
        assertTrue(pause.mayTry())
        pause.failed()
        now += 120
        assertTrue(pause.mayTry(), "the pause stops growing at its longest")
        pause.succeeded()
        repeat(2) { pause.failed() }
        assertTrue(pause.mayTry(), "a success starts the count over")

        val unreadable = FailurePause(3, 30, 120) { now }
        unreadable.failed(all = true)
        assertFalse(unreadable.mayTry(), "nothing to try at all pauses at once")
    }

    @Test
    fun `the setup search looks beside a server's name only on its owner's domain`() {
        assertEquals("example.com", BlueMapDiscovery.parentOf("mc.example.com"))
        assertEquals("example.co.uk", BlueMapDiscovery.parentOf("play2.example.co.uk"))
        assertNull(BlueMapDiscovery.parentOf("coolserver.somehost.net"), "a host's name for a customer's server")
        assertNull(BlueMapDiscovery.parentOf("node-12.somehost.net"))
        // Hosts' machine names: never a server's own.
        for (machine in listOf("server.somehost.net", "srv1.somehost.net", "game.somehost.net", "mcserver.somehost.net")) {
            assertNull(BlueMapDiscovery.parentOf(machine), machine)
        }
        assertEquals("example.net", BlueMapDiscovery.parentOf("lobby.example.net"))
        // A number on the end: fine when typed, not when found from an IP address.
        assertEquals("example.net", BlueMapDiscovery.parentOf("mc2.example.net"))
        assertNull(BlueMapDiscovery.parentOf("mc3.somehost.net", numbered = false))
        assertEquals("example.net", BlueMapDiscovery.parentOf("play.example.net", numbered = false))
        assertNull(BlueMapDiscovery.parentOf("play.co.uk"), "a public suffix is nobody's own")
        assertNull(BlueMapDiscovery.parentOf("example.com"))

        val urls = BlueMapDiscovery.candidates(BlueMapDiscovery.Where("coolserver.somehost.net", 25565)).map(URI::toString)
        assertTrue(urls.none { "//map.somehost.net" in it || "//bluemap.somehost.net" in it || "//somehost.net/" in it }, urls.toString())
        assertTrue("https://map.coolserver.somehost.net/" in urls, "the server's own name is still looked under")
        assertTrue("https://coolserver.somehost.net/map/" in urls)
    }

    @Test
    fun `an update is only announced if it has a jar for this Minecraft version`() {
        val installed = SemanticVersion.parse("1.11.0+26.2")
        fun release(vararg jars: String) =
            """{"tag_name":"v1.12.0","assets":[${jars.joinToString(",") { "{\"name\":\"$it\"}" }}]}"""
        assertEquals("1.12.0", UpdateChecker.newerVersion(installed, release("skysmapexposer-1.12.0+26.2.jar", "skysmapexposer-1.12.0+26.3.jar")))
        assertNull(UpdateChecker.newerVersion(installed, release("skysmapexposer-1.12.0+26.3.jar", "skysmapexposer-1.12.0+26.4.jar")))
        // No jars listed (none attached yet, or an answer without them): the version alone decides.
        assertEquals("1.12.0", UpdateChecker.newerVersion(installed, release()))
        assertEquals("1.12.0", UpdateChecker.newerVersion(installed, """{"tag_name":"v1.12.0"}"""))
        assertNull(UpdateChecker.newerVersion(installed, release("skysmapexposer-1.11.0+26.2.jar").replace("v1.12.0", "v1.11.0")))
    }
}
