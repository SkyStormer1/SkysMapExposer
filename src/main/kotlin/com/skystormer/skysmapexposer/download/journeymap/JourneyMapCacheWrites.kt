package com.skystormer.skysmapexposer.download.journeymap

import java.util.concurrent.atomic.AtomicInteger
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.download.InOrder
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.construct
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.Place
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.placeOf
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.NotOpened
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.toldNotOpened
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.whileOpen
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheFiles.Target
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import journeymap.common.chunk.JMChunkCache
import journeymap.common.chunk.JMChunkSnapshot
import journeymap.common.chunk.JMChunkStorage
import net.minecraft.world.level.ChunkPos
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    internal val MARK_AT = arrayOf(intArrayOf(0, 0), intArrayOf(15, 15), intArrayOf(0, 15), intArrayOf(15, 0))
    internal val ADDED = intArrayOf(15, 9, 4, 12)
    internal val WITHDRAWN = intArrayOf(15, 9, 4, 11)

    /** So many errors go in the log, not one for each region of a big download. */
    private const val MOST_TOLD = 20

    /** False once JourneyMap's classes turned out not to be as expected; nothing more is tried. */
    @Volatile
    var working = true
        private set

    internal fun stop(why: String, e: Throwable) {
        if (!working) return
        working = false
        Log.warn("Downloaded and shared areas will not be kept in JourneyMap's chunk cache ({}): {}", why, e.toString())
    }

    private val troubles = AtomicInteger()

    /** An error while [why]: only one in JourneyMap's own classes ends it all. A file in use or a full drive may be over the next time. */
    private fun trouble(why: String, e: Throwable) {
        if (e is LinkageError || e is ReflectiveOperationException || e is ClassCastException) stop(why, e)
        else if (troubles.incrementAndGet() <= MOST_TOLD) Log.warn("Not kept in JourneyMap's chunk cache ({}): {}", why, e.toString())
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
        } else trouble(Ui.text("skysmapexposer.jm.writing_region", regionX, regionZ), e)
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
            trouble(Ui.text("skysmapexposer.jm.taking_back_undone_jobs"), e)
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
     * Whether JourneyMap now holds a chunk of its own at ([cx], [cz]) in memory of the cache at
     * [place]: you were there, so nothing of this mod's belongs there any more.
     */
    fun isRealNow(place: Place, cx: Int, cz: Int): Boolean =
        whileOpen(place.folder) { JMChunkCache.INSTANCE.getMemOnly(ChunkPos(cx, cz)) }?.let(::kindOf) == Kind.REAL

    /** Each chunk of region ([rx], [rz]) of the cache at [place] by kind, `z * 32 + x`; null if this is not working or its heights are not known. Off the client thread. */
    fun kindsIn(place: Place, rx: Int, rz: Int): Array<Kind>? = if (working) Target.of(place)?.kinds(rx, rz) else null

    /** The ledger of a job whose backups go in [backups], listing the chunks it put in the cache. */
    private fun ledgerIn(backups: Path): Path = backups.resolve(LEDGER)

    /** Held while the cache is written: jobs, live sync and restores may each be at it, on threads of their own. */
    private val files = ReentrantLock()

    private const val LEDGER = "journeymap-cache.txt"

    /** For a job's own writes to be over before it is undone. */
    private const val UNDERWAY_WAIT_S = 60L

    internal const val CHUNKS = 32 * 32

    /** The folder beside a job's copies with this mod's chunks it wrote over or took out of the cache, in files as JourneyMap's own. */
    private const val KEPT = "journeymap-cache"
}
