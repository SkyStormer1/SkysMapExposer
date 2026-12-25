package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.download.journeymap.JourneyMapRegionJob.CHUNKS
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook

/**
 * BlueMap's pictures as columns of blocks, for JourneyMap's chunk cache and for painting ([JourneyMapPainter]).
 * On Xaero's map `XaeroWriter.BlueMapPixels` does this a block at a time, as it is written.
 */
internal object JourneyMapColumns {

    /**
     * BlueMap's [picture] of a region as columns for JourneyMap's chunk cache: each block BlueMap has
     * as the block [guesser] takes its colour for, at its height, over water as deep as it looks,
     * with the guessed biome, as a download writes Xaero's map; only of [chunks] (`z * 32 + x`) if given.
     */
    fun downloadColumns(
        picture: BlueMapPicture.RegionPicture, detail: DetailedBlueMap.Region?, guesser: BlockGuesser, chunks: java.util.BitSet? = null,
    ): SharedTerrain.Region {
        val region = SharedTerrain.Region(picture.regionX, picture.regionZ)
        val pixel = BlockGuesser.Pixel()
        val votes = arrayOfNulls<BiomeVotes>(CHUNKS * CHUNKS)
        for (pz in 0 until BlueMapPicture.REGION) for (px in 0 until BlueMapPicture.REGION) {
            if (picture.colour[pz * BlueMapPicture.REGION + px] == 0) continue
            val index = (pz shr 4) * 32 + (px shr 4)
            if (chunks != null && !chunks.get(index)) continue
            // The guessed biome: JourneyMap's day pictures keep none of their own.
            guesser.decide(picture, detail, px, pz, null, pixel)
            // JourneyMap looks through a carpet, a lantern or glass to what is under it: the block BlueMap's flat colour looks like.
            support(pixel, picture.colour[pz * BlueMapPicture.REGION + px], guesser)
            val chunk = region.chunks[index] ?: SharedTerrain.SharedChunk().also { region.chunks[index] = it }
            val c = (px and 15) * 16 + (pz and 15)
            put(chunk, c, pixel)
            if (detail != null) (votes[index] ?: BiomeVotes().also { votes[index] = it }).add(c, pixel)
        }
        for (index in votes.indices) votes[index]?.settle(region.chunks[index]!!)
        return region
    }

    /**
     * A chunk's biome guesses against the tints of its 3D model: a block with no tint of its own
     * (planks, stone) keeps the guess, so where the tinted ones around it proved that guess wrong it
     * takes theirs. JourneyMap mixes neighbouring biomes' colours, and would show the wrong one.
     */
    internal class BiomeVotes {
        /** A guess, or none, over land or water: an ocean must not settle the land beside it. */
        private data class Guess(val biome: net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>?, val water: Boolean)

        private val guesses = arrayOfNulls<Guess>(256)
        private val found = HashMap<Guess, HashMap<net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>, Int>>()

        fun add(column: Int, pixel: BlockGuesser.Pixel) {
            val guess = Guess(pixel.guess, pixel.water)
            if (pixel.tinted) found.getOrPut(guess) { HashMap() }.merge(pixel.biome, 1, Int::plus) else guesses[column] = guess
        }

        fun settle(chunk: SharedTerrain.SharedChunk) {
            for (c in guesses.indices) {
                val guess = guesses[c] ?: continue
                found[guess]?.maxByOrNull { it.value }?.let { chunk.biome[c] = it.key }
            }
        }
    }

    /** Gives a block that can be seen through ([pixel]) one under it, of BlueMap's [colour] there. */
    private fun support(pixel: BlockGuesser.Pixel, colour: Int, guesser: BlockGuesser) {
        if (pixel.bed == null && !pixel.state.isSolidRender) pixel.bed =
            // Under water that colour is the water's.
            if (pixel.water) net.minecraft.world.level.block.Blocks.GRAVEL.defaultBlockState()
            else guesser.pick(colour, pixel.biome)
    }

    /**
     * Chunk ([chunkX], [chunkZ]) by BlueMap's flat ground [around] a region alone, for the slopes at the
     * edge of [region]; its biomes are [guess]'s inside the region, else the nearest ones there, which
     * JourneyMap blends across the edge. Null where there is none.
     */
    internal fun flatChunk(
        around: JourneyMapNaturalLook.Around, chunkX: Int, chunkZ: Int, guesser: BlockGuesser, region: SharedTerrain.Region,
        guess: com.skystormer.skysmapexposer.biomes.BiomeGuide.Guess? = null,
    ): SharedTerrain.SharedChunk? {
        val inside = Math.floorDiv(chunkX, CHUNKS) == region.regionX && Math.floorDiv(chunkZ, CHUNKS) == region.regionZ
        val chunk = SharedTerrain.SharedChunk()
        val pixel = BlockGuesser.Pixel()
        var any = false
        for (x in 0 until 16) for (z in 0 until 16) {
            val colour = around.colourAt(chunkX * 16 + x, chunkZ * 16 + z)
            if (colour == 0) continue
            any = true
            val height = around.heightAt(chunkX * 16 + x, chunkZ * 16 + z)
            val biome = if (inside) guess?.at(x + (chunkX and 31) * 16, z + (chunkZ and 31) * 16)?.let(guesser::biomeKey) else null
            guesser.decide(colour, height, biome, pixel)
            pixel.height = height
            pixel.light = 0
            pixel.bed = null
            pixel.bedBelow = 1
            support(pixel, colour, guesser)
            put(chunk, x * 16 + z, pixel)
            if (biome == null) nearestBiome(region, chunkX * 16 + x, chunkZ * 16 + z)?.let { chunk.biome[x * 16 + z] = it }
        }
        return chunk.takeIf { any }
    }

    /** The biome of [region]'s column nearest to block ([x], [z]) of the world, or null where it has none there. */
    internal fun nearestBiome(region: SharedTerrain.Region, x: Int, z: Int): net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>? {
        val px = (x - region.regionX * JourneyMapFiles.REGION).coerceIn(0, JourneyMapFiles.REGION - 1)
        val pz = (z - region.regionZ * JourneyMapFiles.REGION).coerceIn(0, JourneyMapFiles.REGION - 1)
        region.chunks[(pz shr 4) * CHUNKS + (px shr 4)]?.let { return it.biome[(px and 15) * 16 + (pz and 15)] }
        // Outside a partial area: the edge of a chunk next to it.
        for ((dx, dz) in listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1, -1 to -1, 1 to -1, -1 to 1, 1 to 1)) {
            val cx = (px shr 4) + dx
            val cz = (pz shr 4) + dz
            if (cx !in 0 until CHUNKS || cz !in 0 until CHUNKS) continue
            val chunk = region.chunks[cz * CHUNKS + cx] ?: continue
            return chunk.biome[px.coerceIn(cx * 16, cx * 16 + 15).and(15) * 16 + pz.coerceIn(cz * 16, cz * 16 + 15).and(15)]
        }
        return null
    }

    /** Column [c] of [chunk] as [pixel] has it. */
    private fun put(chunk: SharedTerrain.SharedChunk, c: Int, pixel: BlockGuesser.Pixel) {
        chunk.state[c] = pixel.state
        chunk.bed[c] = pixel.bed
        chunk.bedBelow[c] = pixel.bedBelow.toShort()
        chunk.biome[c] = pixel.biome
        chunk.light[c] = pixel.light
        chunk.top[c] = pixel.height.toShort()
        chunk.height[c] = pixel.ground.toShort()
        if (pixel.water) {
            chunk.overlays[c] = listOf(SharedTerrain.SharedOverlay(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(), pixel.light, false, pixel.waterOpacity))
        } else {
            chunk.glowing[c] = pixel.glowing
        }
    }
}
