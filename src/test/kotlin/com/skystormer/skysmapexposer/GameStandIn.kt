package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.serverdata.DiskSpace
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.ServerRange
import com.skystormer.skysmapexposer.terrain.DrawnGround
import com.skystormer.skysmapexposer.terrain.LiveSync
import com.skystormer.skysmapexposer.terrain.SyncTarget
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.VoxyTarget
import com.skystormer.skysmapexposer.terrain.readGround
import me.cortex.voxy.common.config.section.SectionSerializationStorage
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend
import me.cortex.voxy.common.thread.Service
import me.cortex.voxy.common.voxelization.VoxelizedSection
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper
import me.cortex.voxy.common.world.WorldEngine
import me.cortex.voxy.common.world.WorldUpdater
import me.cortex.voxy.common.world.other.Mapper
import me.cortex.voxy.common.world.service.VoxelIngestService
import me.cortex.voxy.commonImpl.VoxyCommon
import me.cortex.voxy.commonImpl.VoxyInstance
import me.cortex.voxy.commonImpl.WorldIdentifier
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientChunkCache
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.registries.Registries
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.dimension.BuiltinDimensionTypes
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.Queue

/**
 * As much of a running game as terrain fills and live sync ask about: a level, which of its chunks are loaded ([loaded]),
 * Voxy itself with its ground in memory, and a map mod that keeps what live sync hands it ([patches]). None of the game
 * is started: its objects are made without their constructors, and only what is asked for is in them.
 */
internal class GameStandIn(folder: Path, url: String = "http://127.0.0.1:1/") : AutoCloseable {

    /** The chunks the server has sent you. */
    val loaded = HashSet<ChunkPos>()

    /** What live sync gave the map mod. */
    val patches = ArrayList<WorldMapLivePatch>()

    private val put = ArrayList<() -> Unit>()
    val level: ClientLevel = bare(ClientLevel::class.java)
    private val identifier = WorldIdentifier(Level.OVERWORLD, 0L, BuiltinDimensionTypes.OVERWORLD)
    private val voxy = object : VoxyInstance() {
        override fun createStorage(identifier: WorldIdentifier) = SectionSerializationStorage(MemoryStorageBackend(1))
    }

    val records = ServerRecords(folder.resolve("records"))
    val session: Session = Session::class.java.getDeclaredConstructor(Config.Server::class.java, ServerRecords::class.java)
        .apply { isAccessible = true }.newInstance(Config.Server(listOf("test"), url, mapOf(OVERWORLD to "world")), records)
    val target: VoxyTarget = targetOf(identifier)
    val sync: SyncTarget get() = target.sync(session, OVERWORLD)
    val engine: WorldEngine = voxy.getOrCreate(identifier)!!

    init {
        val chunks = bare(Chunks::class.java)
        chunks.loaded = loaded
        chunks.chunk = bare(LevelChunk::class.java)
        set(level, field(ClientLevel::class.java, ClientChunkCache::class.java), chunks)
        set(level, Level::class.java.getDeclaredField("dimension"), Level.OVERWORLD)
        val game = bare(Minecraft::class.java)
        set(game, field(Minecraft::class.java, ClientLevel::class.java), level)
        swap(field(Minecraft::class.java, Minecraft::class.java), game)
        swap(VoxyCommon::class.java.getDeclaredField("INSTANCE"), voxy)
        // Not the field itself: it is final.
        val adapter = MapMods::class.java.getDeclaredField("adapter\$delegate").apply { isAccessible = true }.get(null)
        val value = adapter.javaClass.getDeclaredField("_value").apply { isAccessible = true }
        val was = value.get(adapter)
        put += { value.set(adapter, was) }
        value.set(adapter, mapMod())
        LiveSync.playerChunkX = 0
        LiveSync.playerChunkZ = 0
        LiveSync.syncRadius = 0
        LiveSync.gameBusy = false
        TerrainFill.liveDimension = OVERWORLD
        TerrainFill.livePlayerChunkX = 0
        TerrainFill.livePlayerChunkZ = 0
        put += {
            TerrainFill.liveDimension = null
            LiveSync.syncRadius = Config.voxySyncRadius
        }
    }

    private fun targetOf(world: WorldIdentifier) = VoxyTarget::class.java.declaredConstructors.first { it.parameterCount == 5 }
        .apply { isAccessible = true }.newInstance(world, MIN_Y, HEIGHT, true, 1) as VoxyTarget

    /** Voxy for the world with this [seed], which it does not have open. */
    fun targetOf(seed: Long): VoxyTarget = targetOf(WorldIdentifier(Level.OVERWORLD, seed, BuiltinDimensionTypes.OVERWORLD))

    /** The same for live sync. */
    fun syncOf(seed: Long): SyncTarget = targetOf(seed).sync(session, OVERWORLD)

    /** The drive has this many bytes free, as last asked. */
    fun driveHas(free: Long) = (ServerData::class.java.getDeclaredField("disk").apply { isAccessible = true }.get(null) as DiskSpace).note(free)

    private fun mapMod(): MapAdapter = Proxy.newProxyInstance(MapAdapter::class.java.classLoader, arrayOf(MapAdapter::class.java), InvocationHandler { _, method, args ->
        when {
            method.name == "enqueueLiveSync" -> patches.add(args[0] as WorldMapLivePatch)
            method.returnType == Boolean::class.javaPrimitiveType -> false
            else -> null
        }
    }) as MapAdapter

    /** How many sections Voxy was given and has not taken in. */
    val inLine: Int get() = line().size

    private fun line() = VoxelIngestService::class.java.getDeclaredField("ingestQueue").apply { isAccessible = true }.get(voxy.ingestService) as Queue<*>

    /**
     * Has Voxy take in all it was given. Not by its own way of doing it: that reads parts of the game that are only open
     * to it once it is loaded as a mod.
     */
    fun settle() {
        val service = voxy.ingestService
        val queue = line()
        while (true) {
            val given = queue.poll() ?: break
            val parts = given.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.map { it.apply { isAccessible = true }.get(given) }
            val (x, y, z) = parts.filterIsInstance<Int>()
            takeIn(parts.filterIsInstance<LevelChunkSection>().single(), x, y, z)
        }
        (VoxelIngestService::class.java.getDeclaredField("service").apply { isAccessible = true }.get(service) as Service).drain()
        while (voxy.serviceManager.tryRunAJob() == 0) Unit
    }

    private fun takeIn(from: LevelChunkSection, x: Int, y: Int, z: Int) {
        val section = VoxelizedSection.createEmpty().setPosition(x, y, z)
        val plains = TestGround.registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS)
        var solid = 0
        for (by in 0 until 16) for (bz in 0 until 16) for (bx in 0 until 16) {
            val state = from.getBlockState(bx, by, bz)
            if (!state.isAir) solid++
            section.section[(by * 16 + bz) * 16 + bx] = engine.mapper.getBaseId(15, state, plains)
        }
        section.lvl0NonAirCount = solid
        WorldVoxilizedSectionMipper.mipSection(section, engine.mapper)
        WorldUpdater.insertUpdate(engine, section)
    }

    /** What Voxy has of a chunk, once it has taken everything in. */
    fun ground(x: Int, z: Int): LongArray {
        settle()
        return readGround(engine, ChunkPos(x, z), MIN_Y, HEIGHT)
    }

    /** The block Voxy has at [x], [y], [z] of the world. */
    fun block(x: Int, y: Int, z: Int, ground: LongArray = ground(x shr 4, z shr 4)): Block =
        ground[DrawnGround.cell(x and 15, y - MIN_Y, z and 15)].let { if (Mapper.isAir(it)) Blocks.AIR else engine.mapper.getBlockStateFromBlockId(Mapper.getBlockId(it)).block }

    /** The height of the highest block Voxy has in a column, or null with nothing there. */
    fun top(x: Int, z: Int, ground: LongArray = ground(x shr 4, z shr 4)): Int? =
        (HEIGHT - 1 downTo 0).firstOrNull { !Mapper.isAir(ground[DrawnGround.cell(x and 15, it, z and 15)]) }?.let { it + MIN_Y }

    /** The server sends its own land for [mods], [reach] chunks around you. */
    fun serverSends(reach: Int, vararg mods: String) {
        ServerData::class.java.getDeclaredField("range").apply { isAccessible = true }.set(null, ServerRange(OVERWORLD, 0, 0, reach, mods.toSet()))
        put += { ServerData::class.java.getDeclaredField("range").apply { isAccessible = true }.set(null, null) }
    }

    override fun close() {
        put.asReversed().forEach { it() }
        // Its own way of stopping waits for threads it does not have.
        VoxyInstance::class.java.getDeclaredField("isRunning").apply { isAccessible = true }.setBoolean(voxy, false)
        records.io.shutdown()
        // Or the folder is deleted from under the last saves.
        records.io.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Puts [value] in a static field until this is closed. */
    private fun swap(field: Field, value: Any?) {
        val (base, at) = unsafe.staticFieldBase(field) to unsafe.staticFieldOffset(field)
        val was = unsafe.getObjectVolatile(base, at)
        put += { unsafe.putObjectVolatile(base, at, was) }
        unsafe.putObjectVolatile(base, at, value)
    }

    /** The game's chunks: [loaded] tells which there are. */
    private class Chunks(level: ClientLevel) : ClientChunkCache(level, 2) {
        lateinit var loaded: Set<ChunkPos>
        lateinit var chunk: LevelChunk
        override fun getChunk(x: Int, z: Int, status: ChunkStatus, load: Boolean): LevelChunk? = chunk.takeIf { ChunkPos(x, z) in loaded }
        override fun hasChunk(x: Int, z: Int): Boolean = ChunkPos(x, z) in loaded
    }

    companion object {
        const val OVERWORLD = "minecraft:overworld"
        const val MIN_Y = -64
        const val HEIGHT = 128

        private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

        @Suppress("UNCHECKED_CAST")
        private fun <T> bare(type: Class<T>): T = unsafe.allocateInstance(type) as T

        /** The one field of [owner] that holds a [type]: a static one if it holds itself. */
        private fun field(owner: Class<*>, type: Class<*>): Field =
            owner.declaredFields.first { it.type == type && Modifier.isStatic(it.modifiers) == (owner == type) }

        private fun set(on: Any, field: Field, value: Any?) = unsafe.putObjectVolatile(on, unsafe.objectFieldOffset(field), value)
    }
}
