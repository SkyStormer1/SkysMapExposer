package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapLiveSync
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.terrain.VoxySyncIndex
import com.skystormer.skysmapexposer.terrain.VoxySyncPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.BitSet

class WorldMapLiveSyncTest {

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
            visitSeenMs = 0L,
            coverBeforeMs = 0L,
            preferBlueMap = false,
            isLiveSse = true,
            checkContentHash = false,
            nowMs = now,
        )
        assertEquals(WorldMapSyncPolicy.ChunkAction.REPLACE, liveReplace)
        // Same content hash -> do not touch the map tile on live SSE or periodic revalidation.
        assertNull(WorldMapSyncPolicy.resolveWrite(liveReplace, syncedPacked, 0L, 0L, 0x123456, isLiveSse = true, nowMs = now))
        assertNull(WorldMapSyncPolicy.resolveWrite(liveReplace, syncedPacked, 0L, 0L, 0x123456, isLiveSse = false, nowMs = now))
        // Different content hash -> replace.
        assertEquals(
            WorldMapSyncPolicy.WriteMode.REPLACE,
            WorldMapSyncPolicy.resolveWrite(liveReplace, syncedPacked, 0L, 0L, 0x654321, isLiveSse = true, nowMs = now),
        )
        // Recently visited chunk within grace window -> skip.
        assertEquals(
            WorldMapSyncPolicy.ChunkAction.SKIP,
            WorldMapSyncPolicy.planChunk(
                isLoadedNow = false,
                syncedPacked = 0,
                isExternal = true,
                visitSeenMs = now - VoxySyncPolicy.SELF_VOXEL_GRACE_MS / 2,
                coverBeforeMs = 0L,
                preferBlueMap = true,
                isLiveSse = true,
                checkContentHash = true,
                nowMs = now,
            ),
        )
        // Visited chunk outside grace window with no Last-Modified -> never fabricate nowMs.
        val oldVisit = now - VoxySyncPolicy.SELF_VOXEL_GRACE_MS - 60_000L
        val conditional = WorldMapSyncPolicy.planChunk(
            isLoadedNow = false,
            syncedPacked = 0,
            isExternal = false,
            visitSeenMs = oldVisit,
            coverBeforeMs = 0L,
            preferBlueMap = false,
            isLiveSse = true,
            checkContentHash = false,
            nowMs = now,
        )
        assertEquals(WorldMapSyncPolicy.ChunkAction.REPLACE_IF_TILE_NEWER, conditional)
        assertNull(WorldMapSyncPolicy.resolveWrite(conditional, 0, oldVisit, 0L, 0x654321, isLiveSse = true, nowMs = now))
    }
}
