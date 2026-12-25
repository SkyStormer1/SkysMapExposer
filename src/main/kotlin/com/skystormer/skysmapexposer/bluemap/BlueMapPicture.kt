package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.tiles.TilePixels

/**
 * BlueMap's finest tiles read as data rather than as a picture: for every block, its colour, the
 * height of the ground and the block light there. This is what a download writes into either map.
 *
 * BlueMap's tiles are 500 blocks square and Xaero's regions 512, so the two grids never line up; a
 * region is filled from the (up to four) tiles it overlaps, by [RegionPicture.fill].
 */
object BlueMapPicture {

    /** Blocks along one side of one of Xaero's regions. */
    const val REGION = 512

    /**
     * One finest-level tile, decoded. [colour] is 0xRRGGBB with the top byte set wherever BlueMap
     * has anything and 0 where it has nothing; [height] and [light] mean nothing where [colour] is 0.
     */
    class Tile(val tileX: Int, val tileZ: Int, val size: Int, val colour: IntArray, val height: ShortArray, val light: ByteArray) {
        val originX: Int get() = tileX * size
        val originZ: Int get() = tileZ * size

        /** The height at ([x], [z]) of this tile, [TilePixels.NONE] where BlueMap has nothing. */
        fun heightAt(x: Int, z: Int): Int = if (colour[z * size + x] == 0) TilePixels.NONE else height[z * size + x].toInt()
    }

    /**
     * Decodes BlueMap's PNG: `(size + 1)` wide and twice that high, colour on top and, below it,
     * the height in the low 16 bits (signed) and the block light in bits 16 to 23. The extra
     * column and row belong to the next tile and are dropped.
     */
    fun decode(tileX: Int, tileZ: Int, size: Int, bytes: ByteArray): Tile = decode(tileX, tileZ, size, TilePixels.read(bytes, size))

    /** [decode] from a tile already read ([TilePixels.read]). */
    fun decode(tileX: Int, tileZ: Int, size: Int, source: IntArray): Tile {
        val width = size + 1
        val colour = IntArray(size * size)
        val height = ShortArray(size * size)
        val light = ByteArray(size * size)
        for (z in 0 until size) {
            for (x in 0 until size) {
                val from = z * width + x
                val pixel = source[from]
                if (pixel ushr 24 == 0) continue
                val i = z * size + x
                colour[i] = PRESENT or (pixel and 0xFFFFFF)
                height[i] = TilePixels.height(source, width, from).toShort()
                light[i] = TilePixels.light(source, width, from).toByte()
            }
        }
        return Tile(tileX, tileZ, size, colour, height, light)
    }

    /**
     * What BlueMap has for one of Xaero's regions, block by block, `z * 512 + x` from the region's
     * north-west corner. [colour] follows [Tile.colour]'s rule: 0 means BlueMap has nothing there.
     */
    class RegionPicture(val regionX: Int, val regionZ: Int) {
        val colour = IntArray(REGION * REGION)
        val height = ShortArray(REGION * REGION)
        val light = ByteArray(REGION * REGION)

        /** Guessed biomes for the blocks nobody has mapped ([BiomeGuide]), or null to use a placeholder. */
        @Volatile
        var guess: BiomeGuide.Guess? = null

        /** BlueMap's flat ground over and around the region, where a download asked for it. */
        internal var around: com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook.Around? = null

        /** How many blocks BlueMap has anything for. */
        var count = 0
            private set

        /**
         * The ground just outside the region, to light its first row and column by: north of it
         * (`x + 1`, `x` from -1 to 511) and west of it (`z` from 0 to 511), [TilePixels.NONE] where
         * BlueMap has nothing or no tile was given ([fillRim]).
         */
        private val northRim = IntArray(REGION + 1) { TilePixels.NONE }
        private val westRim = IntArray(REGION) { TilePixels.NONE }

        val originX: Int get() = regionX * REGION
        val originZ: Int get() = regionZ * REGION

        fun has(x: Int, z: Int): Boolean = colour[z * REGION + x] != 0

        /**
         * Copies what [tile] has inside this region and inside the block rectangle
         * [clipMinX]..[clipMaxX], [clipMinZ]..[clipMaxZ] (inclusive, world blocks).
         */
        fun fill(tile: Tile, clipMinX: Int, clipMinZ: Int, clipMaxX: Int, clipMaxZ: Int) {
            val (minX, minZ, maxX, maxZ) = tileWithin(
                tile, maxOf(originX, clipMinX), maxOf(originZ, clipMinZ), minOf(originX + REGION - 1, clipMaxX), minOf(originZ + REGION - 1, clipMaxZ),
            ) ?: return
            for (z in minZ..maxZ) {
                val from = (z - tile.originZ) * tile.size - tile.originX
                val into = (z - originZ) * REGION - originX
                for (x in minX..maxX) {
                    val c = tile.colour[from + x]
                    if (c == 0) continue
                    if (colour[into + x] == 0) count++
                    colour[into + x] = c
                    height[into + x] = tile.height[from + x]
                    light[into + x] = tile.light[from + x]
                }
            }
        }

        /** Takes the ground just north and west of the region ([northRim], [westRim]) from [tile], where it has any. */
        fun fillRim(tile: Tile) {
            tileWithin(tile, originX - 1, originZ - 1, originX + REGION - 1, originZ - 1)?.let { (minX, z, maxX) ->
                for (x in minX..maxX) northRim[x - originX + 1] = tile.heightAt(x - tile.originX, z - tile.originZ)
            }
            tileWithin(tile, originX - 1, originZ, originX - 1, originZ + REGION - 1)?.let { (x, minZ, _, maxZ) ->
                for (z in minZ..maxZ) westRim[z - originZ] = tile.heightAt(x - tile.originX, z - tile.originZ)
            }
        }

        /**
         * The colour at ([x], [z]) lit as [TilePixels.decode] lights it, from its neighbours in this
         * region (so across tile edges too) and just outside it ([fillRim]), 0 where BlueMap has
         * nothing: what BlueMap's terrain shows.
         */
        fun shaded(x: Int, z: Int): Int {
            val c = colour[z * REGION + x]
            return if (c == 0) 0 else TilePixels.shadeAt(c, x, z, 1, ::heightAt)
        }

        /** Copies one 16×16 chunk of pixels, heights and light from [other], keeping [count] accurate. */
        fun copyChunkFrom(other: RegionPicture, chunkInRegionX: Int, chunkInRegionZ: Int) {
            val x0 = chunkInRegionX * 16
            val z0 = chunkInRegionZ * 16
            fun copyPixel(x: Int, z: Int, onlyIfAbsent: Boolean) {
                val i = z * REGION + x
                val c = other.colour[i]
                if (c == 0) return
                if (onlyIfAbsent && colour[i] != 0) return
                if (colour[i] == 0) count++
                colour[i] = c
                height[i] = other.height[i]
                light[i] = other.light[i]
            }
            if (z0 > 0) {
                for (x in maxOf(0, x0 - 1) until x0 + 16) copyPixel(x, z0 - 1, onlyIfAbsent = true)
            }
            if (x0 > 0) {
                for (z in z0 until z0 + 16) copyPixel(x0 - 1, z, onlyIfAbsent = true)
            }
            for (z in z0 until z0 + 16) {
                for (x in x0 until x0 + 16) copyPixel(x, z, onlyIfAbsent = false)
            }
        }

        private fun heightAt(x: Int, z: Int): Int = when {
            z < 0 -> northRim[x + 1]
            x < 0 -> westRim[z]
            colour[z * REGION + x] == 0 -> TilePixels.NONE
            else -> height[z * REGION + x].toInt()
        }

        /** How many of the 256 blocks of chunk ([chunkX], [chunkZ]) of this region BlueMap has, 0 to 256. */
        fun countInChunk(chunkX: Int, chunkZ: Int): Int {
            var n = 0
            for (z in chunkZ * 16 until chunkZ * 16 + 16) {
                for (x in chunkX * 16 until chunkX * 16 + 16) if (colour[z * REGION + x] != 0) n++
            }
            return n
        }
    }

    /**
     * What BlueMap has for region ([regionX], [regionZ]) from its tiles of [size] blocks ([tile], null
     * where it has none), only inside the blocks [minX]..[maxX], [minZ]..[maxZ] when given: what a
     * download writes, into either map.
     */
    fun region(
        regionX: Int, regionZ: Int, size: Int, minX: Int?, minZ: Int?, maxX: Int?, maxZ: Int?, tile: (Int, Int) -> Tile?,
    ): RegionPicture {
        val picture = RegionPicture(regionX, regionZ)
        val left = maxOf(picture.originX, minX ?: Int.MIN_VALUE)
        val top = maxOf(picture.originZ, minZ ?: Int.MIN_VALUE)
        val right = minOf(picture.originX + REGION - 1, maxX ?: Int.MAX_VALUE)
        val bottom = minOf(picture.originZ + REGION - 1, maxZ ?: Int.MAX_VALUE)
        for ((tx, tz) in tilesOver(left, top, right, bottom, size)) tile(tx, tz)?.let { picture.fill(it, left, top, right, bottom) }
        // The row north of the region and the column west of it, for lighting its edges: nearly
        // always in tiles already read, as tile and region edges rarely meet.
        val rim = tilesOver(picture.originX - 1, picture.originZ - 1, picture.originX + REGION - 1, picture.originZ - 1, size) +
            tilesOver(picture.originX - 1, picture.originZ, picture.originX - 1, picture.originZ + REGION - 1, size)
        for ((tx, tz) in rim.distinct()) tile(tx, tz)?.let(picture::fillRim)
        return picture
    }

    /**
     * Whether any of [gaps] (chunks of region ([regionX], [regionZ]), index `z * 32 + x`) is under
     * BlueMap tile ([tileX], [tileZ]) of [size] blocks: a download filling only the gaps needs that
     * tile, and no other.
     */
    fun anyGapUnder(gaps: java.util.BitSet, regionX: Int, regionZ: Int, tileX: Int, tileZ: Int, size: Int): Boolean {
        val (x0, z0, x1, z1) = tileWithin(tileX, tileZ, size, regionX * REGION, regionZ * REGION, regionX * REGION + REGION - 1, regionZ * REGION + REGION - 1)
            ?: return false
        for (cz in (z0 shr 4)..(z1 shr 4)) for (cx in (x0 shr 4)..(x1 shr 4)) {
            if (gaps[(cz - regionZ * 32) * 32 + (cx - regionX * 32)]) return true
        }
        return false
    }

    /**
     * The blocks of tile ([tileX], [tileZ]), of [size] blocks, inside [minX]..[maxX], [minZ]..[maxZ]:
     * `minX, minZ, maxX, maxZ`, or null if none.
     */
    private fun tileWithin(tileX: Int, tileZ: Int, size: Int, minX: Int, minZ: Int, maxX: Int, maxZ: Int): IntArray? {
        val x0 = maxOf(tileX * size, minX)
        val z0 = maxOf(tileZ * size, minZ)
        val x1 = minOf(tileX * size + size - 1, maxX)
        val z1 = minOf(tileZ * size + size - 1, maxZ)
        return if (x0 > x1 || z0 > z1) null else intArrayOf(x0, z0, x1, z1)
    }

    private fun tileWithin(tile: Tile, minX: Int, minZ: Int, maxX: Int, maxZ: Int): IntArray? =
        tileWithin(tile.tileX, tile.tileZ, tile.size, minX, minZ, maxX, maxZ)

    /** The finest tiles, of [size] blocks, a block rectangle overlaps. */
    fun tilesOver(minX: Int, minZ: Int, maxX: Int, maxZ: Int, size: Int): List<Pair<Int, Int>> =
        Squares(minX, minZ, maxX, maxZ, size).all()

    /** Xaero's regions a block rectangle overlaps. */
    fun regionsOver(minX: Int, minZ: Int, maxX: Int, maxZ: Int): List<Pair<Int, Int>> = tilesOver(minX, minZ, maxX, maxZ, REGION)

    /** The finest tiles, of [size] blocks, region ([regionX], [regionZ]) overlaps. */
    fun tilesInRegion(regionX: Int, regionZ: Int, size: Int): List<Pair<Int, Int>> =
        tilesOver(regionX * REGION, regionZ * REGION, regionX * REGION + REGION - 1, regionZ * REGION + REGION - 1, size)

    /** The regions finest tile ([tileX], [tileZ]), of [size] blocks, overlaps. */
    fun regionsInTile(tileX: Int, tileZ: Int, size: Int): List<Pair<Int, Int>> =
        regionsOver(tileX * size, tileZ * size, tileX * size + size - 1, tileZ * size + size - 1)

    /**
     * Which finest tiles have anything in them, read off one coarse tile: each of its pixels covers
     * [blocksPerPixel] blocks square, and every finest tile any present pixel touches is counted.
     * [coarse] is decoded at the coarse tile's own size, so its origin is in coarse pixels.
     */
    fun finestTilesIn(coarse: Tile, blocksPerPixel: Int, finestSize: Int, into: MutableSet<Pair<Int, Int>>) =
        finestTilesWhere(coarse.tileX, coarse.tileZ, coarse.size, blocksPerPixel, finestSize, into) { x, z -> coarse.colour[z * coarse.size + x] != 0 }

    /**
     * [finestTilesIn] coarse tile ([tileX], [tileZ]), [size] pixels a side, from where it has
     * anything: [present], `size + 1` wide as BlueMap sends it ([TilePixels.presence]).
     */
    fun finestTilesIn(tileX: Int, tileZ: Int, size: Int, present: java.util.BitSet, blocksPerPixel: Int, finestSize: Int, into: MutableSet<Pair<Int, Int>>) =
        finestTilesWhere(tileX, tileZ, size, blocksPerPixel, finestSize, into) { x, z -> present[z * (size + 1) + x] }

    private inline fun finestTilesWhere(
        tileX: Int, tileZ: Int, size: Int, blocksPerPixel: Int, finestSize: Int, into: MutableSet<Pair<Int, Int>>, has: (Int, Int) -> Boolean,
    ) {
        for (z in 0 until size) {
            for (x in 0 until size) {
                if (!has(x, z)) continue
                val blockX = (tileX * size + x) * blocksPerPixel
                val blockZ = (tileZ * size + z) * blocksPerPixel
                into.addAll(tilesOver(blockX, blockZ, blockX + blocksPerPixel - 1, blockZ + blocksPerPixel - 1, finestSize))
            }
        }
    }

    private const val PRESENT = 0xFF shl 24
}
