package com.skystormer.skysmapexposer.download.journeymap

import journeymap.client.cartography.render.NetherCaveRenderer
import journeymap.common.chunk.JMChunkSnapshot
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.CHUNKS
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns.flatChunk
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapShared
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.LandPatch
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapColumns.downloadColumns
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.mojang.blaze3d.platform.NativeImage
import journeymap.client.cartography.render.SurfaceRenderer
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
 *
 * A cave layer of real chunks is painted by its cave renderer for the Nether instead ([paintLayer]).
 */
internal class JourneyMapPainter private constructor(
    private val dimension: String, private val level: ClientLevel, private val type: DimensionType,
    private val hands: List<Hand>,
) {
    /** What one thread draws with, never shared. */
    private class Hand(val snapshots: JourneyMapCacheWrites.Snapshots, val renderer: SurfaceRenderer)

    /** The blocks [meet] has seen to. */
    private val met = HashSet<BlockState>()

    private val key = levelKey(dimension)
    private var working = true

    /**
     * [region]'s day picture, see-through where it has no block or JourneyMap paints none. [around]
     * stands in for chunks the region does not have (its neighbours, for the slopes at the edges).
     */
    fun paint(region: SharedTerrain.Region, around: (chunkX: Int, chunkZ: Int) -> SharedTerrain.SharedChunk?): IntArray? = synchronized(PAINTING) {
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
            fun paintBand(hand: Hand, band: List<Int>) = paintRows(band, region.regionX, region.regionZ, { region.chunks[it] != null }, { index, cx, cz ->
                ((if (index >= 0) region.chunks[index] else null) ?: edges[ChunkPos.pack(cx, cz)])?.let { hand.snapshots.of(cx, cz, it) }
            }, { day, night, md -> hand.renderer.render(day, night, md) }, out)
            val others = bands.drop(1).mapIndexed { i, band -> threads.submit { paintBand(hands[i + 1], band) } }
            try {
                paintBand(hands[0], bands[0])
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
     * [patch]'s cave layer as JourneyMap draws it around you: black where there is no cave, or see-through if that is what
     * you set. What the layer shows of each chunk is looked at on the way ([LandPatch.look]). On this thread alone, and three
     * rows of chunks at a time: with all their blocks they take a lot of memory.
     */
    fun paintLayer(patch: LandPatch): IntArray = synchronized(PAINTING) {
        val out = IntArray(JourneyMapFiles.REGION * JourneyMapFiles.REGION)
        val wanted = patch.touched(withEmpty = true)
        val rows = (0 until 32).filter { z -> (0 until 32).any { x -> wanted.get(z * 32 + x) } }
        val renderer = timedOr({ TimedNetherCaveRenderer() }, { NetherCaveRenderer() })
        paintRows(rows, patch.regionX, patch.regionZ, wanted::get, { index, cx, cz ->
            patch.sectionsAt(cx, cz)?.let { sections ->
                if (index >= 0 && wanted.get(index)) patch.look(index, sections)
                hands[0].snapshots.of(cx, cz, sections)
            }
        }, { image, _, md -> renderer.render(image, md, patch.layer) }, out)
        out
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

    /**
     * Paints with [render] the chunks of [rows] (0 to 31, in order) of region ([regionX], [regionZ]) that are [wanted] into
     * [out]. [snapshot] gives them and those beside them, by number in the region (-1 outside it) and place in the world.
     */
    private fun paintRows(
        rows: List<Int>, regionX: Int, regionZ: Int, wanted: (Int) -> Boolean, snapshot: (index: Int, chunkX: Int, chunkZ: Int) -> JMChunkSnapshot?,
        render: (day: ComparableNativeImage, night: ComparableNativeImage, md: ChunkMD) -> Boolean, out: IntArray,
    ) {
        // Three rows of chunks at a time: a whole region of them takes a lot of memory.
        val loaded = java.util.TreeMap<Int, Map<Long, ChunkMD>>()
        fun load(z: Int) = loaded.getOrPut(z) {
            val row = HashMap<Long, ChunkMD>()
            for (x in -1..32) {
                val made = snapshot(if (x in 0..31 && z in 0..31) z * 32 + x else -1, regionX * 32 + x, regionZ * 32 + z) ?: continue
                // JourneyMap looks its neighbours up by its own packed position.
                JourneyMapOtherWorld.OtherChunk(level, made, key, type).let { row[it.coord.pack()] = it }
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
                            if (!wanted(z * 32 + x)) continue
                            val md = chunks[ChunkPos.pack(regionX * 32 + x, regionZ * 32 + z)] ?: continue
                            day.fillRect(0, 0, 16, 16, 0)
                            ChunkRenderContext.instance().begin(md)
                            try {
                                if (!render(day, night, md)) continue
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
        /** Held by whoever paints: JourneyMap keeps the blocks it has met in plain maps. */
        private val PAINTING = Any()

        /** The chunks of [patch] as JourneyMap paints them, for live sync; null where it cannot. Off the client thread. */
        fun paintLive(patch: WorldMapLivePatch, registries: net.minecraft.core.RegistryAccess): IntArray? {
            val painter = JourneyMapPainter.of(patch.dimension) ?: return null
            val guesser = BlockGuesser(registries, patch.dimension, JourneyMapShared::baseColour)
            val columns = downloadColumns(patch.picture, null, guesser)
            // The picture has a strip of the chunks beside them too. JourneyMap takes the rest of such a chunk
            // for a hole, and draws a line along it: they come from the ground around, with only the holes
            // BlueMap has, or not at all ([WorldMapLivePatch.ground]).
            for (i in columns.chunks.indices) if (!patch.replace.get(i) && !patch.fillEmpty.get(i)) columns.chunks[i] = null
            val around = JourneyMapNaturalLook.Around(patch.regionX, patch.regionZ).also { patch.ground.values.forEach(it::fill) }
            return painter.paint(columns) { cx, cz ->
                if (besideAny(columns, cx, cz)) flatChunk(around, cx, cz, guesser, columns, patch.picture.guess) else null
            }?.also { landOnly(it, columns) }
        }

        /** The land in [patch] as JourneyMap paints it, for its live writer; null where it cannot. Off the client thread. */
        fun paintLand(patch: LandPatch): IntArray? = JourneyMapPainter.of(patch.dimension)?.paint(patch.land) { cx, cz ->
            // JourneyMap takes a chunk it does not have for a hole, and draws a line along it.
            if (!besideAny(patch.land, cx, cz)) null else patch.beside(cx, cz) ?: carriedOn(patch.land, cx, cz)
        }

        /** A chunk beside those of [region], as if their edges just carried on: flat to the shading, so no line is drawn there. */
        internal fun carriedOn(region: SharedTerrain.Region, chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk {
            val out = SharedTerrain.SharedChunk()
            val x0 = (chunkX - region.regionX * CHUNKS) * 16
            val z0 = (chunkZ - region.regionZ * CHUNKS) * 16
            for (x in 0 until 16) for (z in 0 until 16) {
                var nearest = Int.MAX_VALUE
                for (nx in maxOf(0, (x0 shr 4) - 1)..minOf(CHUNKS - 1, (x0 shr 4) + 1)) for (nz in maxOf(0, (z0 shr 4) - 1)..minOf(CHUNKS - 1, (z0 shr 4) + 1)) {
                    val from = region.chunks[nz * CHUNKS + nx] ?: continue
                    val px = (x0 + x).coerceIn(nx * 16, nx * 16 + 15)
                    val pz = (z0 + z).coerceIn(nz * 16, nz * 16 + 15)
                    val away = kotlin.math.abs(x0 + x - px) + kotlin.math.abs(z0 + z - pz)
                    if (away >= nearest) continue
                    nearest = away
                    copyColumn(from, (px and 15) * 16 + (pz and 15), out, x * 16 + z)
                }
            }
            return out
        }

        private fun copyColumn(from: SharedTerrain.SharedChunk, i: Int, to: SharedTerrain.SharedChunk, o: Int) {
            to.state[o] = from.state[i]
            to.height[o] = from.height[i]
            to.top[o] = from.top[i]
            to.biome[o] = from.biome[i]
            to.light[o] = from.light[i]
            to.glowing[o] = from.glowing[i]
            to.overlays[o] = from.overlays[i]
            to.bed[o] = from.bed[i]
            to.bedBelow[o] = from.bedBelow[i]
        }

        /** Whether chunk ([chunkX], [chunkZ]) of the world touches one that [region] has. */
        internal fun besideAny(region: SharedTerrain.Region, chunkX: Int, chunkZ: Int): Boolean {
            val x = chunkX - region.regionX * CHUNKS
            val z = chunkZ - region.regionZ * CHUNKS
            for (nz in maxOf(0, z - 1)..minOf(CHUNKS - 1, z + 1)) for (nx in maxOf(0, x - 1)..minOf(CHUNKS - 1, x + 1)) {
                if (region.chunks[nz * CHUNKS + nx] != null) return true
            }
            return false
        }

        /** Takes the water out of a [painted] region: JourneyMap draws it one flat blue, where BlueMap's flat tiles and 3D ones show depth. */
        internal fun landOnly(painted: IntArray, columns: SharedTerrain.Region) {
            for (i in painted.indices) if (isWater(columns, i)) painted[i] = 0
        }

        /** Whether pixel [i] of the region of [columns] is water, seen from above. */
        private fun isWater(columns: SharedTerrain.Region, i: Int): Boolean {
            val px = i % JourneyMapFiles.REGION
            val pz = i / JourneyMapFiles.REGION
            return columns.chunks[(pz shr 4) * CHUNKS + (px shr 4)]?.overlays?.get((px and 15) * 16 + (pz and 15)) != null
        }

        /** Whether JourneyMap painted [colour]: not see-through, nor black, a block it has no colour for. */
        fun isPainted(colour: Int): Boolean = colour ushr 24 == 255 && colour and 0xFFFFFF != 0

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
