package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.mojang.blaze3d.platform.NativeImage
import journeymap.client.cartography.render.SurfaceRenderer
import journeymap.client.log.StatTimer
import journeymap.client.model.block.BlockFlag
import journeymap.client.model.block.BlockMD
import journeymap.client.model.chunk.ChunkMD
import journeymap.client.model.chunk.ChunkRenderContext
import journeymap.client.texture.ComparableNativeImage
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.dimension.DimensionType

/**
 * The Explored look of a download: the day picture of its blocks, painted by JourneyMap's
 * own surface renderer, so downloaded ground has the colours and shading of ground you walked over.
 * It is the picture a download writes, before anything is written: undo, "unexplored only" and
 * writing it again work as for any other look.
 *
 * Hooks into JourneyMap's inner classes: if they change, [paint] answers null after a line in the
 * log, and the download is drawn in the look given up for it. One thread at a time; it shares each
 * region among a few of its own, JourneyMap keeping what it draws with per thread and renderer.
 */
internal class JourneyMapPainter private constructor(
    private val dimension: String, private val level: ClientLevel, private val type: DimensionType,
    private val hands: List<Hand>,
) {
    /** What one thread draws with, never shared. */
    private class Hand(val snapshots: JourneyMapCacheWrites.Snapshots, val renderer: SurfaceRenderer)

    /** With timers of its own: JourneyMap's are one for all, and warn in its log when two renderers run at once. */
    private class TimedRenderer : SurfaceRenderer() {
        init {
            renderSurfaceTimer = StatTimer.getDisposable("SkysMapExposer.renderSurface")
            renderSurfacePrepassTimer = StatTimer.getDisposable("SkysMapExposer.renderSurface-prepass")
        }
    }

    /** The blocks [meet] has seen to. */
    private val met = HashSet<BlockState>()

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
            val rows = (0 until 32).filter { z -> (0 until 32).any { x -> region.chunks[z * 32 + x] != null } }
            if (rows.isEmpty()) return out
            // Everything the threads share is made before they start, and only read by them.
            val edges = HashMap<Long, SharedTerrain.SharedChunk>()
            for (z in rows.flatMap { listOf(it - 1, it, it + 1) }.distinct()) for (x in -1..32) {
                if (x in 0..31 && z in 0..31 && region.chunks[z * 32 + x] != null) continue
                val cx = region.regionX * 32 + x
                val cz = region.regionZ * 32 + z
                around(cx, cz)?.let { edges[ChunkPos.pack(cx, cz)] = it }
            }
            region.chunks.forEach { it?.let(::meet) }
            edges.values.forEach(::meet)
            val bands = rows.chunked((rows.size + hands.size - 1) / hands.size)
            val others = bands.drop(1).mapIndexed { i, band -> threads.submit { paintRows(hands[i + 1], band, region, edges, out) } }
            try {
                paintRows(hands[0], bands[0], region, edges, out)
            } finally {
                // Waited for whatever happens: their renderers are used again.
                others.forEach { runCatching { it.get() } }
            }
            others.forEach { it.get() }
            return out
        } catch (e: Throwable) {
            working = false
            Log.warn("Could not have JourneyMap paint downloaded ground: {}", e.toString())
            return null
        }
    }

    /**
     * Has JourneyMap work out the blocks of [chunk] it has not drawn before, and their colours: it
     * keeps those in plain maps, which must not be changed by several threads.
     */
    private fun meet(chunk: SharedTerrain.SharedChunk) {
        fun meet(state: BlockState?) {
            if (state == null || !met.add(state)) return
            val md = BlockMD.get(state)
            if (md.isIgnore) return
            md.textureColor
            if (md.hasFlag(BlockFlag.HasBlockEntity)) md.generateColor()
        }
        if (met.isEmpty()) for (block in listOf(Blocks.AIR, Blocks.STONE, Blocks.DIRT, Blocks.WATER, Blocks.GRAVEL)) BlockMD.get(block.defaultBlockState())
        for (i in chunk.state.indices) {
            meet(chunk.state[i])
            meet(chunk.bed[i])
            chunk.overlays[i]?.forEach { meet(it.state) }
        }
    }

    /** Paints the chunks of [rows] (0 to 31, in order) of [region] into [out]. */
    private fun paintRows(
        hand: Hand, rows: List<Int>, region: SharedTerrain.Region, edges: Map<Long, SharedTerrain.SharedChunk>, out: IntArray,
    ) {
        // Three rows of chunks at a time: a whole region of them takes a lot of memory.
        val loaded = java.util.TreeMap<Int, Map<Long, ChunkMD>>()
        fun load(z: Int) = loaded.getOrPut(z) {
            val row = HashMap<Long, ChunkMD>()
            for (x in -1..32) {
                val cx = region.regionX * 32 + x
                val cz = region.regionZ * 32 + z
                val own = if (x in 0..31 && z in 0..31) region.chunks[z * 32 + x] else null
                val snapshot = (own ?: edges[ChunkPos.pack(cx, cz)])?.let { hand.snapshots.of(cx, cz, it) } ?: continue
                // JourneyMap looks its neighbours up by its own packed position.
                JourneyMapOtherWorld.OtherChunk(level, snapshot, key, type).let { row[it.coord.pack()] = it }
            }
            row
        }
        ComparableNativeImage(NativeImage.Format.RGBA, 16, 16).use { day ->
            ComparableNativeImage(NativeImage.Format.RGBA, 16, 16).use { night ->
                for (z in rows) {
                    loaded.headMap(z - 1).clear()
                    val chunks = load(z - 1) + load(z) + load(z + 1)
                    JourneyMapOtherWorld.with(type, chunks) {
                        for (x in 0 until 32) {
                            if (region.chunks[z * 32 + x] == null) continue
                            val md = chunks[ChunkPos.pack(region.regionX * 32 + x, region.regionZ * 32 + z)] ?: continue
                            day.fillRect(0, 0, 16, 16, 0)
                            ChunkRenderContext.instance().begin(md)
                            try {
                                if (!hand.renderer.render(day, night, md)) continue
                            } finally {
                                ChunkRenderContext.instance().end()
                            }
                            for (pz in 0 until 16) for (px in 0 until 16) {
                                out[(z * 16 + pz) * JourneyMapFiles.REGION + x * 16 + px] = day.getPixel(px, pz)
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        /** How many threads paint, the caller's among them: half the processor's at most, the game needing the rest. */
        private val HANDS = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)

        private val threads by lazy {
            java.util.concurrent.ThreadPoolExecutor(HANDS, HANDS, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(), daemonThreads("SkysMapExposer JourneyMap painting"))
                .also { it.allowCoreThreadTimeOut(true) }
        }

        /** A painter for [dimension], or null where JourneyMap cannot paint it here. */
        fun of(dimension: String): JourneyMapPainter? = try {
            val level = Minecraft.getInstance().level
            val type = level?.let {
                if (MapExposerClient.dimensionOf(it) == dimension) it.dimensionType().takeIf { JourneyMapOtherWorld.hooked }
                else JourneyMapOtherWorld.typeOf(dimension, it.registryAccess())
            }
            // One with JourneyMap's shared timers, where they are not as expected, works alone.
            val timed = try {
                TimedRenderer()
                true
            } catch (e: LinkageError) {
                false
            }
            val hands = if (type == null) emptyList() else List(if (timed) HANDS else 1) {
                JourneyMapCacheWrites.snapshots(dimension)?.let { Hand(it, if (timed) TimedRenderer() else SurfaceRenderer()) }
            }.filterNotNull()
            if (level == null || type == null || hands.isEmpty()) null else JourneyMapPainter(dimension, level, type, hands)
        } catch (e: Throwable) {
            Log.warn("JourneyMap's painter is not as expected: {}", e.toString())
            null
        }
    }
}
