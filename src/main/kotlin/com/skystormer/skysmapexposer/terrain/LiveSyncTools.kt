package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.terrain.LiveSyncJobs.LiveSyncJob
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.lruMap
import net.minecraft.world.level.ChunkPos

/** What live sync reads and builds BlueMap's tiles with, made as it starts. Those left null are not needed, or cannot be had. */
internal class LiveSyncTools(job: LiveSyncJob) {

    val layout = job.blueMap.layout(job.map)
    val tileSize = layout.tileSize
    private val hiresLayout = if (job.textureBlocks != null) runCatching { job.blueMap.hiresLayout(job.map) }.getOrNull() else null

    init {
        job.no3dTiles = hiresLayout == null
        job.flatTileSize = tileSize
        job.hiresLayout = hiresLayout
    }

    val guide = ChunkMakers.guideFor(job.dimension)
    val worldMapGuesses = lruMap<Long, BiomeGuide.Guess?>(8)
    val surfaceBuilder = if (job.voxyEnabled && job.vanillaColors != null) job.makers?.surfaceBuilder(job.vanillaColors, guide, tileSize) else null

    /** What 3D ground is made with. */
    class Detailed(val layout: BlueMap.HiresLayout, private val textures: ChunkRebuilder.Textures, private val rebuilder: ChunkRebuilder) {
        fun build(chunks: List<ChunkPos>, tiles: List<ChunkRebuilder.Tile>): List<BuiltChunk> = rebuilder.build(chunks, tiles, textures)
    }

    val detailed = if (hiresLayout != null && job.textureBlocks != null && job.makers != null) {
        Detailed(hiresLayout, ChunkRebuilder.Textures(job.blueMap.textures(job.map)), job.makers.rebuilder(job.textureBlocks))
    } else null

    /** The same, if Voxy is to get 3D ground: Bobby and Distant Horizons may want it alone. */
    val detailedForVoxy = detailed.takeIf { job.voxy3d }

    val emptySection = if (job.voxyEnabled) job.makers?.emptySection else null
}
