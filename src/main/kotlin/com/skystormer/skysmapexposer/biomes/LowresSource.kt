package com.skystormer.skysmapexposer.biomes

import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.BlockPalette
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.packXZ
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService

/**
 * BlueMap's finest lowres tiles, looked up by block, with each block's colour already in Oklab and
 * already sorted into water or not. [BiomeFeatures] reads the ground around a block from here, and
 * a download fills its regions from the same tiles ([tile]).
 *
 * Tiles come from [load] (BlueMap, or files on disk when training) and the last few are kept, as
 * neighbouring regions share tiles and a block's surroundings reach into the next tile. Safe to use
 * from one thread at a time; [loadAhead] calls [load] from several of its pool's threads at once, so
 * [load] must be safe for that when it is used.
 */
class LowresSource(
    private val size: Int,
    private val hasSea: Boolean,
    private val load: (Int, Int) -> BlueMapPicture.Tile?,
) : BiomeFeatures.Ground {

    /**
     * One tile and, for each of its blocks, Oklab and whether it is water: worked out only when first
     * asked for ([sample], biome guessing), so a download without a biome guide never pays for it.
     */
    class Lowres(val tile: BlueMapPicture.Tile, private val hasSea: Boolean) {
        private class Lab(size: Int) {
            val l = FloatArray(size)
            val a = FloatArray(size)
            val b = FloatArray(size)
            val water = BooleanArray(size)
        }

        private val lab: Lab by lazy(LazyThreadSafetyMode.NONE) {
            val out = Lab(tile.colour.size)
            for (i in tile.colour.indices) {
                val colour = tile.colour[i]
                if (colour == 0) continue
                val lab = BlockPalette.toLab(colour and 0xFFFFFF)
                out.l[i] = lab.l
                out.a[i] = lab.a
                out.b[i] = lab.b
                out.water[i] = BlockPalette.isWater(lab.l, lab.a, lab.b, tile.height[i].toInt(), hasSea)
            }
            out
        }

        val l: FloatArray get() = lab.l
        val a: FloatArray get() = lab.a
        val b: FloatArray get() = lab.b
        val water: BooleanArray get() = lab.water
    }

    /** Twice the tiles one region and the ground around it reach, so the next region finds its shared ones kept. */
    private val cache = lruMap<Long, Lowres?>(maxOf(KEEP, 2 * across(size) * across(size)))

    private var lastKey = Long.MIN_VALUE
    private var last: Lowres? = null

    /** Tile ([tileX], [tileZ]), or null if BlueMap has nothing there. */
    fun tile(tileX: Int, tileZ: Int): Lowres? {
        val key = packXZ(tileX, tileZ)
        if (key == lastKey) return last
        val found = if (cache.containsKey(key)) cache[key] else load(tileX, tileZ)?.let { Lowres(it, hasSea) }.also { cache[key] = it }
        lastKey = key
        last = found
        return found
    }

    /**
     * Loads the tiles over the blocks from ([minX], [minZ]) to ([maxX], [maxZ]) not kept yet, all at
     * once on [pool], rather than one after another as [sample] reaches them: over the internet each
     * is a wait, and a region reads up to 9. Those already kept are marked as just used, so loading
     * the rest never lets them go. The first that fails ends it, with that failure, as [tile] would
     * have: the others are not waited for, and nothing is asked twice.
     */
    fun loadAhead(minX: Int, minZ: Int, maxX: Int, maxZ: Int, pool: ExecutorService) {
        val missing = BlueMapPicture.tilesOver(minX, minZ, maxX, maxZ, size).filter { (tx, tz) ->
            val key = packXZ(tx, tz)
            // Read rather than only looked for: reading marks it as just used.
            if (cache.containsKey(key)) false.also { cache[key] } else true
        }
        if (missing.size < 2) return
        val loading = missing.map { (tx, tz) -> packXZ(tx, tz) to pool.submit(Callable { load(tx, tz) }) }
        try {
            for ((key, future) in loading) {
                val tile = try {
                    future.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
                cache[key] = tile?.let { Lowres(it, hasSea) }
            }
        } finally {
            // Stopped part way (the worker interrupted): the rest are not waited for.
            for ((_, future) in loading) future.cancel(true)
        }
    }

    /** Removes tile ([tileX], [tileZ]) from both the single-entry fast slot and the LRU cache. */
    fun invalidate(tileX: Int, tileZ: Int) {
        val key = packXZ(tileX, tileZ)
        if (key == lastKey) {
            lastKey = Long.MIN_VALUE
            last = null
        }
        cache.remove(key)
    }

    /** Clears all cached tiles. */
    fun clear() {
        lastKey = Long.MIN_VALUE
        last = null
        cache.clear()
    }

    override fun sample(x: Int, z: Int, out: FloatArray): Boolean {
        val lowres = tile(Math.floorDiv(x, size), Math.floorDiv(z, size)) ?: return false
        val i = Math.floorMod(z, size) * size + Math.floorMod(x, size)
        if (lowres.tile.colour[i] == 0) return false
        out[0] = lowres.l[i]
        out[1] = lowres.a[i]
        out[2] = lowres.b[i]
        out[3] = lowres.tile.height[i].toFloat()
        out[4] = if (lowres.water[i]) 1f else 0f
        return true
    }

    private companion object {
        /** At least this many tiles kept: a region and the ground around it reach at most 3 by 3 of BlueMap's usual tiles; a few more for the next region. */
        const val KEEP = 12

        /** The most tiles of [size] blocks across that one region and the ground [BiomeGuide.guess] reads around it reach. */
        fun across(size: Int) = (BlueMapPicture.REGION + 2 * BiomeGuide.REACH + size - 1) / size + 1
    }
}
