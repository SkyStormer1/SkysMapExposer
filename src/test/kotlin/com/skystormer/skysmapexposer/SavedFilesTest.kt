package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.overlay.XaeroGapStore
import com.skystormer.skysmapexposer.terrain.DhGround
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The record files players already have, put together here byte by byte as they are on disk: each must read, and what is
 * saved must have the same name and bytes. If one of these fails, the code is wrong, not the test: players would lose their records.
 */
class SavedFilesTest {

    @TempDir
    lateinit var folder: Path

    private val world = "minecraft:overworld"

    /** Chunk (-1, 2) and chunk (3, -4), as they are saved: x in the low half. */
    private val first = 0x00000002_FFFFFFFFL
    private val second = 0xFFFFFFFC_00000003uL.toLong()

    private fun bytes(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).use(write) }.toByteArray()

    private fun put(name: String, content: ByteArray) {
        Files.write(folder.resolve(name), ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(content) } }.toByteArray())
    }

    private fun saved(name: String): ByteArray = GZIPInputStream(Files.newInputStream(folder.resolve(name))).use { it.readBytes() }

    /** The small file beside a record: how many changes, each a chunk and its number (0: none any more), and a checksum of all that. */
    private fun journal(vararg changes: Pair<Long, Int>): ByteArray {
        val block = bytes {
            writeInt(changes.size)
            for ((key, value) in changes) {
                writeLong(key)
                writeInt(value)
            }
        }
        return block + bytes { writeInt(CRC32().apply { update(block) }.value.toInt()) }
    }

    private fun visits(vararg entries: Pair<Long, Int>) = chunks(0x4D425631, *entries)

    private fun synced(vararg entries: Pair<Long, Int>) = chunks(0x56585331, *entries)

    private fun chunks(magic: Int, vararg entries: Pair<Long, Int>) = bytes {
        writeInt(magic)
        writeInt(1)
        writeInt(entries.size)
        for ((key, value) in entries) {
            writeLong(key)
            writeInt(value)
        }
    }

    @Test
    fun visitsReadAndAreSavedAsTheyWere() {
        put("visits-minecraft_overworld.bin", visits(first to 29_000_000, second to 77))
        val log = VisitLog(folder, Runnable::run)
        assertEquals(29_000_000, log.lastSeen(world, -1, 2))
        assertEquals(77, log.lastSeen(world, 3, -4))
        assertEquals(2, log.count(world))
        log.forget(world, 3, -4)
        log.save()
        assertArrayEquals(visits(first to 29_000_000), saved("visits-minecraft_overworld.bin"))
        assertFalse(Files.exists(folder.resolve("visits-minecraft_overworld.bin.new")), "the small file goes with the whole one written")
    }

    @Test
    fun aNumberBelowZeroIsKeptInAVisitLog() {
        val log = VisitLog(folder, Runnable::run, "voxy-kept")
        log.note(world, -1, 2, -5)
        log.save()
        assertArrayEquals(visits(first to -5), saved("voxy-kept-minecraft_overworld.bin"))
        assertEquals(-5, VisitLog(folder, Runnable::run, "voxy-kept").lastSeen(world, -1, 2))
    }

    @Test
    fun whatIsNewIsReadFromTheSmallFileAndAddedToIt() {
        val small = folder.resolve("visits-minecraft_overworld.bin.new")
        put("visits-minecraft_overworld.bin", visits(first to 1))
        Files.write(small, journal(first to 0, second to 9))
        val log = VisitLog(folder, Runnable::run)
        assertEquals(0, log.lastSeen(world, -1, 2))
        assertEquals(9, log.lastSeen(world, 3, -4))
        log.note(world, -1, 2, 10)
        log.takeNew().forEach { it() }
        assertArrayEquals(journal(first to 0, second to 9) + journal(first to 10), Files.readAllBytes(small))
        log.forget(world, 3, -4)
        log.save()
        assertArrayEquals(visits(first to 10), saved("visits-minecraft_overworld.bin"))
        assertFalse(Files.exists(small))
    }

    @Test
    fun aRecordThatStartsFromAnotherIsSavedEvenIfEmpty() {
        put("guessed-biomes-minecraft_overworld.bin", visits(first to 5))
        val from = VisitLog(folder, Runnable::run, "guessed-biomes")
        val log = VisitLog(folder, Runnable::run, "downloaded-ground", startFrom = from)
        assertEquals(5, log.lastSeen(world, -1, 2))
        assertEquals(0, log.count("minecraft:the_nether"))
        log.save()
        assertArrayEquals(visits(first to 5), saved("downloaded-ground-minecraft_overworld.bin"))
        assertArrayEquals(visits(), saved("downloaded-ground-minecraft_the_nether.bin"))
        // Its own file is there now: what the other gets later is not its.
        from.note(world, 3, -4, 6)
        assertEquals(1, VisitLog(folder, Runnable::run, "downloaded-ground", startFrom = from).count(world))
    }

    @Test
    fun chunksGivenToVoxyReadAreCountedAndAreSavedAsTheyWere() {
        val flat = VoxySyncIndex.pack(0x123456, 7)
        val detailed = VoxySyncIndex.pack(0xABCDEF, 9, hires3d = true)
        assertEquals(0x47123456, flat)
        assertEquals(0x69ABCDEF, detailed)
        put("voxy-sync-minecraft_overworld.bin", synced(first to flat, second to detailed))
        val index = VoxySyncIndex(folder, Runnable::run)
        assertEquals(2, index.count(world))
        assertEquals(1, index.countHires3d(world))
        assertEquals(flat, index.get(world, -1, 2))
        assertEquals(detailed, index.get(world, 3, -4))
        // Voxy has ground of its own there now: known, but not saved.
        index.markExternal(world, -1, 2)
        index.save()
        assertTrue(index.isExternal(world, -1, 2))
        assertEquals(1, index.count(world))
        assertArrayEquals(synced(second to detailed), saved("voxy-sync-minecraft_overworld.bin"))
        assertEquals(1, VoxySyncIndex(folder, Runnable::run).count(world))
    }

    @Test
    fun chunksGivenToVoxyAreCountedWithWhatTheSmallFileSays() {
        val detailed = VoxySyncIndex.pack(1, 2, hires3d = true)
        put("worldmap-sync-minecraft_overworld.bin", synced(first to VoxySyncIndex.pack(3, 4)))
        Files.write(folder.resolve("worldmap-sync-minecraft_overworld.bin.new"), journal(first to 0, second to detailed))
        val index = VoxySyncIndex(folder, Runnable::run, prefix = "worldmap-sync")
        assertEquals(1, index.count(world))
        assertEquals(1, index.countHires3d(world))
        index.save()
        assertArrayEquals(synced(second to detailed), saved("worldmap-sync-minecraft_overworld.bin"))
    }

    @Test
    fun flatTilesReadAndAreSavedAsTheyWere() {
        fun file(lastHash: Int, lastAt: Long) = bytes {
            writeInt(0x56464C32)
            writeInt(1)
            writeInt(1)
            writeLong(0xFFFFFFFF_00000002uL.toLong()) // tile (-1, 2), its x in the high half
            writeInt(4)
            for (hash in listOf(11, 12, 13, lastHash)) writeInt(hash)
            for (at in listOf(100L, 200L, 300L, lastAt)) writeLong(at)
        }
        put("voxy-flat-minecraft_overworld.bin", file(14, 400L))
        val record = FlatRecord(folder, Runnable::run)
        assertTrue(record.has(world, -1, 2, 64))
        assertEquals(listOf(3), record.differing(world, -1, 2, intArrayOf(11, 12, 13, 99)))
        record.set(world, -1, 2, 4, 3, 99, 500L)
        record.save()
        assertArrayEquals(file(99, 500L), saved("voxy-flat-minecraft_overworld.bin"))
    }

    @Test
    fun groundGivenToDistantHorizonsReadsAndIsSavedAsItWas() {
        fun file(vararg entry: Int) = bytes {
            writeInt(0x44484732)
            writeInt(1)
            writeInt(1)
            writeLong(first)
            writeByte(entry.size)
            entry.forEach(::writeInt)
        }
        put("dh-ground-minecraft_overworld.bin", file(1_000, 5, 6, 7))
        val ground = DhGround(folder, Runnable::run)
        assertTrue(ground.isOurs(world, -1, 2, 7))
        assertFalse(ground.isOurs(world, -1, 2, 8))
        ground.gave(world, -1, 2, hash = 8, before = 7, at = 2_000_000L)
        ground.save()
        assertArrayEquals(file(2_000, 7, 8, 6, 7), saved("dh-ground-minecraft_overworld.bin"))
    }

    @Test
    fun gapsInXaerosMapReadAndAreSavedAsTheyWere() {
        fun file(vararg keys: Long) = bytes {
            writeInt(0x534D4731)
            writeInt(1)
            writeInt(keys.size)
            keys.forEach(::writeLong)
        }
        put("layer-gaps-minecraft_the_nether_cave_3.bin", file(first, second))
        val store = XaeroGapStore(folder, Runnable::run)
        val gaps = store.gapsIn("minecraft:the_nether cave 3")
        assertEquals(setOf(first, second), gaps.toSet())
        gaps.remove(second)
        store.save()
        assertArrayEquals(file(first), saved("layer-gaps-minecraft_the_nether_cave_3.bin"))
    }
}
