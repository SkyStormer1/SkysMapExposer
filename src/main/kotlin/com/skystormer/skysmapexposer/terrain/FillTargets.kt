package com.skystormer.skysmapexposer.terrain

import com.seibel.distanthorizons.api.DhApi
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper
import com.skystormer.skysmapexposer.Ui
import de.johni0702.minecraft.bobby.FakeChunkManager
import de.johni0702.minecraft.bobby.FakeChunkStorage
import de.johni0702.minecraft.bobby.ext.ClientChunkCacheExt
import me.cortex.voxy.common.world.WorldSection
import me.cortex.voxy.common.world.other.Mapper
import me.cortex.voxy.common.world.service.VoxelIngestService
import me.cortex.voxy.commonImpl.VoxyCommon
import me.cortex.voxy.commonImpl.WorldIdentifier
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtOps
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import net.minecraft.world.level.chunk.UpgradeData
import net.minecraft.world.ticks.LevelChunkTicks
import java.util.concurrent.TimeUnit

/**
 * Somewhere rebuilt chunks go: Bobby, Voxy or Distant Horizons. Each is touched only when that mod
 * is installed (its classes are compiled against, never shipped), and each only gets chunks it
 * has nothing better for.
 */
interface FillTarget {
    val name: String

    /**
     * Whether this chunk should be built for this mod: never over real data. Throws when the mod
     * cannot say what it has (the fill then drops it, with the reason); not knowing is never "nothing".
     * Called off the client thread.
     */
    fun wants(pos: ChunkPos): Boolean

    /** Of [positions], the ones [wants] says yes to; a mod may ask about them all at once. Called off the client thread. */
    fun wanted(positions: List<ChunkPos>): Set<ChunkPos> = positions.filterTo(HashSet()) { wants(it) }

    /**
     * The work on a chunk that needs nothing of the mod's (turning it into the mod's own form), done
     * on a rebuilding thread, several at once, before [accept]. Must not touch the mod itself.
     */
    fun prepare(chunk: BuiltChunk): Any? = null

    /** Hands one chunk over, with what [prepare] made of it. Called off the client thread, one chunk at a time. */
    fun accept(chunk: BuiltChunk, prepared: Any?)

    /** Whether the mod is still working through what it was given, so the fill should wait. */
    fun busy(): Boolean = false

    /** After each small area; [last] once more when the fill is over, so what it wrote last shows too. */
    fun afterBatch(last: Boolean = false) {}

    /** Once the fill is over, however it ended, dropped or not: let go of what it held for the fill. */
    fun finished() {}

    companion object {
        /** Whether [mod] is here to be filled or kept in sync. Never Voxy on 26.4: it has no 26.4 build yet, and nothing may touch another version's. */
        fun isInstalled(mod: String): Boolean {
            //? if >=26.4 {
            /*if (mod == "voxy") return false
            *///?}
            return FabricLoader.getInstance().isModLoaded(mod)
        }

        /** The installed mods switched on in the settings. */
        fun chosen(): List<String> = installed().filter { it !in Config.fillOff }

        /** The installed mods' names, for the settings screen. */
        fun installed(): List<String> = buildList {
            if (isInstalled("bobby")) add("Bobby")
            if (isInstalled("voxy")) add("Voxy")
            if (isInstalled("distanthorizons")) add("Distant Horizons")
        }

        /**
         * The targets ready in [level] right now, with a note for each installed one that is not.
         * Call on the client thread. Each mod is asked itself whether it already has a chunk.
         */
        fun ready(level: ClientLevel, factory: PalettedContainerFactory): Pair<List<FillTarget>, List<String>> {
            val targets = ArrayList<FillTarget>()
            val notes = ArrayList<String>()
            val chosen = chosen()
            if ("Bobby" in chosen) BobbyTarget.create(level, factory).fold({ targets += it }, { notes += "Bobby: ${it.message}" })
            if ("Voxy" in chosen) VoxyTarget.create(level).fold({ targets += it }, { notes += "Voxy: ${it.message}" })
            if ("Distant Horizons" in chosen) DhTarget.create(level).fold({ targets += it }, { notes += "Distant Horizons: ${it.message}" })
            return targets to notes
        }
    }
}

/**
 * Bobby: chunks go through Bobby's own storage, the same object Bobby saves to, so its region
 * files are never written behind its back. Only chunks Bobby has nothing saved for are written; a
 * chunk you later load for real replaces ours as usual. Chunks carry a [MARKER] tag.
 */
class BobbyTarget private constructor(
    private val level: ClientLevel,
    private val manager: FakeChunkManager,
    private val storage: FakeChunkStorage,
    private val factory: PalettedContainerFactory,
) : FillTarget {
    override val name = "Bobby"
    private var lastReload = 0L

    /** The session the fill is for: a chunk finished after you left notes nothing in the next one. */
    private val session = Session.current

    override fun wants(pos: ChunkPos): Boolean = pos in wanted(listOf(pos))

    /**
     * Every chunk's saved copy asked for at once: Bobby reads them on its own thread. Read as saved, not with Bobby's
     * loadTag: that says there is nothing where a chunk was saved by another Minecraft version, and what you explored
     * then would be written over.
     */
    override fun wanted(positions: List<ChunkPos>): Set<ChunkPos> {
        val version = SharedConstants.getCurrentVersion().dataVersion().version()
        val asked = positions.map { it to storage.read(it) }
        return asked.filter { (_, saved) -> mayFill(saved.get(30, TimeUnit.SECONDS).orElse(null), version) }.mapTo(HashSet()) { it.first }
    }

    override fun prepare(chunk: BuiltChunk): Any = tag(chunk)

    override fun accept(chunk: BuiltChunk, prepared: Any?) {
        storage.save(chunk.pos, prepared as CompoundTag)
        // Its biomes are guessed from BlueMap's colours, and Bobby shows the chunk to your map as if
        // the server sent it: noted, so the map says "(guessed)" until you go there yourself.
        session?.let { DownloadedGuesses.note(it, MapExposerClient.dimensionOf(level), listOf(chunk.pos.x() to chunk.pos.z())) }
    }

    override fun afterBatch(last: Boolean) {
        // Shows what was just written, near you, without waiting for you to move. At most every 5 s
        // while filling, as each reload reads Bobby's files again; the [last] one never waits, or the
        // chunks of a batch just before it would show only when Bobby next reloads by itself.
        val now = System.currentTimeMillis()
        if (!last && now - lastReload < 5_000L) return
        lastReload = now
        // Only into the level this was made for: by the time the task runs, you may have left it
        // or changed dimension, and its manager would load into a world that is gone.
        Minecraft.getInstance().execute { if (Minecraft.getInstance().level === level) manager.loadMissingChunksFromCache() }
    }

    private fun tag(chunk: BuiltChunk): CompoundTag {
        val root = CompoundTag()
        root.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version())
        root.putInt("xPos", chunk.pos.x())
        root.putInt("yPos", chunk.minSectionY)
        root.putInt("zPos", chunk.pos.z())
        root.putBoolean("isLightOn", true)
        root.putString("Status", "full")
        root.putBoolean(MARKER, true)
        val sections = ListTag()
        val blockCodec = factory.blockStatesContainerCodec()
        val biomeCodec = factory.biomeContainerCodec()
        for (i in chunk.sections.indices) {
            val section = CompoundTag()
            section.putByte("Y", (chunk.minSectionY + i).toByte())
            section.put("block_states", blockCodec.encodeStart(NbtOps.INSTANCE, chunk.sections[i].states).getOrThrow())
            section.put("biomes", biomeCodec.encodeStart(NbtOps.INSTANCE, chunk.sections[i].biomes).getOrThrow())
            if (!chunk.blockLight[i].isEmpty) section.putByteArray("BlockLight", chunk.blockLight[i].data)
            if (!chunk.skyLight[i].isEmpty) section.putByteArray("SkyLight", chunk.skyLight[i].data)
            sections.add(section)
        }
        // Open sky over the top of the world.
        val above = CompoundTag()
        above.putByte("Y", (chunk.minSectionY + chunk.sections.size).toByte())
        above.putByteArray("SkyLight", ByteArray(2048) { 0xFF.toByte() })
        sections.add(above)
        root.put("sections", sections)
        root.put("block_entities", ListTag())
        return root
    }

    companion object {
        /** Marks a chunk this mod made, so other tools can tell it from a real one. */
        const val MARKER = "skysmapexposer_bluemap"

        fun isOurs(saved: CompoundTag): Boolean = saved.getBooleanOr(MARKER, false)

        /** Whether a fill may write where [saved] is: nothing, or a chunk of ours that Bobby can't show, as another version than [version] made it. */
        internal fun mayFill(saved: CompoundTag?, version: Int): Boolean =
            saved == null || (isOurs(saved) && saved.getIntOr("DataVersion", 0) != version)

        fun create(level: ClientLevel, factory: PalettedContainerFactory): Result<FillTarget> {
            val manager = (level.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager()
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.not_active_in_this")))
            val storage = manager.storage
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.its_dynamic_multi_world")))
            return Result.success(BobbyTarget(level, manager, storage, factory))
        }
    }
}

/**
 * Voxy: each section goes straight into Voxy's own ingest, with the light BlueMap drew. A chunk is
 * only filled when Voxy has nothing but air for it: Voxy keeps the world in 32-block cubes, and the
 * chunk's quarter of each is looked at.
 */
class VoxyTarget private constructor(
    private val world: WorldIdentifier,
    private val minY: Int,
    private val height: Int,
) : FillTarget {
    override val name = "Voxy"
    @Volatile private var closed = false

    fun close() {
        closed = true
    }

    override fun wants(pos: ChunkPos): Boolean {
        if (closed) return false
        val bit = ((pos.z() and 1) shl 1) or (pos.x() and 1)
        return (wantsSectionColumn(pos.x() shr 1, pos.z() shr 1) and (1 shl bit)) != 0
    }

    /**
     * Returns a 4-bit mask (`bit = ((z and 1) shl 1) or (x and 1)`) of the chunks inside the 2×2
     * Voxy section column ([sectionX], [sectionZ]) that are completely air. Acquires each 32-block
     * cube once instead of four times.
     */
    fun wantsSectionColumn(sectionX: Int, sectionZ: Int): Int {
        if (closed) return 0
        // Voxy's world not loaded is not knowing what it has, never "nothing".
        val engine = world.nullable ?: throw IllegalStateException(Ui.text("skysmapexposer.fill.cant_tell_what_it_has"))
        var emptyMask = ALL_FOUR
        for (cubeY in Math.floorDiv(minY, 32)..Math.floorDiv(minY + height - 1, 32)) {
            if (closed) return 0
            val cube = engine.acquireIfExists(0, sectionX, cubeY, sectionZ) ?: continue
            try {
                if (cube.nonEmptyBlockCount == 0) continue
                val data = cube._unsafeGetRawDataArray()
                for (q in 0 until 4) {
                    val bit = 1 shl q
                    if ((emptyMask and bit) == 0) continue
                    val offsetX = (q and 1) * 16
                    val offsetZ = (q shr 1) * 16
                    loop@ for (y in 0 until 32) for (z in offsetZ until offsetZ + 16) for (x in offsetX until offsetX + 16) {
                        if (!Mapper.isAir(data[WorldSection.getIndex(x, y, z)])) {
                            emptyMask = emptyMask and bit.inv()
                            break@loop
                        }
                    }
                }
                if (emptyMask == 0) return 0
            } finally {
                cube.release()
            }
        }
        return emptyMask
    }

    override fun accept(chunk: BuiltChunk, prepared: Any?) {
        accept(chunk, clearAboveMaxSectionY = null, emptySection = null, replaceExisting = false)
    }

    /**
     * Ingests [chunk] into Voxy, returning `true` only if the target is still open and every
     * required section (including any clearing sections when upgrading/downgrading quality) was
     * accepted by [VoxelIngestService.rawIngest].
     */
    fun accept(
        chunk: BuiltChunk,
        clearAboveMaxSectionY: Int? = null,
        emptySection: LevelChunkSection? = null,
        replaceExisting: Boolean = false,
    ): Boolean {
        if (closed || world.nullable == null) return false
        // Submit the replacement terrain before clearing any old sections. If Voxy rejects the
        // new data, retain the old sections and let the next sync retry the chunk.
        for (i in chunk.sections.indices) {
            if (closed) return false
            val section = chunk.sections[i]
            if (section.hasOnlyAir() && chunk.blockLight[i].isEmpty) continue
            if (!VoxelIngestService.rawIngest(
                    world, section, chunk.pos.x(), chunk.minSectionY + i, chunk.pos.z(),
                    chunk.blockLight[i], chunk.skyLight[i],
                )
            ) {
                return false
            }
        }
        if (replaceExisting && emptySection != null) {
            val minSy = chunk.minSectionY
            val maxSy = maxOf(minSy + height / 16 - 1, clearAboveMaxSectionY ?: Int.MIN_VALUE)
            for (sy in minSy..maxSy) {
                if (closed) return false
                val idx = sy - minSy
                if (idx in chunk.sections.indices && (!chunk.sections[idx].hasOnlyAir() || !chunk.blockLight[idx].isEmpty)) continue
                if (!VoxelIngestService.rawIngest(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)) return false
            }
            return true
        }
        if (clearAboveMaxSectionY != null && emptySection != null) {
            val newMaxSy = chunk.minSectionY + maxOf(chunk.maxOccupiedSection, -1)
            for (sy in (newMaxSy + 1)..clearAboveMaxSectionY) {
                if (closed) return false
                if (!VoxelIngestService.rawIngest(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)) {
                    return false
                }
            }
        }
        return true
    }

    override fun busy(): Boolean = ingestQueueSize() > 2_000

    companion object {
        private const val ALL_FOUR = 0b1111
        private val EMPTY_BLOCK_LIGHT = DataLayer()
        private val FULL_SKY_LIGHT = DataLayer(ByteArray(2048) { 0xFF.toByte() })

        fun ingestQueueSize(): Int = VoxyCommon.getInstance()?.ingestService?.taskCount ?: 0

        fun create(level: ClientLevel): Result<VoxyTarget> {
            if (!VoxyCommon.isAvailable() || VoxyCommon.getInstance() == null) {
                return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.switched_off_in_its")))
            }
            val world = WorldIdentifier.of(level) ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_no_world_open")))
            return Result.success(VoxyTarget(world, level.minY, level.height))
        }
    }
}

/**
 * Distant Horizons: each chunk is handed to its API as a chunk of the level you are in, which DH
 * turns into its own far-away terrain as if the chunk had been loaded.
 */
class DhTarget private constructor(
    private val level: ClientLevel,
    private val wrapper: IDhApiLevelWrapper,
) : FillTarget {
    override val name = "Distant Horizons"

    /**
     * DH's own cache of what it has, for this fill. DH answers no question about its terrain without
     * one ("Missing cache"), so without it every chunk looked empty and was built again on each run.
     */
    private val cache = DhApi.Delayed.terrainRepo.createSoftCache()
    private var saidNotRead = false

    /**
     * Only where DH has nothing but air for the chunk, and never a chunk you have loaded: DH takes
     * those in itself, but not at once, and until then it has nothing for them either.
     */
    override fun wants(pos: ChunkPos): Boolean {
        // Found in game: just after joining, the chunks around you were filled over.
        if (level.chunkSource.hasChunk(pos.x(), pos.z())) return false
        val result = DhApi.Delayed.terrainRepo.getAllTerrainDataAtChunkPos(wrapper, pos.x(), pos.z(), cache)
        if (!result.success) {
            // DH could not read this place (its file, or too busy): not knowing, never "nothing". Left alone,
            // as DH may have what you explored there, and the fill goes on elsewhere.
            if (result.message?.startsWith(DH_COULD_NOT_READ) == true) {
                if (!saidNotRead) Log.warn("Distant Horizons could not read what it has at chunk {}, {}: places like it are left out of this fill", pos.x(), pos.z())
                saidNotRead = true
                return false
            }
            // Any other failure (no world loaded yet, cancelled): the fill drops DH and says why.
            Log.warn("Distant Horizons could not say what it has at chunk {}, {}: {}", pos.x(), pos.z(), result.message)
            throw IllegalStateException(Ui.text("skysmapexposer.fill.cant_tell_what_it_has"))
        }
        // Succeeding with no columns is how DH says it has nothing there ("No data found.").
        val columns = result.payload ?: return true
        for (row in columns) for (column in row ?: continue) for (point in column ?: continue) {
            if (point != null && !point.blockStateWrapper.isAir) return false
        }
        return true
    }

    override fun finished() {
        cache.close()
    }

    /** DH keeps the chunk it is given, so it gets its own copy of the sections, made on a rebuilding thread. */
    override fun prepare(chunk: BuiltChunk): Any {
        val sections = Array(chunk.sections.size) { chunk.sections[it].copy() }
        return LevelChunk(level, chunk.pos, UpgradeData.EMPTY, LevelChunkTicks(), LevelChunkTicks(), 0L, sections, null, null)
    }

    override fun accept(chunk: BuiltChunk, prepared: Any?) {
        val result = DhApi.Delayed.terrainRepo.overwriteChunkDataAsync(wrapper, arrayOf<Any>(prepared as LevelChunk, level))
        if (!result.success) throw IllegalStateException(result.message)
    }

    companion object {
        /** How DH begins its failure for a place it could not read, found in the code of 3.3.3, 3.3.4 and 3.4.1. */
        private const val DH_COULD_NOT_READ = "Unable to find/generate any data"

        fun create(level: ClientLevel): Result<FillTarget> {
            val proxy = DhApi.Delayed.worldProxy
            if (proxy == null || !proxy.worldLoaded()) return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_no_world_loaded")))
            val wrapper = proxy.allLoadedLevelWrappers.firstOrNull { it.wrappedMcObject === level }
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_not_loaded_this")))
            return Result.success(DhTarget(level, wrapper))
        }
    }
}
