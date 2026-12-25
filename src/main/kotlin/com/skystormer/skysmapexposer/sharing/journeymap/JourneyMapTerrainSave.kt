package com.skystormer.skysmapexposer.sharing.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.isWaterBlock
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.sharing.TerrainSave
import net.minecraft.client.Minecraft
import net.minecraft.core.RegistryAccess
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.ThreadLocalRandom

/**
 * Saving terrain files from JourneyMap, the same files as Xaero's save writes ([SharedTerrain]), so
 * whoever gets one adds it to either map. JourneyMap's map keeps only pictures, but its chunk cache
 * keeps every block, which is read here ([JourneyMapChunkCache]): for each column, the top block
 * under any water as the ground, the water over it as a layer as deep as it is, the biome and the
 * light, as Xaero records them. The surface only, as JourneyMap's day map. Chunks from before the
 * season began are left out, as from Xaero's map.
 *
 * What it needs of the game (the world's registries, JourneyMap's folders, the season dates) is
 * taken on the client thread as the save starts; the cache is read, the season checked and the
 * file written off it.
 */
internal object JourneyMapTerrainSave {

    /**
     * Saves the chunks of [wanted] (inclusive), or every region JourneyMap has cached when null, of
     * [dimension] from JourneyMap's cache to a file, as [TerrainSave] says; read and written off the
     * client thread.
     */
    fun save(dimension: String, wanted: ShareFormat.Area?, confirmed: Boolean): SharedTerrain.Answer = TerrainSave.save(confirmed) { plan(dimension, wanted) }

    private fun plan(dimension: String, wanted: ShareFormat.Area?): Pair<TerrainSave.Plan?, String?> {
        val registries = Minecraft.getInstance().level?.registryAccess() ?: return null to Ui.text("skysmapexposer.common.not_in_world")
        val folder = JourneyMapFiles.chunkCacheFolder(dimension) ?: return null to Ui.text("skysmapexposer.edit.journeymap_has_no_map")
        val regions = SharedTerrain.regionsIn(wanted, SharedTerrain.regionFiles(folder, JourneyMapChunkCache.FILE_NAME))
        val area = SharedTerrain.fileArea(wanted, regions) ?: return null to Ui.text("skysmapexposer.edit.nothing_your_map_there")
        val me = ChatShare.me()
        val records = ServerRecords.current
        // The season dates ([MapAge], the same rule as Xaero's map), taken here; the chunks are checked against them as they are read.
        val age = JourneyMapFiles.dayFolder(dimension)?.let { JourneyMapFiles.age(dimension, it) }
        return TerrainSave.Plan(dimension, MapLayers.SURFACE, area, regions.size) { save ->
            background("SkysMapExposer JourneyMap terrain file") { write(save, me, dimension, area, regions, folder, registries, age, records) }
        } to null
    }

    private fun write(
        save: TerrainSave, me: String, dimension: String, area: ShareFormat.Area, regions: List<Pair<Int, Int>>, cacheFolder: Path,
        registries: RegistryAccess, age: MapAge?, records: ServerRecords?,
    ) {
        val shareId = ThreadLocalRandom.current().nextInt(1 shl 30)
        var oldLeftOut = 0
        var unreadLeftOut = 0
        try {
            for ((index, region) in regions.withIndex()) {
                if (save.ended) return
                save.done = index
                val (rx, rz) = region
                val unread = BitSet()
                val cache = JourneyMapChunkCache.readRegion(JourneyMapChunkCache.file(cacheFolder, rx, rz), registries, withBlocks = true, unread = unread)
                val writer = SharedTerrain.Writer()
                val mayHoldOld = age?.mayHoldOld(rx, rz) == true
                for (cz in maxOf(area.top, rz * 32)..minOf(area.bottom, rz * 32 + 31)) {
                    for (cx in maxOf(area.left, rx * 32)..minOf(area.right, rx * 32 + 31)) {
                        val i = (cz - rz * 32) * 32 + (cx - rx * 32)
                        if (unread[i]) unreadLeftOut++
                        val chunk = cache[i] ?: continue
                        // A downloaded or shared chunk taken back by an undo: empty, not yours.
                        if (JourneyMapCacheWrites.kindOf(chunk) == JourneyMapCacheWrites.Kind.WITHDRAWN) continue
                        if (mayHoldOld && age.isOld(cx, cz)) {
                            oldLeftOut++
                            continue
                        }
                        writer.chunk(cx, cz, columns(chunk) ?: continue, VisitedLand.exploredForFile(records, dimension, cx, cz))
                    }
                }
                if (writer.chunks == 0) continue
                save.write(rx, rz, writer.chunks, writer.pack(ShareFormat.Header(me, dimension, shareId, index, regions.size, area)))
            }
            save.end(oldLeftOut, unread = unreadLeftOut)
        } catch (e: Exception) {
            save.fail(e)
        }
    }

    /** [chunk]'s 256 columns as Xaero records them; null if JourneyMap cached no heights for it. */
    fun columns(chunk: JourneyMapChunkCache.Chunk): SharedTerrain.SharedChunk? {
        val surface = chunk.surface ?: return null
        val out = SharedTerrain.SharedChunk()
        for (x in 0 until 16) for (z in 0 until 16) {
            val i = x * 16 + z
            // A column with nothing in it: a downloaded or shared chunk's column that was not kept.
            if (surface[x + z * 16] <= chunk.minBuild) continue
            val top = (surface[x + z * 16] - 1).coerceIn(chunk.minBuild, chunk.maxBuild - 1)
            val topState = chunk.blockAt(x, top, z)
            // Water is a layer over the ground, as deep as it is, as Xaero keeps it.
            var ground = top
            while (ground > chunk.minBuild && isWaterBlock(chunk.blockAt(x, ground, z))) ground--
            val state = chunk.blockAt(x, ground, z)
            val depth = top - ground
            out.state[i] = state
            out.height[i] = ground.toShort()
            out.top[i] = top.toShort()
            out.biome[i] = chunk.biomeAt(x, z, ground)
            out.light[i] = chunk.lightAt(x, (top + 1).coerceAtMost(chunk.maxBuild - 1), z).toByte()
            out.glowing[i] = state.lightEmission > 0
            if (depth > 0) {
                out.overlays[i] = listOf(SharedTerrain.SharedOverlay(topState, out.light[i], false, depth.coerceAtMost(MAX_DEPTH)))
            }
        }
        return out
    }

    /** The deepest a water layer is recorded, as a byte. */
    private const val MAX_DEPTH = 255
}
