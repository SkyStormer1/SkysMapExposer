package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture.REGION
import com.skystormer.skysmapexposer.tiles.TilePixels
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The Natural look of a Detailed download into JourneyMap, which keeps finished pictures. It starts
 * from the flat tiles' shading, so it is never less than Standard, and adds the shadows trees, cliffs
 * and roofs throw, darker hollows, the sea floor's own shape seen through water as deep as it is, and
 * at night the warm light of lamps ([Glow]). Plain arithmetic on arrays; any thread.
 */
internal object JourneyMapNaturalLook {

    /** Blocks of ground around a region that its own shadows and hollows depend on. */
    const val MARGIN = 20
    private const val WIDE = REGION + 2 * MARGIN

    /** Heights of a region and the [MARGIN] blocks around it, [TilePixels.NONE] where BlueMap has nothing. */
    class Around(regionX: Int, regionZ: Int) {
        val minX = regionX * REGION - MARGIN
        val minZ = regionZ * REGION - MARGIN
        val maxX = minX + WIDE - 1
        val maxZ = minZ + WIDE - 1
        internal val heights = IntArray(WIDE * WIDE) { TilePixels.NONE }
        private val colours = IntArray(WIDE * WIDE)

        /** BlueMap's flat colour at block ([x], [z]) of the world, inside the margin; 0 where it has nothing. */
        fun colourAt(x: Int, z: Int): Int = colours[(z - minZ) * WIDE + x - minX]
        fun heightAt(x: Int, z: Int): Int = heights[(z - minZ) * WIDE + x - minX]

        fun fill(tile: BlueMapPicture.Tile) {
            for (z in maxOf(minZ, tile.originZ)..minOf(maxZ, tile.originZ + tile.size - 1)) {
                for (x in maxOf(minX, tile.originX)..minOf(maxX, tile.originX + tile.size - 1)) {
                    heights[(z - minZ) * WIDE + x - minX] = tile.heightAt(x - tile.originX, z - tile.originZ)
                    colours[(z - minZ) * WIDE + x - minX] = tile.colour[(z - tile.originZ) * tile.size + x - tile.originX]
                }
            }
        }
    }

    /** The day picture of [flat], with the 3D tiles' [columns]; 0 where BlueMap has nothing. */
    fun day(flat: BlueMapPicture.RegionPicture, columns: HiresSurface.Columns, around: Around): IntArray {
        // Ground nobody has mapped neither throws a shadow nor makes a hollow: it counts as no height at all.
        val known = FloatArray(WIDE * WIDE) { if (around.heights[it] == TilePixels.NONE) 0f else 1f }
        val top = FloatArray(WIDE * WIDE) { if (known[it] == 0f) 0f else around.heights[it].toFloat() }
        val near = Smooth.known(top, known, WIDE, 1.5f)
        val far = Smooth.known(top, known, WIDE, 4f)
        val ridge = Smooth.known(top, known, WIDE, 2f)
        val sea = SeaBed(columns)
        val out = IntArray(REGION * REGION)
        for (z in 0 until REGION) for (x in 0 until REGION) {
            val i = z * REGION + x
            val base = flat.shaded(x, z)
            if (base == 0) continue
            val w = (z + MARGIN) * WIDE + x + MARGIN
            val shadow = if (known[w] == 0f) 0f else shadowAt(top, known, w)
            if (columns.depth[i].toInt() != 0 && columns.waterColour[i] != 0) {
                out[i] = sea.colour(i, x, z, 1 - 0.6f * SHADOW * shadow)
                continue
            }
            if (known[w] == 0f) {
                out[i] = base
                continue
            }
            val hollow = ((near[w] - top[w]) / 6).coerceIn(0f, 1f) * 0.6f + ((far[w] - top[w]) / 12).coerceIn(0f, 1f) * 0.4f
            val light = (1 - SHADOW * shadow) * (1 - HOLLOW * hollow) * (1 + RIDGE * ((top[w] - ridge[w]) / 8).coerceIn(0f, 1f))
            val sky = SHADOW * shadow
            out[i] = rgb(red(base) * light, green(base) * light + 2 * sky, blue(base) * light + 9 * sky)
        }
        return out
    }

    /** How deep in shadow the ground at [at] is, 0 to 1: the sun stands in the north-west, as the flat shading has it. */
    private fun shadowAt(top: FloatArray, known: FloatArray, at: Int): Float {
        var most = 0f
        for (step in 1..MARGIN) {
            val from = at - step * (WIDE + 1)
            if (known[from] == 0f) continue
            val above = (top[from] - top[at] - step * SUN_DROP) / SOFTNESS
            if (above > 0) most = maxOf(most, minOf(above, 1f) * FADE[step])
        }
        return most
    }

    /** The sea floor of a region, lit by its own slopes. */
    private class SeaBed(private val columns: HiresSurface.Columns) {
        private val known = FloatArray(REGION * REGION)
        private val bed = FloatArray(REGION * REGION) { i ->
            val depth = columns.depth[i].toInt()
            if (depth < 0 || columns.colour[i] == 0) 0f else (columns.height[i] - depth).toFloat().also { known[i] = 1f }
        }
        private val any = columns.depth.any { it.toInt() != 0 }
        private val fine = if (any) Smooth.known(bed, known, REGION, 0.5f) else bed
        private val wide = if (any) Smooth.known(bed, known, REGION, 2.5f) else bed

        /** The bed's slope along one axis at [i]; level where a neighbour is not known. */
        private fun slope(i: Int, at: Int, step: Int): Float {
            val before = if (at > 0) i - step else i
            val after = if (at < REGION - 1) i + step else i
            if (known[before] == 0f || known[after] == 0f || before == after) return 0f
            return (fine[after] - fine[before]) / (if (at == 0 || at == REGION - 1) 1 else 2)
        }

        fun colour(i: Int, x: Int, z: Int, sun: Float): Int {
            val water = columns.waterColour[i]
            val tint = columns.tint[i]
            val seen = known[i] != 0f
            val lit = if (!seen) 1.08f else {
                val rise = ((slope(i, x, 1) + slope(i, z, REGION)) * DIAGONAL).coerceIn(-2.5f, 2.5f)
                (1.08f + rise * 0.10f).coerceIn(0.55f, 1.6f) * (1 - 0.45f * ((wide[i] - bed[i]) / 6).coerceIn(0f, 1f))
            }
            val through = if (seen) exp(-columns.depth[i] / CLEAR) else 0f
            val ground = columns.groundColour[i]
            val body = (0.55f + 0.45f * lit.coerceIn(0.6f, 1.4f)) * (1 - through)
            val brightest = maxOf(red(tint), green(tint), blue(tint)).coerceAtLeast(1)
            fun channel(bed: Int, tinted: Int, wet: Int, deep: Float) =
                (bed * lit * (0.35f + 0.65f * tinted / brightest) * through + wet * deep * body) * sun
            return rgb(
                channel(red(ground), red(tint), red(water), 0.72f),
                channel(green(ground), green(tint), green(water), 0.80f),
                channel(blue(ground), blue(tint), blue(water), 0.88f),
            )
        }
    }

    /**
     * Lamplight over a region at night. [light] is the block light (0 to 15) of the region and the
     * [REACH] blocks around it, [SIZE] a side.
     */
    class Glow(light: ByteArray) {
        private val level: FloatArray
        private val lamp: FloatArray
        private val halo: FloatArray

        init {
            val all = FloatArray(SIZE * SIZE) { light[it] / 15f }
            val soft = Smooth.plain(all, SIZE, 1f)
            level = FloatArray(all.size) { (all[it] * 0.45f + soft[it] * 0.55f).pow(1.35f) }
            val source = FloatArray(all.size) { ((all[it] - 0.86f) / 0.14f).coerceIn(0f, 1f) }
            val close = Smooth.plain(source, SIZE, 3f)
            val wide = Smooth.plain(source, SIZE, 7f)
            // A whole lake of lava is all source: held back, so its own colour is not lost in white.
            lamp = FloatArray(all.size) { source[it] * (1 - (close[it] * 3).coerceAtMost(1f)) }
            halo = FloatArray(all.size) { (close[it] * 0.55f + wide[it] * 0.72f).coerceAtMost(0.12f) }
        }

        /** The night colour at ([x], [z]) of the region, whose day picture shows [day]. */
        fun night(day: Int, x: Int, z: Int): Int {
            val i = (z + REACH) * SIZE + x + REACH
            val l = level[i]
            // Moonlight, bluer than day, then the lamps: orange far off and paler close up.
            val near = l * 0.55f
            fun lit(warm: Float, hot: Float) = (warm * (1 - near) + hot * near) * l * 1.25f
            return rgb(
                red(day) * (0.62f * MOON + lit(1f, 1f)) + lamp[i] * 95 + halo[i] * 255,
                green(day) * (0.80f * MOON + lit(0.70f, 0.86f)) + lamp[i] * 70 + halo[i] * 140,
                blue(day) * (1.25f * MOON + lit(0.36f, 0.62f)) + lamp[i] * 25 + halo[i] * 47,
            )
        }

        companion object {
            /** How far outside the region lamps still show in it. */
            const val REACH = 21
            const val SIZE = REGION + 2 * REACH
            private const val MOON = 0.27f
        }
    }

    /** Soft (Gaussian) averages of square arrays, [size] a side; the edge stands in for what is past it. */
    internal object Smooth {
        fun plain(from: FloatArray, size: Int, spread: Float): FloatArray {
            val reach = ceil(3 * spread).toInt()
            val weights = FloatArray(2 * reach + 1) { exp(-(it - reach) * (it - reach) / (2 * spread * spread)) }
            val sum = weights.sum()
            for (i in weights.indices) weights[i] /= sum
            val across = FloatArray(from.size)
            for (z in 0 until size) for (x in 0 until size) {
                var total = 0f
                for (k in -reach..reach) total += from[z * size + (x + k).coerceIn(0, size - 1)] * weights[k + reach]
                across[z * size + x] = total
            }
            val out = FloatArray(from.size)
            for (k in -reach..reach) for (z in 0 until size) {
                val row = (z + k).coerceIn(0, size - 1) * size
                val weight = weights[k + reach]
                for (x in 0 until size) out[z * size + x] += across[row + x] * weight
            }
            return out
        }

        /** [plain] over only what is [known] (1, else 0): 0 where nothing near is. */
        fun known(from: FloatArray, known: FloatArray, size: Int, spread: Float): FloatArray {
            val out = plain(FloatArray(from.size) { from[it] * known[it] }, size, spread)
            if (known.all { it == 1f }) return out
            val share = plain(known, size, spread)
            for (i in out.indices) out[i] = if (share[i] > 0.0001f) out[i] / share[i] else 0f
            return out
        }
    }

    private fun red(colour: Int) = (colour ushr 16) and 255
    private fun green(colour: Int) = (colour ushr 8) and 255
    private fun blue(colour: Int) = colour and 255
    private fun rgb(red: Float, green: Float, blue: Float): Int =
        -0x1000000 or (channel(red) shl 16) or (channel(green) shl 8) or channel(blue)

    private fun channel(value: Float): Int = (value + 0.5f).toInt().coerceIn(0, 255)

    private const val DIAGONAL = 0.70710677f
    /** How far the sun's ray drops over one diagonal step. */
    private const val SUN_DROP = 1.4142135f * 0.9f
    private const val SOFTNESS = 2f
    private const val SHADOW = 0.38f
    private const val HOLLOW = 0.35f
    private const val RIDGE = 0.10f
    /** Water this deep hides about two thirds of its bed. */
    private const val CLEAR = 9f
    private val FADE = FloatArray(MARGIN + 1) { sqrt(1 - it / (MARGIN + 1f)) }
}
