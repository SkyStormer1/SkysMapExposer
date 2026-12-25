package com.skystormer.skysmapexposer.serverdata

import com.mojang.serialization.Lifecycle
import com.skystormer.skysmapexposer.serverdata.lss.WireSectionCursor
import com.skystormer.skysmapexposer.serverdata.lss.WireSectionCursor.WireColumn
import com.skystormer.skysmapexposer.serverdata.lss.WireSectionCursor.WireContainer
import com.skystormer.skysmapexposer.serverdata.lss.WireSectionCursor.WireSection
import io.netty.buffer.Unpooled
import net.minecraft.SharedConstants
import net.minecraft.core.MappedRegistry
import net.minecraft.core.RegistrationInfo
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerDataTest {

    // --- Messages ---

    private fun <T : Any> again(codec: StreamCodec<FriendlyByteBuf, T>, sent: T): T {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        codec.encode(buf, sent)
        return codec.decode(buf).also { assertEquals(0, buf.readableBytes(), "all of it read") }
    }

    @Test
    fun `messages come out as they went in`() {
        val ask = again(Protocol.Ask.CODEC, Protocol.Ask(longArrayOf(Protocol.pack(-3, 7), 5), longArrayOf(0, 99)))
        assertArrayEquals(longArrayOf(Protocol.pack(-3, 7), 5), ask.chunks)
        assertArrayEquals(longArrayOf(0, 99), ask.times)
        val chunk = again(Protocol.Chunk.CODEC, Protocol.Chunk(-1, 2, "minecraft:overworld", 123, 1, 0, byteArrayOf(1, 2)))
        assertEquals(listOf(-1, 2, "minecraft:overworld", 123L), listOf(chunk.x, chunk.z, chunk.dimension, chunk.time))
        assertArrayEquals(byteArrayOf(1, 2), chunk.body)
        val welcome = again(Protocol.Welcome.CODEC, Protocol.Welcome(20, true, 256, true, 1))
        assertEquals(listOf(true, 256, 1), listOf(welcome.enabled, welcome.distance, welcome.flags))
        assertEquals(listOf(-3, 7), listOf(Protocol.x(Protocol.pack(-3, 7)), Protocol.z(Protocol.pack(-3, 7))))
    }

    @Test
    fun `an answer from another version is not read any further`() {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeVarInt(21).writeByte(9).writeByte(9)
        val welcome = Protocol.Welcome.CODEC.decode(buf)
        assertFalse(welcome.enabled)
        assertEquals(21, welcome.version)
        assertEquals(-1, welcome.flags, "it says nothing about maps, so what the server said before is kept")
        assertEquals(0, buf.readableBytes())
    }

    // --- Reading and saving a chunk ---

    private fun one(name: Int) = WireContainer(0, intArrayOf(name), LongArray(0))

    @Test
    fun `a chunk the server sent is read and saved block for block`() {
        val names = listOf("minecraft:air", "minecraft:stone", "minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]", "minecraft:desert", "minecraft:nosuchblock")
        val cells = IntArray(4096) { if (it == 0) 2 else if (it == 4095) 3 else if (it < 256) 1 else 0 }
        val body = WireSectionCursor.emit(
            WireColumn(
                names,
                listOf(
                    WireSection(MIN, 4096, 0, one(1), one(3), null, null),
                    WireSection(MIN + 1, 257, 0, WireContainer(4, intArrayOf(0, 1, 2, 4), WireSectionCursor.pack(cells, 4)), one(3), ByteArray(2048) { 0x11 }, ByteArray(2048) { -1 }),
                ),
            ),
            WireSectionCursor.Layout.V20,
        )
        val read = reader.read(body)
        assertEquals(COUNT, read.size)
        val again = saved.read(written(ChunkPos(1, -2), read, 77, overSeen = false))!!
        for (sections in listOf(read, again)) {
            assertEquals(Blocks.STONE, sections[0].blocks.getBlockState(5, 5, 5).block)
            assertEquals(names[2], names[2].takeIf { ChunkReader.blockState(it) == sections[1].blocks.getBlockState(0, 0, 0) })
            assertEquals(Blocks.STONE, sections[1].blocks.getBlockState(1, 0, 0).block)
            assertEquals(Blocks.STONE, sections[1].blocks.getBlockState(15, 15, 15).block, "a block this game does not have is not a hole")
            assertTrue(sections[1].blocks.getBlockState(3, 3, 3).isAir)
            assertEquals(1, sections[1].blockLight!!.get(4, 4, 4))
            assertEquals(15, sections[COUNT - 1].skyLight!!.get(0, 0, 0), "open sky above")
        }
        //? if >=26.4 {
        /*assertTrue(again[1].blocks.getBiome(0, 0, 0).unwrapKey().get().identifier().path == "desert")
        *///?} else {
        assertTrue(again[1].blocks.getNoiseBiome(0, 0, 0).unwrapKey().get().identifier().path == "desert")
        //?}
    }

    @Test
    fun `a saved chunk says where it is from`() {
        val sections = world { _, _ -> Blocks.STONE.defaultBlockState() }
        assertEquals(Held(Origin.SERVER, 50), SavedChunk.held(written(ChunkPos(0, 0), sections, 50, overSeen = false)))
        assertEquals(Held(Origin.SERVER_OVER_SEEN, 50), SavedChunk.held(written(ChunkPos(0, 0), sections, 50, overSeen = true)))
        assertEquals(Held.NOTHING, SavedChunk.held(null))
        assertEquals(Origin.BLUEMAP, SavedChunk.held(CompoundTag().apply { putInt("DataVersion", version); putBoolean("skysmapexposer_bluemap", true) }).origin)
        assertEquals(Held(Origin.SEEN, 940), SavedChunk.held(CompoundTag().apply { putInt("DataVersion", version); putLong("age", 1_000_000) }), "Bobby's own, a minute early")
    }

    @Test
    fun `a chunk of another version of the game is not read`() {
        val tag = written(ChunkPos(0, 0), world { _, _ -> Blocks.STONE.defaultBlockState() }, 5, overSeen = false)
        tag.putInt("DataVersion", 1)
        assertNull(saved.read(tag))
        // The server's own can be had again; yours cannot.
        assertEquals(Held(Origin.SERVER, 0L), SavedChunk.held(tag), "asked for as if there were nothing, as Bobby cannot show it")
        assertEquals(Origin.BLUEMAP, SavedChunk.held(CompoundTag().apply { putInt("DataVersion", 1); putBoolean("skysmapexposer_bluemap", true) }).origin)
        assertEquals(Origin.UNKNOWN, SavedChunk.held(CompoundTag().apply { putInt("DataVersion", 1); putLong("age", 1_000_000) }).origin)
        val over = written(ChunkPos(0, 0), world { _, _ -> Blocks.STONE.defaultBlockState() }, 5, overSeen = true)
        over.putInt("DataVersion", 1)
        assertEquals(Origin.UNKNOWN, SavedChunk.held(over).origin)
    }

    // --- What a map shows of it ---

    @Test
    fun `a map gets the top block, what it is seen through, and the biome there`() {
        val columns = SurfaceColumns.of(
            world { y, cell ->
                when (cell) {
                    // Sand under five blocks of water with a plant in it, and glass above.
                    0 -> if (y < 10) Blocks.SAND.defaultBlockState() else if (y < 15) Blocks.WATER.defaultBlockState() else if (y == 20) Blocks.ICE.defaultBlockState() else null
                    // Grass on dirt: a map looks past the plant.
                    1 -> if (y < 5) Blocks.DIRT.defaultBlockState() else if (y == 5) Blocks.SHORT_GRASS.defaultBlockState() else null
                    2 -> if (y < 5) Blocks.STONE.defaultBlockState() else if (y == 5) Blocks.MOSS_CARPET.defaultBlockState() else null
                    // Nothing at all.
                    3 -> null
                    else -> if (y == 0) Blocks.GLOWSTONE.defaultBlockState() else null
                } ?: Blocks.AIR.defaultBlockState()
            },
        )!!
        fun at(cell: Int) = (cell and 15) * 16 + (cell shr 4)
        assertEquals(Blocks.SAND, columns.state[at(0)]!!.block)
        assertEquals(MIN * 16 + 9, columns.height[at(0)].toInt())
        assertEquals(MIN * 16 + 20, columns.top[at(0)].toInt())
        assertEquals(listOf(Blocks.ICE, Blocks.WATER), columns.overlays[at(0)]!!.map { it.state.block })
        assertEquals(5, columns.overlays[at(0)]!![1].opacity, "as deep as the water is")
        assertEquals(Blocks.DIRT, columns.state[at(1)]!!.block)
        assertNull(columns.overlays[at(1)])
        assertEquals(Blocks.MOSS_CARPET, columns.state[at(2)]!!.block)
        assertEquals(Blocks.STONE, columns.bed[at(2)]!!.block)
        assertTrue(columns.state[at(3)]!!.isAir)
        assertNull(columns.biome[at(3)])
        assertTrue(columns.glowing[at(4)])
        assertNotNull(columns.biome[at(4)])
        assertFalse(SurfaceColumns.hasUnknownBiome(columns))
        assertNull(SurfaceColumns.of(world { _, _ -> Blocks.AIR.defaultBlockState() }))
    }

    @Test
    fun `a biome this game does not have is not named on a map`() {
        val names = listOf("minecraft:stone", "minecraft:no_such_biome", "minecraft:desert")
        // The lower half of the section has the unknown one, the west side of the upper half too.
        val cells = IntArray(64) { if (it shr 4 < 2 || it and 3 == 0) 0 else 1 }
        val biomes = WireContainer(1, intArrayOf(1, 2), WireSectionCursor.pack(cells, 1))
        // No sky light, so it is worked out here, and the note has to survive that.
        val body = WireSectionCursor.emit(WireColumn(names, listOf(WireSection(MIN, 4096, 0, one(0), biomes, null, null))), WireSectionCursor.Layout.V20)
        val sections = reader.read(body)
        assertTrue(sections[0].isUnknownBiome(0, 0, 0))
        assertFalse(sections[0].isUnknownBiome(15, 15, 15))
        val columns = SurfaceColumns.of(sections)!!
        assertNull(columns.biome[0])
        assertEquals("desert", columns.biome[15 * 16 + 15]!!.identifier().path)
        assertTrue(SurfaceColumns.hasUnknownBiome(columns))
    }

    // --- What replaces what ---

    @Test
    fun `better land replaces worse, never the other way round`() {
        fun action(origin: Origin, time: Long, sent: Long) = Rules.action(Held(origin, time), sent)
        assertEquals(Rules.Action.REPLACE, action(Origin.NOTHING, 0, 1))
        assertEquals(Rules.Action.REPLACE, action(Origin.BLUEMAP, 0, 1))
        assertEquals(Rules.Action.REPLACE, action(Origin.SERVER, 10, 11))
        assertEquals(Rules.Action.KEEP, action(Origin.SERVER, 10, 9))
        assertEquals(Rules.Action.MERGE, action(Origin.SEEN, 10, 11))
        assertEquals(Rules.Action.KEEP, action(Origin.SEEN, 10, 10))
        assertEquals(Rules.Action.MERGE, action(Origin.SERVER_OVER_SEEN, 10, 11), "what was kept once stays kept")
        assertEquals(Rules.Action.KEEP, action(Origin.UNKNOWN, 0, Long.MAX_VALUE))
    }

    @Test
    fun `whose land Voxy and Distant Horizons have is told from the records`() {
        fun held(empty: Boolean = false, blueMaps: Boolean = false, visited: Int = 0, kept: Int = 0, served: Int = 0, time: Int = 0) =
            Rules.heldByRecords(empty, blueMaps, visited, kept, served, time)
        assertEquals(Held.UNKNOWN, held(), "no record at all may be land you explored before this mod was there")
        assertEquals(Held.NOTHING, held(empty = true))
        assertEquals(Held.NOTHING, held(empty = true, visited = 9, served = 9, time = 600), "the files of that mod were deleted")
        assertEquals(Held(Origin.SERVER, 600), held(empty = true, time = -600), "the server really sent an empty chunk")
        assertEquals(Origin.BLUEMAP, held(blueMaps = true).origin)
        assertEquals(Origin.BLUEMAP, held(blueMaps = true, served = 9, time = 600).origin, "BlueMap's land was written after the server's")
        assertEquals(Held(Origin.SEEN, 540), held(blueMaps = true, visited = 10, served = 9, time = 600), "and your own ground is under it")
        assertEquals(Origin.SEEN, held(blueMaps = true, kept = 5).origin, "your own ground is under what came from BlueMap")
        assertEquals(Held(Origin.SEEN, 540), held(visited = 10), "a minute early")
        assertEquals(Held(Origin.SERVER, 600), held(served = 10, time = 600))
        assertEquals(Held(Origin.SERVER, 540), held(served = 10), "sent by way of another mod")
        assertEquals(Held(Origin.SERVER_OVER_SEEN, 600), held(visited = 10, served = 10, time = 600))
        assertEquals(Held(Origin.SEEN, 1140), held(visited = 20, served = 10, time = 600), "you were there after that")
        assertEquals(Held(Origin.SERVER, 1), held(served = 10, time = 1), "given, but maybe not taken in: asked for again")
    }

    @Test
    fun `with several mods the oldest copy counts, and land nobody can tell about is left alone`() {
        val seen = Held(Origin.SEEN, 50)
        val server = Held(Origin.SERVER, 90)
        assertEquals(50L, Rules.askWith(listOf(seen, server)))
        assertEquals(0L, Rules.askWith(listOf(seen, Held.NOTHING)), "one of them has nothing yet")
        assertEquals(0L, Rules.askWith(listOf(server, Held(Origin.BLUEMAP, 0))))
        assertEquals(90L, Rules.askWith(listOf(Held.UNKNOWN, server)))
        assertEquals(null, Rules.askWith(listOf(Held.UNKNOWN, Held.UNKNOWN)))
        assertEquals(null, Rules.askWith(emptyList()))
    }

    @Test
    fun `ores and chests you saw stay where the server hides them, mined ones go, new builds come`() {
        val stone = Blocks.STONE.defaultBlockState()
        val air = Blocks.AIR.defaultBlockState()
        val mine = world { y, cell ->
            when {
                y == 5 && cell == 0 -> Blocks.DIAMOND_ORE.defaultBlockState()
                y == 5 && cell == 1 -> Blocks.CHEST.defaultBlockState()
                y == 5 && cell == 2 -> Blocks.GOLD_ORE.defaultBlockState()
                y == 5 && cell == 3 -> Blocks.DIRT.defaultBlockState()
                y == 6 && cell == 4 -> air
                y < 40 -> stone
                else -> air
            }
        }
        val sent = world { y, cell ->
            when {
                y == 5 && cell == 2 -> air
                y < 40 -> stone
                y == 40 && cell == 9 -> Blocks.OAK_PLANKS.defaultBlockState()
                else -> air
            }
        }
        // As the server sends it, that section has something else in it too, or it would count as hidden whole.
        sent[0].blocks.setBlockState(9, 9, 9, Blocks.GRANITE.defaultBlockState(), false)
        val merged = KeepSeen.merge(sent, mine)
        assertEquals(Blocks.DIAMOND_ORE, merged[0].blocks.getBlockState(0, 5, 0).block)
        assertEquals(Blocks.CHEST, merged[0].blocks.getBlockState(1, 5, 0).block)
        assertTrue(merged[0].blocks.getBlockState(2, 5, 0).isAir, "mined")
        assertEquals(Blocks.STONE, merged[0].blocks.getBlockState(3, 5, 0).block, "plain ground is never hidden, so it changed")
        assertEquals(Blocks.STONE, merged[0].blocks.getBlockState(4, 6, 0).block, "filled in since")
        assertEquals(Blocks.OAK_PLANKS, merged[2].blocks.getBlockState(9, 8, 0).block, "built since")
        assertEquals(Blocks.STONE, sent[0].blocks.getBlockState(0, 5, 0).block, "what was sent is not changed itself")
    }

    @Test
    fun `a cave you explored stays where the server sends one solid block`() {
        val air = Blocks.AIR.defaultBlockState()
        val stone = Blocks.STONE.defaultBlockState()
        val mine = world { y, cell -> if (y in 4..8 && cell < 100) air else if (y < 40) stone else air }
        val merged = KeepSeen.merge(world { y, _ -> if (y < 40) stone else air }, mine)
        assertTrue(merged[0].blocks.getBlockState(0, 5, 0).isAir)
    }

    @Test
    fun `what is in a chest stays with the chest and goes with it`() {
        val chest = Blocks.CHEST.defaultBlockState()
        val old = world { y, cell -> if (y == 1 && cell < 2) chest else Blocks.STONE.defaultBlockState() }
        val now = world { y, cell -> if (y == 1 && cell == 0) chest else Blocks.STONE.defaultBlockState() }
        val tag = CompoundTag()
        val list = ListTag()
        for (x in 0..1) list.add(CompoundTag().apply { putInt("x", 32 + x); putInt("y", MIN * 16 + 1); putInt("z", -16); putString("id", "chest$x") })
        tag.put("block_entities", list)
        val kept = SavedChunk.blockEntitiesStillThere(tag, old, now, MIN)
        assertEquals(listOf("chest0"), kept.map { (it as CompoundTag).getStringOr("id", "") })
    }

    // --- Saving to several mods ---

    private class Mod(override val name: String, val has: () -> Held, val takes: () -> Boolean = { true }) : LandTarget {
        override val full = false
        val got = ArrayList<Boolean>()
        override fun held(positions: List<ChunkPos>) = positions.map { has() }
        override fun write(chunk: SentChunk, merge: Boolean, mayWrite: () -> Boolean): Boolean {
            if (!mayWrite()) return true
            if (!takes()) return false
            got += merge
            return true
        }
        override fun close() {}
    }

    private val sentChunk get() = SentChunk(ChunkPos(1, 2), 100) { world { _, _ -> Blocks.STONE.defaultBlockState() } }

    private fun saveTo(vararg mods: Mod, real: Boolean = false, went: ArrayList<Pair<String, Throwable>> = ArrayList()): Saved =
        saveTo(mods.toList(), sentChunk, {}, { !real }) { mod, e -> went += mod.name to e }

    @Test
    fun `a chunk goes to each mod by what that one has, and counts once all took it`() {
        val empty = Mod("a", { Held.NOTHING })
        val seen = Mod("b", { Held(Origin.SEEN, 50) })
        val newer = Mod("c", { Held(Origin.SEEN, 200) })
        val unknown = Mod("d", { Held.UNKNOWN })
        assertEquals(100L, (saveTo(empty, seen, newer, unknown) as Saved.At).time)
        assertEquals(listOf(listOf(false), listOf(true), emptyList(), emptyList()), listOf(empty, seen, newer, unknown).map { it.got })
        assertEquals(0L, (saveTo(unknown) as Saved.At).time)
    }

    @Test
    fun `one mod that is busy, fails or breaks does not stop the others, and the chunk is asked for again`() {
        val bad = listOf<Pair<Mod, Saved>>(
            Mod("full", { Held.NOTHING }, { false }) to Saved.LATER,
            Mod("busy", { throw TryLater() }) to Saved.LATER,
            Mod("closed", { error("no world") }) to Saved.LATER,
            Mod("gone", { throw NoSuchMethodError("x") }) to Saved.LATER,
            Mod("silent", { Held(Origin.SEEN, 50) }, { throw CantRead() }) to Saved.UNREAD,
            Mod("fails", { Held.NOTHING }, { throw java.io.IOException("x") }) to Saved.FAILED,
            Mod("refuses", { Held.NOTHING }, { error("x") }) to Saved.FAILED,
        )
        for ((mod, end) in bad) {
            val good = Mod("good", { Held.NOTHING })
            val went = ArrayList<Pair<String, Throwable>>()
            assertEquals(end, saveTo(mod, good, went = went), mod.name)
            assertEquals(1, good.got.size, mod.name)
            if (mod.name == "closed") assertTrue(went.single().second is IllegalStateException)
            if (mod.name == "refuses") assertFalse(went.single().second is IllegalStateException, "a refused chunk does not mean the mod is gone")
        }
    }

    @Test
    fun `nothing is written where the game has the real chunk now`() {
        val mod = Mod("a", { Held.NOTHING })
        saveTo(mod, real = true)
        assertEquals(0, mod.got.size)
    }

    @Test
    fun `a chunk no mod wants is not even unpacked`() {
        val chunk = SentChunk(ChunkPos(0, 0), 100) { error("unpacked") }
        assertTrue(saveTo(listOf(Mod("a", { Held.UNKNOWN })), chunk, {}, { true }) { _, e -> throw e } is Saved.At)
        assertEquals(Saved.FAILED, saveTo(listOf(Mod("a", { Held.NOTHING })), chunk, {}, { true }) { _, _ -> }, "and one that can't be read is given up after three tries")
    }

    // --- Limits ---

    @Test
    fun `the disk is warned about once, and land stops until there is room again`() {
        val gb = 1L shl 30
        val disk = DiskSpace()
        assertFalse(disk.check(null), "not known is not full")
        assertFalse(disk.check(6 * gb))
        assertTrue(disk.check(4 * gb))
        assertFalse(disk.full)
        assertFalse(disk.check(3 * gb), "said once")
        disk.check(gb - 1)
        assertTrue(disk.full)
        disk.check(null)
        assertTrue(disk.full, "nothing new is known")
        disk.check(gb + 1)
        assertTrue(disk.full, "not on and off all the time")
        disk.check(2 * gb)
        assertFalse(disk.full)
    }

    @Test
    fun `never asked for further than the server sends`() {
        assertEquals(256, ServerData.askedDistance(0, 256))
        assertEquals(512, ServerData.askedDistance(0, 4096))
        assertEquals(64, ServerData.askedDistance(128, 64))
        assertEquals(32, ServerData.askedDistance(32, 256))
        assertEquals(0, ServerData.askedDistance(32, 0))
    }

    @Test
    fun `we say what we can do in one number`() {
        assertEquals(1 or 4 or 8, Protocol.CAPABILITIES)
    }

    // --- What to ask for ---

    private fun Wanted.fresh(distance: Int, skip: (Long) -> Boolean = { false }): Wanted.Next {
        repeat(Wanted.SLOW_TICKS) { next(0, 0, distance, skip)?.let { return it } }
        error("never time")
    }

    private fun Wanted.known(distance: Int, time: Long = 0): Wanted {
        fresh(distance).lookUp.forEach { lookedUp(it, time, keep = false) }
        return this
    }

    @Test
    fun `A chunk that changed while it was passed over is asked for once it is not`() {
        val wanted = Wanted().known(2, time = 5)
        for (x in -2..2) for (z in -2..2) wanted.answered(Protocol.pack(x, z))
        val at = Protocol.pack(1, 0)
        wanted.changed(at)
        assertEquals(0, wanted.fresh(2) { it == at }.chunks.size, "you were just there: your mods are still saving it")
        assertEquals(0, wanted.fresh(2) { it == at }.chunks.size)
        assertEquals(listOf(at), wanted.fresh(2).chunks.toList())
        // Left with its real chunk: that one is as new as it gets.
        wanted.changed(at)
        wanted.fresh(2) { it == at }
        wanted.leftRealChunk(at, 9)
        assertEquals(0, wanted.fresh(2).chunks.size)
    }

    @Test
    fun `every chunk around you is asked for once looked up, the nearest first`() {
        val all = ArrayList<Long>()
        Wanted.nearestFirst(10, -10, 3) { all.add(it) }
        assertEquals(49, all.toSet().size)
        assertEquals(49, all.size, "none twice")
        val wanted = Wanted()
        assertEquals(0, wanted.fresh(2).chunks.size, "not before Bobby was looked at")
        val asked = Wanted().known(2).fresh(2)
        assertEquals(25, asked.chunks.size)
        assertEquals(Protocol.pack(0, 0), asked.chunks[0])
        assertTrue(asked.times.all { it == 0L })
    }

    @Test
    fun `what is answered is not asked for again until it changes`() {
        val at = Protocol.pack(1, 1)
        val wanted = Wanted().known(1, time = 5)
        assertTrue(at in wanted.fresh(1).chunks)
        assertTrue(wanted.arrived(at))
        assertFalse(at in wanted.fresh(1).chunks, "being saved")
        wanted.saved(at, 60)
        assertFalse(at in wanted.fresh(1).chunks)
        wanted.changed(at)
        val next = wanted.fresh(1)
        assertEquals(60L, next.times[next.chunks.indexOf(at)], "and the server is told what we have")
    }

    @Test
    fun `a change while the chunk is being saved is not missed`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        wanted.fresh(0)
        wanted.arrived(at)
        wanted.changed(at)
        assertFalse(at in wanted.fresh(0).chunks)
        wanted.saved(at, 60)
        assertTrue(at in wanted.fresh(0).chunks)
    }

    @Test
    fun `a chunk that can not be saved is given up after three tries`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        repeat(3) {
            assertTrue(at in wanted.fresh(0).chunks)
            wanted.arrived(at)
            wanted.saved(at, null)
        }
        assertFalse(at in wanted.fresh(0).chunks)
    }

    @Test
    fun `land a mod cannot read is asked for again after a wait, a few times, and once it changes`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0, time = 5)
        for (n in 1L..Wanted.MAX_TRIES) {
            assertTrue(at in wanted.fresh(0).chunks)
            wanted.arrived(at)
            assertEquals(n == Wanted.MAX_TRIES, wanted.notRead(at), "only the last try is worth a warning")
            assertFalse(at in wanted.fresh(0).chunks, "not right away")
            repeat((Wanted.UNREAD_TICKS * n).toInt()) { wanted.next(0, 0, 0) { false } }
        }
        assertFalse(at in wanted.fresh(0).chunks)
        wanted.changed(at)
        assertEquals(0L, wanted.fresh(0).let { it.times[it.chunks.indexOf(at)] }, "never counted as saved")
    }

    @Test
    fun `land you are in and land not to be touched is not asked for`() {
        val wanted = Wanted()
        wanted.fresh(1).lookUp.forEach { wanted.lookedUp(it, 5, keep = it == Protocol.pack(1, 0)) }
        val next = wanted.fresh(1) { it == Protocol.pack(0, 0) }
        assertEquals(7, next.chunks.size)
    }

    @Test
    fun `no more is asked for at once than the server takes`() {
        val wanted = Wanted()
        repeat(4) { wanted.known(20) }
        assertEquals(Protocol.MAX_ASKED, wanted.fresh(20).chunks.size)
        assertNotNull(wanted)
    }

    @Test
    fun `a chunk memory ran out on is asked for again, however often`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        repeat(5) {
            assertTrue(at in wanted.fresh(0).chunks)
            wanted.arrived(at)
            wanted.notSaved(at)
        }
        wanted.withdraw()
        assertEquals(0, wanted.waitingFor)
        assertTrue(at in wanted.fresh(0).chunks, "and after a pause too")
    }

    @Test
    fun `what is far behind is forgotten, so travelling does not fill the memory, and it is looked up again on the way back`() {
        val wanted = Wanted()
        var most = 0
        for (x in 0..5000 step 10) {
            wanted.forgetFar(x, 0, 10)
            Wanted.nearestFirst(x, 0, 5) { wanted.lookedUp(it, 7, keep = true); true }
            most = maxOf(most, wanted.remembered)
        }
        assertTrue(most < 2 * 11 * 40, "$most")
        wanted.forgetFar(0, 0, 10)
        assertEquals(121, wanted.fresh(5).lookUp.size)
        assertFalse(wanted.forgetFar(7, 0, 10), "not on every step")
    }

    /**
     * Answers like the server does (its `IncomingRequestRouter`). Once it began to send a chunk, it only sends it again if we
     * say we have nothing. Otherwise it says ours is up to date, even while the chunk is still on its way.
     */
    private class Server(private val wanted: Wanted) {
        private val sent = HashSet<Long>()

        /** Whether [at] is sent for the list [next]; if it was asked for and is not, the answer goes to [wanted]. */
        fun sends(next: Wanted.Next, at: Long): Boolean {
            val i = next.chunks.indexOf(at)
            if (i < 0) return false
            if (sent.add(at) || next.times[i] == 0L) return true
            wanted.answered(at)
            return false
        }

        fun change(at: Long) {
            sent.remove(at)
            wanted.changed(at)
        }
    }

    @Test
    fun `a newer copy that was dropped comes again, though the server thinks it was delivered`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0, time = 5)
        val server = Server(wanted)
        assertTrue(server.sends(wanted.fresh(0), at))
        wanted.notSaved(at)
        assertTrue(server.sends(wanted.fresh(0), at), "no room, or out of memory")
        wanted.arrived(at)
        wanted.saved(at, null)
        assertTrue(server.sends(wanted.fresh(0), at), "or not saved")
        wanted.arrived(at)
        wanted.saved(at, 60)
        assertFalse(at in wanted.fresh(0).chunks)
        server.change(at)
        assertEquals(60L, wanted.fresh(0).times[0], "and what we have counts again after that")
    }

    @Test
    fun `a chunk asked for again while it is on its way does not count as delivered`() {
        val at = Protocol.pack(0, 0)
        // The answer first, then the chunk; the chunk first, then the answer; the answer while it is being saved.
        for (order in 0..2) for (fails in listOf(false, true)) {
            val wanted = Wanted().known(0, time = 5)
            val server = Server(wanted)
            assertTrue(server.sends(wanted.fresh(0), at))
            val again = wanted.fresh(0)
            if (order == 0) assertFalse(server.sends(again, at))
            if (fails && order == 1) wanted.notSaved(at) else wanted.arrived(at)
            if (order > 0) assertFalse(server.sends(again, at))
            if (!(fails && order == 1)) wanted.saved(at, if (fails) null else 60)
            assertEquals(fails, server.sends(wanted.fresh(0), at), "order $order, fails $fails")
        }
    }

    @Test
    fun `what was lost is not forgotten on a long trip`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0, time = 5)
        val server = Server(wanted)
        assertTrue(server.sends(wanted.fresh(0), at))
        wanted.notSaved(at)
        wanted.forgetFar(500, 0, 10)
        wanted.forgetFar(0, 0, 10)
        assertEquals(1, wanted.fresh(0).lookUp.size)
        wanted.lookedUp(at, 5, keep = false)
        assertTrue(server.sends(wanted.fresh(0), at))
    }

    @Test
    fun `a second copy that comes while the first is saved is not lost`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0, time = 5)
        val server = Server(wanted)
        assertTrue(server.sends(wanted.fresh(0), at))
        assertTrue(wanted.arrived(at))
        assertFalse(wanted.arrived(at))
        wanted.saved(at, 60)
        assertTrue(server.sends(wanted.fresh(0), at))
    }

    @Test
    fun `a change that happens while the older copy is on its way is not missed`() {
        val at = Protocol.pack(0, 0)
        val wanted = Wanted().known(0)
        wanted.fresh(0)
        wanted.changed(at)
        wanted.arrived(at)
        wanted.saved(at, 60)
        assertTrue(at in wanted.fresh(0).chunks)
        wanted.changed(at)
        wanted.answered(at)
        assertTrue(at in wanted.fresh(0).chunks, "nor when the answer was that ours is up to date")
        wanted.answered(at)
        assertFalse(at in wanted.fresh(0).chunks)
    }

    @Test
    fun `rings that are done are skipped, and gone through again when something in them changes`() {
        val wanted = Wanted().known(3, time = 5)
        wanted.fresh(3).chunks.forEach { wanted.answered(it) }
        val at = Protocol.pack(1, 1)
        var looked = 0
        fun asked() = wanted.fresh(3) { looked++; false }.chunks.toList()
        asked()
        looked = 0
        assertEquals(emptyList<Long>(), asked())
        assertEquals(0, looked, "nothing to go through")
        wanted.changed(at)
        assertEquals(listOf(at), asked())
        wanted.arrived(at)
        wanted.saved(at, 9)
        assertEquals(emptyList<Long>(), asked())
        // A step to the side: only the new column is unknown.
        var next: Wanted.Next? = null
        while (next == null) next = wanted.next(1, 0, 3) { false }
        assertEquals((-3..3).map { Protocol.pack(4, it) }.toSet(), next.lookUp.toSet())
        // Asked for less far, moved away and back: what was forgotten is looked up again.
        wanted.forgetFar(100, 0, 1)
        wanted.forgetFar(0, 0, 3)
        assertEquals(49, wanted.fresh(3).lookUp.size)
    }

    @Test
    fun `everything is looked at again when the rules change`() {
        val wanted = Wanted()
        wanted.fresh(1).lookUp.forEach { wanted.lookedUp(it, 5, keep = true) }
        assertEquals(0, wanted.fresh(1).chunks.size)
        wanted.lookAgain()
        assertEquals(9, wanted.fresh(1).lookUp.size)
    }

    private fun written(pos: ChunkPos, sections: Array<Section>, time: Long, overSeen: Boolean) =
        saved.write(pos, sections) { SavedChunk.noteServer(it, time, overSeen) }

    /** A world of three sections with something in them; [cell] counts x + z * 16. */
    private fun world(block: (y: Int, cell: Int) -> BlockState): Array<Section> = Array(COUNT) { s ->
        val blocks = LevelChunkSection(factory)
        for (y in 0 until 16) for (cell in 0 until 256) blocks.setBlockState(cell and 15, y, cell shr 4, block(s * 16 + y, cell), false)
        Section(MIN + s, blocks, null, null)
    }

    internal companion object {
        const val MIN = -4
        const val COUNT = 24

        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        val version: Int get() = SharedConstants.getCurrentVersion().dataVersion().version()
        val biomes by lazy {
            val registry = MappedRegistry(Registries.BIOME, Lifecycle.stable())
            //? if >=26.3 {
            val vanilla = VanillaRegistries.createWorldLookup()
            //?} else {
            /*val vanilla = VanillaRegistries.createLookup()
            *///?}
            vanilla.lookupOrThrow(Registries.BIOME).listElements().forEach { registry.register(it.key(), it.value(), RegistrationInfo.BUILT_IN) }
            registry.freeze()
        }
        val factory: PalettedContainerFactory by lazy { PalettedContainerFactory.create(RegistryAccess.ImmutableRegistryAccess(listOf(biomes)).freeze()) }
        val reader by lazy { ChunkReader(factory, biomes, MIN, COUNT, hasSky = true) }
        val saved by lazy { SavedChunk(factory, MIN, COUNT) }
    }
}
