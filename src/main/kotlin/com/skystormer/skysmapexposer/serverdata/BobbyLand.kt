package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import de.johni0702.minecraft.bobby.ChunkSerializer
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.LongPredicate
import java.util.function.Supplier

/**
 * Bobby. Chunks go through its own storage, and near you they also take the place of the ones Bobby shows. Each
 * chunk carries a note inside it that says where it came from ([SavedChunk]).
 */
internal class BobbyLand(
    private val level: ClientLevel, private val records: ServerRecords, bobby: BobbyTarget, factory: PalettedContainerFactory, private val workers: Executor,
    /** Keeps a chunk you visited before the server's land first changes it. False if there is no room for it. */
    private val keep: (ChunkPos, CompoundTag) -> Boolean,
) : LandTarget {
    override val name = bobby.name
    private val manager = bobby.manager
    private val storage = bobby.storage
    private val savedChunks = SavedChunk(factory, level.minSectionY, level.sectionsCount)

    private val toShow = ConcurrentLinkedQueue<Pair<ChunkPos, Supplier<LevelChunk>>>()

    /** How long [toShow] is. Counting the queue itself goes through all of it. */
    private val showing = AtomicInteger()

    /** How many of [notShown] are being read from Bobby's files. */
    private val reading = AtomicInteger()

    /** Saved but not shown yet, because memory was low. Client thread only. */
    private val notShown = LongLinkedOpenHashSet()

    private val saved = AtomicInteger()
    private val said = AtomicInteger()
    private var ticks = 0

    @Volatile private var closed = false
    @Volatile private var written: CompletableFuture<*> = CompletableFuture.completedFuture(null)

    override val full: Boolean get() = showing.get() > MAX_TO_SHOW

    /**
     * Read the way it is in the file. Bobby's own `loadTag` says there is nothing for a chunk from another version of
     * the game, but that is still land you may have explored.
     */
    override fun held(positions: List<ChunkPos>): List<Held> {
        val asked = positions.map { storage.read(it) }
        return asked.map {
            try {
                SavedChunk.held(it.get(WAIT_S, TimeUnit.SECONDS).orElse(null))
            } catch (_: TimeoutException) {
                throw TryLater()
            } catch (_: java.util.concurrent.ExecutionException) {
                Held.UNKNOWN
            }
        }
    }

    override fun write(chunk: SentChunk, merge: Boolean, mayWrite: () -> Boolean): Boolean {
        var yours: CompoundTag? = null
        val tag = try {
            // Bobby writes files on its own thread. Without waiting for it now and then, they would pile up there.
            written.get(WAIT_S, TimeUnit.SECONDS)
            if (merge) {
                val old = storage.read(chunk.pos).get(WAIT_S, TimeUnit.SECONDS).orElse(null)
                // One the server's land is in already was kept when that happened.
                yours = old?.takeIf { SavedChunk.held(it).origin == Origin.SEEN }
                merged(chunk, old) ?: throw CantRead()
            } else tag(chunk, chunk.sections)
        } catch (_: TimeoutException) {
            throw TryLater()
        }
        if (closed || !mayWrite()) return true
        // Without room for a copy your land stays as it is.
        if (yours != null && !keep(chunk.pos, yours)) return true
        // What live sync made ready for it from before is not written over this.
        records.bobbySyncIndex.rewrite { storage.save(chunk.pos, tag) }
        records.bobbySyncIndex.remove(MapExposerClient.dimensionOf(level), chunk.pos.x(), chunk.pos.z())
        if (saved.incrementAndGet() % WRITTEN_EVERY == 0) {
            // Only to wait for. One failed write, maybe not even ours, must not stop everything after it.
            written = storage.synchronize(false).exceptionally { error ->
                if (said.incrementAndGet() <= MAX_SAID) Log.warn("Bobby could not write a chunk: {}", error.toString())
                null
            }
        }
        if (manager.shouldBeLoaded(chunk.pos.x(), chunk.pos.z())) {
            if (roomToShow()) show(chunk.pos, tag) else onClient { notShown.add(Protocol.pack(chunk.pos.x(), chunk.pos.z())) }
        }
        return true
    }

    /** The server's chunk with your hidden blocks kept, or null if yours can't be read. Then it must stay as it is. */
    private fun merged(chunk: SentChunk, old: CompoundTag?): CompoundTag? {
        old ?: return tag(chunk, chunk.sections)
        val mine = savedChunks.read(old) ?: return null
        val sections = KeepSeen.merge(chunk.sections, mine)
        return tag(chunk, sections, overSeen = true, SavedChunk.blockEntitiesStillThere(old, mine, sections, level.minSectionY))
    }

    private fun tag(chunk: SentChunk, sections: Array<Section>, overSeen: Boolean = false, blockEntities: ListTag = ListTag()): CompoundTag =
        savedChunks.write(chunk.pos, sections, blockEntities) { SavedChunk.noteServer(it, chunk.time, overSeen) }

    private fun show(pos: ChunkPos, tag: CompoundTag) {
        val made = ChunkSerializer.deserialize(pos, tag, level).right
        showing.incrementAndGet()
        toShow.add(pos to made)
    }

    private fun next(): Pair<ChunkPos, Supplier<LevelChunk>>? = toShow.poll()?.also { showing.decrementAndGet() }

    /** Puts what was saved in place of what Bobby shows, for a few milliseconds at most. */
    override fun tick() {
        if (++ticks % FORGET_TICKS == 0) notShown.removeIf(LongPredicate { !manager.shouldBeLoaded(Protocol.x(it), Protocol.z(it)) })
        if (!roomToShow()) {
            // These are whole chunks in memory. Drop them, and read them from Bobby's files again later.
            while (true) notShown.add((next() ?: break).first.let { Protocol.pack(it.x(), it.z()) })
            return
        }
        showLeftOut()
        val started = System.nanoTime()
        while (System.nanoTime() - started < SHOW_NANOS) {
            val (pos, chunk) = next() ?: break
            val (x, z) = pos.x() to pos.z()
            if (!manager.shouldBeLoaded(x, z) || MapExposerClient.hasServersChunk(level, x, z)) continue
            // In this order: the old one takes its light with it, and making the new one adds its own. This also stops a load that is under way.
            manager.unload(x, z, false)
            manager.load(x, z, chunk.get())
        }
    }

    private fun roomToShow() = MemoryGuard.game.level == MemoryGuard.Level.FINE

    /** There is room again. A few at a time, so we notice when it runs out. Bobby loads what came into view since by itself. */
    private fun showLeftOut() {
        val room = SHOW_AGAIN - showing.get() - reading.get()
        if (notShown.isEmpty() || room <= 0) return
        repeat(minOf(room, notShown.size)) {
            val at = notShown.removeFirstLong()
            val pos = ChunkPos(Protocol.x(at), Protocol.z(at))
            if (!manager.shouldBeLoaded(pos.x(), pos.z())) return@repeat
            reading.incrementAndGet()
            workers.execute {
                try {
                    if (!closed) storage.loadTag(pos).get(WAIT_S, TimeUnit.SECONDS).ifPresent { show(pos, it) }
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                    onClient { notShown.add(at) }
                } catch (_: TimeoutException) {
                    onClient { notShown.add(at) }
                } catch (e: Exception) {
                    if (said.incrementAndGet() <= MAX_SAID) Log.warn("Could not show chunk {}, {}: {}", pos.x(), pos.z(), e.toString())
                } finally {
                    reading.decrementAndGet()
                }
            }
        }
    }

    private fun onClient(what: () -> Unit) = Minecraft.getInstance().execute { if (!closed) what() }

    override fun close() {
        closed = true
        toShow.clear()
    }

    private companion object {
        const val WAIT_S = 30L
        const val MAX_TO_SHOW = 1500
        const val WRITTEN_EVERY = 64
        const val SHOW_AGAIN = 24
        const val SHOW_NANOS = 3_000_000L
        const val FORGET_TICKS = 200
        const val MAX_SAID = 5
    }
}
