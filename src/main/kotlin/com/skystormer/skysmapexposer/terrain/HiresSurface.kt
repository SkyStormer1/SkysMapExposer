package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.tiles.TilePixels.OPAQUE
import com.skystormer.skysmapexposer.multiplyColour
import com.skystormer.skysmapexposer.overColour
import com.skystormer.skysmapexposer.shadeColour
import java.io.IOException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Projects the visible faces of a BlueMap model onto a flat map at one pixel per block. */
internal object HiresSurface {

    /** A rectangle of terrain. [colour] includes coverage, and 0 is an unrendered pixel. */
    class Columns(size: Int) {
        val colour = IntArray(size)
        val groundColour = IntArray(size)
        /** The water's own colour with its biome's tint, 0 on land. */
        val waterColour = IntArray(size)
        val height = ShortArray(size)
        /** 0 for land and -1 for water whose bed BlueMap could not see. */
        val depth = ShortArray(size)
        val light = ByteArray(size)
        /** The texture number of the ground, or -1. */
        val material = IntArray(size) { -1 }
        /** Biome tint from the 3D face (0xRRGGBB) and kind (0 none, 1 grass, 2 foliage, 3 water). */
        val tint = IntArray(size)
        val tintKind = ByteArray(size)
        /** The texture number of a sea plant standing under the water, or -1, and the height of its top block. */
        val plant = IntArray(size) { -1 }
        val plantHeight = ShortArray(size)

        /** How far under the top of the sea plant in column [i] the sea floor is: more than one for a tall one. */
        fun bedBelowPlant(i: Int): Int = (depth[i] - (height[i] - plantHeight[i])).coerceAtLeast(1)

        fun copyFrom(from: Columns, source: Int, target: Int) {
            colour[target] = from.colour[source]
            groundColour[target] = from.groundColour[source]
            waterColour[target] = from.waterColour[source]
            height[target] = from.height[source]
            depth[target] = from.depth[source]
            light[target] = from.light[source]
            material[target] = from.material[source]
            tint[target] = from.tint[source]
            tintKind[target] = from.tintKind[source]
            plant[target] = from.plant[source]
            plantHeight[target] = from.plantHeight[source]
        }
    }

    /**
     * A tile's samples. Kept per thread and used again for each tile ([samples]), rather than made
     * anew: a download goes through thousands of tiles, and each would otherwise leave its arrays
     * for the garbage collector. Only the first [reset] samples are cleared and used.
     */
    private class Samples(val capacity: Int) {
        val y = FloatArray(capacity)
        val material = IntArray(capacity)
        val raw = IntArray(capacity)
        val lit = IntArray(capacity)
        val light = ByteArray(capacity)
        val tint = IntArray(capacity)
        val tintKind = ByteArray(capacity)

        fun reset(size: Int): Samples {
            y.fill(Float.NEGATIVE_INFINITY, 0, size)
            material.fill(-1, 0, size)
            raw.fill(0, 0, size)
            lit.fill(0, 0, size)
            light.fill(0, 0, size)
            tint.fill(0, 0, size)
            tintKind.fill(0, 0, size)
            return this
        }
    }

    private val kept = ThreadLocal<Array<Samples>>()

    /** Two cleared sets of [size] samples, solid and overlay, this thread's own. */
    private fun samples(size: Int): Array<Samples> {
        val have = kept.get()?.takeIf { it[0].capacity >= size }
            ?: Array(2) { Samples(size) }.also { kept.set(it) }
        have[0].reset(size)
        have[1].reset(size)
        return have
    }

    /** Four samples per block keep narrow roofs, slabs and other partial faces visible in the flat map. */
    fun render(
        tile: HiresTile, textures: List<FloorColumns.Texture>, x: Int, z: Int, width: Int, height: Int,
        cancelled: () -> Boolean,
    ): Columns {
        val samplesWide = width * 2
        val (solid, overlay) = samples(width * height * 4)
        var left = MAX_SAMPLES
        val plants = IntArray(width * height) { -1 }
        val plantTops = FloatArray(width * height)
        for (t in 0 until tile.triangles) {
            if (t % 1024 == 0 && cancelled()) break
            val up = tile.normal(t, 1)
            val textureId = tile.texture(t)
            val texture = textures.getOrNull(textureId) ?: continue
            if (texture.seaPlant) {
                // Upright leaves, which no view from above shows: only noted, by the middle of the face.
                val px = floor((tile.x(t, 0) + tile.x(t, 1) + tile.x(t, 2)) / 3 - x)
                val pz = floor((tile.z(t, 0) + tile.z(t, 1) + tile.z(t, 2)) / 3 - z)
                val top = maxOf(tile.y(t, 0), tile.y(t, 1), tile.y(t, 2))
                if (px >= 0 && px < width && pz >= 0 && pz < height && top.isFinite()) {
                    val i = pz.toInt() * width + px.toInt()
                    if (plants[i] < 0 || top > plantTops[i]) {
                        plants[i] = textureId
                        plantTops[i] = top
                    }
                }
                continue
            }
            if (up <= 0f) continue
            val raw = multiplyColour(texture.colour, tile.color(t))
            val alpha = raw ushr 24
            if (alpha == 0) continue
            val x0 = tile.x(t, 0) - x
            val z0 = tile.z(t, 0) - z
            val x1 = tile.x(t, 1) - x
            val z1 = tile.z(t, 1) - z
            val x2 = tile.x(t, 2) - x
            val z2 = tile.z(t, 2) - z
            val det = (x1 - x0) * (z2 - z0) - (z1 - z0) * (x2 - x0)
            if (!det.isFinite() || abs(det) < EPSILON) continue
            val minX = floor(minOf(x0, x1, x2)).toInt().coerceIn(0, width) * 2
            val maxX = ceil(maxOf(x0, x1, x2)).toInt().coerceIn(0, width) * 2
            val minZ = floor(minOf(z0, z1, z2)).toInt().coerceIn(0, height) * 2
            val maxZ = ceil(maxOf(z0, z1, z2)).toInt().coerceIn(0, height) * 2
            val visits = (maxX - minX) * (maxZ - minZ)
            if (visits == 0) continue
            left -= visits
            if (left < 0) throw IOException("too much projected geometry in tile")
            val h0 = tile.y(t, 0)
            val h1 = tile.y(t, 1)
            val h2 = tile.y(t, 2)
            if (!(h0.isFinite() && h1.isFinite() && h2.isFinite())) continue
            val ao0 = tile.occlusion(t, 0)
            val ao1 = tile.occlusion(t, 1)
            val ao2 = tile.occlusion(t, 2)
            val blockLight = tile.blocklight(t)
            val daylight = maxOf(tile.sunlight(t), blockLight) / 15f
            val brightness = (0.62f + 0.38f * daylight) * (0.82f + 0.18f * up)
            val rawTint = tile.color(t)
            val shortName = TextureBlocks.short(texture.path)
            val kind: Byte = when {
                texture.plainWater -> 3
                shortName in GRASS_TINTS -> 1
                shortName in FOLIAGE_TINTS -> 2
                else -> 0
            }
            val layer = if (texture.plainWater || alpha < 255) overlay else solid
            for (sz in minZ until maxZ) for (sx in minX until maxX) {
                val dx = sx * 0.5f + 0.25f - x0
                val dz = sz * 0.5f + 0.25f - z0
                val b = (dx * (z2 - z0) - dz * (x2 - x0)) / det
                val c = ((x1 - x0) * dz - (z1 - z0) * dx) / det
                if (b < -EPSILON || c < -EPSILON || b + c > 1 + EPSILON) continue
                val y = h0 + (h1 - h0) * b + (h2 - h0) * c
                val i = sz * samplesWide + sx
                if (y <= layer.y[i]) continue
                layer.y[i] = y
                layer.material[i] = textureId
                layer.raw[i] = raw
                layer.light[i] = blockLight.toByte()
                layer.tint[i] = rawTint
                layer.tintKind[i] = kind
                val ao = ao0 + (ao1 - ao0) * b + (ao2 - ao0) * c
                layer.lit[i] = shadeColour(raw, brightness * (0.60f + 0.40f * ao))
            }
        }

        val out = Columns(width * height)
        for (pz in 0 until height) {
            if (cancelled()) break
            for (px in 0 until width) {
                val i = pz * width + px
                resolve(out, i, (pz * samplesWide + px) * 2, samplesWide, solid, overlay, textures)
                if (plants[i] < 0 || out.depth[i] <= 0) continue
                val top = columnY(plantTops[i])
                if (top < out.height[i] && top > out.height[i] - out.depth[i]) {
                    out.plant[i] = plants[i]
                    out.plantHeight[i] = top.toShort()
                }
            }
        }
        return out
    }

    private fun resolve(out: Columns, i: Int, first: Int, stride: Int, solid: Samples, overlay: Samples, textures: List<FloorColumns.Texture>) {
        var coverage = 0
        var red = 0
        var green = 0
        var blue = 0
        var land = -1
        var water = -1
        var waterSamples = 0
        for (sample in 0 until 4) {
            val s = first + (sample and 1) + (sample shr 1) * stride
            val hasGround = solid.material[s] >= 0
            val top = if (overlay.y[s] > solid.y[s] + EPSILON) overlay else solid
            val id = top.material[s]
            if (id < 0) continue
            val wet = textures[id].plainWater
            var colour = top.lit[s]
            if (wet) {
                waterSamples++
                if (water < 0 || !hasBed(solid, overlay, water) && hasBed(solid, overlay, s)) water = s
                val depth = if (hasGround) (overlay.y[s] - solid.y[s]).coerceAtLeast(0f) else WATER_DARK_DEPTH
                val bed = shadeColour(if (hasGround) solid.lit[s] else colour, 1f / (1f + 0.18f * depth))
                val opacity = maxOf(colour ushr 24, (90 + depth * 4).toInt()).coerceAtMost(242)
                colour = overColour(bed or OPAQUE, colour, opacity)
            } else {
                if (land < 0 || top.y[s] > maxOf(solid.y[land], overlay.y[land])) land = s
                if (top === overlay && hasGround) colour = overColour(solid.lit[s], colour, colour ushr 24)
            }
            val alpha = colour ushr 24
            coverage += alpha
            red += ((colour ushr 16) and 255) * alpha
            green += ((colour ushr 8) and 255) * alpha
            blue += (colour and 255) * alpha
        }
        if (coverage == 0) return
        val wet = water >= 0 && (waterSamples >= 2 || land < 0)
        val s = if (wet) water else land
        val top = if (overlay.y[s] > solid.y[s] + EPSILON) overlay else solid
        val ground = if (wet) solid else top
        val topY = columnY(top.y[s])
        val depth = if (!wet) 0 else if (hasBed(solid, overlay, s)) (topY - columnY(solid.y[s])).coerceIn(1, Short.MAX_VALUE.toInt()) else -1
        val alpha = ((coverage + 2) / 4).coerceAtLeast(1)
        out.colour[i] = (alpha shl 24) or (red / coverage shl 16) or (green / coverage shl 8) or (blue / coverage)
        out.groundColour[i] = ground.raw[s]
        if (wet) out.waterColour[i] = top.raw[s]
        out.height[i] = topY.toShort()
        out.depth[i] = depth.toShort()
        out.light[i] = top.light[s]
        out.material[i] = ground.material[s]
        val tintSample = if (wet) top else ground
        out.tint[i] = tintSample.tint[s]
        out.tintKind[i] = tintSample.tintKind[s]
    }

    private fun hasBed(solid: Samples, water: Samples, i: Int): Boolean =
        solid.material[i] >= 0 && columnY(water.y[i]) > columnY(solid.y[i])

    private fun columnY(faceY: Float): Int = ceil(faceY.coerceIn(-2047f, 2048f) - EPSILON).toInt() - 1

    private const val EPSILON = 0.0001f
    private const val WATER_DARK_DEPTH = 10f
    private const val MAX_SAMPLES = 16_000_000
    private val GRASS_TINTS = setOf("grass_block_top", "short_grass", "tall_grass_top", "tall_grass_bottom", "fern", "large_fern_top")
    private val FOLIAGE_TINTS = setOf("oak_leaves", "jungle_leaves", "acacia_leaves", "dark_oak_leaves", "mangrove_leaves", "vine")
}
