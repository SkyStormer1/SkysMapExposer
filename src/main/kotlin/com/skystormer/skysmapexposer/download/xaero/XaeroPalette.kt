package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.BlockPalette
import com.skystormer.skysmapexposer.download.ColorCalibration
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.material.Fluids
import xaero.lib.platform.ClientOnlyServices
import xaero.map.region.MapBlock
import xaero.map.region.MapRegion

/**
 * The download guesser ([BlockGuesser]) with blocks coloured as Xaero colours them: its own texture
 * colours, times the biome's tint. And whether a pixel of your own map already shows what BlueMap
 * does ([stillMatches]), so a download leaves it alone.
 *
 * Built and used on the client thread only; it reads the level's registries and Xaero's block
 * colours.
 */
class XaeroPalette(level: ClientLevel, dimensionId: String) : BlockGuesser(level.registryAccess(), dimensionId, { state ->
    try {
        if (vanillaColours()) {
            state.getMapColor(level, ORIGIN).col
        } else {
            val colour = ClientOnlyServices.PLATFORM.blockUtils.textureColorUtils
                .getBlockTextureColor(state, true, level, level.registryAccess().lookupOrThrow(Registries.BLOCK), ORIGIN)
            if (colour and 0xFFFFFF == 0) state.getMapColor(level, ORIGIN).col else colour and 0xFFFFFF
        }
    } catch (e: Throwable) {
        state.getMapColor(level, ORIGIN).col
    }
}) {

    var calibrated = false
        private set

    /**
     * Samples up to 256 already-explored flat non-water blocks in [region] against BlueMap's
     * [picture] to learn an Oklab colour alignment for this server/resource pack. Runs until
     * [ColorCalibration.MIN_SAMPLES] usable pairs are found.
     */
    fun calibrateFrom(region: MapRegion, picture: BlueMapPicture.RegionPicture) {
        if (calibrated) return
        val samples = ArrayList<ColorCalibration.Sample>(MAX_SAMPLES)
        for (pz in 1 until BlueMapPicture.REGION step 3) {
            for (px in 1 until BlueMapPicture.REGION step 3) {
                val i = pz * BlueMapPicture.REGION + px
                val bm = picture.colour[i]
                if (bm == 0) continue
                val h = picture.height[i].toInt()
                if (picture.colour[i - 1] == 0 || picture.colour[i - BlueMapPicture.REGION] == 0) continue
                if (picture.height[i - 1].toInt() != h || picture.height[i - BlueMapPicture.REGION].toInt() != h) continue
                if (isWater(bm, h)) continue
                val tileChunk = region.getChunk(px shr 6, pz shr 6)?.takeIf { it.loadState == LOADED } ?: continue
                val tile = tileChunk.getTile((px shr 4) and 3, (pz shr 4) and 3)?.takeIf { it.isLoaded } ?: continue
                val old = tile.getBlock(px and 15, pz and 15) ?: continue
                val state = old.state ?: continue
                val biome = old.biome ?: continue
                if (state.isAir || !old.overlays.isNullOrEmpty() || state.fluidState.`is`(Fluids.WATER)) continue
                samples.add(ColorCalibration.Sample(bm and 0xFFFFFF, drawnColorOf(state, biome)))
                if (samples.size >= MAX_SAMPLES) break
            }
            if (samples.size >= MAX_SAMPLES) break
        }
        if (samples.size >= ColorCalibration.MIN_SAMPLES) {
            calibration = ColorCalibration.fit(samples)
            calibrated = true
        }
    }

    /**
     * Whether the pixel [old] from your own map already shows what BlueMap does, in which case it
     * is better left alone: it is a real block, where the one written would only be a lookalike.
     * Water matches water of any depth (yours knows the real bed and depth, BlueMap does not), and
     * water never matches land or the other way round. Land is compared by the colour Xaero would
     * draw.
     */
    fun stillMatches(old: MapBlock, water: Boolean, colour: Int, biome: ResourceKey<Biome>): Boolean {
        val state = old.state ?: return false
        val overlays = old.overlays
        val oldIsWater = state.fluidState.`is`(Fluids.WATER) ||
            (!overlays.isNullOrEmpty() && overlays[0].state?.fluidState?.`is`(Fluids.WATER) == true)
        if (water || oldIsWater) return water && oldIsWater
        if (state.isAir && old.numberOfOverlays == 0) return false
        if (!overlays.isNullOrEmpty()) return false
        val drawn = BlockPalette.toLab(drawnColour(state, biome))
        val target = calibration.applyLab(BlockPalette.toLab(colour and 0xFFFFFF))
        return BlockPalette.distance(drawn, target) < KEEP
    }

    companion object {
        private val ORIGIN: BlockPos = BlockPos(0, 64, 0)
        private const val LOADED = 2
        private const val MAX_SAMPLES = 256

        private fun vanillaColours(): Boolean = runCatching {
            val settings = Class.forName("xaero.map.WorldMap").getField("settings").get(null) ?: return false
            settings.javaClass.getField("colours").getInt(settings) == 1
        }.getOrDefault(false)

        /**
         * How close, in squared Oklab distance, your own pixel's colour has to be to BlueMap's to be
         * kept. About the difference between two neighbouring shades of the same grass.
         */
        private const val KEEP = 0.0025f
    }
}
