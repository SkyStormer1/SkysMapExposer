package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.ColorCalibration
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture.REGION
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.overColour
import com.skystormer.skysmapexposer.shadeColour
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import java.util.BitSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Additional 3D models for a permanent download. Each model is fetched and projected on the finding thread. */
internal class DetailedBlueMap(
    private val blueMap: BlueMap, private val map: String,
    private val fetch: (Int, Int) -> ByteArray?,
    private val cancelled: () -> Boolean,
    private val clock: () -> Long = System::nanoTime,
    private val biomePicker: BiomePicker? = null,
) {
    constructor(
        blueMap: BlueMap, session: Session, map: String, cancelled: () -> Boolean, biomePicker: BiomePicker? = null,
    ) : this(
        blueMap, map, { x, z -> TerrainFill.recentModel(session, map, x, z) ?: blueMap.hiresTile(map, x, z) }, cancelled, System::nanoTime, biomePicker,
    )

    private class Source(val layout: BlueMap.HiresLayout, val textures: List<FloorColumns.Texture>) {
        /** A matching texture name is a hint, not proof of which block or state used it. */
        val blocks = textures.map { texture ->
            val id = Identifier.tryParse(texture.path) ?: return@map null
            if (!id.path.startsWith("block/")) return@map null
            fun block(path: String): BlockState? = BuiltInRegistries.BLOCK.getValue(Identifier.fromNamespaceAndPath(id.namespace, path))
                .takeUnless { it == Blocks.AIR }?.defaultBlockState()
            block(id.path.removePrefix("block/")) ?: block(TextureBlocks.stem(texture.path))
        }
    }

    private var loaded: Source? = null
    private var sourceLogs = 0

    /** The 3D layer's settings and textures; not to be had while [failures] pauses, as after a failed read. */
    private fun source(): Source? {
        loaded?.let { return it }
        if (!failures.mayTry()) return null
        return runCatching {
            val (layout, textures) = FloorColumns.hiresOf(blueMap, map)
            Source(layout, textures)
        }.onSuccess {
            loaded = it
            failures.succeeded()
        }.onFailure {
            if (!cancelled()) {
                if (sourceLogs++ < FAILURE_LIMIT) Log.warn("Could not read the 3D layer for BlueMap map '{}': {}", map, it.toString())
                failures.failed(all = true)
            }
        }.getOrNull()
    }

    /** A small cache for models crossing region boundaries. Large models are used and then let go. */
    private val sent = lruMap<Pair<Int, Int>, ByteArray>(16)
    private var emptyInARow = 0
    private var failureLogs = 0
    /** BlueMap has no 3D layer here at all: Standard for the rest of the download. */
    private var stopped = false
    /** After failures in a row, Standard for a while, then one 3D tile tried again. */
    private val failures = FailurePause(FAILURE_LIMIT, FIRST_PAUSE_NS, LONGEST_PAUSE_NS, clock)
    @Volatile private var usedDetail = false
    @Volatile private var usedStandard = false
    val fetchedBytes = AtomicLong()

    class Region internal constructor(
        val columns: HiresSurface.Columns,
        private val blocks: List<BlockState?>,
        private val biomePicker: BiomePicker? = null,
    ) {
        fun hasColumn(i: Int): Boolean = columns.colour[i] ushr 24 >= 128

        /** Uses the model's coverage to retain the standard picture under a partial or missing face. */
        fun picture(
            i: Int,
            lowres: BlueMapPicture.RegionPicture,
            shading: TilePixels.Shading = TilePixels.Shading.XAERO,
            calibration: ColorCalibration.Transform = ColorCalibration.Transform.IDENTITY,
        ): Int {
            val x = i % REGION
            val z = i / REGION
            val colour = columns.colour[i]
            if (colour ushr 24 == 0) return calibration.applyRgb(lowres.shaded(x, z, shading))
            val y = columns.height[i].toInt()
            fun neighbour(index: Int): Int = when {
                hasColumn(index) -> columns.height[index].toInt()
                lowres.colour[index] != 0 -> lowres.height[index].toInt()
                else -> y
            }
            val north = if (z > 0) neighbour(i - REGION) else y
            val west = if (x > 0) neighbour(i - 1) else y
            val slopeScale = if (shading == TilePixels.Shading.JOURNEYMAP) 0.055f else 0.045f
            val slope = ((y - north) + (y - west)).coerceIn(-4, 4) * slopeScale
            val shaded = calibration.applyRgb(shadeColour(colour, 1 + slope))
            if (colour ushr 24 == 255) return shaded
            return overColour(calibration.applyRgb(lowres.shaded(x, z, shading)), shaded, colour ushr 24)
        }

        fun decide(i: Int, colour: Int, biome: ResourceKey<Biome>?, guesser: BlockGuesser, into: BlockGuesser.Pixel) {
            val depth = columns.depth[i].toInt()
            val ground = columns.groundColour[i]
            val water = depth != 0
            val resolvedBiome = biome ?: columns.tintKind[i].toInt().takeIf { it in 1..3 }?.let { kind ->
                biomePicker?.pickKey(kind - 1, columns.tint[i])
            }
            guesser.decide(if (water || ground == 0) colour else ground, columns.height[i].toInt(), resolvedBiome, into, water)
            if (depth > 0) {
                into.depth = depth
                into.state = blocks.getOrNull(columns.material[i]) ?: guesser.pick(ground, into.biome)
            } else if (!water) {
                blocks.getOrNull(columns.material[i])?.let { into.state = it }
            }
        }
    }

    /** Only models covering pixels which the flat source has and the current download can change. */
    fun region(lowres: BlueMapPicture.RegionPicture, gaps: BitSet?): Region? {
        if (cancelled()) return null
        val wanted = wantedColumns(lowres, gaps)
        if (wanted == 0) return null
        val source = if (stopped) null else source()
        if (source == null) {
            usedStandard = true
            return null
        }
        val columns = project(lowres, gaps, source.layout, source.textures, cancelled, ::tile)
        if (!cancelled()) {
            val covered = columns?.colour?.count { it ushr 24 > 0 } ?: 0
            usedDetail = usedDetail || covered > 0
            usedStandard = usedStandard || covered < wanted
        }
        return columns?.let { Region(it, source.blocks, biomePicker) }
    }

    fun note(): String = when {
        !usedStandard -> ""
        usedDetail -> Ui.text("skysmapexposer.download.quality_some_standard")
        else -> Ui.text("skysmapexposer.download.quality_only_standard")
    }

    private fun tile(x: Int, z: Int, render: (HiresTile) -> HiresSurface.Columns): HiresSurface.Columns? {
        if (cancelled() || stopped || !failures.mayTry()) return null
        val key = x to z
        return try {
            val bytes = sent[key] ?: (fetch(x, z) ?: EMPTY).also {
                if (it.isNotEmpty()) fetchedBytes.addAndGet(it.size.toLong())
                if (it.size <= MAX_KEPT_BYTES) sent[key] = it
            }
            if (bytes.isEmpty()) return missing()
            val tile = HiresTile.read(BlueMap.gunzipIfNeeded(bytes, MAX_TILE_BYTES))
            if (tile.triangles == 0) return missing()
            render(tile).also { emptyInARow = 0; failures.succeeded() }
        } catch (e: Exception) {
            if (!cancelled()) {
                if (failureLogs++ < FAILURE_LIMIT) Log.warn("Could not use BlueMap 3D tile ({}, {}): {}", x, z, e.toString())
                failures.failed()
                missing()
            }
            null
        }
    }

    private fun missing(): HiresSurface.Columns? {
        if (!usedDetail && ++emptyInARow >= EMPTY_LIMIT) stopped = true
        return null
    }

    companion object {
        private val EMPTY = ByteArray(0)
        /** A 3D tile unpacking to more than this is not used (Standard there): a usual one is well under 1 MB. */
        private const val MAX_TILE_BYTES = 16 * 1024 * 1024
        private const val MAX_KEPT_BYTES = 768 * 1024
        private const val EMPTY_LIMIT = 32
        private const val FAILURE_LIMIT = 3
        private val FIRST_PAUSE_NS = TimeUnit.SECONDS.toNanos(30)
        private val LONGEST_PAUSE_NS = TimeUnit.MINUTES.toNanos(5)

        fun wantedColumns(lowres: BlueMapPicture.RegionPicture, gaps: BitSet?): Int {
            if (gaps == null) return lowres.count
            var count = 0
            var chunk = gaps.nextSetBit(0)
            while (chunk in 0 until 1024) {
                count += lowres.countInChunk(chunk and 31, chunk shr 5)
                chunk = gaps.nextSetBit(chunk + 1)
            }
            return count
        }

        /** Converts region-local positions into model-local positions, including translated or negative tiles. */
        fun project(
            lowres: BlueMapPicture.RegionPicture, gaps: BitSet?, layout: BlueMap.HiresLayout, textures: List<FloorColumns.Texture>,
            cancelled: () -> Boolean, tile: (Int, Int, (HiresTile) -> HiresSurface.Columns) -> HiresSurface.Columns?,
        ): HiresSurface.Columns? {
            var result: HiresSurface.Columns? = null
            val originX = lowres.regionX * REGION
            val originZ = lowres.regionZ * REGION
            val size = layout.tileSize
            val firstX = layout.tileX(originX)
            val lastX = layout.tileX(originX + REGION - 1)
            val firstZ = layout.tileZ(originZ)
            val lastZ = layout.tileZ(originZ + REGION - 1)
            fun wanted(x: Int, z: Int) = lowres.has(x, z) && (gaps == null || gaps[(z shr 4) * 32 + (x shr 4)])
            for (tz in firstZ..lastZ) for (tx in firstX..lastX) {
                if (cancelled()) return null
                val tileX = layout.blockX(tx) - originX
                val tileZ = layout.blockZ(tz) - originZ
                var left = REGION
                var top = REGION
                var right = -1
                var bottom = -1
                for (z in maxOf(0, tileZ) until minOf(REGION, tileZ + size)) {
                    for (x in maxOf(0, tileX) until minOf(REGION, tileX + size)) {
                        if (!wanted(x, z)) continue
                        left = minOf(left, x)
                        top = minOf(top, z)
                        right = maxOf(right, x)
                        bottom = maxOf(bottom, z)
                    }
                }
                if (right < left) continue
                val width = right - left + 1
                val columns = tile(tx, tz) { model ->
                    HiresSurface.render(model, textures, left - tileX, top - tileZ, width, bottom - top + 1, cancelled)
                } ?: continue
                for (z in top..bottom) for (x in left..right) {
                    val i = (z - top) * width + x - left
                    if (!wanted(x, z) || columns.colour[i] ushr 24 == 0) continue
                    val into = result ?: HiresSurface.Columns(REGION * REGION).also { result = it }
                    into.copyFrom(columns, i, z * REGION + x)
                }
            }
            return result
        }
    }
}

/**
 * Failures in a row: after [limit] of them, nothing is tried for [firstPause] nanoseconds, then
 * once; each failure of that one try doubles the pause, up to [longestPause]. A success starts
 * over. So a server that is really down is asked once in a while, not for every region, and one
 * that comes back is used again. One thread at a time.
 */
internal class FailurePause(
    private val limit: Int, private val firstPause: Long, private val longestPause: Long, private val clock: () -> Long,
) {
    private var inARow = 0
    private var pause = firstPause
    private var until = 0L
    private var paused = false

    fun mayTry(): Boolean = !paused || clock() - until >= 0

    fun succeeded() {
        inARow = 0
        pause = firstPause
        paused = false
    }

    /** [all]: nothing at all can be tried (the layer's settings did not read), so the pause starts at once. */
    fun failed(all: Boolean = false) {
        if (paused && clock() - until < 0) return
        if (++inARow < limit && !all && !paused) return
        if (paused) pause = minOf(pause * 2, longestPause)
        until = clock() + pause
        paused = true
    }
}
