package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.mojang.blaze3d.platform.NativeImage
import journeymap.client.cartography.render.SurfaceRenderer
import journeymap.client.model.chunk.ChunkMD
import journeymap.client.model.chunk.ChunkRenderContext
import journeymap.client.texture.ComparableNativeImage
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.dimension.DimensionType

/**
 * The Explored look of a Detailed download: the day picture of its blocks, painted by JourneyMap's
 * own surface renderer, so downloaded ground has the colours and shading of ground you walked over.
 * It is the picture a download writes, before anything is written: undo, "unexplored only" and
 * writing it again work as for any other look.
 *
 * Hooks into JourneyMap's inner classes: if they change, [paint] answers null after a line in the
 * log, and the download is drawn in the look given up for it. One thread at a time.
 */
internal class JourneyMapPainter private constructor(
    private val dimension: String, private val level: ClientLevel, private val type: DimensionType,
    private val snapshots: JourneyMapCacheWrites.Snapshots,
) {
    private val renderer = SurfaceRenderer()
    private val key = levelKey(dimension)
    private var working = true

    /**
     * [region]'s day picture, see-through where it has no block or JourneyMap paints none. [around]
     * stands in for chunks the region does not have (its neighbours, for the slopes at the edges).
     */
    fun paint(region: SharedTerrain.Region, around: (chunkX: Int, chunkZ: Int) -> SharedTerrain.SharedChunk?): IntArray? {
        if (!working) return null
        try {
            val out = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION)
            // Three rows of chunks at a time: a whole region of them takes a lot of memory.
            val chunks = HashMap<Long, ChunkMD>()
            fun load(z: Int) {
                for (x in -1..32) {
                    val cx = region.regionX * 32 + x
                    val cz = region.regionZ * 32 + z
                    val own = if (x in 0..31 && z in 0..31) region.chunks[z * 32 + x] else null
                    val snapshot = (own ?: around(cx, cz))?.let { snapshots.of(cx, cz, it) } ?: continue
                    chunks[packXZ(cx, cz)] = JourneyMapOtherWorld.OtherChunk(level, snapshot, key, type)
                }
            }
            load(-1)
            load(0)
            ComparableNativeImage(NativeImage.Format.RGBA, 16, 16).use { day ->
                ComparableNativeImage(NativeImage.Format.RGBA, 16, 16).use { night ->
                    for (z in 0 until 32) {
                        load(z + 1)
                        // JourneyMap looks its neighbours up by its own packed position.
                        JourneyMapOtherWorld.with(type, chunks.values.associateBy { it.coord.pack() }) {
                            for (x in 0 until 32) {
                                if (region.chunks[z * 32 + x] == null) continue
                                val md = chunks[packXZ(region.regionX * 32 + x, region.regionZ * 32 + z)] ?: continue
                                day.fillRect(0, 0, 16, 16, 0)
                                ChunkRenderContext.instance().begin(md)
                                try {
                                    if (!renderer.render(day, night, md)) continue
                                } finally {
                                    ChunkRenderContext.instance().end()
                                }
                                for (pz in 0 until 16) for (px in 0 until 16) {
                                    out[(z * 16 + pz) * JourneyMapFiles.REGION + x * 16 + px] = day.getPixel(px, pz)
                                }
                            }
                        }
                        for (x in -1..32) chunks.remove(packXZ(region.regionX * 32 + x, region.regionZ * 32 + z - 1))
                    }
                }
            }
            return out
        } catch (e: Throwable) {
            working = false
            Log.warn("Could not have JourneyMap paint downloaded ground: {}", e.toString())
            return null
        }
    }

    companion object {
        /** A painter for [dimension], or null where JourneyMap cannot paint it here. */
        fun of(dimension: String): JourneyMapPainter? = try {
            val level = Minecraft.getInstance().level
            val type = level?.let {
                if (MapExposerClient.dimensionOf(it) == dimension) it.dimensionType().takeIf { JourneyMapOtherWorld.hooked }
                else JourneyMapOtherWorld.typeOf(dimension, it.registryAccess())
            }
            val snapshots = if (type == null) null else JourneyMapCacheWrites.snapshots(dimension)
            if (level == null || type == null || snapshots == null) null else JourneyMapPainter(dimension, level, type, snapshots)
        } catch (e: Throwable) {
            Log.warn("JourneyMap's painter is not as expected: {}", e.toString())
            null
        }
    }
}
