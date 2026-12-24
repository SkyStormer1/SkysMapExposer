package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import journeymap.client.JourneymapClient
import journeymap.client.model.block.BlockFlag
import journeymap.client.model.block.BlockMD
import journeymap.common.chunk.JMChunkCache
import journeymap.common.chunk.JMChunkSnapshot
import journeymap.common.chunk.JMChunkStorage
import net.minecraft.client.Minecraft
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.levelgen.Heightmap
import java.io.IOException
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.BitSet
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Downloaded and shared map areas written into JourneyMap's chunk cache, as JourneyMap writes the
 * chunks you explore, so they are there for whatever reads it: saving a terrain file
 * ([JourneyMapTerrainSave]), JourneyMap's line under the mouse, and its own redrawing. Only the top
 * of each column is known (its block, height, biome, light and any water over it), so these chunks
 * hold that and air beneath.
 *
 * Never over a chunk JourneyMap cached itself: only where it has none, or over one of these, so the
 * real blocks of what you explored always win, and exploring a chunk replaces one of these with the
 * real thing. Each is marked in the block light of its lowest layer (which lies in bedrock or void
 * in any real chunk, unlit), so it can be told apart: [ADDED], or [WITHDRAWN] once an undo has taken
 * it back, or a clear has. JourneyMap's cache cannot drop a chunk, so an undo writes an empty one in
 * its place ([Batch.clear], [restored]), which saving leaves out; what was there of this mod's, or was
 * written over, is kept beside the copy of the map made just then ([KEPT]), so an undo puts it back too.
 *
 * Written through JourneyMap's own cache for the dimension it has open (the one you are in), and
 * through a cache store of its kind for any other, which JourneyMap does not have open then.
 * Hooks into JourneyMap's inner classes: if they change, this stops with a line in the log, and
 * only saving loses the downloaded and shared areas, as before.
 */
internal object JourneyMapCacheWrites {

    /** What is in the cache for a chunk. Only where it is [free] may this mod write: never over JourneyMap's own, nor what could not be read. */
    enum class Kind(val free: Boolean) { ABSENT(true), REAL(false), ADDED(true), WITHDRAWN(true), UNREADABLE(false) }

    /** Where the mark goes in the lowest layer, and its two forms. */
    private val MARK_AT = arrayOf(intArrayOf(0, 0), intArrayOf(15, 15), intArrayOf(0, 15), intArrayOf(15, 0))
    private val ADDED = intArrayOf(15, 9, 4, 12)
    private val WITHDRAWN = intArrayOf(15, 9, 4, 11)

    /** False once JourneyMap's classes turned out not to be as expected; nothing more is tried. */
    @Volatile
    var working = true
        private set

    private val construct: Constructor<JMChunkSnapshot>? by lazy {
        try {
            JMChunkSnapshot::class.java.getDeclaredConstructor(
                ChunkPos::class.java, Array<LevelChunkSection>::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Map::class.java, Array<DataLayer>::class.java,
            ).apply { isAccessible = true }
        } catch (e: Throwable) {
            stop(Ui.text("skysmapexposer.jm.journeymaps_chunk_snapshot_not"), e)
            null
        }
    }

    /**
     * JourneyMap writes the chunks put in its cache on a thread of its own: what still waits, and
     * whether it is at it. A flush does not wait for them, so files read right after were the old
     * ones; and once 1024 wait, any more are dropped without a word.
     */
    private val queue: Pair<Map<*, *>, AtomicBoolean>? by lazy {
        try {
            fun held(name: String) = JMChunkCache::class.java.getDeclaredField(name).apply { isAccessible = true }.get(JMChunkCache.INSTANCE)
            held("pendingWrites") as Map<*, *> to held("writeDrainScheduled") as AtomicBoolean
        } catch (e: Throwable) {
            Log.warn("Cannot tell when JourneyMap has written its chunk cache, so its topo and biome maps may lag behind: {}", e.toString())
            null
        }
    }

    /** JourneyMap was too slow to write once ([settle]): not waited for again until it has caught up, or each chunk would wait as long. */
    @Volatile private var behind = false

    /** Waits until at most [left] chunks wait to be written by JourneyMap; with none, until the last is in its file. */
    private fun settle(left: Int) {
        val (waiting, writing) = queue ?: return
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETTLE_WAIT_S)
        while (waiting.size > left || (left == 0 && writing.get())) {
            if (behind) return
            if (System.nanoTime() > until) {
                behind = true
                return Log.warn("JourneyMap is still writing its chunk cache after {} s; going ahead", SETTLE_WAIT_S)
            }
            Thread.sleep(2)
        }
        behind = false
    }

    private fun stop(why: String, e: Throwable) {
        if (!working) return
        working = false
        Log.warn("Downloaded and shared areas will not be kept in JourneyMap's chunk cache ({}): {}", why, e.toString())
    }

    /** Which kind chunk [chunk] of [JourneyMapChunkCache] is, read with its light. */
    fun kindOf(chunk: JourneyMapChunkCache.Chunk?): Kind {
        chunk ?: return Kind.ABSENT
        return kindByLight { x, z -> chunk.lightAt(x, chunk.minBuild, z) }
    }

    /** Which kind [snapshot], as JourneyMap holds it, is. */
    fun kindOf(snapshot: JMChunkSnapshot): Kind = try {
        val bottom = snapshot.getBlockLight(0)
        if (bottom == null) Kind.REAL else kindByLight { x, z -> bottom.get(x, 0, z) }
    } catch (e: Throwable) {
        Kind.REAL
    }

    private inline fun kindByLight(light: (Int, Int) -> Int): Kind {
        val seen = IntArray(4) { light(MARK_AT[it][0], MARK_AT[it][1]) }
        return when {
            seen.contentEquals(ADDED) -> Kind.ADDED
            seen.contentEquals(WITHDRAWN) -> Kind.WITHDRAWN
            else -> Kind.REAL
        }
    }

    /**
     * One job's writes into the cache at [place], on a thread of their own, in the order handed over;
     * the chunks written are listed beside its copies in [backups] for an undo ([restored]).
     */
    class Batch(private val place: Place, private val backups: Path) {
        private val work = InOrder("SkysMapExposer JourneyMap cache")
        private val target by lazy { Target.of(place) { abandoned } }
        @Volatile var written = 0
            private set
        private val over = CountDownLatch(1)

        /** Not waited for any more ([abandon]), or JourneyMap's cache is off: nothing more is written. */
        @Volatile private var abandoned = false

        init {
            underway[backups] = this
        }

        /** Nothing more is written from here on, but for the chunk it is at: what comes after, as an undo, is not written over. */
        fun abandon() {
            abandoned = true
        }

        /** Whether it is over, waited for up to [seconds]. */
        fun await(seconds: Long): Boolean = over.await(seconds, TimeUnit.SECONDS)

        /** Regions handed over and not yet written. */
        val pending: Int get() = work.pending

        /**
         * The columns of [region] that [keep] (`x * 16 + z` within each chunk, by chunk index) allows,
         * into the cache wherever it has no chunk of its own.
         */
        fun add(region: SharedTerrain.Region, keep: (chunkIndex: Int, column: Int) -> Boolean) =
            hand(region.regionX, region.regionZ) { written += putIn(it, region, besideCopy(region.regionX, region.regionZ), keep) }

        /** Takes back what is in the cache of [chunks] (`z * 32 + x`) of region ([regionX], [regionZ]), cleared off the map: only this mod's. */
        fun clear(regionX: Int, regionZ: Int, chunks: BitSet) =
            hand(regionX, regionZ) { takeOut(it, regionX, regionZ, chunks, besideCopy(regionX, regionZ)) }

        /** Where to keep what was in the cache: only beside a copy of the region. Land nobody was in is not kept here either. */
        private fun besideCopy(x: Int, z: Int): Path? = backups.takeIf { Backups.hasFirstCopy(it, "$x,$z.png") }

        private fun hand(regionX: Int, regionZ: Int, write: (Target) -> Unit) {
            if (abandoned) return
            work.hand({
                // Off for one region, off for the rest.
                if (it is NotOpened) abandoned = true
                failed(regionX, regionZ, it)
            }) {
                if (working && !abandoned) target?.let { target -> files.withLock { target.use(write) } }
            }
        }

        /** Once everything handed over is written, or could not be, [done] is told how many chunks went in. Only the first close counts. */
        fun close(done: (Int) -> Unit) = work.close {
            try {
                done(written)
            } finally {
                underway.remove(backups, this)
                over.countDown()
            }
        }
    }

    /** Jobs' writes not yet over, by where their copies go: an undo of one waits for it ([restored]). */
    private val underway = ConcurrentHashMap<Path, Batch>()

    /** A region that could not be written: not put down to JourneyMap's classes if its cache just was not open. */
    private fun failed(regionX: Int, regionZ: Int, e: Throwable) {
        if (e is NotOpened) {
            if (toldNotOpened.add(e.folder)) Log.warn("Not keeping downloaded and shared areas in JourneyMap's chunk cache, from region {}, {} on: {}", regionX, regionZ, e.message)
        } else stop(Ui.text("skysmapexposer.jm.writing_region", regionX, regionZ), e)
    }

    /**
     * One region's writes on the calling thread, off the client's, for live sync, which has no job:
     * as [Batch.add], listed beside the copies in [backups], or nowhere if null (its region has no
     * copy there to be undone from).
     */
    fun add(place: Place, region: SharedTerrain.Region, backups: Path?, keep: (chunkIndex: Int, column: Int) -> Boolean) {
        if (!working) return
        try {
            val target = Target.of(place) ?: return
            files.withLock { target.use { putIn(it, region, backups, keep) } }
        } catch (e: Throwable) {
            failed(region.regionX, region.regionZ, e)
        }
    }

    /** What becomes of a chunk about to be written, for an undo ([firstSeen]). */
    enum class Note { LIST, KEEP, NONE }

    /**
     * How a chunk that is [kind] in the cache is noted before a job first writes it: listed, to be
     * taken out again, where there was none of this mod's; or kept as it is, to be put back. Not
     * again if this job [listed] it as its own, or has [kept] it: what was there first is what an
     * undo brings back, however often a job writes the same chunk, as live sync does.
     */
    fun firstSeen(kind: Kind, listed: Boolean, kept: Boolean): Note = when {
        kind != Kind.ADDED -> Note.LIST
        listed || kept -> Note.NONE
        else -> Note.KEEP
    }

    /**
     * Notes the chunks [about] to be written of region ([rx], [rz]) beside the copies in [backups]
     * ([firstSeen]): those listed go in its ledger, and those kept, as they are in [held], in files as
     * JourneyMap's own. Before any is written, so a crash part way loses nothing. Those that may be
     * written: all but any that could not be kept, as on a full drive, which stay as they are.
     */
    private fun note(target: Target, backups: Path, rx: Int, rz: Int, about: BitSet, kinds: Array<Kind>, held: Array<JourneyMapChunkCache.Chunk?>): BitSet {
        val ledger = ledgerIn(backups)
        val listed = (if (Files.isRegularFile(ledger)) listed(Files.readAllLines(ledger))[rx to rz] else null) ?: BitSet()
        val folder = backups.resolve(KEPT)
        val kept = JourneyMapChunkCache.chunksIn(JourneyMapChunkCache.file(folder, rx, rz))
        val notes = about.stream().toArray().groupBy { firstSeen(kinds[it], listed[it], kept[it]) }
        notes[Note.LIST]?.let { new ->
            Files.writeString(ledger, lines(rx to rz, BitSet().apply { new.forEach(::set) }), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
        val keep = notes[Note.KEEP] ?: return about
        Files.createDirectories(folder)
        JMChunkStorage(folder).use { store ->
            for (index in keep) target.copy(rx, rz, index, held[index] ?: continue)?.let { target.write(store, it) }
            store.flush()
        }
        // Read back: JourneyMap only logs a chunk it could not write.
        val wanted = BitSet(CHUNKS).apply { keep.forEach(::set) }
        val there = target.readFrom(folder, rx, rz, wanted)
        val may = mayWrite(about, wanted) { there[it] != null }
        val lost = about.cardinality() - may.cardinality()
        if (lost > 0) Log.warn("{} chunks of region {}, {} in JourneyMap's chunk cache could not be copied first, so they are left as they are", lost, rx, rz)
        return may
    }

    /** Those of [about] to be written that may be: not one [toKeep] that is not [kept]. */
    internal fun mayWrite(about: BitSet, toKeep: BitSet, kept: (Int) -> Boolean): BitSet =
        (about.clone() as BitSet).apply { toKeep.stream().forEach { if (!kept(it)) clear(it) } }

    /**
     * Those of [chunks] where JourneyMap's cache names no other biomes than [region] has. Where it has a chunk it mapped
     * itself, that one is what it names. Off the client thread.
     */
    fun sameBiomes(place: Place, region: SharedTerrain.Region, chunks: BitSet): BitSet {
        if (!working) return BitSet()
        return try {
            val target = Target.of(place) ?: return BitSet()
            files.withLock {
                val kinds = target.kinds(region.regionX, region.regionZ)
                val own = BitSet(CHUNKS).apply { chunks.stream().forEach { if (kinds[it] == Kind.REAL) set(it) } }
                val held = target.read(region.regionX, region.regionZ, own)
                BitSet(CHUNKS).apply { chunks.stream().forEach { if (kinds[it].free || (own.get(it) && sameBiomes(held[it], region.chunks[it]))) set(it) } }
            }
        } catch (e: Throwable) {
            Log.warn("Could not compare the biomes in JourneyMap's chunk cache: {}", e.toString())
            BitSet()
        }
    }

    /** Looked at once every 4 blocks, as biomes are kept. */
    private fun sameBiomes(held: JourneyMapChunkCache.Chunk?, now: SharedTerrain.SharedChunk?): Boolean =
        held != null && now != null && (0 until 16).all { cell ->
            val x = (cell shr 2) * 4 + 2
            val z = (cell and 3) * 4 + 2
            held.biomeAt(x, z, null) == now.biome[x * 16 + z]
        }

    /**
     * The columns of [region] that [keep] allows, into [target] wherever it has no chunk of its own,
     * over what this mod has there already, and noted in [backups] for an undo ([note]). How many
     * chunks were written.
     */
    private fun putIn(target: Target, region: SharedTerrain.Region, backups: Path?, keep: (chunkIndex: Int, column: Int) -> Boolean): Int {
        val rx = region.regionX
        val rz = region.regionZ
        val kinds = target.kinds(rx, rz)
        val about = BitSet(CHUNKS)
        for (index in 0 until CHUNKS) {
            val chunk = region.chunks[index] ?: continue
            if (kinds[index].free && (0 until 256).any { chunk.state[it] != null && keep(index, it) }) about.set(index)
        }
        if (about.isEmpty) return 0
        val held = target.read(rx, rz, ours(about, kinds))
        val may = if (backups != null) note(target, backups, rx, rz, about, kinds, held) else about
        return put(target, rx, rz, may) { index -> target.build(rx, rz, index, held[index], region.chunks[index], { keep(index, it) }, ADDED) }
    }

    /** Those of [chunks] that are this mod's by [kinds]. */
    private fun ours(chunks: BitSet, kinds: Array<Kind>): BitSet =
        BitSet(CHUNKS).apply { chunks.stream().forEach { if (kinds[it] == Kind.ADDED) set(it) } }

    /** Writes what [make] makes of [chunks] of region ([rx], [rz]), and has the other maps draw them again. How many were written. */
    private fun put(target: Target, rx: Int, rz: Int, chunks: BitSet, make: (Int) -> JMChunkSnapshot?): Int {
        val put = BitSet(CHUNKS)
        chunks.stream().forEach { index -> if (make(index)?.let(target::putIfFree) == true) put.set(index) }
        if (put.isEmpty) return 0
        // In the files before anything reads them to draw.
        target.flush()
        JourneyMapOtherMaps.rewritten(target.place, rx, rz, put)
        return put.cardinality()
    }

    /**
     * Takes back those of [chunks] (`z * 32 + x`) of region ([rx], [rz]) that are this mod's: each
     * becomes an empty marked one, once what it held is noted in [backups]. One explored since is
     * left alone. Their lamps go too ([JourneyMapLights]), kept in [backups] as well. How many were taken back.
     */
    private fun takeOut(target: Target, rx: Int, rz: Int, chunks: BitSet, backups: Path?): Int {
        // Of every chunk that leaves the day map, one explored since too: its lamps shine into those beside it.
        target.place.server?.let { JourneyMapLights.drop(it, target.place.dimension, rx, rz, chunks, backups) }
        val kinds = target.kinds(rx, rz)
        val ours = ours(chunks, kinds)
        if (ours.isEmpty) return 0
        val may = if (backups != null) note(target, backups, rx, rz, ours, kinds, target.read(rx, rz, ours)) else ours
        var taken = 0
        may.stream().forEach { index -> if (target.build(rx, rz, index, null, null, { false }, WITHDRAWN)?.let(target::putIfFree) == true) taken++ }
        target.flush()
        JourneyMapOtherMaps.changed(target.place.dimension, rx, rz)
        return taken
    }

    /** Puts back [chunks] of region ([rx], [rz]) kept in [from] ([KEPT]) just as they were, noting in [before] what they replace. How many. */
    private fun putBack(target: Target, rx: Int, rz: Int, chunks: BitSet, from: Path, before: Path): Int {
        if (chunks.isEmpty) return 0
        val kept = target.readFrom(from, rx, rz, chunks)
        val kinds = target.kinds(rx, rz)
        val about = BitSet(CHUNKS)
        for (index in 0 until CHUNKS) if (kept[index] != null && kinds[index].free) about.set(index)
        if (about.isEmpty) return 0
        val may = note(target, before, rx, rz, about, kinds, target.read(rx, rz, ours(about, kinds)))
        return put(target, rx, rz, may) { index -> target.copy(rx, rz, index, kept[index]!!) }
    }

    /** The chunks (`z * 32 + x`) with nothing on them in a region's day picture [pixels]. */
    internal fun emptyIn(pixels: IntArray): BitSet = BitSet(CHUNKS).apply {
        for (chunk in 0 until CHUNKS) {
            val at = (chunk shr 5) * 16 * JourneyMapFiles.REGION + (chunk and 31) * 16
            if ((0 until 256).all { pixels[at + (it shr 4) * JourneyMapFiles.REGION + (it and 15)] ushr 24 == 0 }) set(chunk)
        }
    }

    /** [emptyIn] region ([rx], [rz]) of the day map in folder [day]; a picture that does not read is not called empty. */
    fun emptyOn(day: Path, rx: Int, rz: Int): BitSet = JourneyMapFiles.read(JourneyMapFiles.regionFile(day, rx, rz))?.let(::emptyIn) ?: BitSet()

    /**
     * What putting a copy back does to a region's chunks of this mod's: those to take out, and those
     * of the [kept] to put back. Its job's own ([listed]) go, and so does whatever is where the day
     * map it put back is [empty]: from a job after the copy, when it is not the newest. What was kept
     * there was itself put in after the copy, as live sync's folder is used a whole session.
     */
    internal fun undoing(listed: BitSet, kept: BitSet, empty: BitSet): Pair<BitSet, BitSet> =
        (listed.clone() as BitSet).apply { or(empty) } to (kept.clone() as BitSet).apply { andNot(empty) }

    /**
     * After the copies of [regions] in [from] were put back into [day], the day map's folder, those of
     * before being in [before]: the cache at [place] is made to match ([undoing]). The chunks the
     * undone job added (its ledger) are taken back, and those it wrote over or took back itself
     * ([KEPT]) are put in again as they were; and [before] is given the same the other way round,
     * for a redo. The ledger stays, for the copy to be put back again. Off the client thread; how
     * many were taken back and put in, or null if JourneyMap's cache was not to be had in time.
     */
    fun restored(place: Place, from: Path, before: Path, day: Path, regions: Collection<Pair<Int, Int>>): Pair<Int, Int>? {
        if (!working) return 0 to 0
        var taken = 0
        var put = 0
        try {
            // Its own writes first, should any still be on their way: a job left behind on leaving the world, or live sync's.
            underway[from]?.let { batch ->
                if (!batch.await(UNDERWAY_WAIT_S)) {
                    Log.warn("Still writing into JourneyMap's chunk cache what is being undone; the rest of it is dropped")
                    batch.abandon()
                }
            }
            JourneyMapLiveSync.awaitWrites(UNDERWAY_WAIT_S)
            val target = Target.of(place) ?: return 0 to 0
            if (!files.tryLock(UNDERWAY_WAIT_S, TimeUnit.SECONDS)) return null
            try {
                target.use {
                    val ledger = ledgerIn(from)
                    val listed = if (Files.isRegularFile(ledger)) listed(Files.readAllLines(ledger)) else emptyMap()
                    val folder = from.resolve(KEPT)
                    for ((rx, rz) in regions) {
                        val kept = JourneyMapChunkCache.chunksIn(JourneyMapChunkCache.file(folder, rx, rz))
                        val ours = it.kinds(rx, rz).any { kind -> kind == Kind.ADDED }
                        if (!ours && kept.isEmpty) continue
                        val (out, back) = undoing(listed[rx to rz] ?: BitSet(), kept, emptyOn(day, rx, rz))
                        taken += takeOut(it, rx, rz, out, before)
                        put += putBack(it, rx, rz, back, folder, before)
                    }
                }
            } finally {
                files.unlock()
            }
        } catch (e: NotOpened) {
            Log.warn("Could not take what was undone back out of JourneyMap's chunk cache: {}", e.message)
        } catch (e: Throwable) {
            stop(Ui.text("skysmapexposer.jm.taking_back_undone_jobs"), e)
        }
        return taken to put
    }

    /** Makes JourneyMap's chunks of downloaded ones without keeping them ([JourneyMapPainter]); for one thread at a time. */
    class Snapshots internal constructor(
        private val make: (Int, Int, SharedTerrain.SharedChunk) -> JMChunkSnapshot?, private val whole: (Int, Int, Array<Section>) -> JMChunkSnapshot?,
    ) {
        fun of(chunkX: Int, chunkZ: Int, chunk: SharedTerrain.SharedChunk): JMChunkSnapshot? = make(chunkX, chunkZ, chunk)

        /** A real chunk, every section from the bottom up. */
        fun of(chunkX: Int, chunkZ: Int, sections: Array<Section>): JMChunkSnapshot? = whole(chunkX, chunkZ, sections)
    }

    /** [Snapshots] of [dimension], sharing nothing with any others; null if this is not working or its heights are not known. */
    fun snapshots(dimension: String): Snapshots? {
        if (!working || construct == null) return null
        val target = placeOf(dimension)?.let { Target.of(it) } ?: return null
        return Snapshots({ x, z, chunk ->
            target.build(x shr 5, z shr 5, (z and 31) * 32 + (x and 31), null, chunk, { true }, ADDED, forDayMap = true)
        }, target::whole)
    }

    /** [read] with no write into the cache by this mod under way, for files opened past JourneyMap; null if that takes too long. */
    fun <T> whileNotWriting(read: () -> T): T? {
        if (!files.tryLock(UNDERWAY_WAIT_S, TimeUnit.SECONDS)) return null
        return try { read() } finally { files.unlock() }
    }

    /** A ledger's lines ("x z", a chunk each) by region: the chunks of each, `z * 32 + x`. */
    internal fun listed(lines: List<String>): Map<Pair<Int, Int>, BitSet> {
        val byRegion = LinkedHashMap<Pair<Int, Int>, BitSet>()
        for (line in lines) {
            val (cx, cz) = line.trim().split(' ').takeIf { it.size == 2 }?.map { it.toIntOrNull() } ?: continue
            if (cx == null || cz == null) continue
            byRegion.getOrPut(Math.floorDiv(cx, 32) to Math.floorDiv(cz, 32)) { BitSet(32 * 32) }.set(Math.floorMod(cz, 32) * 32 + Math.floorMod(cx, 32))
        }
        return byRegion
    }

    /** [chunks] of [region] as a ledger's lines: [listed] the other way. */
    internal fun lines(region: Pair<Int, Int>, chunks: BitSet): String =
        chunks.stream().toArray().joinToString("") { "${region.first * 32 + (it and 31)} ${region.second * 32 + (it shr 5)}\n" }

    /**
     * A dimension's chunk cache, as it was found when a job began: writes go to this folder whatever
     * world or dimension you are in by the time they are made.
     */
    class Place internal constructor(
        val dimension: String,
        /** This mod's folder for the server, where what was drawn is noted ([JourneyMapOtherMaps]). */
        val server: Path?,
        internal val folder: Path,
        internal val registries: RegistryAccess,
        /** Its build heights, if you were in it. */
        internal val heights: Pair<Int, Int>?,
    )

    /**
     * Where [dimension]'s chunks go in the world you are in; null outside one. With its [dimensionFolder],
     * in the world that is of, which on a network may be another than the one you are in.
     */
    fun placeOf(dimension: String, dimensionFolder: Path? = null): Place? {
        val level = Minecraft.getInstance().level ?: return null
        val here = JourneyMapFiles.chunkCacheFolder(dimension)?.let(::plain)
        val folder = dimensionFolder?.let { plain(JourneyMapFiles.chunkCacheIn(it)) } ?: here ?: return null
        val heights = if (folder == here && level.dimension().identifier().toString() == dimension) level.minY to level.maxY + 1 else null
        return Place(dimension, JourneyMapEdits.serverFolder(), folder, level.registryAccess(), heights)
    }

    /** Whose a cache folder is just now: JourneyMap's, about to be, or nobody's, so this mod's to write itself. */
    enum class Holder { JOURNEYMAP, OPENING, NOBODY }

    /**
     * Who has [folder], with [opened] the one JourneyMap has open and [here] that of the dimension you
     * are in. JourneyMap opens a dimension's cache a moment after you are in it, and still has the last
     * one's open until then.
     */
    fun holderOf(folder: Path, opened: Path?, here: Path?): Holder = when (folder) {
        opened -> Holder.JOURNEYMAP
        here -> Holder.OPENING
        else -> Holder.NOBODY
    }

    /** JourneyMap never opened the cache of the dimension you are in, [folder] (its chunk cache is off). */
    private class NotOpened(val folder: Path) : IOException("JourneyMap does not have it open")

    /** The folders [NotOpened] was logged for, until JourneyMap has them open. */
    private val toldNotOpened = ConcurrentHashMap.newKeySet<Path>()

    /** The folders whose unreadable chunks were logged. */
    private val toldUnread = ConcurrentHashMap.newKeySet<Path>()

    private val storageField by lazy { JMChunkCache::class.java.getDeclaredField("storage").apply { isAccessible = true } }
    private val folderField by lazy { JMChunkStorage::class.java.getDeclaredField("folderPath").apply { isAccessible = true } }

    /** The storage JourneyMap has open, and its folder. */
    private fun opened(): Pair<Any, Path>? = storageField.get(JMChunkCache.INSTANCE)?.let { it to plain(folderField.get(it) as Path) }

    /** [folder] written one way, to be compared. */
    private fun plain(folder: Path): Path = folder.toAbsolutePath().normalize()

    /** Your dimension's cache folder, and what it was asked for: the level, and JourneyMap's id for the world. */
    private class Here(level: Any, val world: String?, val folder: Path?, val at: Long) {
        private val level = WeakReference(level)

        /** Whether it still holds, by the level and the world: a server may name its world once you are in it, which moves the folder. */
        fun isOf(level: Any): Boolean = this.level.get() === level && world == JourneymapClient.getInstance().currentWorldId
    }

    @Volatile private var hereNow: Here? = null

    /** The cache folder of the dimension you are in, asked of JourneyMap again now and then: just after you join it may still answer for the last world. */
    private fun hereFolder(): Path? {
        val level = Minecraft.getInstance().level ?: return null
        val now = System.nanoTime()
        hereNow?.let { if (it.isOf(level) && now - it.at < HERE_NS) return it.folder }
        val world = JourneymapClient.getInstance().currentWorldId
        val folder = JourneyMapFiles.chunkCacheFolder(MapExposerClient.dimensionOf(level))?.let(::plain)
        hereNow = Here(level, world, folder, now)
        return folder
    }

    /** Whether [folder] is not that of the dimension you are in, by what [hereFolder] last said: false if that no longer holds. Asks JourneyMap nothing. */
    private fun isElsewhere(folder: Path): Boolean {
        val level = Minecraft.getInstance().level ?: return true
        return hereNow?.let { it.isOf(level) && it.folder != folder } == true
    }

    /** The folder JourneyMap was waited for to open once and did not: not waited for again until it has. */
    @Volatile private var neverOpened: Path? = null

    /** What [use] answers with the storage JourneyMap has [folder] open in, which it cannot close or change meanwhile; null if it does not have it open. */
    private inline fun <T> whileOpen(folder: Path, use: (storage: Any) -> T): T? = synchronized(JMChunkCache.INSTANCE) {
        opened()?.takeIf { it.second == folder }?.let {
            if (neverOpened == folder) neverOpened = null
            toldNotOpened.remove(folder)
            use(it.first)
        }
    }

    /**
     * Whether JourneyMap now holds a chunk of its own at ([cx], [cz]) in memory of the cache at
     * [place]: you were there, so nothing of this mod's belongs there any more.
     */
    fun isRealNow(place: Place, cx: Int, cz: Int): Boolean =
        whileOpen(place.folder) { JMChunkCache.INSTANCE.getMemOnly(ChunkPos(cx, cz)) }?.let(::kindOf) == Kind.REAL

    /** Where chunks go: JourneyMap's own open cache, or the folder's files; nowhere any more once [stopped]. */
    private class Target(val place: Place, private val minBuild: Int, private val maxBuild: Int, private val stopped: () -> Boolean) {
        private val folder = place.folder
        private val registries = place.registries
        private val builder = CacheChunkBuilder(registries, minBuild, maxBuild, ::topOf)

        /** What goes into the files past JourneyMap, which does not have them open ([sendOwn]). */
        private val own = LinkedHashMap<Long, JMChunkSnapshot>()

        /** What JourneyMap was given and has not been seen to write, and the storage it had open then: it drops them if it closes that first. */
        private val given = LinkedHashMap<Long, JMChunkSnapshot>()
        private var givenTo: Any? = null

        companion object {
            /** For the cache at [place]; null, after saying so once in the log, if its build heights are not known. */
            fun of(place: Place, stopped: () -> Boolean = { false }): Target? {
                val (min, max) = place.heights ?: heights(place.registries, place.folder, place.dimension) ?: return null.also {
                    if (unknownHeights.add(place.dimension)) Log.warn("Not keeping downloaded and shared areas of {} in JourneyMap's chunk cache: its build heights are not known until you visit it", place.dimension)
                }
                return Target(place, min, max, stopped)
            }

            private val unknownHeights = java.util.Collections.synchronizedSet(HashSet<String>())

            /**
             * Build heights found for a dimension you are not in, by its cache folder: they never change,
             * and finding them reads a whole region file, which the other maps would do for every region.
             */
            private val knownHeights = java.util.concurrent.ConcurrentHashMap<Path, Pair<Int, Int>>()

            /**
             * The build heights of [dimension], which you are not in: as JourneyMap's own cached chunks of
             * it record them, else its dimension type's where that has the same name (as the game's
             * own dimensions do); null if neither knows. Never guessed: chunks of the wrong height would
             * be wrong for JourneyMap.
             */
            private fun heights(registries: RegistryAccess, folder: Path, dimension: String): Pair<Int, Int>? =
                knownHeights[folder] ?: findHeights(registries, folder, dimension)?.also { knownHeights[folder] = it }

            private fun findHeights(registries: RegistryAccess, folder: Path, dimension: String): Pair<Int, Int>? {
                val cached = try {
                    SharedTerrain.regionFiles(folder, JourneyMapChunkCache.FILE_NAME).firstNotNullOfOrNull { (rx, rz) ->
                        JourneyMapChunkCache.readRegion(JourneyMapChunkCache.file(folder, rx, rz), registries).firstOrNull { it != null }
                    }
                } catch (e: Exception) {
                    null
                }
                if (cached != null) return cached.minBuild to cached.maxBuild
                val type = try {
                    registries.lookupOrThrow(Registries.DIMENSION_TYPE).getValue(Identifier.parse(dimension))
                } catch (e: Exception) {
                    null
                }
                return type?.let { it.minY() to it.minY() + it.height() }
            }
        }

        /** Each chunk of region ([rx], [rz]) by kind, `z * 32 + x`: from the file, and JourneyMap's memory where it has newer. */
        fun kinds(rx: Int, rz: Int): Array<Kind> {
            val kinds = kindsInFile(rx, rz)
            whileOpen(folder) {
                for (i in kinds.indices) JMChunkCache.INSTANCE.getMemOnly(ChunkPos(rx * 32 + (i and 31), rz * 32 + (i shr 5)))?.let { kinds[i] = kindOf(it) }
            }
            return kinds
        }

        private fun kindsInFile(rx: Int, rz: Int): Array<Kind> {
            // Only the light is needed, for the mark: the blocks are left undecoded.
            val unread = BitSet(CHUNKS)
            val read = JourneyMapChunkCache.readRegion(JourneyMapChunkCache.file(folder, rx, rz), registries, withLight = true, unread = unread)
            if (!unread.isEmpty && toldUnread.add(folder)) Log.warn("{} chunks of region {}, {} in JourneyMap's chunk cache could not be read, so they are left as they are", unread.cardinality(), rx, rz)
            return Array(CHUNKS) { if (unread[it]) Kind.UNREADABLE else kindOf(read[it]) }
        }

        /** The chunks [only] of region ([rx], [rz]) as they are in the cache now. */
        fun read(rx: Int, rz: Int, only: BitSet): Array<JourneyMapChunkCache.Chunk?> {
            if (only.isEmpty) return arrayOfNulls(CHUNKS)
            flush()
            return readFrom(folder, rx, rz, only)
        }

        /** As [read], from files of its kind in [from]. */
        fun readFrom(from: Path, rx: Int, rz: Int, only: BitSet? = null): Array<JourneyMapChunkCache.Chunk?> =
            JourneyMapChunkCache.readRegion(JourneyMapChunkCache.file(from, rx, rz), registries, withBlocks = true, only = only)

        /** Chunk [index] of region ([rx], [rz]) with the columns of [added] that [keep] allows over [base]'s ([CacheChunkBuilder.build]), marked [mark]. */
        fun build(
            rx: Int, rz: Int, index: Int, base: JourneyMapChunkCache.Chunk?, added: SharedTerrain.SharedChunk?, keep: (Int) -> Boolean, mark: IntArray,
            forDayMap: Boolean = false,
        ): JMChunkSnapshot? {
            val make = construct ?: return null
            val built = builder.build(base, added, keep, evenIfEmpty = mark === WITHDRAWN, forDayMap) ?: return null
            val bottom = built.light[0] ?: DataLayer().also { built.light[0] = it }
            for (m in MARK_AT.indices) bottom.set(MARK_AT[m][0], 0, MARK_AT[m][1], mark[m])
            return make.newInstance(ChunkPos(rx * 32 + (index and 31), rz * 32 + (index shr 5)), built.sections, minBuild shr 4, minBuild, maxBuild, heightsOf(built.surface), built.light)
        }

        /** Chunk ([chunkX], [chunkZ]) of the world with all of its blocks. Only to be drawn, so it has no mark. */
        fun whole(chunkX: Int, chunkZ: Int, sections: Array<Section>): JMChunkSnapshot? {
            val make = construct ?: return null
            if (sections.size != (maxBuild - minBuild) shr 4) return null
            val surface = IntArray(256) { column ->
                var h = sections.size * 16 - 1
                while (h >= 0 && sections[h shr 4].let { it.blocks.hasOnlyAir() || it.blocks.getBlockState(column and 15, h and 15, column shr 4).isAir }) h--
                minBuild + h + 1
            }
            return make.newInstance(ChunkPos(chunkX, chunkZ), Array(sections.size) { sections[it].blocks }, minBuild shr 4, minBuild, maxBuild, heightsOf(surface), Array(sections.size) { sections[it].blockLight })
        }

        private fun heightsOf(surface: IntArray) = EnumMap<Heightmap.Types, IntArray>(Heightmap.Types::class.java).also {
            it[Heightmap.Types.WORLD_SURFACE] = surface
            it[Heightmap.Types.MOTION_BLOCKING] = surface.copyOf()
        }

        /** [chunk], one of this mod's, just as it is. */
        fun copy(rx: Int, rz: Int, index: Int, chunk: JourneyMapChunkCache.Chunk): JMChunkSnapshot? = build(rx, rz, index, chunk, null, { false }, ADDED)

        /** Whether JourneyMap's topo map takes [state] for ground, or looks past it to what is under it. */
        private fun topOf(state: BlockState?): GroundUnder.Top = if (state == null) GroundUnder.Top.NONE else tops.getOrPut(state) {
            val block = BlockMD.get(state)
            when {
                !block.isIgnore && !block.hasFlag(BlockFlag.NoTopo) && !block.hasAnyFlag(BlockMD.FlagsPlantAndCrop) -> GroundUnder.Top.GROUND
                state.`is`(BlockTags.LEAVES) || state.`is`(BlockTags.LOGS) -> GroundUnder.Top.TREE
                else -> GroundUnder.Top.PLANT
            }
        }

        private val tops = HashMap<BlockState, GroundUnder.Top>()

        fun write(into: JMChunkStorage, snapshot: JMChunkSnapshot) = into.write(snapshot, registries)

        /**
         * Writes [snapshot], unless JourneyMap has a chunk of its own there by now. Who has the folder is
         * looked at for each: a trip through a portal, or to another world, changes it, and its files
         * must never have two writers. False if it was not written.
         */
        fun putIfFree(snapshot: JMChunkSnapshot): Boolean {
            if (stopped()) return false
            // Before the look at what is there: this can take a while.
            settle(MOST_WAITING)
            if (given.isNotEmpty() && opened()?.first !== givenTo) resendDropped()
            val pos = snapshot.chunkPos
            while (true) {
                val put = whileOpen(folder) { storage ->
                    if (stopped() || JMChunkCache.INSTANCE.getMemOnly(pos)?.let(::kindOf) == Kind.REAL) return false
                    JMChunkCache.INSTANCE.put(snapshot, registries)
                    givenTo = storage
                    given[pos.pack()] = snapshot
                }
                if (put != null) return true
                if (!awaitOpening()) {
                    own[pos.pack()] = snapshot
                    return true
                }
            }
        }

        /**
         * Writes what is for the files into them, all at once and let go of again, with JourneyMap kept
         * from opening them meanwhile; if it has them by now, they are put as its own ([putIfFree]).
         */
        private fun sendOwn() {
            while (own.isNotEmpty()) {
                if (stopped()) return own.clear()
                hereFolder()
                val sent = synchronized(JMChunkCache.INSTANCE) {
                    (opened()?.second != folder && isElsewhere(folder)).also { if (it) writeOwn() }
                }
                if (sent) return own.clear()
                if (!awaitOpening()) continue
                val again = own.values.toList()
                own.clear()
                again.forEach(::putIfFree)
            }
        }

        private fun writeOwn() = JMChunkStorage(folder).use { store ->
            for ((region, chunks) in byRegion(own.values)) {
                // Been there and gone again since they were looked at: yours stay.
                val kinds = kindsInFile(region.first, region.second)
                for (chunk in chunks) if (kinds[indexOf(chunk)].free) write(store, chunk)
            }
            store.flush()
        }

        private fun byRegion(chunks: Collection<JMChunkSnapshot>) = chunks.groupBy { it.chunkPos.let { at -> (at.x shr 5) to (at.z shr 5) } }

        private fun indexOf(chunk: JMChunkSnapshot): Int = (chunk.chunkPos.z and 31) * 32 + (chunk.chunkPos.x and 31)

        /** Waits while JourneyMap is about to open the folder: true once it has, false if it is not going to. */
        private fun awaitOpening(): Boolean {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(OPEN_WAIT_S)
            while (true) {
                when (holderOf(folder, opened()?.second, hereFolder())) {
                    Holder.JOURNEYMAP -> return true
                    Holder.NOBODY -> return false
                    Holder.OPENING -> {
                        if (neverOpened == folder) throw NotOpened(folder)
                        if (System.nanoTime() > until) {
                            neverOpened = folder
                            throw NotOpened(folder)
                        }
                        Thread.sleep(20)
                    }
                }
            }
        }

        /** What JourneyMap was given and closed its storage before writing, into the files by whoever has them now. */
        private fun resendDropped() {
            if (given.isEmpty()) return
            val dropped = given.values.toList()
            given.clear()
            givenTo = null
            byRegion(dropped).forEach { (region, chunks) ->
                val kinds = kinds(region.first, region.second)
                for (chunk in chunks) if (kinds[indexOf(chunk)].free) putIfFree(chunk)
            }
        }

        /** [write], and what it put is in the files; only under [files], so they never have two writers. */
        fun use(write: (Target) -> Unit) {
            try {
                write(this)
                flush()
            } finally {
                own.clear()
            }
        }

        /** What was put is in the files. */
        fun flush() {
            sendOwn()
            if (given.isEmpty()) return
            settle(0)
            val written = whileOpen(folder) { storage -> (storage === givenTo).also { if (it) JMChunkCache.INSTANCE.flush() } } == true
            if (written) return given.clear()
            resendDropped()
            sendOwn()
            settle(0)
            whileOpen(folder) { JMChunkCache.INSTANCE.flush() }
        }
    }

    /** Each chunk of region ([rx], [rz]) of the cache at [place] by kind, `z * 32 + x`; null if this is not working or its heights are not known. Off the client thread. */
    fun kindsIn(place: Place, rx: Int, rz: Int): Array<Kind>? = if (working) Target.of(place)?.kinds(rx, rz) else null

    /** The ledger of a job whose backups go in [backups], listing the chunks it put in the cache. */
    private fun ledgerIn(backups: Path): Path = backups.resolve(LEDGER)

    /** Held while the cache is written: jobs, live sync and restores may each be at it, on threads of their own. */
    private val files = ReentrantLock()

    private const val LEDGER = "journeymap-cache.txt"

    /** Chunks left waiting for JourneyMap to write before more are put: well under the 1024 it holds. */
    private const val MOST_WAITING = 512

    private const val SETTLE_WAIT_S = 15L

    /** For JourneyMap to open the cache of a dimension you just came into. */
    private const val OPEN_WAIT_S = 15L

    /** For a job's own writes to be over before it is undone. */
    private const val UNDERWAY_WAIT_S = 60L

    /** Your dimension's folder is asked for again after this. */
    private const val HERE_NS = 500_000_000L

    private const val CHUNKS = 32 * 32

    /** The folder beside a job's copies with this mod's chunks it wrote over or took out of the cache, in files as JourneyMap's own. */
    private const val KEPT = "journeymap-cache"
}
