package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.serverdata.BobbyPutBack
import com.skystormer.skysmapexposer.serverdata.Origin
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.SavedChunk
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import com.skystormer.skysmapexposer.terrain.DhGround
import com.skystormer.skysmapexposer.terrain.DhInLine
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.SyncIndex
import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.ChunkPos
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.Executor

/** Telling this mod's land from yours in Bobby and Distant Horizons, and never writing over yours. */
class FarLandTest {

    private val direct = Executor { it.run() }
    private val world = "minecraft:overworld"
    private val size = 64

    private val given = 1_000_000L
    private val dropped = given + DhGround.TAKING_IN_MS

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
    fun `what Distant Horizons was given is waited for until it has it, and what it threw away is in doubt`() {
        val line = DhInLine()
        val (a, b, c) = (1..3).map { ChunkPos(it, 0) }
        for ((i, pos) in listOf(a, b, c).withIndex()) line.gave(world, pos, hash = i + 1, record = i + 10, at = given)
        fun look(at: Long, inLine: ChunkPos? = null) = line.look(world, { it == inLine }, { if (it == a) 1 else 0 }, at).mapValues { it.value.record }
        assertEquals(emptyMap<ChunkPos, Int>(), look(given))
        assertFalse(line.isWaiting(world, a), "taken in")
        assertTrue(line.isWaiting(world, b) && line.isWaiting(world, c))
        assertFalse(line.isWaiting("minecraft:the_nether", b))
        assertEquals(mapOf(b to 11), look(dropped, inLine = c), "still in line is not lost")
        assertFalse(line.isWaiting(world, b))
        line.gave(world, a, hash = 7, record = 12, at = dropped)
        assertEquals(mapOf(a to 12), look(dropped - 5_000L, inLine = c), "the clock was set back: not waited for until it has caught up")
        assertEquals(mapOf(world to listOf(c)), line.leave().mapValues { it.value.keys.toList() })
        assertFalse(line.isWaiting(world, c))
    }

    @Test
    fun `a chunk Distant Horizons threw away as you left is given again`(@TempDir folder: Path) {
        val records = ServerRecords(folder)
        val pos = ChunkPos(4, 5)
        records.dhSyncIndex.put(world, 4, 5, 77, 3, hires3d = true)
        val record = records.dhSyncIndex.get(world, 4, 5)
        records.dhInLine.gave(world, pos, hash = 9, record = record)
        records.doubtDhInLine()
        val now = records.dhSyncIndex.get(world, 4, 5)
        assertTrue(now > 0 && now != record)
        records.doubtDhInLine()
        assertEquals(now, records.dhSyncIndex.get(world, 4, 5), "once")
        // On a server without a BlueMap any more the records are closed by themselves.
        records.dhInLine.gave(world, pos, hash = 9, record = now)
        records.end(restarting = true, handOver = true)
        assertEquals(now, records.dhSyncIndex.get(world, 4, 5), "they go on being used")
        records.end(restarting = true, handOver = false)
        assertTrue(records.dhSyncIndex.get(world, 4, 5) != now)
    }

    @Test
    fun `putting a chunk back into Bobby stops what live sync made ready from before`(@TempDir folder: Path) {
        val index = SyncIndex(folder, direct)
        val before = index.rewrites
        var saved = ""
        index.rewrite { saved = "yours" }
        assertEquals("yours", saved)
        assertTrue(index.rewrites != before)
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

    @Test
    fun `a chunk of yours with something of BlueMap's in it stays yours`() {
        TestGround.start()
        val version = SharedConstants.getCurrentVersion().dataVersion().version()
        val seen = CompoundTag().apply { putInt("DataVersion", version) }
        fun over(saved: CompoundTag) = CompoundTag().apply {
            putInt("DataVersion", version)
            SavedChunk.noteOver(this, saved)
        }
        val held = SavedChunk.held(over(seen))
        assertEquals(Origin.BLUEMAP_OVER_SEEN, held.origin)
        assertFalse(BobbyTarget.isOurs(over(seen)))
        // As old as your visit: what the server has under the ground can be newer than that, though not than BlueMap's picture.
        val visited = seen.copy().apply { putLong("age", 9_000_000L) }
        assertEquals(SavedChunk.held(visited).time, SavedChunk.held(over(over(visited))).time)
        assertEquals(Origin.BLUEMAP_OVER_SEEN, SavedChunk.held(over(over(seen))).origin, "however often")
        // A newer copy from the server goes in as it does over your own land, an older one does not.
        assertEquals(Rules.Action.MERGE, Rules.action(held, held.time + 60L))
        assertEquals(Rules.Action.KEEP, Rules.action(held, held.time - 60L))
        assertTrue(BobbyPutBack.mayPutBack(held.origin), "yours from before can be put back over it")
        // The server's stays the server's, as old as it was.
        val sent = CompoundTag().apply {
            putInt("DataVersion", version)
            SavedChunk.noteServer(this, 5_000L, overSeen = true)
        }
        assertEquals(SavedChunk.held(sent), SavedChunk.held(over(sent)))
    }
}
