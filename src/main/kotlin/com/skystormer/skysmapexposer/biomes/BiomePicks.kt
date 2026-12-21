package com.skystormer.skysmapexposer.biomes

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.Registries
import net.minecraft.locale.Language
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome

/**
 * The biomes picked to tint on the map, for either map: each with its own see-through colour, in the
 * order they were picked; and the biomes the maps have that the game does not know, to pick from.
 * Client thread only.
 */
object BiomePicks {

    private val picked = LinkedHashMap<ResourceKey<Biome>, Int>()

    /** Bumped whenever the picks change, so whatever was worked out from them is worked out again. */
    var version = 0
        private set

    val any: Boolean get() = picked.isNotEmpty()

    /** The picks and their colours, in the order they were picked. */
    val all: Map<ResourceKey<Biome>, Int> get() = picked

    /**
     * "Highlighted: …" and the biomes picked, by name; null while none are. As many names as [fits]
     * allows, in the order picked, then "and N more" for the rest (at least one name is always given).
     * The whole list is tried first (so a list that fits is always shown whole, and the chat's list is
     * built once); else counted up from one name and stopped at the first that does not fit, so a
     * frame with many picks builds only a few lines, not one for every count.
     */
    fun highlightedLine(fits: (String) -> Boolean = { true }): String? {
        if (!any) return null
        val names = picked.keys.toList()
        val start = Ui.text("skysmapexposer.map.highlighted")
        fun line(shown: Int): String {
            val more = names.size - shown
            return start + names.take(shown).joinToString(", ", transform = ::nameOf) + if (more > 0) Ui.text("skysmapexposer.map.and_more", more) else ""
        }
        val whole = line(names.size)
        if (names.size == 1 || fits(whole)) return whole
        var best = line(1)
        for (shown in 2 until names.size) {
            val longer = line(shown)
            if (!fits(longer)) break
            best = longer
        }
        return best
    }

    fun isPicked(biome: ResourceKey<Biome>): Boolean = biome in picked

    /** The tint of [biome], or null if it is not picked. */
    fun colourOf(biome: ResourceKey<Biome>): Int? = picked[biome]

    fun toggle(biome: ResourceKey<Biome>) {
        if (picked.remove(biome) == null) picked[biome] = nextColour()
        version++
    }

    fun clear() {
        if (picked.isEmpty()) return
        picked.clear()
        version++
    }

    /**
     * Biomes a map has recorded that this version of the game does not know, by dimension: from a
     * map made with a newer version, or a server running one. The game has no list of them, so each
     * map hands over the biomes it comes across ([noticed]) and the map bar offers these alongside
     * the rest.
     */
    private val unknown = HashMap<String, MutableSet<ResourceKey<Biome>>>()

    /** Bumped whenever another of [unknownIn] turns up, so the map bar's list is worked out again. */
    var unknownVersion = 0
        private set

    fun unknownIn(dimension: String?): Set<ResourceKey<Biome>> = dimension?.let { unknown[it] }.orEmpty()

    /** [biomes] a map has in [dimension]: those the game does not know are kept for the map bar. */
    fun noticed(dimension: String, biomes: Collection<ResourceKey<Biome>>) {
        val registry = Minecraft.getInstance().level?.registryAccess()?.lookupOrThrow(Registries.BIOME) ?: return
        val known = unknown.getOrPut(dimension) { HashSet() }
        val added = biomes.filter { it !in known && registry.get(it).isEmpty }
        if (added.isEmpty()) return
        known.addAll(added)
        unknownVersion++
        Log.info("Biomes on the map this game version does not know: {}", added.joinToString { it.identifier().toString() })
    }

    /** Leaving the server: the biomes noticed there may not be on the next one's. */
    fun forgetUnknown() {
        if (unknown.isEmpty()) return
        unknown.clear()
        unknownVersion++
    }

    /**
     * The biome's name in the game's language, as its own screens show it; one this version has no
     * name for is named from its id (`dappled_forest` is "Dappled Forest").
     */
    fun nameOf(key: ResourceKey<Biome>): String {
        val languageKey = key.identifier().toLanguageKey("biome")
        if (Language.getInstance().has(languageKey)) return Component.translatable(languageKey).string
        return key.identifier().path.split('_').joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
    }

    /** The first colour of [COLOURS] not in use, or the least used once all are. */
    private fun nextColour(): Int {
        val used = picked.values.groupingBy { it }.eachCount()
        return COLOURS.minBy { used[it] ?: 0 }
    }

    /**
     * See-through tints that stand apart from each other, in the order they are handed out
     * ([nextColour]): the first five stand apart from terrain's greens and blues too; cyan, white
     * and green, which can sink into water, snow or grass, come only once those are in use.
     */
    private val COLOURS = intArrayOf(
        0x90FF3B30.toInt(), 0x90FFCC00.toInt(), 0x90FF2DAA.toInt(), 0x90AF52DE.toInt(),
        0x90FF9500.toInt(), 0x9000E5FF.toInt(), 0x90FFFFFF.toInt(), 0x9034C759.toInt(),
    )
}
