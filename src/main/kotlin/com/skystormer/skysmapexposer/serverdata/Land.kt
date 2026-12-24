package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.BobbyCopies
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import com.skystormer.skysmapexposer.terrain.DhTarget
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import com.skystormer.skysmapexposer.terrain.VoxyTarget
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The land the server sends for one level, on its way to every ticked mod. It works out what to ask for, unpacks what
 * arrives and hands it over. Chunks are only kept in memory until they are saved. If too many are waiting, nothing
 * more is asked for ([full]).
 *
 * What is still wanted ([Wanted]) belongs to one thread of its own ([KEEPER]). With a big distance there are a million
 * chunks to keep track of, and that would make the game stutter.
 */
internal class Land(val level: ClientLevel, val records: ServerRecords) {

    private val dimension = MapExposerClient.dimensionOf(level)
    private val server = Backups.server()
    private val factory = PalettedContainerFactory.create(level.registryAccess())
    private val reader = ChunkReader(
        factory, level.registryAccess().lookupOrThrow(Registries.BIOME), level.minSectionY, level.sectionsCount, level.dimensionType().hasSkyLight(),
    )

    /** Only for [KEEPER]. */
    private val wanted = Wanted()

    @Volatile private var targets: List<LandTarget> = emptyList()
        set(value) {
            field = value
            into = value.mapTo(HashSet()) { it.name }
        }

    /** The names of the mods that are given land now. */
    @Volatile
    var into: Set<String> = emptySet()
        private set

    /** The ticked mods that can't be given land right now, and why, by name. */
    @Volatile
    var problems: Map<String, String> = emptyMap()
        private set
    private var wantedMods: List<String> = emptyList()
    private var askedModsAt = 0L

    /** Mods that broke in a way that will not get better, by name. Not tried again until you rejoin. */
    private val broken = ConcurrentHashMap<String, String>()

    /** Goes up when [targets] change, so an answer that was looked up for the old ones is not used. */
    @Volatile private var generation = 0

    /** When each real chunk was unloaded (ms), or [LOADED] while the server has it loaded for you. */
    private val real = ConcurrentHashMap<Long, Long>()
    private val waitingBytes = AtomicLong()
    private val waiting = AtomicInteger()
    private val asking = AtomicBoolean()
    private val settling = AtomicBoolean()

    /** What the server was last asked for is still open. Client thread. */
    private var asked = false
    private var ticks = 0
    private var forgotAtX = Int.MIN_VALUE
    private var forgotAtZ = Int.MIN_VALUE

    @Volatile private var closed = false

    // Counted as things happen, so the settings screen only has to read them.
    val saved = AtomicInteger()
    private val failed = AtomicInteger()
    val inWork: Int get() = waiting.get()

    init {
        // Chunks that were already there when this was made, for example after the settings were saved.
        Minecraft.getInstance().player?.takeIf { it.level() === level }?.chunkPosition()?.let { at ->
            Wanted.nearestFirst(at.x(), at.z(), Minecraft.getInstance().options.effectiveRenderDistance + 1) {
                if (MapExposerClient.hasServersChunk(level, Protocol.x(it), Protocol.z(it))) real[it] = LOADED
                true
            }
        }
    }

    /** Whether some ticked mod can be given land now. */
    val ready: Boolean get() = targets.isNotEmpty()

    val full: Boolean get() = waitingBytes.get() > ASK_BELOW_BYTES || waiting.get() > MAX_WAITING || targets.any { it.full }

    fun loadedReal(x: Int, z: Int) {
        real[Protocol.pack(x, z)] = LOADED
    }

    fun unloadedReal(x: Int, z: Int) {
        val now = System.currentTimeMillis()
        val at = Protocol.pack(x, z)
        // The game says this very late for some chunks, see [forgetFar].
        if (real.replace(at, LOADED, now)) keep { wanted.leftRealChunk(at, now / 1000L) }
    }

    /** Whether the game has the server's own chunk there now, or had it a moment ago. The mods save that one themselves, which takes a bit. */
    private fun isReal(at: Long): Boolean {
        val since = real[at]
        if (since != null && (since == LOADED || System.currentTimeMillis() - since < SAVES_WITHIN_MS)) return true
        return MapExposerClient.hasServersChunk(level, Protocol.x(at), Protocol.z(at))
    }

    /** Client thread, every tick. [mods] are the ticked mods that should get land here. */
    fun tick(mods: List<String>) {
        ticks++
        val now = System.currentTimeMillis()
        if (mods != wantedMods || (now - askedModsAt > READY_EVERY_MS && (targets.size < mods.size))) {
            askedModsAt = now
            open(mods)
        }
        // Its kept land is of one map only. It is opened again for the other.
        if (ticks % SETTLE_TICKS == 0) targets.firstOrNull { it is MapLand && it.isOfAnotherMap() }?.let { drop(it, IllegalStateException(Ui.text("skysmapexposer.serverdata.map_not_open")), broke = false) }
        targets.forEach { it.tick() }
        if (ticks % SETTLE_TICKS == 0 && settling.compareAndSet(false, true)) {
            WORKERS.execute {
                try {
                    if (!closed) for (target in targets) guarded(target) { target.settle { pos -> keep { wanted.saved(Protocol.pack(pos.x(), pos.z()), null) } } }
                } finally {
                    settling.set(false)
                }
            }
        }
    }

    /** Opens the mods of [mods] that are not open yet, and closes the others. Client thread. */
    private fun open(mods: List<String>) {
        wantedMods = mods
        val before = targets
        val notes = LinkedHashMap<String, String>()
        val now = mods.mapNotNull { mod ->
            before.firstOrNull { it.name == mod } ?: run {
                val opened = broken[mod]?.let { Result.failure(IllegalStateException(it)) } ?: try {
                    create(mod)
                } catch (e: Exception) {
                    Result.failure(e)
                } catch (e: LinkageError) {
                    Result.failure(e)
                }
                opened.onFailure { notes[mod] = it.message ?: it.javaClass.simpleName }.getOrNull()
            }
        }
        problems = notes
        if (now == before) return
        (before - now.toSet()).forEach { runCatching { it.close() } }
        targets = now
        lookAgain()
    }

    private fun create(mod: String): Result<LandTarget> = when (mod) {
        "Bobby" -> BobbyTarget.create(level, factory).map { BobbyLand(level, it, factory, WORKERS, { pos, saved -> keepBobbys(pos, saved, it.folder) }) }
        MapLand.NAME -> mapLand()
        "Voxy" -> VoxyTarget.create(level).map { VoxyLand(level, dimension, records, it) }
        // A server that runs DH itself sends it better land than this, and DH then takes each chunk only once.
        else -> if (DhTarget.serverSendsTerrain()) Result.failure(IllegalStateException(Ui.text("skysmapexposer.serverdata.dh_server")))
        else DhTarget.create(level).map { DhLand(level, dimension, records, it, factory) }
    }

    /** Your map. In a dimension with a ceiling the chunks are kept for its layers, by the map they are for, so it has to be known. */
    private fun mapLand(): Result<LandTarget> {
        if (!level.dimensionType().hasCeiling()) return Result.success(MapLand(dimension, records))
        val map = MapMods.adapter?.mappedFolder(dimension) ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.serverdata.map_not_open")))
        return Result.success(MapLand(dimension, records, LayerLand(dimension, ServerRecords.mapKey(map), records, SavedChunk(factory, level.minSectionY, level.sectionsCount))))
    }

    /** Keeps a chunk you visited as Bobby has it ([BobbyCopies]), counted with the copies of your map. A working thread. */
    private fun keepBobbys(pos: ChunkPos, saved: CompoundTag, store: Path?): Boolean {
        val live = LiveCopies.of(LiveCopies.owner() ?: return false) ?: return false
        return BobbyCopies(dimension, server, store, live::take) { live.batchForBobby(dimension, store) }.keep(pos.x(), pos.z(), saved)
    }

    /** Looks up again what the mods have everywhere, for example because BlueMap may have written there in the meantime. Client thread. */
    fun lookAgain() {
        generation++
        keep { wanted.lookAgain() }
    }

    /** Stops using [target] for now ([open] tries it again), or for good if it [broke]. Any thread. */
    private fun drop(target: LandTarget, why: Throwable, broke: Boolean) {
        val said = why.message ?: why.javaClass.simpleName
        if (broke && broken.putIfAbsent(target.name, said) == null) Log.warn("{} can't be given the server's land any more: {}", target.name, why.toString())
        onClient {
            if (target !in targets) return@onClient
            targets = targets - target
            problems = problems + (target.name to said)
            runCatching { target.close() }
            lookAgain()
        }
    }

    /** Asks [target] something. Null if the mod turned out to be gone. */
    private fun <T> guarded(target: LandTarget, ask: () -> T): T? = try {
        ask()
    } catch (e: IllegalStateException) {
        // It has no world open any more, for example because you are leaving.
        drop(target, e, broke = false)
        null
    } catch (e: LinkageError) {
        drop(target, e, broke = true)
        null
    }

    /**
     * Client thread, every tick: forgets what is far away. The server only tells about changes as far as it sends land
     * ([serverDistance]), so what we know about chunks further away can't be trusted once you come back.
     */
    fun forgetFar(distance: Int, serverDistance: Int) {
        val at = Minecraft.getInstance().player?.chunkPosition() ?: return
        val (x, z) = at.x() to at.z()
        if (maxOf(kotlin.math.abs(x.toLong() - forgotAtX), kotlin.math.abs(z.toLong() - forgotAtZ)) < Wanted.FORGET_EVERY) return
        forgotAtX = x
        forgotAtZ = z
        val now = System.currentTimeMillis()
        // After a teleport the game drops some chunks without saying so. They are not the server's any more.
        val gone = real.filter { (chunk, since) -> since == LOADED && !MapExposerClient.hasServersChunk(level, Protocol.x(chunk), Protocol.z(chunk)) }.keys
            .filter { real.replace(it, LOADED, now) }
        real.values.removeIf { it != LOADED && now - it > SAVES_WITHIN_MS }
        keep {
            wanted.forgetFar(x, z, minOf(distance + FORGET_BEYOND, serverDistance))
            gone.forEach(wanted::lookAgain)
        }
    }

    /** Client thread, every tick: works out the next list for the server, and has it sent with [send]. */
    fun ask(distance: Int, send: (Protocol.Ask) -> Unit) {
        val at = Minecraft.getInstance().player?.chunkPosition() ?: return
        // The server is still sending the chunks right around you itself.
        if (ticks < SETTLING_TICKS) return
        if (full || !asking.compareAndSet(false, true)) return
        val (x, z) = at.x() to at.z()
        keep(always = { asking.set(false) }) {
            val next = wanted.next(x, z, distance, ::isReal) ?: return@keep
            if (next.lookUp.isNotEmpty()) lookUp(next.lookUp)
            if (next.chunks.isNotEmpty()) {
                onClient {
                    asked = true
                    send(Protocol.Ask(next.chunks, next.times))
                }
            }
        }
    }

    /** Client thread: takes back what was asked for and not sent yet. Null if there is nothing to take back. */
    fun withdraw(): Protocol.Ask? {
        if (!asked) return null
        asked = false
        keep { wanted.withdraw() }
        return Protocol.Ask(LongArray(0), LongArray(0))
    }

    fun answered(chunks: LongArray) = keep { chunks.forEach(wanted::answered) }

    fun changed(chunks: LongArray) = keep { chunks.forEach(wanted::changed) }

    /** Finds out what the ticked mods have at [chunks], a few at a time so nearby land does not wait for all of it. */
    private fun lookUp(chunks: LongArray) {
        val mods = targets
        val asOf = generation
        for (some in chunks.asList().chunked(LOOK_UP_AT_ONCE)) {
            LOOKERS.execute {
                val positions = some.map { ChunkPos(Protocol.x(it), Protocol.z(it)) }
                var known: List<Long?>? = null
                try {
                    val held = if (closed || asOf != generation) null else mods.map { mod -> guarded(mod) { mod.held(positions) } }
                    if (held != null && held.none { it == null }) known = positions.indices.map { i -> Rules.askWith(held.map { it!![i] }) }
                } catch (_: TryLater) {
                    // Looked up again on the next round.
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                } catch (e: Exception) {
                    say("Could not look up what is at chunk {}, {}: {}", positions.first(), e)
                    // Not knowing is not the same as there being nothing.
                    known = positions.map { null }
                }
                keep {
                    if (known == null || asOf != generation) return@keep some.forEach(wanted::notLookedUp)
                    some.forEachIndexed { i, at -> wanted.lookedUp(at, known[i] ?: 0L, keep = known[i] == null) }
                }
            }
        }
    }

    /** A chunk from our own connection. Client thread. */
    fun receive(chunk: Protocol.Chunk) {
        if (chunk.dimension != dimension) return
        accept(chunk.x, chunk.z, chunk.time, chunk.body.size.toLong()) {
            require(chunk.codec == 0.toByte()) { "packed as ${chunk.codec}, which was not asked for" }
            reader.read(chunk.body)
        }
    }

    fun complete(sent: List<Section>): Array<Section> = reader.complete(sent)

    /**
     * Takes in a chunk of [bytes] bytes from second [time]. [sections] is called on a working thread. [done] is told
     * whether every ticked mod has it now, or did not need it. Any thread.
     */
    fun accept(x: Int, z: Int, time: Long, bytes: Long, done: (Boolean) -> Unit = {}, sections: () -> Array<Section>) {
        val at = Protocol.pack(x, z)
        if (waitingBytes.get() + bytes > MAX_BYTES || !ready || ServerData.paused) {
            keep { wanted.notSaved(at) }
            return done(false)
        }
        waiting.incrementAndGet()
        waitingBytes.addAndGet(bytes)
        var started = false
        val letGo = {
            waiting.decrementAndGet()
            waitingBytes.addAndGet(-bytes)
        }
        keep(always = {
            if (!started) {
                letGo()
                done(false)
            }
        }) {
            if (!wanted.arrived(at)) return@keep
            started = true
            WORKERS.execute {
                var result: Saved = Saved.LATER
                try {
                    if (!closed) result = save(SentChunk(ChunkPos(x, z), time, sections), at)
                } catch (e: OutOfMemoryError) {
                    MemoryGuard.game.ranOut()
                } catch (e: Exception) {
                    result = Saved.FAILED
                    say("Could not save chunk {}, {}: {}", ChunkPos(x, z), e)
                } finally {
                    letGo()
                    keep {
                        when (val end = result) {
                            Saved.LATER -> wanted.notSaved(at)
                            Saved.FAILED -> wanted.saved(at, null)
                            Saved.UNREAD -> if (wanted.notRead(at)) cantReadAt[at]?.let { sayCantRead(it, x, z) }
                            is Saved.At -> wanted.saved(at, end.time)
                        }
                        cantReadAt.remove(at)
                    }
                    done(result is Saved.At)
                }
            }
        }
    }

    /** Gives [chunk] to each ticked mod that may have it. */
    private fun save(chunk: SentChunk, at: Long): Saved {
        val asOf = generation
        val result = saveTo(targets, chunk, about = { ServerData.noteSent(dimension, at) }, mayWrite = { !closed && !isReal(at) }) { target, e ->
            when (e) {
                is LinkageError -> drop(target, e, broke = true)
                is IllegalStateException -> drop(target, e, broke = false)
                is CantRead -> cantReadAt[at] = target.name
                else -> say("Could not save chunk {}, {}: {}", chunk.pos, e)
            }
        }
        // Another mod was ticked while this was saved, and it does not have the chunk yet.
        if (asOf != generation) return Saved.LATER
        if (result is Saved.At) saved.incrementAndGet()
        return result
    }

    /** The mod that just could not say what it has at a chunk. */
    private val cantReadAt = ConcurrentHashMap<Long, String>()

    /** The mods that never could say what they have somewhere, each said once. */
    private val cantRead = ConcurrentHashMap.newKeySet<String>()

    /** Not after the first try: Distant Horizons can't say it either while it still takes in the land around you. */
    private fun sayCantRead(name: String, x: Int, z: Int) {
        if (cantRead.add(name)) Log.warn("{} can't say what it has at chunk {}, {}, where you were: places like it stay as they are until the server has something newer", name, x, z)
    }

    private fun say(message: String, pos: ChunkPos, e: Throwable) {
        if (!closed && failed.incrementAndGet() <= MAX_SAID) Log.warn(message, pos.x(), pos.z(), e.toString())
    }

    /** Lets go of the level. What is still waiting is not saved, and the server is asked for it again next time. */
    fun close() {
        closed = true
        targets.forEach { runCatching { it.close() } }
        targets = emptyList()
        real.clear()
    }

    /** Runs [what] on [KEEPER], unless you left. [always] runs either way. */
    private fun keep(always: () -> Unit = {}, what: () -> Unit) = KEEPER.execute {
        try {
            if (!closed) what()
        } catch (e: Exception) {
            Log.warn("Could not keep track of the server's land: {}", e.toString())
        } finally {
            always()
        }
    }

    private fun onClient(what: () -> Unit) = Minecraft.getInstance().execute { if (!closed) what() }

    companion object {
        private const val LOADED = Long.MAX_VALUE
        private const val SETTLING_TICKS = 40
        private const val SETTLE_TICKS = 20
        private const val READY_EVERY_MS = 5_000L
        private const val SAVES_WITHIN_MS = 10_000L
        private const val MAX_BYTES = 64L shl 20
        private const val ASK_BELOW_BYTES = 48L shl 20
        private const val MAX_WAITING = 2000
        private const val LOOK_UP_AT_ONCE = 64
        private const val FORGET_BEYOND = 32
        private const val MAX_SAID = 5

        private val KEEPER: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer server data"))
        private val LOOKERS: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer server lookup"))
        internal val WORKERS: ExecutorService =
            Executors.newFixedThreadPool((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6), daemonThreads("SkysMapExposer server land"))

        /** The mods to give land to, going by the ticks alone. */
        fun ticked(): List<String> = Config.FAR_MODS.filter { it in Config.farTerrain && FillTarget.isInstalled(ID.getValue(it)) }

        private val ID = mapOf("Bobby" to "bobby", "Voxy" to "voxy", "Distant Horizons" to "distanthorizons")
    }
}
