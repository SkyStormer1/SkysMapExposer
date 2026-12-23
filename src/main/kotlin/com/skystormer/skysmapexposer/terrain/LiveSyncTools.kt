package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.lruMap
import net.minecraft.world.level.chunk.LevelChunkSection

/** What live sync reads and builds BlueMap's tiles with, made as it starts. Those left null are not needed, or cannot be had. */
internal class LiveSyncTools(job: LiveSyncJob) {

    val layout = job.blueMap.layout(job.map)
    val tileSize = layout.tileSize
    val hiresLayout = if (job.textureBlocks != null) runCatching { job.blueMap.hiresLayout(job.map) }.getOrNull() else null

    init {
        job.no3dTiles = hiresLayout == null
        job.flatTileSize = tileSize
        job.hiresLayout = hiresLayout
    }


    val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
    val worldMapGuesses = lruMap<Long, BiomeGuide.Guess?>(8)
    val surfaceBuilder = if (job.voxyEnabled && job.factory != null && job.vanillaColors != null && job.standingBiome != null) {
        val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
        SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
    } else null

    val hiresTextures = hiresLayout?.let { ChunkRebuilder.Textures(job.blueMap.textures(job.map)) }
    val rebuilder = if (hiresLayout != null && job.textureBlocks != null && job.factory != null && job.standingBiome != null) {
        val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
        ChunkRebuilder(job.textureBlocks, biomes, job.factory, job.minY, job.height, filterDeepCaves = true)
    } else null

    val emptySection = if (job.voxyEnabled && job.factory != null) {
        LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
    } else null
    val minSectionY = Math.floorDiv(job.minY, 16)
}
