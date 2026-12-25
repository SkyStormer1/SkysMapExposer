package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertSame
import com.skystormer.skysmapexposer.backups.xaero.XaeroBackups
import java.nio.ByteBuffer
import com.skystormer.skysmapexposer.backups.BackUpChoice
import com.skystormer.skysmapexposer.backups.BackupCommands
import com.skystormer.skysmapexposer.backups.BackupLimit
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.BobbyCopies
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.backups.MapHome
import com.skystormer.skysmapexposer.backups.NotCopied
import com.skystormer.skysmapexposer.backups.RecordsThen
import com.skystormer.skysmapexposer.backups.UndoHistory
import com.skystormer.skysmapexposer.backups.UndoPlan
import com.skystormer.skysmapexposer.backups.UnfinishedUndo
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob
import com.skystormer.skysmapexposer.serverdata.BobbyPutBack
import com.skystormer.skysmapexposer.serverdata.Origin
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.BitSet

/** What is copied before something changes your map, how long it is kept, and what an undo does without a copy. */
class BackupRulesTest {

    @TempDir
    lateinit var folder: Path

    private val world = Config.OVERWORLD
    private val records by lazy { ServerRecords(folder.resolve("records")) }
    private val map by lazy { Files.createDirectories(folder.resolve("map")) }
    private val root by lazy { Files.createDirectories(folder.resolve("backups")) }
    private val origin by lazy { Backups.Origin(world, SURFACE, map, "here") }

    private fun bits(vararg chunks: Int) = BitSet().apply { chunks.forEach(::set) }
    private fun land(at: Path = map) = VisitedLand.of(records, world, 0, 0, at)

    /** Every chunk of region 0, 0 known to be BlueMap's. */
    private fun allDownloaded(minute: Int = 50) {
        for (i in 0 until 1024) {
            records.downloadedGround.record(world, i and 31, i shr 5, minute)
            records.writtenIn(map).note(world, i and 31, i shr 5, minute)
        }
    }

    // --- Whose land it is ---

    @Test
    fun `only land you were in is worth a copy`() {
        allDownloaded()
        records.downloadedGround.forget(world, 1, 0)
        records.mapServed.note(world, 1, 0, -1)
        records.downloadedGround.forget(world, 2, 0)
        records.givenLand.note(world, 2, 0, -60)
        assertFalse(land().worthCopying(null), "from BlueMap, the server, and a friend who was not there either")
        records.visits.record(world, 3, 0, 40)
        assertTrue(land().worthCopying(null))
        assertEquals(bits(3), land().yours)
    }

    @Test
    fun `land nothing is known of counts as yours, empty places do not`() {
        allDownloaded()
        records.downloadedGround.forget(world, 4, 0)
        assertTrue(land().worthCopying(null), "can't tell")
        assertTrue(land().worthCopying(bits(3, 4)))
        assertFalse(land().worthCopying(bits(3)), "there is no land at 4")
        // A guessed biome alone says nothing: filling Bobby notes one too, whatever your map has there.
        records.guessedBiomes.record(world, 4, 0, 50)
        assertTrue(land().worthCopying(bits(4)))
    }

    @Test
    fun `without records, or where they can't be trusted, everything counts`() {
        allDownloaded()
        assertTrue(VisitedLand.of(null, world, 0, 0, map).worthCopying(null))
        assertTrue(VisitedLand.of(records, world, 0, 0, map, sure = false).worthCopying(null))
    }

    @Test
    fun `records that can't be read count as not known`() {
        Files.createDirectories(folder.resolve("records"))
        allDownloaded()
        records.downloadedGround.save(Runnable::run)
        val file = Files.list(folder.resolve("records")).use { all -> all.toList().single { "downloaded-ground" in it.toString() } }
        Files.write(file, byteArrayOf(1, 2, 3))
        assertTrue(VisitedLand.of(ServerRecords(folder.resolve("records")), world, 0, 0, map).worthCopying(null))
    }

    @Test
    fun `land your map had before Bobby showed the servers still counts`() {
        records.worldMapSyncIndex.markExternal(world, 5, 0)
        ServerGround.noteOffered(records, world, 5, 0, map)
        ServerGround.noteOffered(records, world, 6, 0, map)
        ServerGround.noteBlueMapOffered(records, world, 7, 0, map)
        assertTrue(land().yours[5])
        assertFalse(land().yours[6] || land().notKnown[6])
        assertFalse(land().yours[7] || land().notKnown[7])
        // Written over for real, and so copied before.
        ServerGround.note(records, world, 5, 0, 1000, true, map)
        assertFalse(land().yours[5])
    }

    // --- The size limit ---

    private fun size(name: String, size: Long, old: Boolean = false) = BackupLimit.Batch("2026-01-0${name}_00-00-00-x", size, old)
    private fun names(vararg days: String) = days.map { "2026-01-0${it}_00-00-00-x" }

    @Test
    fun `the oldest go first, whole, until it fits, and the newest is not spared`() {
        val all = listOf(size("3", 40), size("1", 40), size("2", 40))
        assertEquals(names("1"), BackupLimit.plan(all, 120, 100, emptySet(), true).delete)
        assertEquals(names("1", "2", "3"), BackupLimit.plan(all, 120, 30, emptySet(), true).delete)
        assertEquals(emptyList<String>(), BackupLimit.plan(all, 120, null, emptySet(), true).delete)
        assertEquals(emptyList<String>(), BackupLimit.plan(all, 120, 120, emptySet(), true).delete)
        assertEquals(names("2"), BackupLimit.plan(all, 120, 100, names("1").toSet(), true).delete, "1 is in use")
    }

    @Test
    fun `old copies stay until you said they may go`() {
        val all = listOf(size("1", 500, old = true), size("2", 500, old = true), size("3", 40), size("4", 40))
        val plan = BackupLimit.plan(all, 1080, 600, emptySet(), agreed = false)
        assertEquals(emptyList<String>(), plan.delete)
        assertEquals(1 to 500L, plan.askCount to plan.askBytes)
        assertEquals(names("3"), BackupLimit.plan(all, 1080, 50, emptySet(), agreed = false).delete, "new ones keep to it by themselves")
        assertEquals(names("1"), BackupLimit.plan(all, 1080, 600, emptySet(), agreed = true).delete)
    }

    private fun batch(name: String, bytes: Int): Path {
        val batch = Files.createDirectories(root.resolve(name))
        origin.write(batch)
        Files.write(batch.resolve("0_0.zip"), ByteArray(bytes))
        return batch
    }

    @Test
    fun `a batch in use is not deleted under it, and other folders never`() {
        val first = batch("2026-01-01_10-00-00-Overworld", 5000)
        val second = batch("2026-01-02_10-00-00-Overworld", 5000)
        val mine = Files.createDirectories(root.resolve("my own copy"))
        Files.write(mine.resolve("0_0.zip"), ByteArray(9000))
        Files.createDirectories(root.resolve(".deleting-2026-01-01_09-00-00-Overworld/inside"))
        BackupLimit.hold(first)
        assertEquals(listOf(second.fileName.toString()), BackupLimit.tidy(root, 100).deleted)
        assertTrue(Files.exists(first.resolve("0_0.zip")))
        BackupLimit.letGo(first)
        assertEquals(listOf(first.fileName.toString()), BackupLimit.tidy(root, 100).deleted)
        assertEquals(listOf("my own copy"), Files.list(root).use { all -> all.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `copies in use leave less room for others`() {
        val live = batch("2026-01-01_10-00-00-live-sync-x", 600)
        batch("2026-01-02_10-00-00-Overworld", 500)
        val used = BackupLimit.sizeOf(live)
        assertEquals(1000L, BackupLimit.room(root, 1000))
        BackupLimit.hold(live)
        try {
            assertEquals(1000L - used, BackupLimit.room(root, 1000))
            assertEquals(1000L, BackupLimit.room(root, 1000, except = listOf(live)))
            assertEquals(0L, BackupLimit.room(root, 100))
            assertNull(BackupLimit.room(root, null))
            assertNull(Backups.overLimit(100, root, 1000))
            assertTrue("is left" in Backups.overLimit(600, root, 1000)!!)
            assertTrue("more than your limit" in Backups.overLimit(1100, root, 1000)!!)
        } finally {
            BackupLimit.letGo(live)
        }
    }

    @Test
    fun `other files in the folder do not push your copies out`() {
        batch("2026-01-01_10-00-00-Overworld", 500)
        val mine = Files.createDirectories(root.resolve("my own copy"))
        Files.write(mine.resolve("0_0.zip"), ByteArray(90_000))
        val done = BackupLimit.tidy(root, 5000)
        assertEquals(emptyList<String>(), done.deleted)
        assertTrue(done.size < 5000)
    }

    @Test
    fun `an undo says so if its copy does not fit beside those in use`() {
        val was = Config.backupLimitMb
        val live = batch("2026-01-01_10-00-00-live-sync-x", 70 shl 20)
        val undo = undoBatch(100 * MINUTE)
        Files.write(undo.resolve("0_0.zip"), ByteArray(3))
        Files.write(map.resolve("0_0.zip"), ByteArray(40 shl 20))
        BackupLimit.hold(live)
        BackupLimit.hold(undo)
        try {
            Config.backupLimitMb = 100
            assertTrue("you can't take this back" in UndoPlan.of(preview(undo), records, sure = true, redo = false).describe(redo = false))
            BackupLimit.letGo(live)
            assertFalse("you can't take this back" in UndoPlan.of(preview(undo), records, sure = true, redo = false).describe(redo = false))
        } finally {
            Config.backupLimitMb = was
            BackupLimit.letGo(live)
            BackupLimit.letGo(undo)
        }
    }

    @Test
    fun `copies without this versions mark are old, and a yes is remembered`() {
        val old = batch("2026-01-01_10-00-00-Overworld", 5000)
        Files.writeString(old.resolve(Backups.INFO), """{"dimension":"$world","layer":0,"folder":"x","server":"here","created":1}""")
        val asked = BackupLimit.tidy(root, 100)
        assertEquals(emptyList<String>(), asked.deleted)
        assertEquals(1, asked.plan.askCount)
        Files.writeString(root.resolve(BackupLimit.AGREED), "")
        assertEquals(1, BackupLimit.tidy(root, 100).deleted.size)
    }

    @Test
    fun `undo and redo leave out the changes whose copies are gone`() {
        val history = UndoHistory()
        history.changed(".zip", "a", "A")
        history.changed(".zip", "b", "B")
        history.changed(".zip", "c", "C")
        history.undone(history.toUndo(".zip")!!, "C2")
        assertTrue(history.dropGone { it != "C2" && it != "B" })
        assertNull(history.toRedo(".zip"))
        assertEquals("a", history.toUndo(".zip")!!.what)
        assertFalse(history.dropGone { true })
    }

    @Test
    fun `a job is sized by the regions that may have your land`() {
        Files.write(map.resolve("0_0.zip"), ByteArray(300))
        Files.write(map.resolve("1_0.zip"), ByteArray(70))
        allDownloaded()
        val regions = listOf("0_0.zip", "1_0.zip", "9_9.zip")
        assertEquals(70, Backups.estimate(map, regions, records, world, sure = true))
        assertEquals(370, Backups.estimate(map, regions, records, world, sure = false))
        assertTrue(BackupLimit.isOver(371, 370))
        assertFalse(BackupLimit.isOver(371, null))
    }

    @Test
    fun `a job that reaches the limit part way stops copying only if you said to go on`() {
        val was = Config.backupLimitMb
        val mb = 1L shl 20
        try {
            Config.backupLimitMb = 100
            Backups.forget()
            assertFalse(Backups.withoutRoom(60 * mb))
            assertFalse(Backups.withoutRoom(60 * mb), "never asked, so everything is copied")
            Backups.forget()
            Backups.partOnly = true
            assertFalse(Backups.withoutRoom(60 * mb))
            assertTrue(Backups.withoutRoom(60 * mb))
            assertFalse(Backups.withoutRoom(30 * mb), "a smaller one still fits")
        } finally {
            Config.backupLimitMb = was
            Backups.forget()
        }
    }

    // --- Undo without a copy ---

    private fun preview(batch: Path) = Backups.preview(root, batch.fileName.toString(), false, "here", null, MapHome(map.parent, "xaero/world-map") { null }).first!!

    private fun undoBatch(created: Long): Path {
        val batch = Files.createDirectories(root.resolve("2026-01-05_10-00-00-Overworld"))
        Backups.Origin(world, SURFACE, map, "here", created).write(batch)
        return batch
    }

    @Test
    fun `undo clears what was written there since, and never land you were in`() {
        val batch = undoBatch(100 * MINUTE)
        NotCopied.write(batch, "0_0.zip", NotCopied.Why.NOT_VISITED, 100 * MINUTE)
        records.downloadedGround.record(world, 0, 0, 90)
        records.downloadedGround.record(world, 1, 0, 100)
        records.mapServedAt.note(world, 2, 0, 101)
        records.givenLand.note(world, 3, 0, -101)
        records.downloadedGround.record(world, 4, 0, 101)
        records.visits.record(world, 4, 0, 102)
        records.givenLand.note(world, 5, 0, 101)
        records.givenLand.note(world, 6, 0, ServerRecords.LAND_BEFORE)
        records.mapServedAt.note(world, 6, 0, 101)
        for ((x, minute) in listOf(90, 100, 101, 101, 101, 101, 101).withIndex()) records.writtenIn(map).note(world, x, 0, minute)
        assertTrue(Backups.hasCopies(batch))
        val plan = UndoPlan.of(preview(batch), records, sure = true, redo = false)
        assertEquals(mapOf((0 to 0) to bits(1, 2, 3, 5)), plan.clear)
        assertEquals(listOf(0, 1, 0), listOf(plan.back, plan.cleared, plan.lost))
        assertTrue(plan.files.isEmpty())

        // You come there while it is being cleared.
        val rule = plan.rule(records) {}
        assertTrue(rule.clears(1, 0))
        records.visits.record(world, 1, 0, 103)
        assertFalse(rule.clears(1, 0))
        assertFalse(rule.clears(0, 0))
        // And it can be downloaded again.
        // You left when it had got to chunk 2.
        rule.undo!!.done(0, 0) { x, _ -> x <= 2 }
        assertEquals(0, records.downloadedGround.lastSeen(world, 2, 0))
        assertEquals(-101, records.givenLand.lastSeen(world, 3, 0), "still there")
        rule.undo!!.done(0, 0) { _, _ -> true }
        assertEquals(0, records.givenLand.lastSeen(world, 3, 0))
        assertEquals(100, records.downloadedGround.lastSeen(world, 1, 0), "yours now, so left alone")
    }

    @Test
    fun `a region that had no file keeps what you explored there since`() {
        val batch = undoBatch(100 * MINUTE)
        for (region in listOf("0_0.zip", "1_0.zip")) Files.writeString(batch.resolve(region + Backups.ABSENT), "")
        records.downloadedGround.record(world, 0, 0, 101)
        records.visits.record(world, 9, 0, 105)
        records.downloadedGround.record(world, 40, 0, 101)
        val plan = UndoPlan.of(preview(batch), records, sure = true, redo = false)
        assertEquals(listOf("1_0.zip" + Backups.ABSENT), plan.files)
        assertEquals(mapOf((0 to 0) to bits(0)), plan.clear)
        assertEquals(2, plan.cleared)
    }

    @Test
    fun `in the Nether what you saw since stays, and a region going back whole says what goes with it`() {
        val batch = undoBatch(100 * MINUTE)
        for (region in listOf("0_0.zip", "1_0.zip")) Files.writeString(batch.resolve(region + Backups.ABSENT), "")
        for (region in listOf("2_0.zip", "3_0.zip")) Files.writeString(batch.resolve(region), "before")
        records.downloadedGround.record(world, 0, 0, 101)
        records.downloadedGround.record(world, 9, 0, 101)
        records.visits.record(world, 9, 0, 105)
        // On another layer, before any of this.
        records.visits.record(world, 40, 0, 50)
        records.visits.record(world, 64, 0, 105)
        records.visits.record(world, 96, 0, 50)
        val plan = UndoPlan.of(preview(batch), records, sure = false, redo = false)
        assertEquals(listOf("1_0.zip" + Backups.ABSENT, "2_0.zip", "3_0.zip"), plan.files)
        assertEquals(mapOf((0 to 0) to bits(0)), plan.clear)
        assertEquals(listOf(2, 1, 1), listOf(plan.cleared, plan.stays, plan.newer))
        val said = plan.describe(redo = false)
        assertTrue("1 region had no land that you or a friend explored" in said, said)
        assertTrue("What you saw there stays" in said, said)
        assertTrue("What your map drew there since goes too" in said, said)
    }

    @Test
    fun `an undo the game closes on can be undone itself`() {
        val batch = undoBatch(1)
        for (region in listOf("0_0.zip", "1_0.zip")) {
            Files.writeString(batch.resolve(region), "before")
            Files.writeString(map.resolve(region), "after")
        }
        BackupCommands.changed(".zip", "a download", batch.fileName.toString(), root = root)
        val undoing = preview(batch).also { it.started = BackupCommands.beginning(root, ".zip", "a download", redo = false) }
        assertThrows(Error::class.java) {
            Backups.putBack(root, undoing, "here") { from, into, entry ->
                if (entry.startsWith("1")) throw Error("the game closes")
                Backups.putBackFile(from, into, entry)
            }
        }
        val left = root.resolve(BackupCommands.newestBatches(root).single())
        assertNotEquals(batch, left)
        assertEquals("after", Files.readString(left.resolve("0_0.zip")))
    }

    @Test
    fun `a redo clears nothing, and nor does a note that can't be read or land that was taken off`() {
        val batch = undoBatch(100 * MINUTE)
        NotCopied.write(batch, "0_0.zip", NotCopied.Why.NOT_VISITED, 100 * MINUTE)
        records.downloadedGround.record(world, 0, 0, 101)
        assertFalse(UndoPlan.of(preview(batch), records, sure = true, redo = true).any)
        Files.writeString(batch.resolve("0_0.zip" + NotCopied.SUFFIX), "??")
        assertFalse(UndoPlan.of(preview(batch), records, sure = true, redo = false).any)
        NotCopied.write(batch, "0_0.zip", NotCopied.Why.TAKEN_OFF, 100 * MINUTE)
        val plan = UndoPlan.of(preview(batch), records, sure = true, redo = false)
        assertFalse(plan.any)
        assertEquals(1, plan.lost)
    }

    // --- One map or another ---

    @Test
    fun `land downloaded into one map says nothing about another`() {
        allDownloaded()
        assertFalse(land().worthCopying(null))
        // JourneyMap beside Xaero's, or another world behind the same address.
        val other = Files.createDirectories(folder.resolve("other map"))
        assertTrue(land(other).worthCopying(null))
        assertFalse(land(other).worthCopying(BitSet()), "it has no land there")
        Files.write(other.resolve("0_0.zip"), ByteArray(300))
        assertEquals(300, Backups.estimate(other, listOf("0_0.zip"), records, world, sure = true))
        ServerGround.note(records, world, 5, 0, 1000, true, other)
        assertFalse(land(other).notKnown[5])
        assertTrue(land(other).notKnown[6])
        // An undo there leaves alone what the other map had written.
        val batch = undoBatch(100 * MINUTE)
        records.downloadedGround.record(world, 1, 0, 101)
        records.writtenIn(other).note(world, 1, 0, 101)
        NotCopied.write(batch, "0_0.zip", NotCopied.Why.NOT_VISITED, 100 * MINUTE)
        val plan = UndoPlan.of(preview(batch), records, sure = true, redo = false)
        assertFalse(plan.any)
        assertEquals(1, plan.lost)
    }

    @Test
    fun `records from before the map was noted are not sure enough to go without a copy`() {
        // Started from the guessed biomes, which also has chunks that only went into Bobby.
        records.guessedBiomes.record(world, 1, 0, 50)
        assertEquals(50, records.downloadedGround.lastSeen(world, 1, 0), "still BlueMap's for live sync")
        assertTrue(land().worthCopying(bits(1)))
    }

    @Test
    fun `which map land was written into survives a restart, and a restore takes it back`() {
        val chunks = listOf(1 to 0, 2 to 0)
        DownloadedGround.noteFriends(records, world, 0, 0, chunks, BitSet(), map)
        assertEquals(bits(1, 2), VisitedLand.of(records, world, 0, 0, map).notKnown.apply { flip(0, 1024) })
        records.save()
        records.close()
        val again = ServerRecords(folder.resolve("records"))
        assertFalse(VisitedLand.of(again, world, 0, 0, map).notKnown[1])
        DownloadedGround.restored(again, world, listOf(0 to 0), copiedAt = 0, map = map)
        assertTrue(VisitedLand.of(again, world, 0, 0, map).notKnown[1])
        again.close()
    }

    @Test
    fun `it says how many regions go back and how many are cleared`() {
        val batch = undoBatch(100 * MINUTE)
        Files.write(batch.resolve("0_0.zip"), ByteArray(3))
        Files.write(map.resolve("0_0.zip"), ByteArray(500))
        Files.writeString(batch.resolve("1_0.zip" + Backups.ABSENT), "")
        NotCopied.write(batch, "2_0.zip", NotCopied.Why.NO_ROOM, 100 * MINUTE)
        val plan = UndoPlan.of(preview(batch), records, sure = true, redo = false)
        val said = plan.describe(redo = false, limit = 400)
        assertTrue("1 region goes back as it was." in said, said)
        assertTrue("1 region had no land that you or a friend explored" in said, said)
        assertTrue("had no room for a copy" in said, said)
        assertTrue("you can't take this back" in said, said)
        assertFalse("you can't take this back" in plan.describe(redo = false, limit = 500))
        assertEquals("regions put back: 1, cleared: 1", plan.done())
    }

    @Test
    fun `a redo brings back downloaded land, what the undo cleared included`() {
        val batch = undoBatch(100 * MINUTE)
        Files.writeString(batch.resolve("-1,-1.png" + Backups.ABSENT), "")
        NotCopied.write(batch, "0,0.png", NotCopied.Why.NOT_VISITED, 100 * MINUTE)
        for (region in listOf("-1,-1.png", "0,0.png")) Files.writeString(map.resolve(region), "the download")
        records.downloadedGround.record(world, 0, 0, 101)
        records.writtenIn(map).note(world, 0, 0, 101)
        val plan = UndoPlan.of(preview(batch), records, sure = true, redo = false)
        assertEquals(setOf(0 to 0), plan.clear.keys)
        assertEquals(24, plan.copySize)

        // The part that clears copies what it takes off, and the rest is put back after it.
        val cleared = Files.createDirectories(root.resolve("2026-01-05_11-00-00-Overworld"))
        Backups.Origin(world, SURFACE, map, "here", 1).write(cleared)
        Backups.copyAside(map, cleared, "0,0.png")
        Files.writeString(cleared.resolve("list.txt"), "b")
        val restored = Backups.putBack(root, preview(batch).only(plan.files), "here")
        val before = root.resolve(restored.before)
        Files.writeString(before.resolve("list.txt"), "a")
        Backups.takeIn(cleared, before, listOf("0,0.png", "5,5.png"))

        val redo = preview(before)
        assertEquals(setOf("-1,-1.png", "0,0.png"), redo.regions.toSet())
        assertEquals(listOf("5,5.png"), redo.notCopied.map { it.region }, "there was no room for it")
        assertEquals("ab", Files.readString(before.resolve("list.txt")))
        assertFalse(Files.exists(cleared))
        assertTrue(UndoPlan.of(redo, records, sure = true, redo = true).any)
        Backups.putBack(root, redo, "here")
        assertEquals("the download", Files.readString(map.resolve("-1,-1.png")))
    }

    @Test
    fun `takeIn with no cleared folder still notes regions without copies`() {
        val before = Files.createDirectories(root.resolve("2026-01-05_12-00-00-Overworld"))
        Backups.Origin(world, SURFACE, map, "here", 1).write(before)
        Files.writeString(before.resolve("0,0.png"), "existing copy")

        Backups.takeIn(null, before, listOf("0,0.png", "1,0.png"))

        assertEquals("existing copy", Files.readString(before.resolve("0,0.png")))
        assertFalse(Files.exists(before.resolve("0,0.png" + NotCopied.SUFFIX)))
        val notes = NotCopied.readAll(before, Files.list(before).use { it.map { p -> p.fileName.toString() }.toList() })
        assertEquals(listOf("1,0.png"), notes.map { it.region })
        assertEquals(listOf(NotCopied.Why.NOT_VISITED), notes.map { it.why })
    }

    @Test
    fun `an undo you left before it was done is known the next time, once`() {
        assertNull(UnfinishedUndo.read(root))
        UnfinishedUndo(".zip", "download from BlueMap at 10:00", redo = false).write(root)
        val left = UnfinishedUndo.read(root)!!
        assertEquals(listOf(".zip", "download from BlueMap at 10:00", false), listOf(left.map, left.what, left.redo))
        UnfinishedUndo.forget(root)
        assertNull(UnfinishedUndo.read(root))
        UnfinishedUndo(".png", "a copy", redo = false, restore = true).write(root)
        assertTrue(UnfinishedUndo.read(root)!!.restore)
        Files.writeString(root.resolve("undo-begun.json"), "??")
        assertNull(UnfinishedUndo.read(root))
    }

    @Test
    fun `without a map mod Bobby's copies are still listed, put back and limited`() {
        val commands = LiteralArgumentBuilder.literal<FabricClientCommandSource>("mapexposer").also(BackupCommands::commands).build()
        assertEquals(setOf("backup", "backups", "undo", "redo", "restore"), commands.children.mapTo(HashSet()) { it.name })
        assertEquals(setOf("yes", "none"), commands.getChild("backups").getChild("limit").children.mapTo(HashSet()) { it.name })
        assertNull(BackupCommands.newestOfBobbys(root))
        for ((name, file) in listOf("2026-01-05_10-00-00-a" to BobbyCopies.FILE, "2026-01-05_11-00-00-b" to BobbyCopies.FILE, "2026-01-05_12-00-00-c" to "0_0.zip")) {
            Files.writeString(Files.createDirectories(root.resolve(name)).resolve(file), "")
        }
        assertEquals("2026-01-05_11-00-00-b", BackupCommands.newestOfBobbys(root))
    }

    // --- Live sync and the server's land ---

    private var full = 0
    private fun live(limit: Long? = null) = LiveCopies(root, { limit }) { full++ }

    private fun LiveCopies.before(touched: BitSet, minute: Int, land: BitSet? = null, copy: (Path) -> Unit = { LiveCopies.copyOnce(map, it, "0_0.zip") }) =
        before(origin, "0_0.zip", land(), land, touched, minute, copy = copy)

    private fun copies() = Backups.names(root).size

    @Test
    fun `the next time you play a region is not copied again if you were not back`() {
        Files.writeString(map.resolve("0_0.zip"), "yours")
        records.visits.record(world, 1, 0, 100)
        assertTrue(live().before(bits(1), 110).isEmpty)
        assertEquals(1, copies())
        val again = live()
        assertTrue(again.before(bits(1, 2), 200).isEmpty)
        assertEquals(1, copies())
        // Land elsewhere in it that you saw since is not touched.
        records.visits.record(world, 9, 0, 210)
        again.before(bits(1), 220)
        assertEquals(1, copies())
        records.visits.record(world, 1, 0, 230)
        again.before(bits(1), 240)
        assertEquals(2, copies())
        // Deleted since: copied again.
        Backups.names(root).forEach { SafeFiles.deleteTree(root.resolve(it)) }
        again.before(bits(1), 250)
        assertEquals(1, copies())
    }

    @Test
    fun `after an undo the land that is back is copied again before live sync writes over it`() {
        Files.writeString(map.resolve("0_0.zip"), "yours")
        records.visits.record(world, 1, 0, 100)
        // A download goes over it, with a copy of its own.
        val job = undoBatch(105 * MINUTE)
        Files.copy(map.resolve("0_0.zip"), job.resolve("0_0.zip"))
        Files.writeString(map.resolve("0_0.zip"), "downloaded")
        val live = live()
        live.before(bits(1), 110)
        val made = copies()
        live.before(bits(1), 111)
        assertEquals(made, copies())
        Backups.putBack(root, preview(job), "here")
        LiveCopies.putBack(root, map, listOf("0_0.zip"), live)
        val undone = copies()
        live.before(bits(1), 120)
        assertEquals(undone + 1, copies())

        // The same if you only join again after the undo.
        Backups.putBack(root, preview(job), "here")
        val again = copies()
        live().before(bits(1), 130)
        assertEquals(again + 1, copies())
        val newest = root.resolve(Backups.names(root).first())
        assertEquals("yours", Files.readString(newest.resolve("0_0.zip")))
    }

    @Test
    fun `a visit after the clock was put back still counts as newer than the copy`() {
        Files.writeString(map.resolve("0_0.zip"), "yours")
        records.visits.record(world, 1, 0, 100)
        live().before(bits(1), 110)
        records.visits.record(world, 1, 0, 50)
        live().before(bits(1), 51)
        assertEquals(2, copies())
        // And one made before the clock catches up is not made over and over.
        live().before(bits(1), 52)
        assertEquals(2, copies())
    }

    @Test
    fun `the newest batch has the last name, whatever the clock says`() {
        val summer = java.time.LocalDateTime.of(2026, 10, 25, 2, 59, 30)
        assertEquals("2026-10-25_02-59-30", Backups.stamp(root, summer))
        batch("2026-10-25_02-59-30-Overworld", 1)
        Files.createDirectories(root.resolve("my own copy"))
        assertEquals("2026-10-25_02-59-31", Backups.stamp(root, summer.minusMinutes(50)))
        assertEquals("2026-10-25_02-59-31", Backups.stamp(root, summer))
        assertEquals("2026-10-25_03-05-30", Backups.stamp(root, summer.plusMinutes(6)))
    }

    @Test
    fun `a region with no land of yours is not copied`() {
        Files.writeString(map.resolve("0_0.zip"), "BlueMap's")
        allDownloaded()
        assertTrue(live(limit = 0).before(bits(1), 110).isEmpty)
        assertEquals(0, copies())
    }

    @Test
    fun `a copy whose note was never written is made again`() {
        Files.writeString(map.resolve("0_0.zip"), "yours")
        records.visits.record(world, 1, 0, 100)
        live().before(bits(1), 110)
        Files.delete(root.resolve(Backups.names(root).single()).resolve("0_0.zip" + LiveCopies.NOTE))
        live().before(bits(1), 120)
        assertEquals(2, copies())
    }

    @Test
    fun `past the limit land you were in is left alone, the rest is not, and it is said once`() {
        Files.write(map.resolve("0_0.zip"), ByteArray(600))
        records.visits.record(world, 1, 0, 100)
        val live = live(limit = 1000)
        assertTrue(live.before(bits(1), 110).isEmpty)
        records.visits.record(world, 1, 0, 120)
        assertEquals(bits(1), live.before(bits(1, 2), 130, land = bits(1, 2, 3).apply { clear(2) }))
        assertEquals(bits(1), live.before(bits(1), 131))
        assertEquals(1, full)
        assertEquals(1, copies())
    }

    @Test
    fun `a copy that fails is an error and takes no room`() {
        Files.write(map.resolve("0_0.zip"), ByteArray(600))
        records.visits.record(world, 1, 0, 100)
        val live = live(limit = 1000)
        repeat(3) { assertThrows(IOException::class.java) { live.before(bits(1), 110) { throw IOException("full") } } }
        assertTrue(live.before(bits(1), 110).isEmpty)
        assertEquals(0, full)
    }

    // --- Bobby ---

    @Test
    fun `chunks from Bobby are kept, the last one counts, and one cut short is left out`() {
        var room = true
        val live = live()
        val store = folder.resolve("bobby/12345/overworld")
        val bobby = BobbyCopies(world, "here", store, { room }) { live.batchForBobby(world, store) }
        fun chunk(n: Int) = CompoundTag().apply { putInt("n", n) }
        assertTrue(bobby.keep(1, -2, chunk(1)))
        assertTrue(bobby.keep(3, 4, chunk(2)))
        assertTrue(bobby.keep(1, -2, chunk(3)))
        val batch = root.resolve(Backups.names(root).single())
        assertTrue(BobbyCopies.isOne(batch))
        assertTrue(batch.fileName.toString() >= java.time.LocalDateTime.now().minusMinutes(1).format(Backups.STAMP), "named by the real time, so it is not the first to go")
        assertEquals(emptyList<String>(), BackupLimit.tidy(root, 1).deleted, "in use as long as you play")
        val origin = Backups.Origin.read(batch)!!
        assertEquals(true, BobbyCopies.isOfWorld(origin, batch, store))
        assertEquals(false, BobbyCopies.isOfWorld(origin, batch, folder.resolve("bobby/999/overworld")))
        assertNull(BobbyCopies.isOfWorld(origin, batch, null))
        val old = Backups.Origin(world, SURFACE, folder.resolve("first/.bobby/here/12345/overworld"), "here")
        assertEquals(true, BobbyCopies.isOfWorld(old, batch, folder.resolve("copied/.bobby/here/12345/overworld")), "the game folder was copied")
        assertEquals(false, BobbyCopies.isOfWorld(old, batch, folder.resolve("copied/.bobby/here/999/overworld")))
        assertNull(BobbyCopies.isOfWorld(Backups.Origin(world, SURFACE, folder.resolve("first").resolve(batch.fileName), "here"), batch, store))
        assertNotEquals(batch, live.batchForBobby(world, folder.resolve("bobby/999/overworld")), "another world has a batch of its own")
        assertEquals(1, BackupLimit.batches(root).count { !it.old }, "counted in the limit")
        Files.write(batch.resolve(BobbyCopies.FILE), byteArrayOf(0, 0, 0, 7, 0, 0, 0, 7, 0, 0), StandardOpenOption.APPEND)
        val read = BobbyCopies.read(batch)
        assertEquals(setOf(1 to -2, 3 to 4), read.keys)
        assertEquals(chunk(3), BobbyCopies.tagOf(read.getValue(1 to -2)))
        room = false
        assertFalse(bobby.keep(9, 9, chunk(4)))
        assertFalse((9 to 9) in BobbyCopies.read(batch))
        assertFalse(BobbyPutBack.mayPutBack(Origin.SEEN))
        assertTrue(BobbyPutBack.mayPutBack(Origin.SERVER_OVER_SEEN))
    }

    @Test
    fun `putting a copy back forgets who gave the land since`() {
        records.givenLand.note(world, 1, 0, -200)
        records.givenLand.note(world, 2, 0, 50)
        DownloadedGround.restored(records, world, listOf(0 to 0), copiedAt = 100 * MINUTE, map = map)
        assertEquals(0, records.givenLand.lastSeen(world, 1, 0))
        assertNotEquals(0, records.givenLand.lastSeen(world, 2, 0))
    }

    /** The game had chunk ([x], 0) from minute [from] to [to], and the map never drew it. [meanwhile] happens in between. */
    private fun undrawn(x: Int, from: Int, to: Int, meanwhile: () -> Unit = {}) {
        val before = records.beforeReal(world, x, 0)
        records.sawReal(world, x, 0, from, arrived = true)
        meanwhile()
        records.leftUndrawn(world, x, 0, to, before) { records.sawReal(world, x, 0, to, arrived = false) }
    }

    @Test
    fun `a download your map never drew over gives way to the servers land, and is still land you were at`() {
        fun download(x: Int, minute: Int) = records.downloadedGround.record(world, x, 0, minute)
        // 1: downloaded while the game had it. 2: downloaded first. 3: no download. 4: the map drew it. 5: cleared meanwhile.
        undrawn(1, 100, 110) { download(1, 105) }
        for (x in listOf(2, 4, 5)) download(x, 90)
        records.guessedBiomes.record(world, 2, 0, 90)
        undrawn(2, 100, 110)
        undrawn(3, 100, 110)
        records.sawReal(world, 4, 0, 100, arrived = true)
        records.sawReal(world, 4, 0, 110, arrived = false)
        undrawn(5, 100, 110) { DownloadedGround.clear(records, world, listOf(5 to 0), map) }
        assertEquals(listOf(105, 90, 0, 0, 0), (1..5).map { records.downloadedGround.lastSeen(world, it, 0) })
        assertEquals(90, records.guessedBiomes.lastSeen(world, 2, 0))
        val old = 80 * 60L
        assertEquals(listOf(true, true, false, false, false), (1..5).map { ServerGround.mayReplace(records, world, it, 0, old) })
        assertEquals(bits(1, 2, 3, 4, 5), land().yours, "copied before anything goes over it")
        // The map drew it late, or the next time you come.
        records.drawnLate(world, 1, 0)
        records.sawReal(world, 2, 0, 120, arrived = true)
        assertFalse((1..2).any { ServerGround.mayReplace(records, world, it, 0, old) })
    }

    @Test
    fun `an undo clears a download your map never drew over, but not where you had been before it`() {
        val batch = undoBatch(100 * MINUTE)
        NotCopied.write(batch, "0_0.zip", NotCopied.Why.NOT_VISITED, 100 * MINUTE)
        records.sawReal(world, 3, 0, 50, arrived = true)
        for (x in 1..4) {
            records.downloadedGround.record(world, x, 0, 101)
            records.writtenIn(map).note(world, x, 0, 101)
        }
        undrawn(1, 105, 106)
        undrawn(1, 107, 108)
        undrawn(3, 105, 106)
        records.sawReal(world, 4, 0, 105, arrived = true)
        records.sawReal(world, 4, 0, 106, arrived = false)
        assertEquals(mapOf((0 to 0) to bits(1, 2)), UndoPlan.of(preview(batch), records, sure = true, redo = false).clear)
        assertTrue(VisitedLand.exploredForFile(records, world, 1, 0))
    }

    // --- Land from a friend's map ---

    /** A friend's file goes onto the map: chunks [chunks] of region 0, 0, of which [explored] were explored. */
    private fun addFriends(minute: Int, vararg chunks: Int, explored: BitSet = BitSet()) {
        DownloadedGround.noteFriends(records, world, 0, 0, chunks.map { it to 0 }, explored, map)
        for (x in chunks) {
            records.givenLand.note(world, x, 0, if (explored[x]) minute else -minute)
            records.writtenIn(map).note(world, x, 0, minute)
        }
    }

    /** BlueMap goes over [chunks]. */
    private fun download(minute: Int, vararg chunks: Int) {
        DownloadedGround.clear(records, world, chunks.map { it to 0 }, map)
        for (x in chunks) {
            records.downloadedGround.record(world, x, 0, minute)
            records.writtenIn(map).note(world, x, 0, minute)
        }
    }

    /** What a job does before it changes region 0, 0, at [minute], by the rule for what is copied. Returns its batch. */
    private fun before(name: String, minute: Int, takesOff: Boolean = false): Path {
        val batch = Files.createDirectories(root.resolve(name))
        Backups.Origin(world, SURFACE, map, "here", minute * MINUTE).write(batch)
        val land = land()
        if (land.worthCopying(BitSet())) Backups.copyAside(map, batch, "0_0.zip")
        else NotCopied.write(batch, "0_0.zip", if (takesOff) NotCopied.Why.TAKEN_OFF else NotCopied.Why.NOT_VISITED, minute * MINUTE)
        land.then!!.write(batch, "0_0.zip")
        return batch
    }

    private fun undoOf(batch: Path) = UndoPlan.of(preview(batch), records, sure = true, redo = false)

    @Test
    fun `land a friend explored is copied, and undo, redo and restore bring it back as a friends`() {
        val now = Clock.nowMinutes()
        Files.writeString(map.resolve("0_0.zip"), "the friend's")
        addFriends(now - 9, 1, 2, explored = bits(1))
        val batch = before("2026-01-05_10-00-00-Overworld", now)
        assertTrue(Files.exists(batch.resolve("0_0.zip")))
        Files.writeString(map.resolve("0_0.zip"), "the download")
        download(now, 1, 2)
        val redo = putBack(batch)
        assertEquals("the friend's", Files.readString(map.resolve("0_0.zip")))
        assertEquals(listOf(now - 9, 9 - now), (1..2).map { records.givenLand.lastSeen(world, it, 0) })
        val again = putBack(redo)
        assertEquals(listOf(0, 0), (1..2).map { records.givenLand.lastSeen(world, it, 0) })
        putBack(again)
        assertEquals(listOf(now - 9, 9 - now), (1..2).map { records.givenLand.lastSeen(world, it, 0) })
        // The server's land comes over it: copied first, and left alone without room.
        assertEquals(bits(1), live(limit = 0).before(origin, "0_0.zip", land(), BitSet(), bits(1), now))
        assertTrue(live().before(origin, "0_0.zip", land(), BitSet(), bits(1), now).isEmpty)
        val copy = root.resolve(Backups.names(root).single { "live-sync" in it })
        ServerGround.note(records, world, 1, 0, 9000, biomesKnown = true, map = map)
        putBack(copy)
        assertEquals(now - 9, records.givenLand.lastSeen(world, 1, 0))
        assertFalse(ServerGround.isServers(records, world, 1, 0))
    }

    @Test
    fun `a friends land that is not copied is said to be gone, never to be downloaded again`() {
        addFriends(90, 1, 2, 3)
        assertEquals(1, VisitedLand.friendsNotCopied(records, world, listOf(0 to 0, 1 to 0), map, sure = true))
        assertEquals(0, VisitedLand.friendsNotCopied(records, world, listOf(0 to 0), map, sure = true) { x, _ -> x > 3 }, "it doesn't go there")
        val download = before("2026-01-05_10-00-00-Overworld", 100)
        assertTrue(preview(download).notCopied.isNotEmpty())
        download(101, 1, 2)
        val undo = undoOf(download)
        assertEquals(mapOf((0 to 0) to bits(1, 2)), undo.clear)
        assertEquals(1, undo.friendsGone)
        assertTrue("add the file again" in undo.describe(redo = false))
        assertTrue("add the file again" in undo.done())
        // Taking off the friend's map itself.
        val added = Files.createDirectories(root.resolve("2026-01-05_09-00-00-Overworld"))
        Backups.Origin(world, SURFACE, map, "here", 80 * MINUTE).write(added)
        NotCopied.write(added, "0_0.zip", NotCopied.Why.NOT_VISITED, 80 * MINUTE)
        DownloadedGround.clear(records, world, listOf(1 to 0, 2 to 0), map)
        val said = undoOf(added)
        assertEquals(mapOf((0 to 0) to bits(3)), said.clear)
        assertFalse("download it again" in said.describe(redo = false), said.describe(redo = false))
        assertTrue("add the file again" in said.describe(redo = false))
        // Explored by you or your friend too: then the region is copied after all.
        records.visits.record(world, 9, 0, 50)
        assertEquals(0, VisitedLand.friendsNotCopied(records, world, listOf(0 to 0), map, sure = true))
    }

    @Test
    fun `two friends files with a download in between are undone one by one`() {
        val first = before("2026-01-05_10-00-00-a", 90)
        addFriends(90, 1, 2)
        // All within a minute, so the times say nothing.
        val download = before("2026-01-05_10-00-01-b", 90)
        download(90, 2, 3)
        val second = before("2026-01-05_10-00-02-c", 90)
        addFriends(90, 3, 4)
        fun undo(batch: Path): UndoPlan = undoOf(batch).also { plan ->
            DownloadedGround.clear(records, world, plan.clear[0 to 0]?.stream()?.toArray()?.map { it to 0 }.orEmpty(), map)
        }
        undo(second).let {
            assertFalse(it.clear[0 to 0]!![1], "the first friend's stays")
            assertTrue(it.clear[0 to 0]!![3] && it.clear[0 to 0]!![4])
            assertEquals(listOf(1, 0), listOf(it.friendsOff, it.friendsGone))
        }
        undo(download).let {
            assertFalse(it.clear[0 to 0]?.get(1) == true)
            assertEquals(1, it.friendsGone)
        }
        assertEquals(bits(1), undo(first).clear[0 to 0])
    }

    @Test
    fun `clearing a friends land says that it can't be put back, and forgets it`() {
        addFriends(90, 1, 2)
        val clear = before("2026-01-05_10-00-00-Overworld", 100, takesOff = true)
        DownloadedGround.friendsCleared(records, world, 0, 0) { x, _ -> x == 1 }
        assertEquals(listOf(0, -90), (1..2).map { records.givenLand.lastSeen(world, it, 0) })
        val plan = undoOf(clear)
        assertFalse(plan.any)
        assertEquals(listOf(0, 1), listOf(plan.lost, plan.friendsGone))
        assertFalse("download it again" in plan.describe(redo = false))
    }

    @Test
    fun `with an old note, a friends land from that same minute is left if something else was written too`() {
        val batch = undoBatch(100 * MINUTE)
        NotCopied.write(batch, "0_0.zip", NotCopied.Why.NOT_VISITED, 100 * MINUTE)
        addFriends(100, 1, 2)
        assertEquals(bits(1, 2), undoOf(batch).clear[0 to 0], "only the file was added")
        download(100, 2)
        assertEquals(bits(2), undoOf(batch).clear[0 to 0])
    }

    // --- What you want backed up ---

    @Test
    fun `each choice copies what it says, before a download, a clear and a friends file`() {
        // A clear takes land off, a download and a file write it. The rule is the same on both maps.
        for (takesOff in listOf(false, true)) {
            val noted = if (takesOff) NotCopied.Why.TAKEN_OFF else NotCopied.Why.NOT_VISITED
            assertNull(NotCopied.why(Config.BackUp.EXPLORED, worth = true, takesOff))
            assertEquals(noted, NotCopied.why(Config.BackUp.EXPLORED, worth = false, takesOff))
            for (worth in listOf(false, true)) {
                assertNull(NotCopied.why(Config.BackUp.ALL, worth, takesOff))
                assertEquals(NotCopied.Why.NOT_WANTED, NotCopied.why(Config.BackUp.NONE, worth, takesOff))
            }
        }
        assertEquals(Config.BackUp.EXPLORED, Config.edits().default<Config.BackUp>("backUpBefore"))
    }

    @Test
    fun `each choice says what is copied and how much room that takes`() {
        Files.write(map.resolve("0_0.zip"), ByteArray(3000))
        Files.write(map.resolve("1_0.zip"), ByteArray(70_000))
        allDownloaded()
        val sizes = BackUpChoice.sizes(map, listOf(0 to 0, 1 to 0, 9 to 9), ".zip", records, world, sure = true)
        assertEquals(listOf(70_000L, 73_000L, 0L), Config.BackUp.entries.map(sizes::of))
        assertTrue("up to 69 KB" in BackUpChoice.says(Config.BackUp.EXPLORED, sizes))
        assertTrue("up to 72 KB" in BackUpChoice.says(Config.BackUp.ALL, sizes))
        assertTrue("can't be undone" in BackUpChoice.says(Config.BackUp.NONE, sizes))
        val line = BackUpChoice.line(Config.BackUp.ALL, sizes) { "do ${it.word}" }
        assertTrue("[Explored land]" in line.string && "[None]" in line.string && "[All land]" !in line.string, line.string)
        assertEquals(listOf("do explored", "do none"), line.siblings.mapNotNull { (it.style.clickEvent as? net.minecraft.network.chat.ClickEvent.RunCommand)?.command })
    }

    @Test
    fun `with all land, undo and redo put back land that was only downloaded, and a friends`() {
        val now = Clock.nowMinutes()
        Files.writeString(map.resolve("0_0.zip"), "before")
        addFriends(now - 9, 1)
        download(now - 8, 2)
        assertFalse(land().worthCopying(BitSet()))
        val batch = undoBatch(System.currentTimeMillis())
        assertNull(NotCopied.why(Config.BackUp.ALL, land().worthCopying(BitSet()), takesOff = false))
        Backups.copyAside(map, batch, "0_0.zip")
        land().then!!.write(batch, "0_0.zip")
        Files.writeString(map.resolve("0_0.zip"), "after")
        download(now, 1, 2)
        assertEquals(listOf(1, 0, 0), undoOf(batch).let { listOf(it.back, it.cleared, it.friendsGone) })
        val redo = putBack(batch)
        assertEquals("before", Files.readString(map.resolve("0_0.zip")))
        assertEquals(listOf(9 - now, now - 8), listOf(records.givenLand.lastSeen(world, 1, 0), records.downloadedGround.lastSeen(world, 2, 0)))
        putBack(redo)
        assertEquals("after", Files.readString(map.resolve("0_0.zip")))
    }

    @Test
    fun `without a backup an undo clears nothing and says why, before it goes on to an older change`() {
        val batch = undoBatch(100 * MINUTE)
        NotCopied.write(batch, "0_0.zip", NotCopied.Why.NOT_WANTED, 100 * MINUTE)
        download(101, 1, 2)
        assertTrue(Backups.hasCopies(batch), "it stays in the history, so it is not passed over")
        val plan = undoOf(batch)
        assertFalse(plan.any)
        assertEquals(1, plan.notWanted)
        val said = plan.describe(redo = false)
        assertTrue("as you chose" in said && "download it again" !in said, said)
    }

    @Test
    fun `live sync copies land you explored whatever you chose, and all it changes with all land`() {
        Files.writeString(map.resolve("0_0.zip"), "land")
        allDownloaded()
        val land = bits(1, 2)
        fun live(all: Boolean, limit: Long? = null) = LiveCopies(root, { limit }, { all }) { full++ }
        val none = live(all = false)
        none.before(origin, "0_0.zip", land(), land, bits(1), 100)
        assertEquals(0, copies())
        val all = live(all = true)
        repeat(2) { assertTrue(all.before(origin, "0_0.zip", land(), land, bits(1), 100).isEmpty) }
        assertEquals(1, copies(), "once each time you play")
        live(all = true).before(origin, "0_0.zip", land(), land, bits(1), 101)
        assertEquals(2, copies())
        // Past the limit only land you were in is left alone.
        records.visits.record(world, 2, 0, 90)
        assertEquals(bits(2), live(all = true, limit = 0).before(origin, "0_0.zip", land(), land, bits(1, 2), 102))
        live(all = false).before(origin, "0_0.zip", land(), land, bits(2), 102)
        assertEquals(3, copies())
    }

    /** Every record a restore touches, for chunk ([x], 0). */
    private fun said(x: Int) = listOf(
        records.downloadedGround, records.guessedBiomes, records.givenLand, records.mapServed, records.mapServedAt, records.writtenIn(map), records.neverDrawn,
    ).map { it.lastSeen(world, x, 0) } + records.worldMapSyncIndex.get(world, x, 0)

    /** Puts [batch] back as the game does, records and all. Returns the copy of before. */
    private fun putBack(batch: Path): Path {
        val preview = preview(batch)
        val restored = Backups.putBack(root, preview, "here", records = records)
        DownloadedGround.restored(records, world, restored.regions, preview.origin!!.created, map, Backups.recordsIn(preview, restored.regions))
        return root.resolve(restored.before)
    }

    @Test
    fun `an undo and a redo bring back whose land it was with the land`() {
        val now = Clock.nowMinutes()
        Files.writeString(map.resolve("0_0.zip"), "before")
        // 1 is BlueMap's from long ago, 2 the server's, 3 a friend's, 4 live sync's, 5 yours, 6 has nothing.
        records.downloadedGround.record(world, 1, 0, now - 500)
        records.guessedBiomes.record(world, 1, 0, now - 500)
        ServerGround.note(records, world, 2, 0, 9000, biomesKnown = true, map = map, now = now - 400)
        DownloadedGround.noteFriends(records, world, 0, 0, listOf(3 to 0), bits(3), map)
        records.downloadedGround.record(world, 4, 0, now - 300)
        records.worldMapSyncIndex.put(world, 4, 0, 0x1234, 5)
        records.visits.record(world, 5, 0, now - 200, nowMs = 0)
        val before = (1..6).map(::said)
        val batch = undoBatch(System.currentTimeMillis())
        Backups.copyAside(map, batch, "0_0.zip")
        land().then!!.write(batch, "0_0.zip")

        // The download goes over all of them.
        Files.writeString(map.resolve("0_0.zip"), "the download")
        for (x in 1..6) {
            DownloadedGround.clear(records, world, listOf(x to 0), map)
            records.downloadedGround.record(world, x, 0, now)
            records.guessedBiomes.record(world, x, 0, now)
            records.writtenIn(map).note(world, x, 0, now)
        }
        val after = (1..6).map(::said)

        val redo = putBack(batch)
        assertEquals("before", Files.readString(map.resolve("0_0.zip")))
        assertEquals(before, (1..6).map(::said))
        val again = putBack(redo)
        assertEquals("the download", Files.readString(map.resolve("0_0.zip")))
        assertEquals(after, (1..6).map(::said))
        assertTrue((1..6).all { ServerGround.mayReplace(records, world, it, 0, 5000) }, "so the server's land goes over it")
        putBack(again)
        assertEquals(before, (1..6).map(::said))
    }

    @Test
    fun `a redo says nothing of land you were at since the undo`() {
        val now = Clock.nowMinutes()
        Files.writeString(map.resolve("0_0.zip"), "the download")
        val batch = undoBatch(System.currentTimeMillis())
        records.downloadedGround.record(world, 1, 0, now - 50)
        records.downloadedGround.record(world, 2, 0, now - 50)
        Backups.copyAside(map, batch, "0_0.zip")
        land().then!!.write(batch, "0_0.zip")
        for (x in 1..2) DownloadedGround.clear(records, world, listOf(x to 0), map)
        records.sawReal(world, 1, 0, now + 1, arrived = true)
        putBack(batch)
        assertEquals(0, records.downloadedGround.lastSeen(world, 1, 0))
        assertEquals(now + 1, records.visits.lastSeen(world, 1, 0), "you were there, whatever is put back")
        assertEquals(now - 50, records.downloadedGround.lastSeen(world, 2, 0))
    }

    @Test
    fun `a clear undone has its records again, and a copy whose records can't be read still goes back`() {
        Files.writeString(map.resolve("0_0.zip"), "land")
        allDownloaded()
        val batch = undoBatch(System.currentTimeMillis())
        Backups.copyAside(map, batch, "0_0.zip")
        land().then!!.write(batch, "0_0.zip")
        DownloadedGround.clear(records, world, listOf(1 to 0), map)
        putBack(batch)
        assertEquals(50, records.downloadedGround.lastSeen(world, 1, 0))
        assertEquals(50, records.writtenIn(map).lastSeen(world, 1, 0))
        DownloadedGround.clear(records, world, listOf(1 to 0), map)
        Files.write(batch.resolve("0_0.zip" + RecordsThen.SUFFIX), byteArrayOf(1, 2, 3))
        putBack(batch)
        assertEquals("land", Files.readString(map.resolve("0_0.zip")))
        assertEquals(0, records.downloadedGround.lastSeen(world, 1, 0))
        assertNull(VisitedLand.of(records, world, 0, 0, map, sure = false).then, "not for a map the records are not about")
    }

    @Test
    fun `undoing once more clears what a redo brought back into a region that had no file`() {
        val batch = undoBatch(100 * MINUTE)
        Files.writeString(batch.resolve("0_0.zip" + Backups.ABSENT), "")
        // Back since minute 200, with its notes from minute 50. You were at 5, and nothing is known of 6.
        for (x in listOf(1, 5)) records.downloadedGround.record(world, x, 0, 50)
        records.visits.record(world, 5, 0, 210)
        assertEquals(mapOf((0 to 0) to bits(1)), UndoPlan.of(preview(batch), records, sure = true, redo = false).clear)
    }

    @Test
    fun `putting a copy back forgets the biomes guessed since`() {
        records.guessedBiomes.record(world, 1, 0, 101)
        records.visits.record(world, 1, 0, 90)
        records.guessedBiomes.record(world, 2, 0, 99)
        assertEquals(listOf(1 to 0), DownloadedGround.restored(records, world, listOf(0 to 0), copiedAt = 100 * MINUTE, map = map).gone)
        assertEquals(0, records.guessedBiomes.lastSeen(world, 1, 0), "your own biomes are back")
        assertEquals(99, records.guessedBiomes.lastSeen(world, 2, 0))
    }

    private companion object {
        const val SURFACE = Int.MAX_VALUE
        const val MINUTE = 60_000L
    }

    @Test
    fun `a chunk from Bobby a full drive cuts short does not hide those kept after it`() {
        val batch = Files.createDirectories(root.resolve("2026-01-05_10-00-00-bobby"))
        val file = batch.resolve(BobbyCopies.FILE)
        fun entry(x: Int): ByteArray {
            val chunk = byteArrayOf(x.toByte(), 2, 3)
            return ByteBuffer.allocate(16 + chunk.size).putInt(x).putInt(0).putInt(chunk.size).putInt(crc(chunk)).put(chunk).array()
        }
        BobbyCopies.append(file, entry(1))
        assertThrows(IOException::class.java) {
            BobbyCopies.append(file, entry(2)) { channel, bytes ->
                channel.write(bytes.limit(9))
                throw IOException("There is not enough space on the disk")
            }
        }
        BobbyCopies.append(file, entry(3))
        assertEquals(setOf(1 to 0, 3 to 0), BobbyCopies.read(batch).keys)
    }

    @Test
    fun `a clear on Xaero's map you left takes the notes of only what was cleared by then`() {
        // The second tile chunk is the four chunks south of the first.
        val chunks = listOf(0 to 0, 3 to 3, 0 to 4, 4 to 0, 31 to 31)
        for ((x, z) in chunks) records.givenLand.note(world, x, z, -60)
        DownloadedGround.friendsCleared(records, world, 0, 0, XaeroRegionJob.reached(2))
        assertEquals(listOf(4 to 0, 31 to 31), chunks.filter { (x, z) -> ServerRecords.isFriends(records.givenLand.lastSeen(world, x, z)) })
    }

    @Test
    fun `an answer about fewer chunks, or for another patch, says nothing of the ones asked about now`() {
        allDownloaded()
        val live = live()
        val patch = Any()
        fun ask(x: Int, by: Any, vararg touched: Int) = XaeroBackups.keepLive(by, origin, x, 0, live, records, false, bits(*touched), BitSet())
        for (x in 0..2) assertSame(XaeroBackups.Kept.Wait, ask(x, patch, 5))
        Thread.sleep(500)
        assertSame(XaeroBackups.Kept.Yes, ask(0, patch, 5))
        assertSame(XaeroBackups.Kept.Wait, ask(1, patch, 1, 5), "chunk 1 was not looked at")
        assertSame(XaeroBackups.Kept.Wait, ask(2, Any(), 5), "you may have been there since")
    }
}
