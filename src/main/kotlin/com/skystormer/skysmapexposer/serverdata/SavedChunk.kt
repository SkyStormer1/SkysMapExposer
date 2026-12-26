package com.skystormer.skysmapexposer.serverdata

import net.minecraft.SharedConstants
import net.minecraft.core.Holder
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.Tag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.PalettedContainerFactory

/**
 * Turns the game's sections ([ChunkReader] makes them) into the form Bobby saves, and back.
 *
 * Bobby writes chunks the way the game saves its worlds: region files (`r.0.0.mca`) with one NBT tag per chunk. This makes
 * the same tag, so Bobby can't tell it from a chunk it saved itself. What goes in it:
 * - `DataVersion`: which version of Minecraft wrote it. Bobby does not load a chunk from another version;
 * - `sections`: blocks, biomes and light, written by the game's own code, so nothing about their layout is guessed here;
 * - `block_entities`: chests, signs and so on. The server sends none, so only yours are ever in it ([blockEntitiesStillThere]);
 * - our own notes about where the chunk came from. The game and Bobby ignore tags they do not know.
 *
 * The notes are inside the chunk and not in a separate file, so the two always match, and deleting Bobby's folder
 * deletes both. The server's notes have the names the Bobby Server Side mod uses, so land it saved is still recognised.
 */
class SavedChunk(private val factory: PalettedContainerFactory, private val minSection: Int, private val sectionCount: Int) {

    fun write(pos: ChunkPos, sections: Array<Section>, blockEntities: ListTag = ListTag(), note: (CompoundTag) -> Unit): CompoundTag {
        val root = CompoundTag()
        root.putInt("DataVersion", dataVersion())
        root.putInt("xPos", pos.x())
        root.putInt("yPos", minSection)
        root.putInt("zPos", pos.z())
        root.putBoolean("isLightOn", true)
        root.putString("Status", "full")
        note(root)
        val blockCodec = factory.blockStatesContainerCodec()
        val biomeCodec = factory.biomeContainerCodec()
        val list = ListTag()
        for (section in sections) {
            val tag = CompoundTag()
            tag.putByte("Y", section.y.toByte())
            tag.put("block_states", blockCodec.encodeStart(NbtOps.INSTANCE, section.blocks.states).getOrThrow())
            tag.put("biomes", biomeCodec.encodeStart(NbtOps.INSTANCE, section.blocks.biomes).getOrThrow())
            section.blockLight?.takeIf { !it.isEmpty }?.let { tag.putByteArray("BlockLight", it.data) }
            section.skyLight?.takeIf { !it.isEmpty }?.let { tag.putByteArray("SkyLight", it.data) }
            list.add(tag)
        }
        // Open sky over the top of the world.
        val above = CompoundTag()
        above.putByte("Y", (minSection + sectionCount).toByte())
        above.putByteArray("SkyLight", ByteArray(2048) { -1 })
        list.add(above)
        root.put("sections", list)
        root.put("block_entities", blockEntities)
        return root
    }

    /**
     * Reads [saved] back, every section from the bottom up. Null when this version of the game can't read it. The chunk must
     * then be left alone: land that can't be read is still land.
     */
    fun read(saved: CompoundTag): Array<Section>? {
        if (saved.getIntOr("DataVersion", 0) != dataVersion()) return null
        val found = arrayOfNulls<Section>(sectionCount)
        val blockCodec = factory.blockStatesContainerCodec()
        for (tag in saved.getListOrEmpty("sections").filterIsInstance<CompoundTag>()) {
            val i = tag.getByteOr("Y", 0).toInt() - minSection
            if (i !in 0 until sectionCount) continue
            val states = tag.get("block_states") ?: continue
            val blocks = blockCodec.parse(NbtOps.INSTANCE, states).result().orElse(null) as? PalettedContainer ?: return null
            // Light and biomes only matter if the whole section is kept.
            found[i] = Section(minSection + i, LevelChunkSection(blocks, biomes(tag) ?: return null).also { it.recalcBlockCounts() }, light(tag, "BlockLight"), light(tag, "SkyLight"))
        }
        return Array(sectionCount) { found[it] ?: Section(minSection + it, LevelChunkSection(factory), null, null) }
    }

    private fun biomes(section: CompoundTag): PalettedContainer<Holder<Biome>>? {
        val saved = section.get("biomes") ?: return factory.createForBiomes()
        return factory.biomeContainerCodec().parse(NbtOps.INSTANCE, saved).result().orElse(null) as? PalettedContainer
    }

    private fun light(section: CompoundTag, name: String): DataLayer? =
        section.getByteArray(name).orElse(null)?.takeIf { it.size == 2048 }?.let(::DataLayer)

    companion object {
        /** Marks a chunk this mod made from BlueMap, so it can be told from a real one. */
        const val BLUEMAP = "skysmapexposer_bluemap"

        /** The second the server's copy is from. Only chunks sent by the server have it. */
        private const val TIME = "bobbyserverside_time"
        /** In a chunk you saw with something of BlueMap's put in: the second you saw it, as [held] had it before. */
        private const val BLUEMAP_OVER_SEEN = "skysmapexposer_over_seen"
        private const val OVER_SEEN = "bobbyserverside_over_seen"

        private fun isOthers(saved: CompoundTag) = saved.getIntOr("DataVersion", 0) != dataVersion()

        private fun dataVersion() = SharedConstants.getCurrentVersion().dataVersion().version()

        /** Notes in [root] that the server sent this chunk, from second [time], and with [overSeen] that some of your blocks are in it. */
        fun noteServer(root: CompoundTag, time: Long, overSeen: Boolean) {
            root.putLong(TIME, time)
            if (overSeen) root.putBoolean(OVER_SEEN, true)
        }

        /**
         * Notes in [root], made of the chunk in [saved] with what BlueMap showed differently put in, that it is still yours or
         * the server's, and as old as it was: only its look from above is newer.
         */
        fun noteOver(root: CompoundTag, saved: CompoundTag) {
            if (isServers(saved)) return noteServer(root, saved.getLongOr(TIME, 0L), saved.getBooleanOr(OVER_SEEN, false))
            root.putLong(BLUEMAP_OVER_SEEN, held(saved).time)
        }

        /** Whether the chunk in [saved] is one you saw with something of BlueMap's in it. */
        fun isOverSeen(saved: CompoundTag): Boolean = BLUEMAP_OVER_SEEN in saved

        /**
         * What Bobby has at a chunk, going by its notes alone. A chunk only counts as replaceable if a note says so. One without
         * any note is yours, so land is never lost because a note is missing.
         */
        fun held(saved: CompoundTag?): Held = when {
            saved == null -> Held.NOTHING
            isOthers(saved) && (saved.getBooleanOr(OVER_SEEN, false) || (TIME !in saved && !saved.getBooleanOr(BLUEMAP, false))) -> Held.UNKNOWN
            // Bobby can't show it, so it is downloaded again, however new it is.
            isOthers(saved) && TIME in saved -> Held(Origin.SERVER, 0L)
            saved.getBooleanOr(OVER_SEEN, false) -> Held(Origin.SERVER_OVER_SEEN, saved.getLongOr(TIME, 0L))
            saved.getLongOr(TIME, 0L) != 0L -> Held(Origin.SERVER, saved.getLongOr(TIME, 0L))
            saved.getBooleanOr(BLUEMAP, false) -> Held(Origin.BLUEMAP, 0L)
            isOverSeen(saved) -> Held(Origin.BLUEMAP_OVER_SEEN, saved.getLongOr(BLUEMAP_OVER_SEEN, 0L))
            // Bobby notes the millisecond it saved a chunk. A minute early, because clocks differ.
            else -> Held(Origin.SEEN, (saved.getLongOr("age", 0L) / 1000L - 60L).coerceAtLeast(0L))
        }

        /** Whether the server sent the chunk in [saved], or most of it. */
        fun isServers(saved: CompoundTag): Boolean = TIME in saved || saved.getBooleanOr(OVER_SEEN, false)

        /** What is in chests, on signs and so on, for the blocks that are still there. */
        fun blockEntitiesStillThere(saved: CompoundTag, old: Array<Section>, now: Array<Section>, minSection: Int): ListTag {
            val kept = ListTag()
            for (tag: Tag in saved.getListOrEmpty("block_entities")) {
                if (tag !is CompoundTag) continue
                val y = tag.getIntOr("y", Int.MIN_VALUE)
                val i = (y shr 4) - minSection
                if (i !in now.indices) continue
                val x = tag.getIntOr("x", 0) and 15
                val z = tag.getIntOr("z", 0) and 15
                if (old[i].blocks.getBlockState(x, y and 15, z).block == now[i].blocks.getBlockState(x, y and 15, z).block) kept.add(tag.copy())
            }
            return kept
        }
    }
}
