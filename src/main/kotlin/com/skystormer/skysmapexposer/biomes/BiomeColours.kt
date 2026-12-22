package com.skystormer.skysmapexposer.biomes

import com.skystormer.skysmapexposer.MapMods
import net.minecraft.client.Minecraft
import net.minecraft.core.Holder
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BiomeTags
//? if >=26.3
import net.minecraft.util.ARGB
import net.minecraft.world.attribute.EnvironmentAttributes
import net.minecraft.world.level.biome.Biome

/**
 * The colours a map tells a biome by, each 0xRRGGBB, and the one colour that stands for the whole
 * biome ([of]): what JourneyMap's own biome map paints its open ground, or its water for an ocean
 * or a river, or its fog in the nether. JourneyMap says its own, which you may have changed there
 * ([com.skystormer.skysmapexposer.MapAdapter.biomeColours]); without it, they are the game's
 * ([ofGame]), which JourneyMap's start out as.
 */
class BiomeColours(val grass: Int, val water: Int, val fog: Int) {

    /** What the biome is, as far as its colour goes. */
    enum class Ground { WATER, NETHER, LAND }

    fun standingFor(ground: Ground): Int = 0xFFFFFF and when (ground) {
        Ground.WATER -> water
        Ground.NETHER -> fog
        Ground.LAND -> grass
    }

    companion object {
        /** The game's own colours for [biome]. */
        fun ofGame(biome: Biome): BiomeColours {
            // Read as JourneyMap reads it: the biome's own fog, else the game's default.
            val fog = biome.attributes.get(EnvironmentAttributes.FOG_COLOR)?.applyModifier(EnvironmentAttributes.FOG_COLOR.defaultValue())
                ?: EnvironmentAttributes.FOG_COLOR.defaultValue()
            //? if >=26.3 {
            val fogColour = ARGB.colorFromVector3f(fog)
            //?} else {
            /*val fogColour = fog
            *///?}
            return BiomeColours(biome.getGrassColor(0.0, 0.0), biome.waterColor, fogColour)
        }

        /** The colour standing for [key], 0xRRGGBB; null for a biome this game does not know, or outside a world. Client thread. */
        @Suppress("UNNECESSARY_SAFE_CALL") // No game at all in the tests.
        fun of(key: ResourceKey<Biome>): Int? {
            val holder = Minecraft.getInstance()?.level?.registryAccess()?.lookupOrThrow(Registries.BIOME)?.get(key)?.orElse(null) ?: return null
            return (MapMods.adapter?.biomeColours(key) ?: ofGame(holder.value())).standingFor(groundOf(holder))
        }

        private fun groundOf(biome: Holder<Biome>): Ground = when {
            biome.`is`(BiomeTags.IS_OCEAN) || biome.`is`(BiomeTags.IS_RIVER) -> Ground.WATER
            biome.`is`(BiomeTags.IS_NETHER) -> Ground.NETHER
            else -> Ground.LAND
        }
    }
}
