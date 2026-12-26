package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.serverdata.Origin
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.SavedChunk
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.Ui
import de.johni0702.minecraft.bobby.ChunkSerializer
import de.johni0702.minecraft.bobby.FakeChunkManager
import de.johni0702.minecraft.bobby.FakeChunkStorage
import de.johni0702.minecraft.bobby.ext.ClientChunkCacheExt
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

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
