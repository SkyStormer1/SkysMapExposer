package com.skystormer.skysmapexposer.tiles

import com.skystormer.skysmapexposer.bluemap.BlueMap
import java.util.BitSet

/**
 * BlueMap's lowres pictures turned into what the maps draw: shaded colours, and the same shrunk
 * for each zoom factor. No Minecraft classes, so it runs anywhere.
 */
object TilePixels {

    const val OPAQUE = 0xFF shl 24

    /** Which map mod's surface relief lighting is baked into a decoded BlueMap picture. */
    enum class Shading(val id: Byte) {
        XAERO(0),
        JOURNEYMAP(1),
    }

    private val FACTORS = listOf(1, 2, 4, 5, 8, 10, 16, 20, 25, 32, 50, 100)

    /** Divisors of the tile size among the factors the maps zoom by, finest first. */
    fun factorsFor(tileSize: Int): List<Int> = FACTORS.filter { tileSize % it == 0 }

    /** A height where BlueMap has nothing, or that is not known. */
    const val NONE = Int.MIN_VALUE

    /**
     * Turns BlueMap's colour and height halves into one shaded picture, `tileSize + 1` square, 0
     * wherever BlueMap has nothing.
     *
     * BlueMap's colours are flat; its web viewer shades them in a shader from the height half. Here
     * each pixel is lit the way Xaero lights its own map ([xaeroLight]), so BlueMap's part of the
     * map has the same relief and brightness as the part you explored. The first row and column
     * are lit with the ground just outside the tile, [rim], where it is known. [source] is the tile
     * already [read].
     */
    fun decode(
        source: IntArray,
        tileSize: Int,
        blocksPerPixel: Int,
        rim: Rim = Rim.UNKNOWN,
        shading: Shading = Shading.XAERO,
    ): IntArray {
        val width = tileSize + 1

        fun heightAt(x: Int, z: Int): Int = when {
            x < 0 || z < 0 -> rim.at(x, z)
            source[z * width + x] ushr 24 == 0 -> NONE
            else -> height(source, width, z * width + x)
        }

        val pixels = IntArray(width * width)
        for (z in 0 until width) {
            for (x in 0 until width) {
                val colour = source[z * width + x]
                if (colour ushr 24 == 0) continue
                pixels[z * width + x] = shadeAt(colour, x, z, blocksPerPixel, shading, ::heightAt)
            }
        }
        return pixels
    }

    /**
     * [colour], at ([x], [z]), lit as [decode] lights it, with the ground's height around it from
     * [heightAt] ([NONE] where BlueMap has nothing). A neighbour where BlueMap has nothing, or off
     * what is known, counts as level with this pixel.
     */
    inline fun shadeAt(
        colour: Int,
        x: Int,
        z: Int,
        blocksPerPixel: Int,
        shading: Shading = Shading.XAERO,
        heightAt: (Int, Int) -> Int,
    ): Int {
        val here = heightAt(x, z)
        val north = heightAt(x, z - 1).let { if (it == NONE) here else it }
        val diagonal = if (shading == Shading.JOURNEYMAP) {
            heightAt(x - 1, z).let { if (it == NONE) here else it }
        } else {
            heightAt(x - 1, z - 1).let { if (it == NONE) here else it }
        }
        return shade(colour, here, north, diagonal, blocksPerPixel, shading)
    }

    /**
     * The ground just outside a tile, to light its first row and column by: [north] along the row
     * above it (`x` from 0 to `tileSize`), [west] down the column left of it (`z` likewise) and
     * [northWest] at the corner; [NONE] where BlueMap has nothing or that tile is not known.
     */
    class Rim(private val north: IntArray?, private val west: IntArray?, private val northWest: Int) {

        /** The height at ([x], [z]), just outside the tile: [x] or [z] is -1. */
        fun at(x: Int, z: Int): Int = when {
            x < 0 && z < 0 -> northWest
            z < 0 -> north?.get(x) ?: NONE
            else -> west?.get(z) ?: NONE
        }

        companion object {
            /** No neighbour known: the edges lit as level, as BlueMap's tiles were before neighbours were looked at. */
            val UNKNOWN = Rim(null, null, NONE)

            /** From the [Edges] of the tiles [north], [west] and [northWest] of one, each null if not known. */
            fun of(north: Edges?, west: Edges?, northWest: Edges?): Rim =
                Rim(north?.lastRowHeight, west?.lastColumnHeight, northWest?.let { it.lastRowHeight[it.lastRowHeight.size - 2] } ?: NONE)
        }
    }

    /**
     * What lighting a tile's edges takes, kept with the tile ([TileFile]) so that it can be lit again
     * when a neighbour arrives after it: its own first row and column as BlueMap sent them ([firstRow]
     * and [firstColumn], with their heights), and the heights along its last row and column for the
     * tiles south and east of it. Each `tileSize + 1` long; heights [NONE] where BlueMap has nothing.
     */
    class Edges(
        val blocksPerPixel: Int,
        val firstRow: IntArray, val firstRowHeight: IntArray,
        val firstColumn: IntArray, val firstColumnHeight: IntArray,
        val lastRowHeight: IntArray, val lastColumnHeight: IntArray,
    ) {
        /** Every array, in the order they are kept. */
        val all: List<IntArray> get() = listOf(firstRow, firstRowHeight, firstColumn, firstColumnHeight, lastRowHeight, lastColumnHeight)

        companion object {
            /** [Edges] of a tile already [read]. */
            fun of(source: IntArray, tileSize: Int, blocksPerPixel: Int): Edges {
                val width = tileSize + 1
                fun colour(i: Int) = if (source[i] ushr 24 == 0) 0 else source[i]
                fun heightAt(i: Int) = if (source[i] ushr 24 == 0) NONE else height(source, width, i)
                return Edges(
                    blocksPerPixel,
                    IntArray(width) { x -> colour(x) }, IntArray(width) { x -> heightAt(x) },
                    IntArray(width) { z -> colour(z * width) }, IntArray(width) { z -> heightAt(z * width) },
                    IntArray(width) { x -> heightAt((tileSize - 1) * width + x) }, IntArray(width) { z -> heightAt(z * width + tileSize - 1) },
                )
            }

            /** [Edges] from [all], as kept. */
            fun of(blocksPerPixel: Int, all: List<IntArray>): Edges = Edges(blocksPerPixel, all[0], all[1], all[2], all[3], all[4], all[5])
        }
    }

    /**
     * A tile's picture as [decode] made it (`tileSize + 1` square) from what its file keeps: [pixels]
     * at a block a pixel (`tileSize` square), [present] for BlueMap's overlap row and column (never
     * drawn), and its first row and column lit again from [edges] with [rim]. Everything else comes
     * out as it went in.
     */
    fun relit(
        pixels: IntArray,
        present: BitSet,
        tileSize: Int,
        edges: Edges,
        rim: Rim,
        shading: Shading = Shading.XAERO,
    ): IntArray {
        val width = tileSize + 1
        val colours = IntArray(width * width)
        for (z in 0 until width) {
            for (x in 0 until width) {
                colours[z * width + x] = when {
                    x < tileSize && z < tileSize -> pixels[z * tileSize + x]
                    present[z * width + x] -> OPAQUE
                    else -> 0
                }
            }
        }
        val heightAt = { x: Int, z: Int ->
            when {
                x < 0 || z < 0 -> rim.at(x, z)
                z == 0 -> edges.firstRowHeight[x]
                else -> edges.firstColumnHeight[z] // x is 0
            }
        }
        for (x in 0 until width) {
            val colour = edges.firstRow[x]
            colours[x] = if (colour == 0) 0 else shadeAt(colour, x, 0, edges.blocksPerPixel, shading, heightAt)
        }
        for (z in 1 until width) {
            val colour = edges.firstColumn[z]
            colours[z * width] = if (colour == 0) 0 else shadeAt(colour, 0, z, edges.blocksPerPixel, shading, heightAt)
        }
        return colours
    }

    /** [colour] lit as [decode] lights it, with the ground at [here], [north] of it and [diagonal] (north-west for Xaero, west for JourneyMap). */
    fun shade(
        colour: Int,
        here: Int,
        north: Int,
        diagonal: Int,
        blocksPerPixel: Int,
        shading: Shading = Shading.XAERO,
    ): Int {
        val scaledNorth = here - Math.floorDiv(here - north, blocksPerPixel)
        val scaledDiagonal = here - Math.floorDiv(here - diagonal, blocksPerPixel)
        val shade = when (shading) {
            Shading.XAERO -> xaeroLight(here, scaledNorth, scaledDiagonal)
            Shading.JOURNEYMAP -> journeyMapLight(here, scaledNorth, scaledDiagonal)
        }
        return OPAQUE or (channel(colour shr 16, shade) shl 16) or (channel(colour shr 8, shade) shl 8) or channel(colour, shade)
    }

    /**
     * How much JourneyMap brightens or darkens a block at [height], with the block north of it at
     * [north] and west at [west]: flat ground stays at 1.0× (unlike Xaero's ~1.17×), with gentle
     * north-west hillshading matching JourneyMap's day renderer.
     */
    fun journeyMapLight(height: Int, north: Int, west: Int): Float =
        (1f + ((height - north) + (height - west)).coerceIn(-6, 6) * 0.055f).coerceIn(0.68f, 1.28f)

    /**
     * How much Xaero's World Map brightens or darkens a block at [height] on the surface, with the
     * block north of it at [north] and north-west at [northWest]: a factor for its colour. Xaero's
     * own sums (1.47) at its usual settings, "terrain depth" on and "terrain slopes" 3D, in
     * daylight; read out of its `MapPixel.getPixelColours` and `MapBlock.fixHeightType`.
     *
     * Depth: ground below the sea is a little darker. Slopes: a light from the north-west, so flat
     * ground comes out about 1.17×, ground rising towards it up to 1.37× and ground falling away
     * from it 0.7×.
     */
    fun xaeroLight(height: Int, north: Int, northWest: Int): Float {
        val depth = (height / 63f).coerceIn(0.9f, 1f)
        val vertical = (height - north).coerceIn(-128, 127)
        val diagonal = (height - northWest).coerceIn(-128, 127)
        val facing = when {
            vertical < 0 -> 0f
            vertical == 1 && diagonal == 1 -> 1f
            else -> {
                val across = (vertical - diagonal).toFloat()
                (1f + vertical) / kotlin.math.sqrt(across * across + 1f + vertical.toFloat() * vertical) / SQRT2
            }
        }
        val direct = when {
            facing == 1f -> MAX_DIRECT
            facing > 0f -> kotlin.math.ceil(facing * 10f) / 10f * MAX_DIRECT * 0.88388f
            else -> 0f
        }
        return depth * (AMBIENT_COLOURED + AMBIENT_WHITE + direct)
    }

    private const val AMBIENT_COLOURED = 0.2f
    private const val AMBIENT_WHITE = 0.5f
    private const val MAX_DIRECT = 0.6666667f
    private val SQRT2 = kotlin.math.sqrt(2f)

    /**
     * A lowres tile's pixels as BlueMap writes them, `tileSize + 1` wide, the colour half over the
     * height half; the picture decoded once, for [decode] and `BlueMapPicture.decode` to share.
     */
    fun read(bytes: ByteArray, tileSize: Int): IntArray {
        val image = BlueMap.readTile(bytes, tileSize)
        return image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
    }

    /** The ground's height under pixel [i] (`z * width + x`) of a tile already [read], [width] wide: the low 16 bits of the height half, signed. */
    fun height(source: IntArray, width: Int, i: Int): Int = source[width * width + i].toShort().toInt()

    /** The block light under pixel [i] of a tile already [read], as [height] finds it: bits 16 to 19 of the height half. */
    fun light(source: IntArray, width: Int, i: Int): Int = (source[width * width + i] shr 16) and 0x0F

    /** The height of the ground at each pixel BlueMap has anything at, from the height half. */
    fun heights(bytes: ByteArray, tileSize: Int): IntArray {
        val source = read(bytes, tileSize)
        val width = tileSize + 1
        val heights = IntArray(width * width)
        var count = 0
        for (i in 0 until width * width) {
            if (source[i] ushr 24 != 0) heights[count++] = height(source, width, i)
        }
        return heights.copyOf(count)
    }

    /** Which pixels of [colours] have anything. */
    fun presence(colours: IntArray): BitSet {
        val present = BitSet(colours.size)
        for (i in colours.indices) if (colours[i] != 0) present.set(i)
        return present
    }

    /**
     * Which pixels of BlueMap's picture [bytes] have anything, `tileSize + 1` wide: the same as
     * [presence] of it [decode]d, without the shading.
     */
    fun presence(bytes: ByteArray, tileSize: Int): BitSet {
        val source = read(bytes, tileSize)
        val width = tileSize + 1
        val present = BitSet(width * width)
        for (i in 0 until width * width) if (source[i] ushr 24 != 0) present.set(i)
        return present
    }

    /**
     * Averages each [factor]×[factor] square of the tile (leaving out BlueMap's overlap column and
     * row) into one pixel, ignoring pixels BlueMap has nothing at.
     */
    fun shrink(colours: IntArray, imageSize: Int, tileSize: Int, factor: Int): IntArray {
        val side = tileSize / factor
        val out = IntArray(side * side)
        for (outZ in 0 until side) {
            for (outX in 0 until side) {
                var red = 0
                var green = 0
                var blue = 0
                var count = 0
                for (z in outZ * factor until (outZ + 1) * factor) {
                    for (x in outX * factor until (outX + 1) * factor) {
                        val colour = colours[z * imageSize + x]
                        if (colour == 0) continue
                        red += (colour shr 16) and 0xFF
                        green += (colour shr 8) and 0xFF
                        blue += colour and 0xFF
                        count++
                    }
                }
                if (count > 0) {
                    out[outZ * side + outX] = OPAQUE or ((red / count) shl 16) or ((green / count) shl 8) or (blue / count)
                }
            }
        }
        return out
    }

    private fun channel(value: Int, shade: Float): Int = ((value and 0xFF) * shade).toInt().coerceIn(0, 255)
}
