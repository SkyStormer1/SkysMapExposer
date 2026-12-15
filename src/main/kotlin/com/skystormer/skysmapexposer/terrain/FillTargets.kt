package com.skystormer.skysmapexposer.terrain

import com.seibel.distanthorizons.api.DhApi
import com.skystormer.skysmapexposer.Config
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

    /** Whether this chunk should be built for this mod: never over real data. Called off the client thread. */
    fun wants(pos: ChunkPos): Boolean

    /** Hands one chunk over. Called off the client thread. */
    fun accept(chunk: BuiltChunk)

    /** Whether the mod is still working through what it was given, so the fill should wait. */
    fun busy(): Boolean = false

    /** After each small area. */
    fun afterBatch() {}

    /** Stops accepting further chunks cleanly when leaving a world. */
    fun close() {}

    companion object {
        fun isInstalled(mod: String): Boolean = FabricLoader.getInstance().isModLoaded(mod)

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
    private val manager: FakeChunkManager,
    private val storage: FakeChunkStorage,
    private val factory: PalettedContainerFactory,
) : FillTarget {
    override val name = "Bobby"
    private var lastReload = 0L

    override fun wants(pos: ChunkPos): Boolean =
        storage.loadTag(pos).get(30, TimeUnit.SECONDS).isEmpty

    override fun accept(chunk: BuiltChunk) = storage.save(chunk.pos, tag(chunk))

    override fun afterBatch() {
        // Shows what was just written, near you, without waiting for you to move.
        val now = System.currentTimeMillis()
        if (now - lastReload < 5_000L) return
        lastReload = now
        Minecraft.getInstance().execute { manager.loadMissingChunksFromCache() }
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

        fun create(level: ClientLevel, factory: PalettedContainerFactory): Result<FillTarget> {
            val manager = (level.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager()
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.not_active_in_this")))
            val storage = manager.storage
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.its_dynamic_multi_world")))
            return Result.success(BobbyTarget(manager, storage, factory))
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
    private val ingestLock = Any()
    @Volatile private var closed = false

    override fun close() {
        synchronized(ingestLock) { closed = true }
    }

    override fun wants(pos: ChunkPos): Boolean {
        val mask = wantsSectionColumn(pos.x() shr 1, pos.z() shr 1)
        val bit = ((pos.z() and 1) shl 1) or (pos.x() and 1)
        return (mask and (1 shl bit)) != 0
    }

    /**
     * Checks Voxy's 32×32 column ([sectionX], [sectionZ]) once per Y-cube and returns a 4-bit mask
     * (`(dz shl 1) or dx`) of sub-chunks that contain only air. Four times fewer RocksDB lookups
     * than [wants] per chunk.
     */
    fun wantsSectionColumn(sectionX: Int, sectionZ: Int): Int {
        val engine = world.nullable ?: return ALL_FOUR
        var mask = ALL_FOUR
        for (cubeY in Math.floorDiv(minY, 32)..Math.floorDiv(minY + height - 1, 32)) {
            if (mask == 0) return 0
            val cube = engine.acquireIfExists(0, sectionX, cubeY, sectionZ) ?: continue
            try {
                if (cube.nonEmptyBlockCount == 0) continue
                val data = cube._unsafeGetRawDataArray()
                for (dz in 0..1) for (dx in 0..1) {
                    val bit = (dz shl 1) or dx
                    if ((mask and (1 shl bit)) == 0) continue
                    val ox = dx * 16
                    val oz = dz * 16
                    var foundSolid = false
                    for (y in 0 until 32) {
                        for (z in oz until oz + 16) for (x in ox until ox + 16) {
                            if (!Mapper.isAir(data[WorldSection.getIndex(x, y, z)])) {
                                foundSolid = true
                                break
                            }
                        }
                        if (foundSolid) break
                    }
                    if (foundSolid) mask = mask and (1 shl bit).inv()
                }
            } finally {
                cube.release()
            }
        }
        return mask
    }

    override fun accept(chunk: BuiltChunk) = accept(chunk, null, null)

    /**
     * Checks which 16×16×16 sections of chunk ([cx], [cz]) currently contain any non-air voxels in
     * Voxy's 32-block cubes, so [accept] can clear every obsolete section when replacing terrain.
     */
    private fun existingNonAirSections(cx: Int, cz: Int, minSectionY: Int, sectionCount: Int): BooleanArray {
        val occupied = BooleanArray(sectionCount)
        val engine = world.nullable ?: return occupied
        val sectionX = cx shr 1
        val sectionZ = cz shr 1
        val ox = (cx and 1) * 16
        val oz = (cz and 1) * 16
        val minCubeY = Math.floorDiv(minSectionY, 2)
        val maxCubeY = Math.floorDiv(minSectionY + sectionCount - 1, 2)
        for (cubeY in minCubeY..maxCubeY) {
            val cube = engine.acquireIfExists(0, sectionX, cubeY, sectionZ) ?: continue
            try {
                if (cube.nonEmptyBlockCount == 0) continue
                val data = cube._unsafeGetRawDataArray()
                for (dy in 0..1) {
                    val sy = cubeY * 2 + dy
                    val idx = sy - minSectionY
                    if (idx !in 0 until sectionCount) continue
                    val oy = dy * 16
                    var found = false
                    for (y in oy until oy + 16) {
                        for (z in oz until oz + 16) for (x in ox until ox + 16) {
                            if (!Mapper.isAir(data[WorldSection.getIndex(x, y, z)])) {
                                found = true
                                break
                            }
                        }
                        if (found) break
                    }
                    if (found) occupied[idx] = true
                }
            } finally {
                cube.release()
            }
        }
        return occupied
    }

    /**
     * Ingests occupied sections of [chunk] into Voxy, optionally clearing sections up to
     * [clearAboveMaxSectionY] or clearing every previously occupied section when [replaceExisting]
     * is true (used for quality upgrades, downgrades, and replacing stale voxels).
     */
    fun accept(
        chunk: BuiltChunk,
        clearAboveMaxSectionY: Int?,
        emptySection: LevelChunkSection?,
        replaceExisting: Boolean = false,
    ) {
        synchronized(ingestLock) {
            if (closed) return
            val from = chunk.minOccupiedSection.coerceAtLeast(0)
            val to = chunk.maxOccupiedSection.coerceAtMost(chunk.sections.lastIndex)
            if (replaceExisting && emptySection != null) {
                val existingOccupied = existingNonAirSections(chunk.pos.x(), chunk.pos.z(), chunk.minSectionY, chunk.sections.size)
                val newMaxSy = chunk.minSectionY + maxOf(chunk.maxOccupiedSection, -1)
                for (i in chunk.sections.indices) {
                    val section = chunk.sections[i]
                    val hasNew = i in from..to && !(section.hasOnlyAir() && chunk.blockLight[i].isEmpty)
                    val sy = chunk.minSectionY + i
                    if (hasNew) {
                        VoxelIngestService.rawIngest(
                            world, section, chunk.pos.x(), sy, chunk.pos.z(),
                            chunk.blockLight[i], chunk.skyLight[i],
                        )
                    } else if (existingOccupied[i] || (clearAboveMaxSectionY != null && sy in (newMaxSy + 1)..clearAboveMaxSectionY)) {
                        VoxelIngestService.rawIngest(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)
                    }
                }
                return
            }
            for (i in from..to) {
                val section = chunk.sections[i]
                if (section.hasOnlyAir() && chunk.blockLight[i].isEmpty) continue
                VoxelIngestService.rawIngest(
                    world, section, chunk.pos.x(), chunk.minSectionY + i, chunk.pos.z(),
                    chunk.blockLight[i], chunk.skyLight[i],
                )
            }
            if (clearAboveMaxSectionY != null && emptySection != null) {
                val newMaxSy = chunk.minSectionY + maxOf(chunk.maxOccupiedSection, -1)
                for (sy in (newMaxSy + 1)..clearAboveMaxSectionY) {
                    VoxelIngestService.rawIngest(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)
                }
            }
        }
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
     * Only where DH has nothing but air for the chunk, and never a chunk you have loaded: DH takes
     * those in itself, but not at once, and until then it has nothing for them either.
     */
    override fun wants(pos: ChunkPos): Boolean {
        // Found in game: just after joining, the chunks around you were filled over.
        if (level.chunkSource.hasChunk(pos.x(), pos.z())) return false
        val result = DhApi.Delayed.terrainRepo.getAllTerrainDataAtChunkPos(wrapper, pos.x(), pos.z(), null)
        val columns = result.payload ?: return true
        if (!result.success) return true
        for (row in columns) for (column in row ?: continue) for (point in column ?: continue) {
            if (point != null && !point.blockStateWrapper.isAir) return false
        }
        return true
    }

    override fun accept(chunk: BuiltChunk) {
        val sections = Array(chunk.sections.size) { chunk.sections[it].copy() }
        val levelChunk = LevelChunk(level, chunk.pos, UpgradeData.EMPTY, LevelChunkTicks(), LevelChunkTicks(), 0L, sections, null, null)
        val result = DhApi.Delayed.terrainRepo.overwriteChunkDataAsync(wrapper, arrayOf<Any>(levelChunk, level))
        if (!result.success) throw IllegalStateException(result.message)
    }

    companion object {
        fun create(level: ClientLevel): Result<FillTarget> {
            val proxy = DhApi.Delayed.worldProxy
            if (proxy == null || !proxy.worldLoaded()) return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_no_world_loaded")))
            val wrapper = proxy.allLoadedLevelWrappers.firstOrNull { it.wrappedMcObject === level }
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_not_loaded_this")))
            return Result.success(DhTarget(level, wrapper))
        }
    }
}
