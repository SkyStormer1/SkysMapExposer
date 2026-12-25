package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.UnfinishedUndo
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapDiscovery
import com.skystormer.skysmapexposer.download.RegionsLeft
import com.skystormer.skysmapexposer.overlay.RegionAges
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.overlay.XaeroGapStore
import com.skystormer.skysmapexposer.pins.Locks
import com.skystormer.skysmapexposer.serverdata.Held
import com.skystormer.skysmapexposer.serverdata.Origin
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.skystormer.skysmapexposer.terrain.FloorColumns
import com.skystormer.skysmapexposer.terrain.TextureBlocks
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Faults found by comparing code that does the same job in two places. */
class ComparedCopiesTest {

    private val world = "minecraft:overworld"
    private val direct = Executor { it.run() }

    /** [save] fails while a folder is where the file goes, and works once that is gone. */
    private fun writtenOnceItCanBe(folder: Path, name: String, save: () -> Unit) {
        val file = folder.resolve(name)
        Files.createDirectories(file.resolve("in the way"))
        save()
        assertTrue(Files.isDirectory(file))
        Files.delete(file.resolve("in the way"))
        Files.delete(file)
        save()
        assertTrue(Files.isRegularFile(file), "written by the next save, though nothing changed since")
    }

    @Test
    fun `a record that could not be saved is saved the next time`(@TempDir folder: Path) {
        val flat = FlatRecord(folder, direct, "flat")
        flat.set(world, 1, 2, 4, 0, 77, 5_000)
        writtenOnceItCanBe(folder, SafeFiles.recordFile(folder, "flat", world).fileName.toString(), flat::save)
        val gaps = XaeroGapStore(folder, direct)
        gaps.gapsIn(world).add(chunkKey(3, 4))
        writtenOnceItCanBe(folder, SafeFiles.recordFile(folder, "layer-gaps", world).fileName.toString(), gaps::save)
    }

    @Test
    fun `an odd file name does not hide the regions after it`(@TempDir folder: Path) {
        for (name in listOf("0_0.zip", "99999999999_0.zip", "5_-3.zip")) Files.writeString(folder.resolve(name), "")
        val ages = RegionAges(direct)
        assertTrue(ages.isKnown(folder))
        assertTrue(ages.minuteOf(folder, 0, 0) > 0)
        assertTrue(ages.minuteOf(folder, 5, -3) > 0)
        assertEquals(2, ages.count())
    }

    @Test
    fun `locks that can't be read are kept aside, not saved over`(@TempDir folder: Path) {
        val file = Files.writeString(folder.resolve("locks.json"), "[ \"93ec2d75")
        val io = Executors.newSingleThreadExecutor()
        val locks = Locks(file, io)
        assertEquals(0, locks.size)
        val player = UUID.randomUUID()
        locks.set(player, true)
        io.submit {}.get()
        assertTrue(player.toString() in Files.readString(file))
        val aside = Files.list(folder).use { files -> files.toList().single { ".broken-" in it.fileName.toString() } }
        assertEquals("[ \"93ec2d75", Files.readString(aside))
        io.shutdown()
    }

    @Test
    fun `locks are saved again once you deleted a file of them that can't be read`(@TempDir folder: Path) {
        val file = Files.writeString(folder.resolve("locks.json"), "[ \"93ec2d75")
        val io = Executors.newSingleThreadExecutor()
        val locks = Locks(file, io)
        Files.delete(file)
        val player = UUID.randomUUID()
        locks.set(player, true)
        io.submit {}.get()
        assertTrue(player.toString() in Files.readString(file))
        io.shutdown()
    }

    @Test
    fun `a mod of a version that does not fit is only one that can't be opened`() {
        assertTrue(FillTarget.opening<Int> { throw NoSuchMethodError("gone") }.isFailure)
        assertTrue(FillTarget.opening<Int> { error("not ready") }.isFailure)
        assertEquals(3, FillTarget.opening { Result.success(3) }.getOrThrow())
    }

    @Test
    fun `markers come from where BlueMap keeps its live data, as players do`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun serve(path: String, status: Int, body: String) = server.createContext(path) { exchange ->
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        serve("/viewer/settings.json", 200, """{"liveDataRoot":"/live-data"}""")
        serve("/live-data/world/live/markers.json", 200, """{"shops":{"label":"Shops"}}""")
        serve("/live-data/none/live/markers.json", 404, "")
        serve("/live-data/busy/live/markers.json", 503, "")
        server.start()
        try {
            BlueMap("http://127.0.0.1:${server.address.port}/viewer/").use { blueMap ->
                assertEquals("Shops", blueMap.markers("world")!!.getAsJsonObject("shops").get("label").asString)
                assertNull(blueMap.markers("none"))
                assertThrows(IOException::class.java) { blueMap.markers("busy") }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a region that fails is tried again after the others, and costs only itself`() {
        val left = RegionsLeft(listOf(0 to 0, 1 to 0, 2 to 0))
        val broken = IOException("timed out")
        assertEquals(0 to 0, left.next())
        assertFalse(left.failed(0 to 0, 0 to 0, broken))
        assertTrue(left.waitMs > 0)
        assertEquals(1 to 0, left.next())
        left.worked()
        assertEquals(0L, left.waitMs)
        assertEquals(2 to 0, left.next())
        assertTrue(left.failed(2 to 0, 1 to 0, BlueMap.HttpStatus(403, "refused")), "refused is an answer: not asked again")
        assertEquals(0 to 0, left.next())
        assertFalse(left.failed(0 to 0, 0 to 0, broken))
        assertEquals(0 to 0, left.next())
        assertTrue(left.failed(0 to 0, 0 to 0, broken), "given up on after three tries")
        assertNull(left.next())
    }

    @Test
    fun `with BlueMap gone a download ends, and is not tried region by region`() {
        val gone = IOException("connection refused")
        val many = RegionsLeft(List(100) { it to 0 })
        assertThrows(IOException::class.java) { while (true) many.next()!!.let { many.failed(it, it, gone) } }
        assertTrue(many.next()!!.first <= RegionsLeft.MOST_IN_A_ROW)
        val one = RegionsLeft(listOf(0 to 0))
        assertThrows(IOException::class.java) { while (true) one.failed(one.next()!!, 0 to 0, gone) }
        assertNull(one.next())
    }

    @Test
    fun `one tile that never comes costs the regions over it, however often they are tried`() {
        val left = RegionsLeft(List(5) { it to 0 })
        val failed = ArrayList<Pair<Int, Int>>()
        left.next()
        left.worked()
        while (true) {
            val region = left.next() ?: break
            if (left.failed(region, -3 to -1, IOException("503"))) failed += region
        }
        assertEquals(List(4) { it + 1 to 0 }, failed)
    }

    @Test
    fun `a server clock that was ahead does not freeze its land`() {
        val now = 1_000_000L
        assertTrue(Rules.isOlder(sent = 10, held = 20, now))
        assertFalse(Rules.isOlder(sent = 20, held = 20, now))
        assertFalse(Rules.isOlder(sent = now, held = now + 86_400, now), "from the future, it says nothing")
        assertTrue(Rules.isOlder(sent = now, held = now + 60, now), "clocks differ a little")
        assertEquals(now, Rules.askWith(listOf(Held(Origin.SERVER, now + 86_400)), now))
        assertEquals(20L, Rules.askWith(listOf(Held(Origin.SERVER, 20)), now))
    }

    @Test
    fun `the servers land and your visits on one map say nothing of another that was empty`(@TempDir folder: Path) {
        val records = ServerRecords(folder.resolve("records"))
        val first = Files.createDirectories(folder.resolve("xaero"))
        Files.writeString(first.resolve("0_0.zip"), "")
        val second = folder.resolve("journeymap")
        records.visits.record(world, 5, 5, 100)
        ServerGround.note(records, world, 7, 7, 500, biomesKnown = true, first)
        assertEquals(0, records.sinceOf(first))
        assertEquals(Origin.SERVER, ServerGround.held(records, world, 7, 7, first).origin)
        assertEquals(Held.NOTHING, ServerGround.held(records, world, 7, 7, second))
        // Its neighbours were seen too, so the first map has drawn it.
        for (x in 4..6) for (z in 4..6) records.visits.record(world, x, z, 100)
        assertEquals(Origin.SEEN, ServerGround.held(records, world, 5, 5, first).origin)
        assertEquals(Held.NOTHING, ServerGround.held(records, world, 5, 5, second))
        assertFalse(ServerGround.mayReplace(records, world, 5, 5, Long.MAX_VALUE, second), "only what is empty is filled")
        val since = records.sinceOf(second)
        assertTrue(since > 100)
        Files.createDirectories(second)
        Files.writeString(second.resolve("0,0.png"), "")
        assertEquals(since, ServerRecords(folder.resolve("records")).sinceOf(second), "as first seen")
    }

    @Test
    fun `an undo the game closed on part way is told apart from one that never began`(@TempDir root: Path) {
        val undo = UnfinishedUndo(".png", "a download", redo = false)
        undo.write(root)
        assertFalse(UnfinishedUndo.read(root)!!.begun)
        undo.begins(root)
        assertTrue(UnfinishedUndo.read(root)!!.begun)
        assertEquals("a download", UnfinishedUndo.read(root)!!.what)
        UnfinishedUndo.forget(root)
        assertNull(UnfinishedUndo.read(root))
    }

    @Test
    fun `Flowing water carries the biome's water colour, as still water does`() {
        for (texture in listOf(TextureBlocks.WATER, TextureBlocks.WATER_FLOW)) assertEquals(TextureBlocks.TINT_WATER, TextureBlocks.tintOf(texture))
        assertEquals(0.toByte(), TextureBlocks.tintOf("minecraft:block/stone"))
    }

    @Test
    fun `A broken file is copied aside once, and again when it is another`(@TempDir folder: Path) {
        val file = folder.resolve("settings.json")
        fun copies() = Files.list(folder).use { files -> files.filter { "broken" in it.fileName.toString() }.count() }
        Files.writeString(file, "{ typo")
        val first = SafeFiles.keepAside(file)
        assertEquals(first, SafeFiles.keepAside(file))
        assertEquals(1, copies())
        Files.delete(first)
        Files.writeString(folder.resolve("settings.json.broken-2020-01-01_00-00-00"), "{ other")
        assertEquals("{ typo", Files.readString(SafeFiles.keepAside(file)))
        assertEquals(2, copies())
    }

    @Test
    fun `Sea floor goes where a newer copy of the 3D tile has land`() {
        val size = 4
        val bedTop = ShortArray(size * size) { FloorColumns.NONE }
        val waterTop = bedTop.copyOf()
        val colour = IntArray(size * size)
        fun lay(columns: FloorColumns) = SeaFloor.lay(columns, 3, -1, 2, size, bedTop, colour, waterTop, colour.copyOf())
        fun wet() = (0 until size * size).filter { bedTop[it] != FloorColumns.NONE && waterTop[it] != FloorColumns.NONE }
        val sea = FloorColumns(3)
        sea.bedTop.fill(50)
        sea.waterTop.fill(63)
        lay(sea)
        // Its blocks from the second column on, in the two rows from the third on, are over the tile.
        assertEquals(listOf(8, 9, 12, 13), wet())
        sea.bedTop[1] = FloorColumns.NONE
        lay(sea)
        assertEquals(listOf(9, 12, 13), wet())
        lay(FloorColumns(0))
        assertEquals(emptyList<Int>(), wet())
    }

    @Test
    fun `A link with a space in its path stays that link`() {
        val where = BlueMapDiscovery.Where("play.example.org", 25565, links = listOf(URI("https://example.org/live%20map")))
        assertEquals("https://example.org/live%20map/", BlueMapDiscovery.candidates(where).first().toString())
    }
}
