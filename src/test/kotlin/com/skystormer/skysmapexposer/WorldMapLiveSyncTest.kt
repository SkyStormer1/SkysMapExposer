package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapPainter
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.LivePatch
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
import net.minecraft.client.multiplayer.ClientLevel
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet

class WorldMapLiveSyncTest {

    @Test
    fun `a patch that could not be written is tried again later, under anything newer`() {
        fun patch(hash: Int, vararg chunks: Int) = WorldMapLivePatch(
            null, Config.OVERWORLD, 0, 0, BlueMapPicture.RegionPicture(0, 0),
            BitSet(), BitSet().apply { chunks.forEach(::set) }, IntArray(1024) { hash },
        )
        val queue = WorldMapPatchQueue()
        queue.enqueue(patch(1, 0, 1))
        val first = queue.poll()!!
        queue.enqueue(patch(2, 1, 2))
        // Something else had the map for a moment. That does not count against it.
        first.putBack(failed = false)
        assertEquals(1, queue.size())
        val again = queue.poll()!!
        assertEquals(listOf(1, 2, 2), again.hashes.take(3), "the newer copy of a chunk goes over the older one")
        assertEquals(3, again.replace.cardinality())

        val start = System.currentTimeMillis()
        again.putBack(failed = true)
        assertNull(queue.poll(start), "not at once")
        var tries = 1
        while (true) {
            queue.poll(start + 3_600_000L)?.putBack(failed = true) ?: break
            tries++
        }
        assertEquals(LivePatch.MAX_TRIES, tries, "a region that never works is given up")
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
    fun `land written as you left is still noted, but not where you were meanwhile`() {
        val noted = ArrayList<Pair<Int, Int>>()
        val biomes = ArrayList<Pair<Int, Int>>()
        val patch = object : LivePatch(Config.OVERWORLD, 1, 0, BitSet(), BitSet()) {
            override val records = null
            override val isCurrent = false
            override val switchedOn = true
            override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int) = 256
            override fun flatColour(px: Int, pz: Int) = 0
            override fun leaveAlone(level: ClientLevel?, chunkX: Int, chunkZ: Int) = false
            override fun wrote(chunks: Collection<Pair<Int, Int>>, newBiomes: Collection<Pair<Int, Int>>) {
                noted += chunks
                biomes += newBiomes
            }
            override fun recordOutcome(synced: BitSet, external: BitSet) {
                assertEquals(BitSet().apply { set(0); set(33) }, synced)
                assertEquals(BitSet().apply { set(2) }, external)
            }
            override fun putBack(failed: Boolean) = Unit
        }
        val written = BitSet().apply { set(0); set(1); set(33) }
        JourneyMapLiveSync.noteLate(patch, written, BitSet().apply { set(2) }, BitSet().apply { set(1); set(33) }) { x, z -> x == 33 && z == 0 }
        assertEquals(listOf(32 to 0, 33 to 1), noted)
        assertEquals(listOf(33 to 1), biomes)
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
        LiveCopies.copyOnce(map, copies, "0_0.zip")
        Files.writeString(map.resolve("0_0.zip"), "after")
        LiveCopies.copyOnce(map, copies, "0_0.zip")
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

    @Test
    fun `a live patch JourneyMap painted is written as painted`() {
        val size = com.skystormer.skysmapexposer.bluemap.BlueMapPicture.REGION
        val picture = com.skystormer.skysmapexposer.bluemap.BlueMapPicture.RegionPicture(0, 0)
        val tile = com.skystormer.skysmapexposer.bluemap.BlueMapPicture.Tile(0, 0, 16, IntArray(256) { 0xFF666666.toInt() }, ShortArray(256) { 63 }, ByteArray(256))
        picture.fill(tile, 0, 0, 15, 15)
        val all = java.util.BitSet().apply { set(0) }
        val patch = com.skystormer.skysmapexposer.download.WorldMapLivePatch(null, "minecraft:overworld", 0, 0, picture, all, java.util.BitSet(), IntArray(1024))
        // One pixel JourneyMap left out and one it has no colour for: BlueMap's own there.
        patch.painted = IntArray(size * size) { 0xFF2255AA.toInt() }.also { it[0] = 0; it[1] = 0xFF000000.toInt() }
        val pixels = IntArray(size * size)
        com.skystormer.skysmapexposer.download.journeymap.JourneyMapLiveSync.mergePatch(pixels, patch, null)
        assertEquals(listOf(picture.shaded(0, 0), picture.shaded(1, 0), 0xFF2255AA.toInt()), pixels.take(3))
        assertEquals(0, pixels[16], "outside the patch")
    }

    @Test
    fun `water is left out of what JourneyMap painted`() {
        val columns = com.skystormer.skysmapexposer.sharing.SharedTerrain.Region(0, 0)
        val chunk = com.skystormer.skysmapexposer.sharing.SharedTerrain.SharedChunk()
        columns.chunks[32 + 2] = chunk // Pixels 32 to 47 across, 16 to 31 down.
        chunk.overlays[3 * 16 + 5] = emptyList() // Water at 35, 21; the layer itself needs the game.
        val painted = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION) { 0xFF2255AA.toInt() }
        com.skystormer.skysmapexposer.download.journeymap.JourneyMapPainter.landOnly(painted, columns)
        assertEquals(listOf(21 * JourneyMapFiles.REGION + 35), painted.indices.filter { painted[it] == 0 })
    }

    @Test
    fun `patches for a region keep the newest ground around their chunks`() {
        fun tile(x: Int, grey: Int) = BlueMapPicture.Tile(x, 0, 1, intArrayOf(grey), shortArrayOf(64), byteArrayOf(0))
        fun patch(vararg tiles: BlueMapPicture.Tile) = WorldMapLivePatch(null, Config.OVERWORLD, 0, 0, BlueMapPicture.RegionPicture(0, 0), BitSet(), BitSet(), IntArray(1024),
            tiles.associateByTo(HashMap()) { it.tileX to it.tileZ })
        val (old, new, other) = listOf(tile(0, 1), tile(0, 2), tile(1, 3))
        val merged = patch(old).also { it.mergeFrom(patch(new, other)) }
        assertEquals(setOf(new, other), merged.ground.values.toSet())
    }

    @Test
    fun `only the chunks touching a patch's are shaded by, past the region's edge too`() {
        val region = com.skystormer.skysmapexposer.sharing.SharedTerrain.Region(-1, 0)
        region.chunks[5 * 32] = com.skystormer.skysmapexposer.sharing.SharedTerrain.SharedChunk() // Chunk -32, 5.
        val beside = (0..12).flatMap { z -> (-35..-28).map { x -> x to z } }
            .filter { (x, z) -> com.skystormer.skysmapexposer.download.journeymap.JourneyMapPainter.besideAny(region, x, z) }
        assertEquals((4..6).flatMap { z -> (-33..-31).map { x -> x to z } }, beside)
    }

    @Test
    fun `a patch keeps the ground of its chunk and those beside it, out of whichever tiles it is in`() {
        val size = 500
        // Every column's colour and height tell where it is; BlueMap drew nothing at 480, 5.
        fun tile(tx: Int, tz: Int) = BlueMapPicture.Tile(tx, tz, size,
            IntArray(size * size) { if (tx * size + it % size == 480 && tz * size + it / size == 5) 0 else (tx * size + it % size) * 10_000 + tz * size + it / size },
            ShortArray(size * size) { (tz * size + it / size).toShort() }, ByteArray(size * size))
        val tiles = listOf(tile(0, 0), tile(1, 0), tile(0, -1)).associateBy { it.tileX to it.tileZ } // Not 1, -1.
        val ground = HashMap<Pair<Int, Int>, BlueMapPicture.Tile>()
        WorldMapLivePatch.keepGround(ground, 30, 0, size) { x, z -> tiles[x to z] }
        // Chunk 31 is over tiles 0 and 1, so north of it one tile is missing.
        assertEquals(setOf(29 to -1, 30 to -1, 29 to 0, 30 to 0, 31 to 0, 29 to 1, 30 to 1, 31 to 1), ground.keys)
        for ((at, kept) in ground) for (z in 0 until 16) for (x in 0 until 16) {
            val (wx, wz) = at.first * 16 + x to at.second * 16 + z
            assertEquals(if (wx == 480 && wz == 5) 0 else wx * 10_000 + wz, kept.colour[z * 16 + x], "$wx, $wz")
            assertEquals(wz, kept.height[z * 16 + x].toInt())
        }
    }
}
