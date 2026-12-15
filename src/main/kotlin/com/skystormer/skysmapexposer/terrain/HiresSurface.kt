package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.TilePixels.OPAQUE
import com.skystormer.skysmapexposer.multiplyColour
import java.io.IOException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Projects the visible faces of a BlueMap model onto a flat map at one pixel per block. */
internal object HiresSurface {
    class Texture(val path: String, val colour: Int) {
        val water = path == TextureBlocks.WATER || path == TextureBlocks.WATER_FLOW
    }

    /** A rectangle of terrain. [colour] includes coverage, and 0 is an unrendered pixel. */
    class Columns(size: Int) {
        val colour = IntArray(size)
        val groundColour = IntArray(size)
        val height = ShortArray(size)
        /** 0 for land and -1 for water whose bed BlueMap could not see. */
        val depth = ShortArray(size)
        val light = ByteArray(size)
        /** The texture number of the ground, or -1. */
        val material = IntArray(size) { -1 }
        /** Biome tint from the 3D face (0xRRGGBB) and kind (0 none, 1 grass, 2 foliage, 3 water). */
        val tint = IntArray(size)
        val tintKind = ByteArray(size)

        fun copyFrom(from: Columns, source: Int, target: Int) {
            colour[target] = from.colour[source]
            groundColour[target] = from.groundColour[source]
            height[target] = from.height[source]
            depth[target] = from.depth[source]
            light[target] = from.light[source]
            material[target] = from.material[source]
            tint[target] = from.tint[source]
            tintKind[target] = from.tintKind[source]
        }
    }

    private class Samples(size: Int) {
        val y = FloatArray(size) { Float.NEGATIVE_INFINITY }
        val material = IntArray(size) { -1 }
        val raw = IntArray(size)
        val lit = IntArray(size)
        val light = ByteArray(size)
        val tint = IntArray(size)
        val tintKind = ByteArray(size)
    }

    /** Four samples per block keep narrow roofs, slabs and other partial faces visible in the flat map. */
    fun render(
        tile: HiresTile, textures: List<Texture>, x: Int, z: Int, width: Int, height: Int,
        cancelled: () -> Boolean,
    ): Columns {
        val samplesWide = width * 2
        val solid = Samples(width * height * 4)
        val overlay = Samples(width * height * 4)
        var left = MAX_SAMPLES
        for (t in 0 until tile.triangles) {
            if (t % 1024 == 0 && cancelled()) break
            val up = tile.normal(t, 1)
            if (up <= 0f) continue
            val textureId = tile.texture(t)
            val texture = textures.getOrNull(textureId) ?: continue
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
            val brightness = (0.78f + 0.22f * daylight) * (0.88f + 0.12f * up)
            val rawTint = tile.color(t)
            val shortName = TextureBlocks.short(texture.path)
            val kind: Byte = when {
                texture.water -> 3
                shortName in GRASS_TINTS -> 1
                shortName in FOLIAGE_TINTS -> 2
                else -> 0
            }
            val layer = if (texture.water || alpha < 255) overlay else solid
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
                layer.lit[i] = shade(raw, brightness * (0.78f + 0.22f * ao))
            }
        }

        val out = Columns(width * height)
        for (pz in 0 until height) {
            if (cancelled()) break
            for (px in 0 until width) {
                resolve(out, pz * width + px, (pz * samplesWide + px) * 2, samplesWide, solid, overlay, textures)
            }
        }
        return out
    }

    private fun resolve(out: Columns, i: Int, first: Int, stride: Int, solid: Samples, overlay: Samples, textures: List<Texture>) {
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
            val wet = textures[id].water
            var colour = top.lit[s]
            if (wet) {
                waterSamples++
                if (water < 0 || !hasBed(solid, overlay, water) && hasBed(solid, overlay, s)) water = s
                val depth = if (hasGround) (overlay.y[s] - solid.y[s]).coerceAtLeast(0f) else WATER_DARK_DEPTH
                val bed = shade(if (hasGround) solid.lit[s] else colour, 1f / (1f + 0.18f * depth))
                val opacity = maxOf(colour ushr 24, (90 + depth * 4).toInt()).coerceAtMost(242)
                colour = over(bed or OPAQUE, colour, opacity)
            } else {
                if (land < 0 || top.y[s] > maxOf(solid.y[land], overlay.y[land])) land = s
                if (top === overlay && hasGround) colour = over(solid.lit[s], colour, colour ushr 24)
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

    /** [top] over opaque [base] at an alpha of [alpha], from 0 to 255. */
    fun over(base: Int, top: Int, alpha: Int): Int {
        fun mix(shift: Int) = (((base ushr shift) and 255) * (255 - alpha) + ((top ushr shift) and 255) * alpha + 127) / 255
        return OPAQUE or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }

    fun shade(colour: Int, factor: Float): Int {
        fun channel(shift: Int) = (((colour ushr shift) and 255) * factor).toInt().coerceIn(0, 255)
        return (colour and OPAQUE) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private const val EPSILON = 0.0001f
    private const val WATER_DARK_DEPTH = 10f
    private const val MAX_SAMPLES = 16_000_000
    private val GRASS_TINTS = setOf("grass_block_top", "short_grass", "tall_grass_top", "tall_grass_bottom", "fern", "large_fern_top")
    private val FOLIAGE_TINTS = setOf("oak_leaves", "jungle_leaves", "acacia_leaves", "dark_oak_leaves", "mangrove_leaves", "vine")
}
