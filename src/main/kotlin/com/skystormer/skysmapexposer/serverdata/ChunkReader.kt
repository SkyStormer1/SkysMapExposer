package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.serverdata.lss.ClientSkyLightEstimator
import com.skystormer.skysmapexposer.serverdata.lss.IdentityCodec
import com.skystormer.skysmapexposer.serverdata.lss.WireSectionCursor
import net.minecraft.core.Holder
import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.Property
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns the server's message into the game's own sections. [SavedChunk] then turns those into what Bobby writes to disk.
 * Any thread.
 *
 * A message holds one list of names for the whole chunk (`minecraft:oak_stairs[facing=east]`, `minecraft:plains`), then
 * its sections, each 16 blocks high. A section does not repeat the names: it has a short list of its own (a palette) of
 * numbers into the chunk's list, and for each block a number into that palette, packed in as few bits as possible.
 *
 * Names are used, not the game's block numbers, because those numbers change between versions of Minecraft. So a server
 * and a client on different versions still understand each other.
 */
class ChunkReader(
    private val factory: PalettedContainerFactory,
    private val biomes: Registry<Biome>,
    private val minSection: Int,
    private val sectionCount: Int,
    private val hasSky: Boolean,
) {
    private val states = ConcurrentHashMap<String, BlockState>()
    private val biomesByName = ConcurrentHashMap<String, Holder<Biome>>()
    private val unknownBiomes = ConcurrentHashMap.newKeySet<String>()
    private val plains: Holder<Biome> by lazy {
        biomes.get(Identifier.parse("minecraft:plains")).orElse(null) ?: biomes.listElements().findFirst().orElseThrow()
    }

    /** Every section of the world's height, from the bottom, air where the server sent none. */
    fun read(body: ByteArray): Array<Section> {
        val column = WireSectionCursor.parse(body, WireSectionCursor.Layout.V20)
        val raw = column.sections()
        val maxSent = maxOf(sectionCount * 2, 128)
        if (raw.size > maxSent) {
            throw com.skystormer.skysmapexposer.serverdata.lss.WireFormatException("Too many sections (${raw.size} > $maxSent)")
        }
        val names = column.dictionary()
        val validRange = minSection until (minSection + sectionCount)
        val byY = raw.filter { it.sectionY() in validRange }.associateBy { it.sectionY() }
        return complete(byY.values.map { sent ->
            // Starts as all air, so air does not have to be written below.
            val blocks = factory.createForBlockStates()
            val palette = sent.blocks().palette()!!.map { state(names[it]) }
            // No bits per block: the whole section is the same block.
            if (sent.blocks().bits() == 0) {
                val only = palette[0]
                if (!only.isAir) each { x, y, z, _ -> blocks.getAndSetUnchecked(x, y, z, only) }
            } else {
                val cells = WireSectionCursor.unpack(sent.blocks().data(), sent.blocks().bits(), 4096)
                each { x, y, z, i -> palette[cells[i]].let { if (!it.isAir) blocks.getAndSetUnchecked(x, y, z, it) } }
            }
            // Biomes are kept coarser than blocks, by the game too: one for every 4 x 4 x 4 blocks, 64 a section.
            val biomeContainer = factory.createForBiomes()
            val biomePalette = sent.biomes().palette()!!.map { biome(names[it]) }
            val unknown = BooleanArray(biomePalette.size) { names[sent.biomes().palette()!![it]] in unknownBiomes }
            val biomeCells = if (sent.biomes().bits() == 0) IntArray(64) else WireSectionCursor.unpack(sent.biomes().data(), sent.biomes().bits(), 64)
            //? if >=26.4 {
            /*each { x, y, z, _ -> biomeContainer.getAndSetUnchecked(x, y, z, biomePalette[biomeCells[((y shr 2) shl 4) or ((z shr 2) shl 2) or (x shr 2)]]) }
            *///?} else {
            for (y in 0 until 4) for (z in 0 until 4) for (x in 0 until 4) {
                biomeContainer.getAndSetUnchecked(x, y, z, biomePalette[biomeCells[(y shl 4) or (z shl 2) or x]])
            }
            //?}
            val section = LevelChunkSection(blocks, biomeContainer).also { it.recalcBlockCounts() }
            var unknownCells = 0L
            if (unknown.any { it }) for (cell in 0 until 64) if (unknown[biomeCells[cell]]) unknownCells = unknownCells or (1L shl cell)
            Section(sent.sectionY(), section, sent.blockLight()?.let(::DataLayer), sent.skyLight()?.let(::DataLayer), unknownCells)
        })
    }

    /**
     * Fills in what a server leaves out, because a chunk is needed whole, from bottom to top:
     * - sky light it does not know, worked out from the blocks;
     * - sections of nothing but air, which are not sent;
     * - full daylight in the empty sections above the ground.
     */
    fun complete(sent: List<Section>): Array<Section> {
        var sections = sent.toTypedArray()
        if (hasSky && sections.isNotEmpty() && ClientSkyLightEstimator.lacksSkyLight(sections)) {
            ClientSkyLightEstimator().estimate(sections, sectionCount, minSection, factory)?.let { lit ->
                // It makes new sections, without that note.
                val unknown = sent.associate { it.y to it.unknownBiomes }
                sections = lit.sections().map { Section(it.y, it.blocks, it.blockLight, it.skyLight, unknown[it.y] ?: 0L) }.toTypedArray()
            }
        }
        val byHeight = sections.associateBy { it.y }
        val top = sections.maxOfOrNull { it.y } ?: Int.MIN_VALUE
        return Array(sectionCount) { i ->
            val y = minSection + i
            byHeight[y] ?: Section(y, LevelChunkSection(factory), null, if (hasSky && y > top) DataLayer(ByteArray(2048) { -1 }) else null)
        }
    }

    private inline fun each(what: (x: Int, y: Int, z: Int, cell: Int) -> Unit) {
        for (cell in 0 until 4096) what(cell and 15, cell shr 8, (cell shr 4) and 15, cell)
    }

    /** A biome this game does not have, from a newer or modded server, becomes plains. Maps are told not to believe it ([Section.unknownBiomes]). */
    private fun biome(name: String): Holder<Biome> = biomesByName.getOrPut(name) {
        Identifier.tryParse(name)?.let { biomes.get(it).orElse(null) } ?: plains.also {
            if (unknownBiomes.add(name)) Log.warn("This game has no biome {}: plains instead, and maps don't name it", name)
        }
    }

    /** A block this game does not have, from a newer or modded server, becomes stone: air would be a hole. */
    private fun state(name: String): BlockState = states.getOrPut(name) {
        blockState(name) ?: Blocks.STONE.defaultBlockState().also { Log.warn("This game has no block {}: stone instead", name) }
    }

    companion object {
        /** The block written as `minecraft:oak_stairs[facing=east,half=top]`, or null when there is none. */
        fun blockState(name: String): BlockState? {
            val parsed = try {
                IdentityCodec.parse(name)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val block = Identifier.tryParse(parsed.name())?.let { BuiltInRegistries.BLOCK.getOptional(it).orElse(null) } ?: return null
            return parsed.properties().fold(block.defaultBlockState()) { state, (key, value) ->
                block.stateDefinition.getProperty(key)?.let { having(state, it, value) } ?: state
            }
        }

        private fun <T : Comparable<T>> having(state: BlockState, property: Property<T>, value: String): BlockState =
            property.getValue(value).map { state.setValue(property, it) }.orElse(state)
    }
}
