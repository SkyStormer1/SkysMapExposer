package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.MapExposerClient
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BiomeTags
import net.minecraft.world.level.Level
import net.minecraft.world.level.biome.Biome

/**
 * Guesses a biome from the tints BlueMap drew: grass first, then leaves, then water, each matched
 * to the nearest biome's colour. Only the biomes of the dimension being filled are candidates, and
 * water alone picks among the oceans and swamps (most biomes share one water colour).
 *
 * Built on the client thread from the level's own biomes, so it matches what the game will draw.
 */
class BiomePicker private constructor(
    private val candidates: List<Candidate>,
    private val waterOnly: List<Candidate>,
    /** For chunks with no tints at all: the biome where you stand. */
    val fallback: Holder<Biome>,
) {
    private class Candidate(val biome: Holder<Biome>, val grass: Int, val foliage: Int, val water: Int) {
        fun tint(kind: Int) = when (kind) { 0 -> grass; 1 -> foliage; else -> water }
    }

    /** Tints seen in one 4×4 column of a chunk. */
    class Tints {
        private val sums = LongArray(9)
        private val counts = IntArray(3)
        fun grass(rgb: Int) = add(0, rgb)
        fun foliage(rgb: Int) = add(1, rgb)
        fun water(rgb: Int) = add(2, rgb)
        private fun add(kind: Int, rgb: Int) {
            sums[kind * 3] += (rgb shr 16 and 0xFF).toLong()
            sums[kind * 3 + 1] += (rgb shr 8 and 0xFF).toLong()
            sums[kind * 3 + 2] += (rgb and 0xFF).toLong()
            counts[kind]++
        }
        fun count(kind: Int) = counts[kind]
        fun average(kind: Int): Int {
            val c = counts[kind]
            return ((sums[kind * 3] / c).toInt() shl 16) or ((sums[kind * 3 + 1] / c).toInt() shl 8) or (sums[kind * 3 + 2] / c).toInt()
        }
    }

    fun pick(tints: Tints): Holder<Biome>? {
        for (kind in 0..2) {
            if (tints.count(kind) == 0) continue
            return pickHolder(kind, tints.average(kind))
        }
        return null
    }

    /** Nearest biome key for a single tint ([kind]: 0 = grass, 1 = foliage, 2 = water). */
    fun pickKey(kind: Int, rgb: Int): ResourceKey<Biome>? = pickHolder(kind, rgb)?.unwrapKey()?.orElse(null)

    /**
     * The biome for a tint the 3D model really has, where [guess] is only a guess: the guess, unless
     * its colour is plainly not this one and another biome's nearly is.
     */
    fun check(kind: Int, rgb: Int, guess: ResourceKey<Biome>?): ResourceKey<Biome>? {
        val best = pickHolder(kind, rgb) ?: return guess
        val guessed = guess?.let { key -> candidates.firstOrNull { it.biome.unwrapKey().orElse(null) == key } }
            ?: return guess ?: best.unwrapKey().orElse(null)
        val off = distance(rgb, guessed.tint(kind))
        val bestOff = candidates.first { it.biome == best }.let { distance(rgb, it.tint(kind)) }
        return if (off > WRONG_TINT && bestOff * 4 < off) best.unwrapKey().orElse(guess) else guess
    }

    private fun pickHolder(kind: Int, colour: Int): Holder<Biome>? {
        val list = if (kind == 2) waterOnly.ifEmpty { candidates } else candidates
        return list.minByOrNull { distance(colour, it.tint(kind)) }?.biome
    }

    private fun distance(a: Int, b: Int): Int {
        val r = (a shr 16 and 0xFF) - (b shr 16 and 0xFF)
        val g = (a shr 8 and 0xFF) - (b shr 8 and 0xFF)
        val bl = (a and 0xFF) - (b and 0xFF)
        return r * r + g * g + bl * bl
    }

    companion object {
        /** Squared: about 20 off in each channel. A swamp's two greens differ by less. */
        private const val WRONG_TINT = 1200

        fun build(level: ClientLevel, standing: Holder<Biome>): BiomePicker =
            build(level.registryAccess(), MapExposerClient.dimensionOf(level), standing)

        fun build(registries: RegistryAccess, dimensionId: String, fallback: Holder<Biome>? = null): BiomePicker {
            val registry = registries.lookupOrThrow(Registries.BIOME)
            val tag = when (dimensionId) {
                Level.NETHER.identifier().toString() -> BiomeTags.IS_NETHER
                Level.END.identifier().toString() -> BiomeTags.IS_END
                else -> BiomeTags.IS_OVERWORLD
            }
            val all = registry.listElements().toList()
            val inDimension = all.filter { it.`is`(tag) }.ifEmpty { all }
            val candidates = inDimension.map { holder ->
                val biome = holder.value()
                Candidate(holder, biome.getGrassColor(0.0, 0.0) and 0xFFFFFF, biome.foliageColor and 0xFFFFFF, biome.waterColor and 0xFFFFFF)
            }
            val watery = candidates.filter { c ->
                c.biome.`is`(BiomeTags.IS_OCEAN) || c.biome.unwrapKey().map { it.identifier().path.contains("swamp") }.orElse(false)
            }
            return BiomePicker(candidates, watery, fallback ?: candidates.first().biome)
        }
    }
}
