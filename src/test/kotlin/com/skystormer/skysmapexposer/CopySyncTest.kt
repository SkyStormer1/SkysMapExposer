package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import com.skystormer.skysmapexposer.terrain.BuiltChunk
import com.skystormer.skysmapexposer.terrain.ChunkRebuilder
import com.skystormer.skysmapexposer.terrain.CopySync
import com.skystormer.skysmapexposer.terrain.DhGround
import com.skystormer.skysmapexposer.terrain.FillTarget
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
        val times = ArrayList<Pair<ChunkPos, Long>>()
        var answer = LiveCopy.Written.WRITTEN
        var trouble: Throwable? = null
        var servers: Map<ChunkPos, Long> = emptyMap()
        override fun servers(positions: List<ChunkPos>) = servers.filterKeys { it in positions }
        override fun ours(positions: List<ChunkPos>): Set<ChunkPos> {
            trouble?.let { throw it }
            return positions.filterTo(HashSet()) { it in mine }
        }

        override fun replace(chunk: BuiltChunk, oldUntil: Long, canWrite: () -> Boolean): LiveCopy.Written {
            if (!canWrite()) return LiveCopy.Written.NOT_OURS
            written += chunk.pos
            times += chunk.pos to oldUntil
            return answer
        }
    }

    private val tile = CopySync.Got(ChunkRebuilder.Tile(HiresTile.read(ByteArray(0)), 0, 0))
    private fun built(chunks: List<ChunkPos>) = chunks.map { BuiltChunk(it, 0, emptyArray(), emptyArray(), emptyArray(), 0, 0) }

    private fun update(sync: CopySync, asked: MutableList<Pair<Int, Int>> = ArrayList(), stopped: Boolean = false, oldUntil: Long = 0L, tileAt: (Int, Int) -> CopySync.Got = { _, _ -> tile }) =
        sync.update(sync.copies, layout, 0, 0, { x, z -> asked += x to z; tileAt(x, z) }, { chunks, _ -> built(chunks) }, { stopped }, oldUntil)

    @Test
    fun `ground with nothing on record is only recorded, and later squares that changed are found`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(2, 0)))
        val sync = CopySync(world, listOf(copy)) { false }
        assertTrue(sync.compare(0, 0, size, hashes, 10L))
        assertTrue(sync.cells.isEmpty(), "a big old fill is not downloaded all over again")
        assertTrue(copy.flat.differing(world, 0, 0, hashes).isEmpty())
        assertTrue(sync.compare(0, 0, size, intArrayOf(9, 9, 3, 9), 20L))
        assertEquals(listOf(1), sync.cells.map { it.cell })
        assertEquals(listOf(1), copy.flat.differing(world, 0, 0, intArrayOf(9, 9, 3, 9)), "on record only once it was brought up to date")
        sync.compare(0, 0, size, intArrayOf(9, 9, 3, 9), 30L)
        assertEquals(1, sync.cells.size, "asked for once, however often it is found")
    }

    @Test
    fun `a change between the fill and the first look is found, and older ground there is looked at too`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(0, 0), ChunkPos(2, 0)))
        copy.flat.beforeFill(world, 0, 0, hashes, 10L) { false }
        val sync = CopySync(world, listOf(copy)) { false }
        assertTrue(sync.compare(0, 0, size, hashes, 20L) && sync.cells.isEmpty(), "nothing changed since")
        assertTrue(sync.compare(0, 0, size, intArrayOf(1, 9, 3, 4), 30L))
        assertEquals(listOf(1), sync.cells.map { it.cell })

        // Another fill over the same tile, where square 0 had ground of ours before and square 2 had none.
        copy.flat.beforeFill(world, 0, 0, intArrayOf(8, 5, 8, 4), 40L) { it == 0 }
        assertEquals(listOf(0), copy.flat.differing(world, 0, 0, intArrayOf(8, 5, 8, 4)))
        val fresh = FlatRecord(folder.resolve("other"), direct, "test-flat")
        fresh.beforeFill(world, 0, 0, hashes, 10L) { it == 3 }
        assertEquals(listOf(3), fresh.differing(world, 0, 0, hashes), "what was there may be from any time")
    }

    @Test
    fun `nothing counts as dealt with while you change dimension`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(0, 0)))
        var here = false
        // As in the game: in another level every chunk counts as loaded.
        val sync = CopySync(world, listOf(copy), { here }) { !here }
        copy.flat.beforeFill(world, 0, 0, hashes, 10L) { false }
        val later = intArrayOf(9, 9, 9, 9)
        assertFalse(sync.compare(0, 0, size, later, 20L))
        assertEquals(4, copy.flat.differing(world, 0, 0, later).size)
        assertFalse(update(sync).settled)
        here = true
        assertFalse(update(sync) { _, _ -> tile.also { here = false } }.settled, "left halfway")
        here = true
        assertTrue(sync.compare(0, 0, size, later, 30L))
        assertEquals(listOf(0), sync.cells.map { it.cell })
        assertTrue(update(sync).settled)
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
    fun `the server's land beside the square that changed stays, though the same 3D tile covers it`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(1, 1)))
        copy.servers = mapOf(ChunkPos(0, 0) to 6_000L, ChunkPos(1, 0) to 6_000L)
        val sync = CopySync(world, listOf(copy)) { false }
        val looked = sync.update(sync.copies, layout, 0, 0, { _, _ -> tile }, { chunks, _ -> built(chunks) }, { false }, oldUntil = 9_000_000L) { it == ChunkPos(0, 0) }
        assertTrue(looked.settled)
        assertEquals(setOf(ChunkPos(0, 0) to 9_000_000L, ChunkPos(1, 1) to 0L), copy.times.toSet(), "what this mod filled there is still brought up to date")
    }

    @Test
    fun `the server's land is only replaced by something BlueMap drew after it`(@TempDir folder: Path) {
        val minute = 60_000L
        val copy = Copy(folder, direct, emptySet())
        // From minute 100, in square 0; and from minute 200, in square 1.
        copy.servers = mapOf(ChunkPos(0, 0) to 6_000L, ChunkPos(2, 0) to 12_000L)
        val sync = CopySync(world, listOf(copy)) { false }
        sync.compare(0, 0, size, hashes, 150 * minute)
        val later = intArrayOf(9, 9, 9, 9)
        assertTrue(sync.compare(0, 0, size, later, 300 * minute))
        assertEquals(listOf(0), sync.cells.map { it.cell }, "square 1 may have changed before the server's copy")
        assertEquals(listOf(0), copy.flat.differing(world, 0, 0, later))
        assertTrue(update(sync, oldUntil = sync.cells.first().oldUntil).settled)
        assertEquals(listOf(ChunkPos(0, 0)), copy.written)
        update(sync)
        assertEquals(1, copy.written.size, "without a time it can't be told")
    }

    @Test
    fun `what the server sends now is left to it, and looked at once it stops`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(0, 0), ChunkPos(2, 0)))
        var sends = true
        val sync = CopySync(world, listOf(copy), covered = { _, at -> sends && at.x() < 2 }) { false }
        sync.compare(0, 0, size, hashes, 10L)
        val later = intArrayOf(9, 9, 3, 4)
        assertTrue(sync.compare(0, 0, size, later, 20L))
        assertEquals(listOf(1), sync.cells.map { it.cell })
        assertEquals(listOf(0, 1), copy.flat.differing(world, 0, 0, later), "still to be done")
        assertFalse(update(sync).settled)
        assertTrue(copy.written.isEmpty())
        sends = false
        sync.compare(0, 0, size, later, 30L)
        assertEquals(setOf(0, 1), sync.cells.map { it.cell }.toSet())
        assertTrue(update(sync).settled)
        assertEquals(listOf(ChunkPos(0, 0)), copy.written)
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
        copy.answer = LiveCopy.Written.GIVEN
        assertTrue(update(sync).let { it.later && !it.settled }, "handed over is not taken in")
        copy.answer = LiveCopy.Written.SAME
        assertTrue(update(sync).settled)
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

    private val given = 1_000_000L
    private val dropped = given + DhGround.TAKING_IN_MS

    @Test
    fun `a mod that closed its world as you leave is not warned of, one in trouble is`(@TempDir folder: Path) {
        val copy = Copy(folder, direct, setOf(ChunkPos(0, 0))).also { it.trouble = LiveCopy.Closed("has no world loaded") }
        val said = ArrayList<String>()
        val sync = CopySync(world, listOf(copy), warn = { said += it }) { false }
        assertTrue(update(sync).failed, "looked at again all the same")
        assertTrue(said.isEmpty(), said.toString())
        copy.trouble = IllegalStateException("cannot read its files")
        assertTrue(update(sync).failed)
        assertEquals(1, said.size, said.toString())
    }

    @Test
    fun `Distant Horizons ground is ours only while DH has the hash of what it was given`(@TempDir folder: Path) {
        val ground = DhGround(folder, direct)
        assertFalse(ground.isOurs(world, 3, -4, 0, given), "never given")
        ground.gave(world, 3, -4, hash = -77, before = 0, at = given)
        assertTrue(ground.isOurs(world, 3, -4, 0, given) && ground.isTakingIn(world, 3, -4, 0, given))
        assertFalse(ground.isTakingIn(world, 3, -4, -77, given), "taken in")
        assertTrue(ground.isOurs(world, 3, -4, -77, dropped))
        assertFalse(ground.isOurs(world, 3, -4, 12345, given), "a real chunk came after it")
        ground.gave(world, 1, 1, hash = 6, before = 0, at = given)
        ground.forget(world, 1, 1)
        ground.save()
        val again = DhGround(folder, direct)
        assertTrue(again.knows(world, 3, -4) && again.isOurs(world, 3, -4, -77, dropped) && again.isOurs(world, 3, -4, 0, given))
        assertFalse(again.knows(world, 1, 1), "you were there")
        again.forgetAll(world)
        assertFalse(again.isOurs(world, 3, -4, -77, given))
    }

    @Test
    fun `a chunk Distant Horizons never took in does not make its ground ours for good`(@TempDir folder: Path) {
        val ground = DhGround(folder, direct)
        // With DH's check for unchanged chunks off it has no hash, before or after: 0 says nothing.
        ground.gave(world, 0, 0, hash = 5, before = 0, at = given)
        assertFalse(ground.isOurs(world, 0, 0, 0, dropped))
        assertFalse(ground.isTakingIn(world, 0, 0, 0, dropped), "given up on, so it can be given again")
        // The clock was set back: not still being taken in for years.
        assertFalse(ground.isTakingIn(world, 0, 0, 0, given - 5_000L))
    }

    @Test
    fun `a second chunk that Distant Horizons drops leaves the first one ours`(@TempDir folder: Path) {
        val ground = DhGround(folder, direct)
        ground.gave(world, 0, 0, hash = 5, before = 0, at = given)
        ground.gave(world, 0, 0, hash = 6, before = 0, at = given)
        assertTrue(ground.isOurs(world, 0, 0, 5, dropped), "the first landed, the second did not")
        assertTrue(ground.isOurs(world, 0, 0, 6, dropped))
        for (hash in 7..20) ground.gave(world, 0, 0, hash, before = hash - 1, at = given)
        assertTrue(ground.isOurs(world, 0, 0, 20, dropped) && !ground.isOurs(world, 0, 0, 5, dropped))
    }

    @Test
    fun `a chunk saved by Bobby itself is not ours`() {
        assertFalse(BobbyTarget.isOurs(CompoundTag()))
        assertTrue(BobbyTarget.isOurs(CompoundTag().apply { putBoolean(BobbyTarget.MARKER, true) }))
    }

    @Test
    fun `a fill sees that you walked through after it was planned`(@TempDir folder: Path) {
        val visits = VisitLog(folder, direct)
        val planned = 1_000_000_000L
        assertFalse(visits.seenSince(world, 0, 0, planned), "never there")
        visits.record(world, 0, 0, 1, planned - 10 * 60_000L)
        assertFalse(visits.seenSince(world, 0, 0, planned), "long before: the mod was asked what it has")
        visits.record(world, 0, 0, 2, planned - 30_000L)
        assertTrue(visits.seenSince(world, 0, 0, planned), "it may not have been saved yet when planned")
        visits.record(world, 0, 0, 3, planned + 5 * 60_000L)
        assertTrue(visits.seenSince(world, 0, 0, planned))
    }

    @Test
    fun `the game never waits for a slow mod during a fill, and where you came meanwhile is left alone`(@TempDir folder: Path) {
        val visits = VisitLog(folder, direct)
        var given = 0
        fun give(askFirst: () -> Unit) = FillTarget.giveUnlessSeen(visits, askFirst, { visits.lastSeen(world, 0, 0) != 0 }) { given++ }
        assertTrue(give {})
        assertEquals(1, given)
        assertFalse(give {
            // While the mod reads its database, the game notes that you came.
            val game = Thread { visits.record(world, 0, 0, 1) }.apply { start() }
            game.join(5_000)
            assertFalse(game.isAlive, "the game had to wait")
        })
        assertEquals(1, given)
    }

    @Test
    fun `a fill never writes over what you explored in another Minecraft version`() {
        fun saved(version: Int, ours: Boolean) = CompoundTag().apply {
            putInt("DataVersion", version)
            if (ours) putBoolean(BobbyTarget.MARKER, true)
        }
        assertTrue(BobbyTarget.mayFill(null, 5000))
        assertFalse(BobbyTarget.mayFill(saved(5000, ours = false), 5000))
        assertFalse(BobbyTarget.mayFill(saved(4900, ours = false), 5000), "Bobby can't load it, but it can still be upgraded")
        assertFalse(BobbyTarget.mayFill(CompoundTag(), 5000))
        assertFalse(BobbyTarget.mayFill(saved(5000, ours = true), 5000))
        assertTrue(BobbyTarget.mayFill(saved(4900, ours = true), 5000), "ours, and Bobby can't show it")
    }
}
