package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.ChunkRebuilder
import com.skystormer.skysmapexposer.terrain.CopySync
import com.skystormer.skysmapexposer.terrain.DhGround
import com.skystormer.skysmapexposer.terrain.FlatRecord
import com.skystormer.skysmapexposer.terrain.HiresTile
import com.skystormer.skysmapexposer.terrain.LiveCopy
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.ChunkPos
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.Executor

/** Live sync for Bobby and Distant Horizons ([CopySync]): only ground this mod wrote is rebuilt. */
class CopySyncTest {

    private val direct = Executor { it.run() }
    private val world = "minecraft:overworld"
    private val size = 64

    /** Four squares of 32 blocks, 2 by 2 chunks each. */
    private val hashes = intArrayOf(1, 5, 3, 4)
    private val layout = BlueMap.HiresLayout(32, 0, 0)

    private class Copy(folder: Path, io: Executor, val mine: Set<ChunkPos>) : LiveCopy {
        override val name = "Test"
        override val flat = FlatRecord(folder, io, "test-flat")
        val written = ArrayList<ChunkPos>()
        var answer = LiveCopy.Written.WRITTEN
        var trouble: Throwable? = null
        override fun ours(positions: List<ChunkPos>): Set<ChunkPos> {
            trouble?.let { throw it }
            return positions.filterTo(HashSet()) { it in mine }
        }

        override fun replace(chunk: BuiltChunk, canWrite: () -> Boolean): LiveCopy.Written {
            if (!canWrite()) return LiveCopy.Written.NOT_OURS
            written += chunk.pos
            return answer
        }
    }

    private val tile = CopySync.Got(ChunkRebuilder.Tile(HiresTile.read(ByteArray(0)), 0, 0))
    private fun built(chunks: List<ChunkPos>) = chunks.map { BuiltChunk(it, 0, emptyArray(), emptyArray(), emptyArray(), 0, 0) }

    private fun update(sync: CopySync, asked: MutableList<Pair<Int, Int>> = ArrayList(), stopped: Boolean = false, tileAt: (Int, Int) -> CopySync.Got = { _, _ -> tile }) =
        sync.update(sync.copies, layout, 0, 0, { x, z -> asked += x to z; tileAt(x, z) }, { chunks, _ -> built(chunks) }, { stopped })

    @Test
    fun `the first look only records, and later only squares with ground of ours are looked at`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(2, 0)))
        val sync = CopySync(world, listOf(copy)) { false }
        assertTrue(sync.compare(0, 0, size, hashes, 10L))
        assertTrue(sync.cells.isEmpty())
        val later = intArrayOf(9, 9, 3, 9)
        assertTrue(sync.compare(0, 0, size, later, 20L))
        assertEquals(listOf(1), sync.cells.map { it.cell })
        // The others are on record now; the one with our ground only once it was brought up to date.
        assertEquals(listOf(1), copy.flat.differing(world, 0, 0, later))
        sync.compare(0, 0, size, later, 30L)
        assertEquals(1, sync.cells.size, "asked for once, however often it is found")
    }

    @Test
    fun `a 3D change that was not written is found again, though the flat tile looks the same`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(2, 0)))
        val sync = CopySync(world, listOf(copy)) { false }
        sync.compare(0, 0, size, hashes, 10L)
        copy.flat.lookAgain(world, 32..63, 0..31, size, 15L)
        copy.flat.save()
        val rejoined = CopySync(world, listOf(Copy(folder, direct, copy.mine))) { false }
        rejoined.compare(0, 0, size, hashes, 20L)
        assertEquals(listOf(1), rejoined.cells.map { it.cell })
    }

    @Test
    fun `nothing is downloaded where nothing is ours`(@TempDir folder: Path) {
        val asked = ArrayList<Pair<Int, Int>>()
        val sync = CopySync(world, listOf(Copy(folder, direct, emptySet()))) { false }
        assertTrue(update(sync, asked).settled)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `only our chunks are written, and not one the server has sent`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(0, 0), ChunkPos(1, 1)))
        val sync = CopySync(world, listOf(copy)) { it == ChunkPos(1, 1) }
        assertTrue(update(sync).settled)
        assertEquals(listOf(ChunkPos(0, 0)), copy.written)
        assertEquals(1, sync.written)
    }

    @Test
    fun `a failed tile, a busy mod or a mod in trouble leaves it for later`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(0, 0)))
        val sync = CopySync(world, listOf(copy)) { false }
        val failed = update(sync) { _, _ -> CopySync.Got(null, failed = true) }
        assertTrue(failed.failed && !failed.settled && copy.written.isEmpty())
        // BlueMap has no tile there any more: what is filled stays.
        assertTrue(update(sync) { _, _ -> CopySync.Got(null) }.settled && copy.written.isEmpty())
        copy.answer = LiveCopy.Written.LATER
        assertTrue(update(sync).let { it.later && !it.settled })
        for (trouble in listOf(IllegalStateException("not now"), NoSuchMethodError("gone"))) {
            copy.trouble = trouble
            assertTrue(update(sync).let { it.failed && !it.settled })
        }
        assertFalse(update(sync, stopped = true).settled)
    }

    @Test
    fun `one mod in trouble does not keep the other from its update`(@TempDir folder: Path) {
        val broken = Copy(folder.resolve("a"), direct, emptySet()).apply { trouble = IllegalStateException("not now") }
        val fine = Copy(folder.resolve("b"), direct, setOf(ChunkPos(0, 0)))
        val looked = update(CopySync(world, listOf(broken, fine)) { false })
        assertTrue(looked.failed)
        assertEquals(listOf(ChunkPos(0, 0)), fine.written)
    }

    @Test
    fun `Distant Horizons ground is ours only while DH has the hash of what it was given`(@TempDir folder: Path) {
        val ground = DhGround(folder, direct)
        assertFalse(ground.isOurs(world, 3, -4, 0), "never given")
        ground.gave(world, 3, -4, hash = -77, before = 0)
        assertTrue(ground.isOurs(world, 3, -4, 0), "not taken in yet")
        assertFalse(ground.hasLanded(world, 3, -4, 0))
        assertTrue(ground.hasLanded(world, 3, -4, -77))
        assertFalse(ground.isOurs(world, 3, -4, 12345), "a real chunk came after it")
        ground.gave(world, 3, -4, hash = 5, before = -77)
        ground.gave(world, 1, 1, hash = 6, before = 0)
        ground.forget(world, 1, 1)
        ground.save()
        val again = DhGround(folder, direct)
        assertTrue(again.isOurs(world, 3, -4, 5) && again.isOurs(world, 3, -4, -77))
        assertFalse(again.isOurs(world, 3, -4, 0))
        assertFalse(again.isOurs(world, 1, 1, 6), "you were there")
    }

    @Test
    fun `a chunk saved by Bobby itself is not ours`() {
        assertFalse(BobbyTarget.isOurs(CompoundTag()))
        assertTrue(BobbyTarget.isOurs(CompoundTag().apply { putBoolean(BobbyTarget.MARKER, true) }))
    }
}
