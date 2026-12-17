package com.skystormer.skysmapexposer.sharing.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.isWaterBlock
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.client.Minecraft
import net.minecraft.core.RegistryAccess
import net.minecraft.network.chat.Component
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.concurrent.ThreadLocalRandom

/**
 * Saving terrain files from JourneyMap, the same files as Xaero's save writes ([SharedTerrain]), so
 * whoever gets one adds it to either map. JourneyMap's map keeps only pictures, but its chunk cache
 * keeps every block, which is read here ([JourneyMapChunkCache]): for each column, the top block
 * under any water as the ground, the water over it as a layer as deep as it is, the biome and the
 * light, as Xaero records them. The surface only, as JourneyMap's day map. Chunks from before the
 * season began are left out, as from Xaero's map.
 *
 * Read and written off the client thread; one save at a time.
 */
internal object JourneyMapTerrainSave {

    @Volatile
    private var saving = false
    @Volatile
    private var cancelled = false

    /** Whether a save is going, for the menu and commands. */
    val busy: Boolean get() = saving

    /** Stops the save going on, keeping nothing of it; false if there is none. */
    fun cancel(): Boolean {
        if (!saving) return false
        cancelled = true
        return true
    }

    /**
     * Saves the chunks of [wanted] (inclusive), or every region JourneyMap has cached when null, of
     * [dimension] from JourneyMap's cache to a file in the shared maps folder. Anything over
     * [SharedTerrain.WARN_SIDE] chunks a side comes back as a warning to confirm, unless
     * [confirmed]; it never starts without room for it. The outcome comes in chat.
     */
    fun save(dimension: String, wanted: ShareFormat.Area?, confirmed: Boolean): SharedTerrain.Answer {
        if (saving) return SharedTerrain.Answer(Ui.text("skysmapexposer.jm.map_already_being_saved"))
        val registries = Minecraft.getInstance().level?.registryAccess() ?: return SharedTerrain.Answer(Ui.text("skysmapexposer.jm.not_in_world"))
        val folder = JourneyMapFiles.chunkCacheFolder(dimension) ?: return SharedTerrain.Answer(Ui.text("skysmapexposer.jm.journeymap_has_no_map"))
        val regions = SharedTerrain.regionsIn(wanted, SharedTerrain.regionFiles(folder, JourneyMapChunkCache.FILE_NAME))
        if (regions.isEmpty()) return SharedTerrain.Answer(Ui.text("skysmapexposer.jm.nothing_journeymaps_there_save"))
        val area = wanted ?: SharedTerrain.spanning(regions)!!
        SharedTerrain.noRoom(regions.size)?.let { return SharedTerrain.Answer(it) }
        if (!confirmed) SharedTerrain.bigWarning(area.width, area.height, regions.size)?.let { return SharedTerrain.Answer(it, confirm = true) }
        val me = Minecraft.getInstance().player?.gameProfile?.name() ?: "?"
        val old = oldChunks(dimension, regions)
        saving = true
        cancelled = false
        background("SkysMapExposer JourneyMap terrain file") {
            val message = try {
                write(me, dimension, area, regions, folder, registries, old)
            } catch (e: Exception) {
                Log.error("Could not save terrain from JourneyMap", e)
                Component.translatable("skysmapexposer.jm.saving_stopped", e.message ?: e.javaClass.simpleName)
            } finally {
                saving = false
            }
            Minecraft.getInstance().execute { Minecraft.getInstance().player?.sendSystemMessage(message) }
        }
        return SharedTerrain.Answer(Ui.text("skysmapexposer.jm.saving_terrain_chunks_file", area.width, area.height))
    }

    /**
     * The chunks of [regions] from before [dimension]'s season began ([MapAge], the same rule as
     * Xaero's map), which the save leaves out; none without a season start. Client thread, where
     * the visit log is.
     */
    private fun oldChunks(dimension: String, regions: List<Pair<Int, Int>>): LongOpenHashSet? {
        val day = JourneyMapFiles.dayFolder(dimension) ?: return null
        val age = JourneyMapFiles.age(dimension, day) ?: return null
        val old = LongOpenHashSet()
        for ((rx, rz) in regions) {
            if (!age.mayHoldOld(rx, rz)) continue
            for (cz in rz * 32 until rz * 32 + 32) for (cx in rx * 32 until rx * 32 + 32) if (age.isOld(cx, cz)) old.add(packXZ(cx, cz))
        }
        return old
    }

    private fun write(
        me: String, dimension: String, area: ShareFormat.Area, regions: List<Pair<Int, Int>>, cacheFolder: Path,
        registries: RegistryAccess, old: LongOpenHashSet?,
    ): Component {
        val (file, part) = SharedTerrain.newFile(dimension, area)
        val shareId = ThreadLocalRandom.current().nextInt(1 shl 30)
        var chunks = 0
        var oldLeftOut = 0
        try {
            DataOutputStream(BufferedOutputStream(Files.newOutputStream(part))).use { out ->
                SharedTerrain.startFile(out, me, dimension, MapLayers.SURFACE, area)
                for ((index, region) in regions.withIndex()) {
                    if (cancelled) throw Stopped()
                    if (SharedTerrain.nearlyFull()) throw java.io.IOException(Ui.text("skysmapexposer.jm.drive_nearly_full"))
                    val (rx, rz) = region
                    val cache = JourneyMapChunkCache.readRegion(JourneyMapChunkCache.file(cacheFolder, rx, rz), registries, withBlocks = true)
                    val writer = SharedTerrain.Writer()
                    for (cz in maxOf(area.top, rz * 32)..minOf(area.bottom, rz * 32 + 31)) {
                        for (cx in maxOf(area.left, rx * 32)..minOf(area.right, rx * 32 + 31)) {
                            val chunk = cache[(cz - rz * 32) * 32 + (cx - rx * 32)] ?: continue
                            // A downloaded or shared chunk taken back by an undo: empty, not yours.
                            if (JourneyMapCacheWrites.kindOf(chunk) == JourneyMapCacheWrites.Kind.WITHDRAWN) continue
                            if (old?.contains(packXZ(cx, cz)) == true) { oldLeftOut++; continue }
                            writer.chunk(cx, cz, columns(chunk) ?: continue)
                        }
                    }
                    if (writer.chunks == 0) continue
                    val header = ShareFormat.Header(me, dimension, shareId, index, regions.size, area)
                    SharedTerrain.writeRegion(out, rx, rz, writer.chunks, writer.pack(header))
                    chunks += writer.chunks
                }
            }
            if (chunks == 0) {
                Files.deleteIfExists(part)
                return Component.literal(SharedTerrain.nothingSaved(oldLeftOut, Ui.text("skysmapexposer.jm.nothing_journeymaps_there_save")))
            }
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Stopped) {
            runCatching { Files.deleteIfExists(part) }
            return Component.translatable("skysmapexposer.jm.stopped_saving_terrain_file")
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(part) }
            throw e
        }
        Log.info("Saved the terrain of {} chunks from JourneyMap ({} old-season chunks left out) to {}", chunks, oldLeftOut, file)
        return SharedTerrain.savedMessage(chunks, file, Files.size(file), oldLeftOut)
    }

    /** [chunk]'s 256 columns as Xaero records them; null if JourneyMap cached no heights for it. */
    private fun columns(chunk: JourneyMapChunkCache.Chunk): SharedTerrain.SharedChunk? {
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

    private class Stopped : Exception()

    /** The deepest a water layer is recorded, as a byte. */
    private const val MAX_DEPTH = 255
}
