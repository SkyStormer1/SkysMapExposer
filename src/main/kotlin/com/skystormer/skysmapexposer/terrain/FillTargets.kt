package com.skystormer.skysmapexposer.terrain

import com.seibel.distanthorizons.api.DhApi
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.serverdata.Origin
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.SavedChunk
import com.skystormer.skysmapexposer.serverdata.Section
import com.seibel.distanthorizons.api.interfaces.data.IDhApiTerrainDataCache
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper
import com.seibel.distanthorizons.core.api.internal.SharedApi
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector
import com.seibel.distanthorizons.core.pos.DhChunkPos
import com.seibel.distanthorizons.core.world.DhClientWorld
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper
import com.skystormer.skysmapexposer.Ui
import de.johni0702.minecraft.bobby.ChunkSerializer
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
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import net.minecraft.world.level.chunk.UpgradeData
import net.minecraft.world.ticks.LevelChunkTicks
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.function.Supplier
import com.seibel.distanthorizons.core.config.Config as DhConfig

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

    /** Asks the mod what [accept] has to know first and may take a while to find out. Called right before it, but not while the game may wait. */
    fun askFirst(chunk: BuiltChunk, prepared: Any?) {}

    /**
     * Hands one chunk over, with what [prepare] made of it. Called off the client thread, one chunk at a time. The game may
     * wait for it ([giveUnlessSeen]), so what is slow goes in [askFirst].
     */
    fun accept(chunk: BuiltChunk, prepared: Any?)

    /** Whether the mod is still working through what it was given, so the fill should wait. */
    fun busy(): Boolean = false

    /** After each small area; [last] once more when the fill is over, so what it wrote last shows too. */
    fun afterBatch(last: Boolean = false) {}

    /** Once the fill is over, however it ended, dropped or not: let go of what it held for the fill. */
    fun finished() {}

    companion object {
        /**
         * Has [give] hand a chunk over, unless [leaveAlone] says you have been there. [visits] is locked for both: the real
         * chunk is noted there as it comes, so it always reaches the mod after ours, never before. The client thread notes
         * that and may wait here, so what is slow goes in [askFirst].
         */
        internal inline fun giveUnlessSeen(visits: Any, askFirst: () -> Unit, leaveAlone: () -> Boolean, give: () -> Unit): Boolean {
            askFirst()
            return synchronized(visits) {
                if (leaveAlone()) false else true.also { give() }
            }
        }

        /** Whether [mod] is here to be filled or kept in sync. Never Voxy on 26.4: it has no 26.4 build yet, and nothing may touch another version's. */
        fun isInstalled(mod: String): Boolean {
            //? if >=26.4 {
            /*if (mod == "voxy") return false
            *///?}
            return FabricLoader.getInstance().isModLoaded(mod)
        }

        /** The installed mods ticked in the settings. */
        fun chosen(): List<String> = installed().filter { it in Config.farTerrain }

        /** The installed mods' names, for the settings screen. */
        fun installed(): List<String> = buildList {
            if (isInstalled("bobby")) add("Bobby")
            if (isInstalled("voxy")) add("Voxy")
            if (isInstalled("distanthorizons")) add("Distant Horizons")
        }

        /** Has [create] open a mod; one of a version this does not fit is no more than one that can't be opened. */
        internal inline fun <T> opening(create: () -> Result<T>): Result<T> = try {
            create()
        } catch (e: Exception) {
            Result.failure(e)
        } catch (e: LinkageError) {
            Result.failure(e)
        }

        /**
         * The targets ready in [level] right now, with a note for each installed one that is not.
         * Call on the client thread. Each mod is asked itself whether it already has a chunk.
         */
        fun ready(level: ClientLevel, factory: PalettedContainerFactory): Pair<List<FillTarget>, List<String>> {
            val targets = ArrayList<FillTarget>()
            val notes = ArrayList<String>()
            val chosen = chosen()
            if ("Bobby" in chosen) opening { BobbyTarget.create(level, factory) }.fold({ targets += it }, { notes += "Bobby: ${it.message}" })
            if ("Voxy" in chosen) opening { VoxyTarget.create(level) }.fold({ targets += it }, { notes += "Voxy: ${it.message}" })
            if ("Distant Horizons" in chosen) opening { DhTarget.create(level) }.fold({ targets += it }, { notes += "Distant Horizons: ${it.message}" })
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
    internal val manager: FakeChunkManager,
    internal val storage: FakeChunkStorage,
    private val factory: PalettedContainerFactory,
) : FillTarget, LiveCopy {
    override val name = "Bobby"
    private var lastReload = 0L

    /** Where Bobby keeps the chunks of this world, told apart from the server's others. Null if Bobby does not say. */
    internal val folder: Path? by lazy { folderOf(storage) }

    /** The session the fill is for: a chunk finished after you left notes nothing in the next one. */
    private val session = Session.current
    private val dimension = MapExposerClient.dimensionOf(level)

    override val flat: FlatRecord get() = checkNotNull(session).bobbyFlat

    /** A chunk live sync wrote, ready to be shown instead of the old one, if Bobby does so before [until]. */
    private class Fresh(val chunk: Supplier<LevelChunk>, val until: Long)
    private val toShow = LinkedHashMap<ChunkPos, Fresh>()

    override fun wants(pos: ChunkPos): Boolean = pos in wanted(listOf(pos))

    /**
     * Every chunk's saved copy asked for at once: Bobby reads them on its own thread. Read as saved, not with Bobby's
     * loadTag: that says there is nothing where a chunk was saved by another Minecraft version, and what you explored
     * then would be written over.
     */
    override fun wanted(positions: List<ChunkPos>): Set<ChunkPos> {
        val version = SharedConstants.getCurrentVersion().dataVersion().version()
        val asked = positions.map { it to storage.read(it) }
        return asked.filter { (_, saved) -> saved.savedCopy().let { it.read && mayFill(it.tag, version) } }.mapTo(HashSet()) { it.first }
    }

    /** What Bobby has of a chunk: [tag], null for nothing; or not [read], as its file is damaged there. That is not nothing, so the chunk is left alone. */
    private class Copy(val tag: CompoundTag?, val read: Boolean = true)

    /** Waited for. A damaged chunk costs only itself; Bobby not answering at all is thrown. */
    private fun CompletableFuture<Optional<CompoundTag>>.savedCopy(): Copy = try {
        Copy(get(30, TimeUnit.SECONDS).orElse(null))
    } catch (e: ExecutionException) {
        if (!saidUnreadable) Log.warn("Bobby could not read a chunk of its own, so it is left alone: {}", (e.cause ?: e).toString())
        saidUnreadable = true
        Copy(null, read = false)
    }

    @Volatile private var saidUnreadable = false

    override fun prepare(chunk: BuiltChunk): Any = tag(chunk)

    override fun accept(chunk: BuiltChunk, prepared: Any?) {
        storage.save(chunk.pos, prepared as CompoundTag)
        // Its biomes are guessed from BlueMap's colours, and Bobby shows the chunk to your map as if
        // the server sent it: noted, so the map says "(guessed)" until you go there yourself.
        session?.let { DownloadedGuesses.note(it.records, dimension, listOf(chunk.pos.x() to chunk.pos.z())) }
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

    /**
     * Bobby saves the real chunk over ours when you leave it, without our [MARKER]. That takes a moment,
     * so what you only just left is not ours, whatever is saved there.
     */
    override fun ours(positions: List<ChunkPos>): Set<ChunkPos> {
        val visits = checkNotNull(session).visits
        val asked = positions.filterNot { visits.seenJustNow(dimension, it.x(), it.z()) }.map { it to storage.read(it) }
        return asked.filter { (_, tag) -> tag.savedCopy().tag?.let(::isOurs) == true }.mapTo(HashSet()) { it.first }
    }

    override fun servers(positions: List<ChunkPos>): Map<ChunkPos, Long> {
        val visits = checkNotNull(session).visits
        val asked = positions.filterNot { visits.seenJustNow(dimension, it.x(), it.z()) }.map { it to storage.read(it) }
        return asked.mapNotNull { (pos, tag) -> serversFrom(tag.savedCopy().tag)?.let { pos to it } }.toMap()
    }

    /** The second the server's copy in [saved] is from, or null if there is something else. */
    private fun serversFrom(saved: CompoundTag?): Long? = SavedChunk.held(saved).takeIf { it.origin == Origin.SERVER }?.time

    override fun replace(chunk: BuiltChunk, oldUntil: Long, canWrite: () -> Boolean): LiveCopy.Written {
        val visits = checkNotNull(session).visits
        val seen = visits.lastSeenMillis(dimension, chunk.pos.x(), chunk.pos.z())
        val saved = storage.read(chunk.pos).savedCopy().tag
        if (saved == null || (!isOurs(saved) && !Rules.blueMapIsNewer(serversFrom(saved) ?: 0L, oldUntil))) return LiveCopy.Written.NOT_OURS
        val tag = tag(chunk)
        if (saved == tag) return LiveCopy.Written.SAME
        // A real chunk is noted in the visits, under this lock, when it comes and when it goes; Bobby saves it after that.
        synchronized(visits) {
            if (visits.lastSeenMillis(dimension, chunk.pos.x(), chunk.pos.z()) != seen ||
                visits.seenJustNow(dimension, chunk.pos.x(), chunk.pos.z()) || !canWrite()
            ) return LiveCopy.Written.NOT_OURS
            accept(chunk, tag)
        }
        if (manager.shouldBeLoaded(chunk.pos.x(), chunk.pos.z())) {
            // As Bobby makes one it loads; what is left of it is for the client thread.
            val fresh = Fresh(ChunkSerializer.deserialize(chunk.pos, tag, level).right, System.currentTimeMillis() + SHOW_FOR_MS)
            synchronized(toShow) {
                toShow.remove(chunk.pos)
                toShow[chunk.pos] = fresh
            }
        }
        return LiveCopy.Written.WRITTEN
    }

    /**
     * Puts a chunk just written in place of the old one Bobby shows, one a tick. Only that one: having Bobby look for
     * what it is missing goes through all of its view and starts the loads under way again.
     */
    override fun tick() {
        if (Minecraft.getInstance().level !== level) return
        val (pos, fresh) = synchronized(toShow) {
            val first = toShow.entries.firstOrNull() ?: return
            toShow.remove(first.key)
            first.key to first.value
        }
        val (x, z) = pos.x() to pos.z()
        if (MapExposerClient.hasServersChunk(level, x, z)) return
        if (manager.getChunk(x, z) == null) {
            // Still being loaded, maybe from what was saved before: once it is there it is replaced.
            if (manager.shouldBeLoaded(x, z) && System.currentTimeMillis() < fresh.until) synchronized(toShow) { toShow.putIfAbsent(pos, fresh) }
            return
        }
        // In this order: the old one takes its light with it, and making the new one puts its own there.
        manager.unload(x, z, false)
        manager.load(x, z, fresh.chunk.get())
    }

    private fun tag(chunk: BuiltChunk): CompoundTag {
        val sections = Array(chunk.sections.size) { Section(chunk.minSectionY + it, chunk.sections[it], chunk.blockLight[it], chunk.skyLight[it]) }
        return SavedChunk(factory, chunk.minSectionY, sections.size).write(chunk.pos, sections) { it.putBoolean(MARKER, true) }
    }

    companion object {
        /** Marks a chunk this mod made, so other tools can tell it from a real one. */
        const val MARKER = SavedChunk.BLUEMAP
        private const val SHOW_FOR_MS = 30_000L

        fun isOurs(saved: CompoundTag): Boolean = saved.getBooleanOr(MARKER, false)

        /** Whether a fill may write where [saved] is: nothing, or a chunk of ours that Bobby can't show, as another version than [version] made it. */
        internal fun mayFill(saved: CompoundTag?, version: Int): Boolean =
            saved == null || (isOurs(saved) && saved.getIntOr("DataVersion", 0) != version)

        fun create(level: ClientLevel, factory: PalettedContainerFactory): Result<BobbyTarget> {
            val manager = (level.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager()
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.not_active_in_this")))
            val storage = manager.storage
                ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.its_dynamic_multi_world")))
            FarStores.whyNot(FarStores.BOBBY, level)?.let { return Result.failure(IllegalStateException(it)) }
            return Result.success(BobbyTarget(level, manager, storage, factory))
        }

        /** [folder] for [level]; null too if Bobby has nothing open. Only with Bobby installed. */
        internal fun folderNow(level: ClientLevel): Path? = (level.chunkSource as? ClientChunkCacheExt)?.bobby_getFakeChunkManager()?.storage?.let(::folderOf)

        /** Not for others to see in Bobby, so by name: a Bobby that calls it something else is one that does not say. */
        private fun folderOf(storage: FakeChunkStorage): Path? = runCatching {
            FakeChunkStorage::class.java.getDeclaredField("directory").apply { isAccessible = true }.get(storage) as? Path
        }.getOrNull()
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
    private val hasSky: Boolean,
    /** Which of the server's worlds this is ([FarWorlds]). */
    internal val worldId: Int,
) : FillTarget {
    override val name = "Voxy"
    @Volatile private var closed = false

    fun close() {
        closed = true
    }

    override fun wants(pos: ChunkPos): Boolean {
        if (closed) return false
        return isEmptyIn(wantsSectionColumn(pos.x() shr 1, pos.z() shr 1), pos)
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
            if (!give(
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
                if (!give(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)) return false
            }
            return true
        }
        if (clearAboveMaxSectionY != null && emptySection != null) {
            val newMaxSy = chunk.minSectionY + maxOf(chunk.maxOccupiedSection, -1)
            for (sy in (newMaxSy + 1)..clearAboveMaxSectionY) {
                if (closed) return false
                if (!give(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)) {
                    return false
                }
            }
        }
        return true
    }

    /** Whether Voxy has nothing but air for each of [positions]. Throws when it can't tell. Not for the client thread. */
    internal fun empty(positions: List<ChunkPos>): List<Boolean> {
        if (closed) throw IllegalStateException(Ui.text("skysmapexposer.fill.cant_tell_what_it_has"))
        // Four chunks share each piece of Voxy's world, so they are looked at together.
        val masks = HashMap<Pair<Int, Int>, Int>()
        return positions.map {
            val mask = masks.getOrPut((it.x() shr 1) to (it.z() shr 1)) { wantsSectionColumn(it.x() shr 1, it.z() shr 1) }
            isEmptyIn(mask, it)
        }
    }

    /** Puts [sections] of the server's chunk ([x], [z]) in Voxy's queue as they are; false if not all were taken. */
    internal fun giveSent(x: Int, z: Int, sections: List<Section>): Boolean =
        sections.all { !closed && give(world, it.blocks, x, it.y, z, it.blockLight ?: EMPTY_BLOCK_LIGHT, it.skyLight ?: EMPTY_BLOCK_LIGHT) }

    /** Puts one section in Voxy's queue, its biomes made known first ([tellBiomes]); false if it is not taken. */
    private fun give(world: WorldIdentifier, section: LevelChunkSection, x: Int, y: Int, z: Int, blockLight: DataLayer, skyLight: DataLayer): Boolean {
        world.nullable?.mapper?.tellBiomes(section)
        return VoxelIngestService.rawIngest(world, section, x, y, z, blockLight, skyLight).also { if (it) VoxyInLine.game.gaveSection() }
    }

    /**
     * Writes only what BlueMap shows of [chunk] into what Voxy has there ([mergeSeen]). False if Voxy went
     * away or [canWrite] stopped it part way.
     */
    fun merge(chunk: BuiltChunk, canWrite: () -> Boolean): Boolean {
        val voxy = VoxyCommon.getInstance() ?: return false
        val engine = world.nullable ?: return false
        if (closed || !voxy.isIngestEnabled(world)) return false
        engine.acquireRef()
        try {
            return mergeSeen(engine, chunk, minY, height, hasSky) { !closed && canWrite() }
        } finally {
            engine.releaseRef()
        }
    }

    override fun busy(): Boolean = ingestQueueSize() > 2_000

    companion object {
        private const val ALL_FOUR = 0b1111
        private val EMPTY_BLOCK_LIGHT = DataLayer()
        private val FULL_SKY_LIGHT = DataLayer(ByteArray(2048) { 0xFF.toByte() })

        /** Whether chunk [pos] is one of the empty ones in [mask], what [wantsSectionColumn] said of its section column. */
        internal fun isEmptyIn(mask: Int, pos: ChunkPos): Boolean = mask and (1 shl (((pos.z() and 1) shl 1) or (pos.x() and 1))) != 0

        /** As [ingestQueueSize], but never "none" when Voxy is not running. */
        fun queued(): Int = VoxyCommon.getInstance()?.ingestService?.taskCount ?: Int.MAX_VALUE

        fun ingestQueueSize(): Int = VoxyCommon.getInstance()?.ingestService?.taskCount ?: 0

        fun create(level: ClientLevel): Result<VoxyTarget> {
            if (!VoxyCommon.isAvailable() || VoxyCommon.getInstance() == null) {
                return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.switched_off_in_its")))
            }
            val world = WorldIdentifier.of(level) ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_no_world_open")))
            FarStores.whyNot(FarStores.VOXY, level)?.let { return Result.failure(IllegalStateException(it)) }
            return Result.success(VoxyTarget(world, level.minY, level.height, level.dimensionType().hasSkyLight(), FarWorlds.idOf(level)))
        }
    }
}

/**
 * Distant Horizons: each chunk is handed to its API as a chunk of the level you are in, which DH
 * turns into its own far-away terrain as if the chunk had been loaded.
 *
 * What was given is noted with DH's own hash of it ([DhGround]), so live sync can tell it from ground you
 * explored. That hash is not in DH's API: a DH that has it no more is still filled, only not kept up to date.
 * Neither is one whose hashes say nothing: on a server that sends DH its terrain, or with DH's check for unchanged
 * chunks switched off ([whyNotKept]).
 */
class DhTarget private constructor(
    private val level: ClientLevel,
    private val wrapper: IDhApiLevelWrapper,
) : FillTarget, LiveCopy {
    override val name = "Distant Horizons"
    private val session = Session.current
    private val dimension = MapExposerClient.dimensionOf(level)

    /** Which of the server's worlds this is ([FarWorlds]). */
    internal val worldId = FarWorlds.idOf(level)

    override val flat: FlatRecord get() = checkNotNull(session).dhFlat

    override fun unfit(): String? = whyNotKept()

    /** A chunk in DH's form, with the hash DH will have for it, or null when it does not say. */
    private class Prepared(val chunk: LevelChunk, val hash: Int?) {
        /** The hash DH had there before, if ours is to be noted ([askFirst]). */
        var before: Int? = null
    }

    /**
     * DH's own cache of what it has, for this fill. DH answers no question about its terrain without
     * one ("Missing cache"), so without it every chunk looked empty and was built again on each run.
     */
    private val cache = DhApi.Delayed.terrainRepo.createSoftCache()
    private var saidNotRead = false

    /**
     * Only where DH has nothing but air for the chunk, and never a chunk the server sent you: DH takes
     * those in itself, but not at once, and until then it has nothing for them either.
     */
    override fun wants(pos: ChunkPos): Boolean = isEmpty(pos, cache)

    /** [wants], not from [cache], which goes on saying what DH had when it was first asked. */
    internal fun wantsNow(pos: ChunkPos): Boolean = freshly { isEmpty(pos, it) }

    /** [ask] with a cache of its own, so the answer is what DH has now. Slower, as DH reads its files again. */
    private fun <T> freshly(ask: (IDhApiTerrainDataCache) -> T): T {
        val fresh = DhApi.Delayed.terrainRepo.createSoftCache()
        return try {
            ask(fresh)
        } finally {
            fresh.close()
        }
    }

    private fun isEmpty(pos: ChunkPos, cache: IDhApiTerrainDataCache): Boolean {
        // Found in game: just after joining, the chunks around you were filled over.
        if (MapExposerClient.hasServersChunk(level, pos.x(), pos.z())) return false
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

    /**
     * The blocks DH has of the chunk, in [sectionCount] sections, in the order [DrawnGround.cell] gives. Null when it
     * can't give every block, as for land it only keeps roughly. Always as it is now: an older copy could be the server's,
     * without the ores you saw since.
     */
    internal fun blocks(pos: ChunkPos, sectionCount: Int): Array<BlockState>? {
        val result = freshly { DhApi.Delayed.terrainRepo.getAllTerrainDataAtChunkPos(wrapper, pos.x(), pos.z(), it) }
        val columns = result.payload?.takeIf { result.success && it.size == 16 } ?: return null
        val height = sectionCount * 16
        val blocks = Array(height * 256) { Blocks.AIR.defaultBlockState() }
        for (x in 0 until 16) for (z in 0 until 16) {
            val column = columns[x]?.getOrNull(z)?.takeIf { it.isNotEmpty() } ?: return null
            for (point in column) {
                if (point == null || point.detailLevel != 0.toByte()) return null
                if (point.blockStateWrapper.isAir) continue
                val state = point.blockStateWrapper.wrappedMcObject as? BlockState ?: return null
                for (y in point.bottomYBlockPos until point.topYBlockPos) {
                    if (y - level.minY in 0 until height) blocks[DrawnGround.cell(x, y - level.minY, z)] = state
                }
            }
        }
        return blocks
    }

    /** DH's hash of a chunk made by [prepare], or null when it does not say. */
    internal fun hashOfPrepared(prepared: Any): Int? = (prepared as Prepared).hash

    /** Gives DH the server's chunk. Not noted as BlueMap's, so live sync never writes over it. */
    internal fun giveSent(prepared: Any) {
        val result = DhApi.Delayed.terrainRepo.overwriteChunkDataAsync(wrapper, arrayOf<Any>((prepared as Prepared).chunk, level))
        if (!result.success) throw IllegalStateException(result.message)
    }

    /** [hashNow], or null when this DH does not say. */
    internal fun hashOrNull(pos: ChunkPos): Int? = orNull { hashNow(pos) }

    override fun finished() {
        cache.close()
    }

    override fun close() = finished()

    /** DH keeps the chunk it is given, so it gets its own copy of the sections, made on a rebuilding thread. */
    override fun prepare(chunk: BuiltChunk): Any {
        val sections = Array(chunk.sections.size) { chunk.sections[it].copy() }
        val copy = LevelChunk(level, chunk.pos, UpgradeData.EMPTY, LevelChunkTicks(), LevelChunkTicks(), 0L, sections, null, null)
        return Prepared(copy, orNull { hashOf(copy) })
    }

    /** DH may read its database for the hash, and the first look at our own record reads a file. */
    override fun askFirst(chunk: BuiltChunk, prepared: Any?) {
        prepared as Prepared
        if (prepared.hash == null || !isNoted(chunk.pos)) return
        prepared.before = orNull { hashNow(chunk.pos) }
        session?.dhGround?.knows(dimension, chunk.pos.x(), chunk.pos.z())
    }

    /**
     * DH holds a thousand chunks in line for each of its threads, then throws away the one farthest from you for each new one.
     * It has kept up in every fill tried (782 in line at most, of 4,000, in one of 22,000 chunks), so this is only for when it can't.
     */
    override fun busy(): Boolean = try {
        SharedApi.WORLD_CHUNK_UPDATE_MANAGER.getByLevelWrapper(wrapper as ILevelWrapper)?.let { it.queuedCount > maxOf(ENOUGH_IN_LINE, it.maxSize / 2) } ?: false
    } catch (e: LinkageError) {
        // Not in DH's API: a version without it is given chunks as fast as they are made.
        false
    }

    /** DH only puts the chunk in line here, which is quick. */
    override fun accept(chunk: BuiltChunk, prepared: Any?) {
        prepared as Prepared
        val before = prepared.before?.takeIf { isNoted(chunk.pos) }
        val result = DhApi.Delayed.terrainRepo.overwriteChunkDataAsync(wrapper, arrayOf<Any>(prepared.chunk, level))
        if (!result.success) throw IllegalStateException(result.message)
        if (prepared.hash != null && before != null) session?.dhGround?.gave(dimension, chunk.pos.x(), chunk.pos.z(), prepared.hash, before)
    }

    /** Whether DH's hash will tell this chunk is ours: not where the server sends terrain, nor while DH has another in line there, as it drops this one. */
    private fun isNoted(pos: ChunkPos): Boolean = try {
        !serverSendsTerrain() && !isInLine(pos)
    } catch (e: LinkageError) {
        noHash(e)
        false
    }

    internal fun isInLine(pos: ChunkPos): Boolean = SharedApi.isChunkAtChunkPosAlreadyUpdating(wrapper as ILevelWrapper, pos.x(), pos.z())

    /** The hash DH will have for [chunk], made the way it does: with its own height maps, as the hash looks at the blocks on top. */
    private fun hashOf(chunk: LevelChunk): Int {
        val wrapped = SingletonInjector.INSTANCE.get(IWrapperFactory::class.java).createChunkWrapper(arrayOf<Any>(chunk, level))
        wrapped.createDhHeightMaps()
        return wrapped.blockBiomeHashCode
    }

    /** DH's hash of the last chunk it took in there, 0 for none. DH writes it down only when it saves that ground, some seconds later. */
    private fun hashNow(pos: ChunkPos): Int =
        ((wrapper as ILevelWrapper).dhLevel ?: throw LiveCopy.Closed(Ui.text("skysmapexposer.fill.has_no_world_loaded"))).getChunkHash(DhChunkPos(pos.x(), pos.z()))

    /** What is not in DH's API may go with any version of it; the fill does without. */
    private fun orNull(ask: () -> Int): Int? = try {
        ask()
    } catch (e: Exception) {
        noHash(e)
    } catch (e: LinkageError) {
        noHash(e)
    }

    private fun noHash(why: Throwable): Int? {
        if (!saidNoHash) Log.warn("Distant Horizons does not say its chunk hashes ({}): live sync leaves what is filled now alone", why.toString())
        saidNoHash = true
        return null
    }

    override fun ours(positions: List<ChunkPos>): Set<ChunkPos> {
        val session = checkNotNull(session)
        whyNotKept()?.let { throw IllegalStateException(it) }
        return positions.filterTo(HashSet()) {
            session.dhGround.knows(dimension, it.x(), it.z()) && !session.visits.seenJustNow(dimension, it.x(), it.z()) && session.dhGround.isOurs(dimension, it.x(), it.z(), hashNow(it))
        }
    }

    /** Read from this mod's own records, as DH does not write down where its land is from. */
    override fun servers(positions: List<ChunkPos>): Map<ChunkPos, Long> {
        whyNotKept()?.let { throw IllegalStateException(it) }
        return positions.mapNotNull { pos -> serversFrom(pos)?.let { pos to it } }.toMap()
    }

    /** The second the server's copy is from, or null if there is something else, you were ever there, or it was sent in another world. */
    private fun serversFrom(pos: ChunkPos): Long? {
        val records = checkNotNull(session).records
        if (records.visits.lastSeen(dimension, pos.x(), pos.z()) != 0 || !records.dhWorlds.isAbout(dimension, pos.x(), pos.z(), worldId)) return null
        return records.dhServed.lastSeen(dimension, pos.x(), pos.z()).takeIf { it != 0 }?.let { kotlin.math.abs(it.toLong()) }
    }

    override fun replace(chunk: BuiltChunk, oldUntil: Long, canWrite: () -> Boolean): LiveCopy.Written {
        val session = checkNotNull(session)
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        if (whyNotKept() != null) return LiveCopy.Written.LATER
        val hash = hashNow(chunk.pos)
        if (!session.dhGround.isOurs(dimension, x, z, hash) && !Rules.blueMapIsNewer(serversFrom(chunk.pos) ?: 0L, oldUntil)) return LiveCopy.Written.NOT_OURS
        // DH drops a chunk while it has another for the same place in line, whoever gave it: the fill, live sync or the game.
        if (session.dhGround.isTakingIn(dimension, x, z, hash) || isInLine(chunk.pos)) return LiveCopy.Written.LATER
        val prepared = prepare(chunk) as Prepared
        if (prepared.hash == null) return LiveCopy.Written.NOT_OURS
        if (hash == prepared.hash) return LiveCopy.Written.SAME
        val given = FillTarget.giveUnlessSeen(
            session.visits, { askFirst(chunk, prepared) }, { session.visits.seenJustNow(dimension, x, z) || !canWrite() },
        ) { accept(chunk, prepared) }
        if (!given) return LiveCopy.Written.NOT_OURS
        // On record only once DH has its hash: the next look finds it the SAME then.
        return LiveCopy.Written.GIVEN
    }

    companion object {
        /** Not waited for with fewer than this in line, half the least it holds. */
        private const val ENOUGH_IN_LINE = 500

        /** How DH begins its failure for a place it could not read, found in the code of 3.3.3, 3.3.4 and 3.4.1. */
        private const val DH_COULD_NOT_READ = "Unable to find/generate any data"

        @Volatile private var saidNoHash = false

        /**
         * Whether the server runs DH too and sends its terrain. That goes in without a hash, so ground of ours
         * it replaced would still look like ours. And DH takes each chunk only once a session then.
         */
        fun serverSendsTerrain(): Boolean = (SharedApi.tryGetDhClientWorld() as? DhClientWorld)?.networkState?.isReady == true

        /** Why DH's hashes do not say whose its ground is, or null when they do. */
        fun whyNotKept(): String? = when {
            serverSendsTerrain() -> Ui.text("skysmapexposer.copies.dh_server")
            DhConfig.Common.LodBuilding.disableUnchangedChunkCheck.get() -> Ui.text("skysmapexposer.copies.dh_no_check")
            else -> null
        }

        /** For live sync: only while DH says whose its ground is. */
        fun live(level: ClientLevel): Result<DhTarget> =
            whyNotKept()?.let { Result.failure(IllegalStateException(it)) } ?: create(level)

        private fun wrapperOf(level: ClientLevel): IDhApiLevelWrapper? = DhApi.Delayed.worldProxy.allLoadedLevelWrappers.firstOrNull { it.wrappedMcObject === level }

        /** Where DH keeps the land of [level]; null while it has not loaded it. Only with DH installed. */
        internal fun folderNow(level: ClientLevel): Path? =
            if (DhApi.Delayed.worldProxy?.worldLoaded() == true) wrapperOf(level)?.dhSaveFolder?.toPath() else null

        fun create(level: ClientLevel): Result<DhTarget> {
            val proxy = DhApi.Delayed.worldProxy
            if (proxy == null || !proxy.worldLoaded()) return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_no_world_loaded")))
            val wrapper = wrapperOf(level) ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_not_loaded_this")))
            FarStores.whyNot(FarStores.DH, level)?.let { return Result.failure(IllegalStateException(it)) }
            return Result.success(DhTarget(level, wrapper))
        }
    }
}
