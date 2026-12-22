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
 * The biomes picked to tint on the map, for either map: each see-through in the colour JourneyMap's
 * biome map has for it ([BiomeColours]), so several may share one, in the order they were picked;
 * and the biomes the maps have that the game does not know, to pick from. Client thread only.
 */
object BiomePicks {

    private val picked = LinkedHashMap<ResourceKey<Biome>, Int>()

    /** A number for each biome ever picked, its place here: tells biomes apart where their colours do not. */
    private val numbered = ArrayList<ResourceKey<Biome>>()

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

    /** The number of [biome], or null if it is not picked: the same however often it is picked. */
    fun numberOf(biome: ResourceKey<Biome>): Int? = if (biome in picked) numbered.indexOf(biome) else null

    /** The tint of the biome numbered [number] ([numberOf]), or null if it is not picked any more. */
    fun colourOfNumber(number: Int): Int? = picked[numbered[number]]

    fun toggle(biome: ResourceKey<Biome>) {
        if (picked.remove(biome) == null) {
            if (biome !in numbered) numbered.add(biome)
            picked[biome] = tintOf(biome)
        }
        version++
    }

    private var ticks = 0

    /**
     * Client thread, every tick: once a second, the picks' colours are looked up again, as you may
     * change them in JourneyMap, or have joined another server with biomes of its own.
     */
    fun tick() {
        if (++ticks % 20 != 0 || !any || Minecraft.getInstance().level == null) return
        var changed = false
        for (entry in picked.entries) {
            val now = tintOf(entry.key)
            if (now == entry.value) continue
            entry.setValue(now)
            changed = true
        }
        if (changed) version++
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

    private fun tintOf(biome: ResourceKey<Biome>): Int = SEE_THROUGH or (BiomeColours.of(biome) ?: UNKNOWN[numbered.indexOf(biome) % UNKNOWN.size])

    private const val SEE_THROUGH = 0x90 shl 24

    /** For biomes this game does not know, which have no colour in it, nor in JourneyMap: ones that stand apart from each other and from terrain. */
    private val UNKNOWN = intArrayOf(0xFF3B30, 0xFFCC00, 0xFF2DAA, 0xAF52DE, 0xFF9500)
}
