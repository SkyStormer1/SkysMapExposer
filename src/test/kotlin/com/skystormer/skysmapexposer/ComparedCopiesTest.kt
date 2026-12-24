package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.overlay.RegionAges
import com.skystormer.skysmapexposer.overlay.XaeroGapStore
import com.skystormer.skysmapexposer.pins.Locks
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors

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
}
