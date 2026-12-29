package com.skystormer.skysmapexposer

import com.mojang.serialization.Lifecycle
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Kind
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.terrain.DhGround
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import net.minecraft.SharedConstants
import net.minecraft.core.MappedRegistry
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.biome.Biomes
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.zip.DeflaterOutputStream

/** What you explored, and what is known of it, is never lost for not being readable, or for a session ending or starting again. */
class NothingLostTest {

    private val direct = Executor { it.run() }
    private val world = "minecraft:overworld"

    private fun aside(folder: Path) = Files.list(folder).use { files -> files.filter { ".broken-" in it.fileName.toString() }.toList() }

    // ---- files that do not read ----

    @Test
    fun `a record that does not read is kept aside before anything is saved over it, once`(@TempDir folder: Path) {
        VisitLog(folder, direct).apply { record(world, 1, 2, 30) }.save()
        val file = SafeFiles.recordFile(folder, "visits", world)
        val damaged = Files.readAllBytes(file).copyOf(12)
        Files.write(file, damaged)

        assertEquals(0, VisitLog(folder, direct).lastSeen(world, 1, 2))
        val visits = VisitLog(folder, direct)
        assertEquals(0, visits.lastSeen(world, 1, 2))
        assertEquals(1, aside(folder).size, "the same file is not copied again on every join")
        visits.record(world, 3, 4, 40)
        visits.save()
        assertArrayEquals(damaged, Files.readAllBytes(aside(folder).single()))
        assertEquals(40, VisitLog(folder, direct).lastSeen(world, 3, 4))
        assertEquals(1, aside(folder).size)

        // Taken away by hand meanwhile: nothing left to keep, and saved again.
        Files.write(file, damaged.copyOf(11))
        val other = VisitLog(folder, direct)
        assertEquals(0, other.lastSeen(world, 5, 6))
        Files.delete(file)
        other.record(world, 5, 6, 50)
        other.save()
        assertEquals(50, VisitLog(folder, direct).lastSeen(world, 5, 6))
    }

    @Test
    fun `biomes from a friend that do not read are kept aside before a guess is saved there`(@TempDir folder: Path) {
        val file = folder.resolve("0,0.biomes")
        Files.write(file, byteArrayOf(1, 2, 3))
        assertSame(BiomeGrids.UNREADABLE, BiomeGrids.read(file))
        assertSame(BiomeGrids.EMPTY, BiomeGrids.read(folder.resolve("none.biomes")))
        assertNull(JourneyMapImportedBiomes.read(folder, 0, 0))

        val region = SharedTerrain.Region(0, 0)
        JourneyMapImportedBiomes.add(folder, 0, 0, region)
        assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(file), "nothing to add, nothing written")
        assertTrue(aside(folder).isEmpty())

        val chunk = SharedTerrain.SharedChunk()
        chunk.biome.fill(Biomes.PLAINS)
        region.chunks[0] = chunk
        JourneyMapImportedBiomes.add(folder, 0, 0, region)
        assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(aside(folder).single()))
        assertEquals(Biomes.PLAINS, JourneyMapImportedBiomes.biomeIn(folder, 3, 3))
        JourneyMapImportedBiomes.forget()
    }

    /** A chunk cache file with [data] (packed) as its chunk 5 and nothing else; [version] of the file. */
    private fun cacheFile(file: Path, data: ByteArray, version: Byte = 1, length: Int? = null) {
        val packed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(data) } }.toByteArray()
        val start = 16 + 1024 * 8
        val bytes = ByteBuffer.allocate(start + packed.size)
        bytes.put("JMCA".toByteArray()).put(version).put(1)
        bytes.putInt(16 + 5 * 4, start).putInt(16 + 1024 * 4 + 5 * 4, length ?: packed.size)
        bytes.position(start)
        bytes.put(packed)
        Files.write(file, bytes.array())
    }

    @Test
    fun `a chunk in the cache of JourneyMap that does not read is not taken for none`(@TempDir folder: Path) {
        val file = folder.resolve("c.0.0.jmc")
        fun unread(): BitSet = BitSet().also { JourneyMapChunkCache.readRegion(file, registries, withLight = true, unread = it) }
        assertTrue(unread().isEmpty, "no file")
        Files.write(file, ByteArray(0))
        assertTrue(unread().isEmpty, "an empty one has none")
        val five = BitSet().apply { set(5) }
        cacheFile(file, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        assertEquals(five, unread(), "not a chunk")
        cacheFile(file, ByteBuffer.allocate(5).putInt(0x4A4D4353).put(99).array())
        assertEquals(five, unread(), "of a later format")
        cacheFile(file, ByteArray(9), length = 1_000_000)
        assertEquals(five, unread(), "past the end of the file")
        cacheFile(file, ByteArray(9), version = 9)
        assertEquals(1024, unread().cardinality(), "a file of a later format")
        Files.write(file, ByteArray(100))
        assertEquals(1024, unread().cardinality(), "cut short")
        JourneyMapChunkCache.forget()
        assertEquals(setOf(Kind.ABSENT, Kind.ADDED, Kind.WITHDRAWN), Kind.entries.filter { it.free }.toSet())
    }

    // ---- sessions ----

    @Test
    fun `what a closed session would not take is still to be saved`(@TempDir folder: Path) {
        var open = false
        val io = Executor { if (open) it.run() else throw RejectedExecutionException() }
        val index = VoxySyncIndex(folder, io).apply { put(world, 1, 2, 0x123456, 10, hires3d = true) }
        val flat = FlatRecord(folder, io).apply { start(world, 0, 0, intArrayOf(1, 2, 3, 4), 10L) { false } }
        val ground = DhGround(folder, io).apply { gave(world, 5, 6, 7, 0, 1_000L) }
        fun save() {
            index.save()
            flat.save()
            ground.save()
        }
        save()
        open = true
        save()
        assertEquals(1, VoxySyncIndex(folder, direct).count(world))
        assertTrue(FlatRecord(folder, direct).has(world, 0, 0, 64))
        assertTrue(DhGround(folder, direct).isOurs(world, 5, 6, 7, 1_000L))
    }

    @Test
    fun `a session started again keeps its records, and one that ends has them saved`(@TempDir folder: Path) {
        val records = ServerRecords(folder)
        records.visits.record(world, 1, 2, 30)
        records.save()
        records.handOver()
        assertEquals(30, VisitLog(folder, direct).lastSeen(world, 1, 2), "in the file before the next session looks")
        // What goes on from before still notes into them.
        records.voxySyncIndex.put(world, 3, 4, 0x123456, 10, hires3d = false)
        records.save()
        records.close()
        assertEquals(1, VoxySyncIndex(folder, direct).count(world))

        // Noted once closed, as by a download still being written.
        records.downloadedGround.record(world, 8, 9, 50)
        records.save()
        records.saveLate()
        assertEquals(50, VisitLog(folder, direct, "downloaded-ground").lastSeen(world, 8, 9))
    }

    @Test
    fun `a server without a BlueMap keeps its records where they are found once it has one`(@TempDir folder: Path) {
        val at = { address: String -> folder.resolve(Config.normalise(address)) }
        val before = Session.recordsFolder("Play.Example.com:25565", null, at)
        val set = Config.Server(listOf("play.example.com"), "http://example.com/", emptyMap())
        assertEquals(before, Session.recordsFolder("Play.Example.com:25565", set, at))
        assertEquals(null, Session.recordsFolder(null, null, at))
        assertEquals(null, Session.recordsFolder(MapExposerClient.SINGLE_PLAYER, null, at), "a world of your own needs none")

        val records = ServerRecords(checkNotNull(before))
        records.downloadedGround.record(world, 1, 2, 5)
        records.guessedBiomes.record(world, 1, 2, 5)
        records.dhGround.gave(world, 1, 2, 7, 0, 1_000L)
        records.sawReal(world, 1, 2, 30, arrived = true)
        records.servedGround.record(world, 3, 4, 31)
        assertTrue(records.mayHoldSeen(world, 1, 2, synced = 0))
        assertFalse(records.mayHoldSeen(world, 3, 4, synced = 0), "only the server ever sent it")
        assertTrue(records.mayHoldSeen(world, 5, 6, synced = 0), "never heard of, so it may be yours")
        records.end(restarting = false, handOver = false)
        assertTrue(records.io.isShutdown)
        assertEquals(30, VisitLog(before, direct).lastSeen(world, 1, 2))
        assertEquals(31, VisitLog(before, direct, "voxy-served").lastSeen(world, 3, 4))
        assertEquals(0, VisitLog(before, direct, "downloaded-ground").lastSeen(world, 1, 2))
        assertEquals(0, VisitLog(before, direct, "guessed-biomes").lastSeen(world, 1, 2))
        assertFalse(DhGround(before, direct).isOurs(world, 1, 2, 7, 1_000L))
    }

    // ---- the map's own pictures ----

    @Test
    fun `what JourneyMap drew while a region was written stays`() {
        val before = intArrayOf(1, 1, 1, 1)
        val after = intArrayOf(1, 9, 9, 1)
        val now = intArrayOf(1, 1, 5, 6)
        assertArrayEquals(intArrayOf(1, 9, 5, 6), JourneyMapFiles.mergeSince(now, before, after))
        assertArrayEquals(after, JourneyMapFiles.mergeSince(after, before, after), "opened from the new file")
    }

    @Test
    fun `where two pictures of a region differ is told by the chunk`() {
        val one = IntArray(512 * 512)
        val other = one.copyOf()
        assertEquals(0, JourneyMapFiles.differIn(one, other).cardinality())
        other[18 * 16 * 512 + 12 * 16 + 3] = 1
        other[511 * 512 + 511] = 1
        assertEquals(setOf(18 * 32 + 12, 1023), JourneyMapFiles.differIn(one, other).stream().toArray().toSet())
    }

    @Test
    fun `a copy goes back into the world it came from only`(@TempDir folder: Path) {
        val dimension = folder.resolve("null")
        assertTrue(isSameFolder(dimension.resolve("mw1"), dimension.resolve("x").resolve("..").resolve("mw1")))
        assertFalse(isSameFolder(dimension.resolve("mw2"), dimension.resolve("mw1")))
        assertFalse(isSameFolder(null, dimension.resolve("mw1")))
    }

    // ---- what others send ----

    @Test
    fun `no name of a dimension leads out of its folder`() {
        for (bad in listOf("minecraft:../other/overworld", "minecraft:..", "..:overworld", "minecraft:a//b", "minecraft:a/./b", "minecraft:a/", "minecraft:/a")) {
            assertFalse(ShareFormat.validDimension(bad), bad)
            assertFalse(ShareFormat.staysPut(bad), bad)
        }
        assertFalse(ShareFormat.staysPut("minecraft:..\\other"))
        for (good in listOf(world, "minecraft:the_nether", "my.mod:worlds/deep-1", "a:b..c")) assertTrue(ShareFormat.validDimension(good), good)
    }

    private companion object {
        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        val registries: RegistryAccess by lazy {
            val biomes = MappedRegistry(Registries.BIOME, Lifecycle.stable())
            //? if >=26.3 {
            val vanilla = VanillaRegistries.createWorldLookup()
            //?} else {
            /*val vanilla = VanillaRegistries.createLookup()
            *///?}
            vanilla.lookupOrThrow(Registries.BIOME).listElements().forEach { biomes.register(it.key(), it.value(), net.minecraft.core.RegistrationInfo.BUILT_IN) }
            RegistryAccess.ImmutableRegistryAccess(listOf(biomes.freeze(), BuiltInRegistries.BLOCK)).freeze()
        }
    }
}
