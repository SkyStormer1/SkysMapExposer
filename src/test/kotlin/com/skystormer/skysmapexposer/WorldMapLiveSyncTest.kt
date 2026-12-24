package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapPatchQueue
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLiveSync
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

class WorldMapLiveSyncTest {

    @Test
    fun `a patch that could not be saved is tried again later, under anything newer`() {
        fun patch(hash: Int, vararg chunks: Int) = WorldMapLivePatch(
            null, Config.OVERWORLD, 0, 0, BlueMapPicture.RegionPicture(0, 0),
            BitSet(), BitSet().apply { chunks.forEach(::set) }, IntArray(1024) { hash },
        )
        val queue = WorldMapPatchQueue()
        queue.enqueue(patch(1, 0, 1))
        val first = queue.poll()!!
        queue.enqueue(patch(2, 1, 2))
        val start = System.currentTimeMillis()
        queue.tryAgain(first)
        assertEquals(1, queue.size())
        assertNull(queue.poll(start), "not at once")
        val again = queue.poll(start + 3_600_000L)!!
        assertEquals(listOf(1, 2, 2), again.hashes.take(3), "the newer copy of a chunk goes over the older one")
        assertEquals(3, again.replace.cardinality())

        queue.tryAgain(again)
        var tries = 2
        while (true) {
            queue.tryAgain(queue.poll(start + 3_600_000L) ?: break)
            tries++
        }
        assertEquals(WorldMapLivePatch.MAX_TRIES, tries, "a region that never works is given up")
    }

    @Test
    fun `incomplete live patches preserve mapped terrain and only complete chunks become synced`() {
        val original = 0xFF335577.toInt()
        val revised = 0xFF884422.toInt()
        val size = 32
        val colours = IntArray(size * size) { revised }
        colours[0] = 0 // Part of the first chunk is not rendered by BlueMap yet.
        val picture = BlueMapPicture.RegionPicture(0, 0)
        picture.fill(BlueMapPicture.Tile(0, 0, size, colours, ShortArray(size * size) { 64 }, ByteArray(size * size)), 0, 0, 31, 31)
        val replacement = BitSet().apply { set(0); set(1) }
        val patch = WorldMapLivePatch(null, Config.OVERWORLD, 0, 0, picture, BitSet(), replacement, IntArray(1024))
        val pixels = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION) { original }

        val result = JourneyMapLiveSync.mergePatch(pixels, patch, null)

        for (z in 0 until 16) for (x in 0 until 16) assertEquals(original, pixels[z * JourneyMapFiles.REGION + x])
        assertFalse(result.synced[0])
        assertTrue(result.synced[1])
        // Written in BlueMap's own colours, as its terrain shows, whatever your map looks like around it.
        for (z in 0 until 16) for (x in 16 until 32) assertEquals(picture.shaded(x, z), pixels[z * JourneyMapFiles.REGION + x])
        assertTrue(result.changed)
        assertEquals(original, pixels[2 * 16]) // The rest of the region was never requested.
    }

    @Test
    fun `a region opened during a write keeps chunks JourneyMap changed and takes other committed changes`() {
        val size = JourneyMapFiles.REGION
        val original = 0xFF335577.toInt()
        val revised = 0xFF884422.toInt()
        val explored = 0xFF229922.toInt()
        val before = IntArray(size * size) { original }
        val after = before.copyOf()
        for (z in 0 until 16) for (x in 0 until 32) after[z * size + x] = revised
        val current = before.copyOf()
        current[3] = explored // The player explored this chunk while its disk update was running.
        val synced = BitSet().apply { set(0); set(1) }

        assertTrue(JourneyMapLiveSync.mergeDiskResult(current, before, after, synced, BitSet()))
        assertEquals(explored, current[3])
        assertEquals(original, current[4])
        assertEquals(revised, current[16])
        assertEquals(original, current[32])
        assertFalse(synced[0])
        assertTrue(synced[1])
    }

    @Test
    fun `unchanged synced chunks are left alone while changed and visited rules stay safe`() {
        val now = 10_000_000L
        val syncedPacked = VoxySyncIndex.pack(0x123456, 0, hires3d = false)
        val liveReplace = WorldMapSyncPolicy.planChunk(
            isLoadedNow = false,
            syncedPacked = syncedPacked,
            isExternal = false,
            isBlueMaps = false,
            visitSeenMs = 0L,
            coverBeforeMs = 0L,
            preferBlueMap = false,
            isLiveSse = true,
            checkContentHash = false,
            nowMs = now,
        )
        assertEquals(WorldMapSyncPolicy.ChunkAction.REPLACE, liveReplace)
        // Same content hash -> do not touch the map tile on live SSE or periodic revalidation.
        assertNull(WorldMapSyncPolicy.resolveWrite(liveReplace, syncedPacked, 0x123456))
        // Different content hash -> replace.
        assertEquals(
            WorldMapSyncPolicy.WriteMode.REPLACE,
            WorldMapSyncPolicy.resolveWrite(liveReplace, syncedPacked, 0x654321),
        )
        // Recently visited chunk within grace window -> skip.
        assertEquals(
            WorldMapSyncPolicy.ChunkAction.SKIP,
            WorldMapSyncPolicy.planChunk(
                isLoadedNow = false,
                syncedPacked = 0,
                isExternal = true,
                isBlueMaps = false,
                visitSeenMs = now - VoxySyncPolicy.SELF_VOXEL_GRACE_MS / 2,
                coverBeforeMs = 0L,
                preferBlueMap = true,
                isLiveSse = true,
                checkContentHash = true,
                nowMs = now,
            ),
        )
        // Visited chunk outside grace window with a live update -> still yours.
        val oldVisit = now - VoxySyncPolicy.SELF_VOXEL_GRACE_MS - 60_000L
        val conditional = WorldMapSyncPolicy.planChunk(
            isLoadedNow = false,
            syncedPacked = 0,
            isExternal = false,
            isBlueMaps = false,
            visitSeenMs = oldVisit,
            coverBeforeMs = 0L,
            preferBlueMap = false,
            isLiveSse = true,
            checkContentHash = false,
            nowMs = now,
        )
        assertEquals(WorldMapSyncPolicy.ChunkAction.FILL_EMPTY, conditional)
    }

    private fun plan(isBlueMaps: Boolean = false, seen: Long = 0L, cover: Long = 0L, prefer: Boolean = false, live: Boolean = true) =
        WorldMapSyncPolicy.planChunk(false, 0, isExternal = false, isBlueMaps, seen, cover, prefer, live, checkContentHash = false, nowMs = 10_000_000L)

    @Test
    fun `live sync replaces downloaded ground and ground from before the season, and nothing else of yours`() {
        val replace = WorldMapSyncPolicy.ChunkAction.REPLACE
        val fill = WorldMapSyncPolicy.ChunkAction.FILL_EMPTY
        assertEquals(replace, plan(isBlueMaps = true))
        assertEquals(replace, plan(isBlueMaps = true, live = false))
        assertEquals(replace, plan(seen = 1_000L, cover = 2_000L))
        assertEquals(fill, plan(seen = 3_000L, cover = 2_000L))
        // No date: explored before the mod, or a friend's. Not taken for old, even with a cover date set.
        assertEquals(fill, plan())
        assertEquals(fill, plan(cover = 2_000L))
        assertEquals(replace, plan(prefer = true))
        assertEquals(replace, plan(seen = 3_000L, prefer = true))
    }

    @Test
    fun `putting a copy back takes off only what was written since it was made`(@TempDir folder: Path) {
        val ground = VisitLog(folder, Runnable::run, "downloaded-ground")
        val synced = VoxySyncIndex(folder, Runnable::run, prefix = "worldmap-sync")
        ground.record(Config.OVERWORLD, -1, 5, minute = 100)
        ground.record(Config.OVERWORLD, -2, 5, minute = 200)
        ground.record(Config.OVERWORLD, 3, 5, minute = 200)
        synced.put(Config.OVERWORLD, -1, 5, 0x1, 0)

        DownloadedGround.restored(ground, synced, Config.OVERWORLD, listOf(-1 to 0), copiedAt = 150 * 60_000L)

        assertEquals(100, ground.lastSeen(Config.OVERWORLD, -1, 5))
        assertEquals(0, ground.lastSeen(Config.OVERWORLD, -2, 5))
        assertEquals(200, ground.lastSeen(Config.OVERWORLD, 3, 5), "a region not put back")
        assertEquals(0, synced.get(Config.OVERWORLD, -1, 5))

        DownloadedGround.restored(ground, synced, Config.OVERWORLD, listOf(-1 to 0), copiedAt = null)
        assertEquals(0, ground.lastSeen(Config.OVERWORLD, -1, 5))
    }

    @Test
    fun `live sync keeps the first copy of a region`(@TempDir folder: Path) {
        val map = Files.createDirectories(folder.resolve("map"))
        val copies = folder.resolve("copies")
        Files.writeString(map.resolve("0_0.zip"), "before")
        Backups.LiveCopies.copy(map, copies, "0_0.zip")
        Files.writeString(map.resolve("0_0.zip"), "after")
        Backups.LiveCopies.copy(map, copies, "0_0.zip")
        assertEquals("before", Files.readString(copies.resolve("0_0.zip")))
    }

    @Test
    fun `the record of downloaded ground starts from the older downloads, once`(@TempDir folder: Path) {
        val guesses = VisitLog(folder, Runnable::run, "guessed-biomes")
        guesses.record(Config.OVERWORLD, 1, 1, minute = 100)
        fun ground() = VisitLog(folder, Runnable::run, "downloaded-ground", startFrom = guesses)

        val first = ground()
        assertEquals(100, first.lastSeen(Config.OVERWORLD, 1, 1))
        assertEquals(0, first.lastSeen(Config.OVERWORLD, 2, 2))
        first.forget(Config.OVERWORLD, 1, 1)
        assertEquals(100, guesses.lastSeen(Config.OVERWORLD, 1, 1), "the older record is only copied")
        first.save()

        // What Bobby is filled with later is not taken for a download.
        guesses.record(Config.OVERWORLD, 2, 2, minute = 200)
        assertEquals(0, ground().lastSeen(Config.OVERWORLD, 1, 1))
        assertEquals(0, ground().lastSeen(Config.OVERWORLD, 2, 2))
    }
}
