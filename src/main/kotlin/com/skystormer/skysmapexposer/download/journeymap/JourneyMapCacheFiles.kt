package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.plain
import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.MARK_AT
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Log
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
import java.nio.file.Path
import java.util.BitSet
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.Kind
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.kindOf
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.CHUNKS
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.WITHDRAWN
import com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.ADDED

/**
 * JourneyMap's chunk cache as files: whose they are just now ([holderOf]), and putting chunks into them without there
 * ever being two writers ([Target]). Through JourneyMap's own open cache for the dimension you are in, and past it for
 * any other. What is written there, and undone, is [JourneyMapCacheWrites]'s.
 */
internal object JourneyMapCacheFiles {

    internal val construct: Constructor<JMChunkSnapshot>? by lazy {
        try {
            JMChunkSnapshot::class.java.getDeclaredConstructor(
                ChunkPos::class.java, Array<LevelChunkSection>::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Map::class.java, Array<DataLayer>::class.java,
            ).apply { isAccessible = true }
        } catch (e: Throwable) {
            JourneyMapCacheWrites.trouble.stop(Ui.text("skysmapexposer.jm.journeymaps_chunk_snapshot_not"), e)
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
    internal fun settle(left: Int) {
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
    ) {
        /** Where the day pictures of the same map are, by which it is told apart ([JourneyMapNotes]). */
        val day: Path get() = JourneyMapFiles.mapFolder(folder.parent, null)
    }

    /**
     * Where [dimension]'s chunks go in the world you are in; null outside one. With its [dimensionFolder],
     * in the world that is of, which on a network may be another than the one you are in.
     */
    fun placeOf(dimension: String, dimensionFolder: Path? = null): Place? {
        val level = Minecraft.getInstance().level ?: return null
        val here = JourneyMapFiles.chunkCacheFolder(dimension)?.plain()
        val folder = dimensionFolder?.let { JourneyMapFiles.chunkCacheIn(it).plain() } ?: here ?: return null
        val heights = if (folder == here && MapExposerClient.dimensionOf(level) == dimension) level.minY to level.maxY + 1 else null
        return Place(dimension, Session.folderHere(), folder, level.registryAccess(), heights)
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
    internal class NotOpened(val folder: Path) : IOException("JourneyMap does not have it open")

    /** The folders [NotOpened] was logged for, until JourneyMap has them open. */
    internal val toldNotOpened = ConcurrentHashMap.newKeySet<Path>()

    /** The folders whose unreadable chunks were logged. */
    internal val toldUnread = ConcurrentHashMap.newKeySet<Path>()

    private val storageField by lazy { JMChunkCache::class.java.getDeclaredField("storage").apply { isAccessible = true } }
    private val folderField by lazy { JMChunkStorage::class.java.getDeclaredField("folderPath").apply { isAccessible = true } }

    /** The storage JourneyMap has open, and its folder. */
    internal fun opened(): Pair<Any, Path>? = storageField.get(JMChunkCache.INSTANCE)?.let { it to (folderField.get(it) as Path).plain() }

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
        val folder = JourneyMapFiles.chunkCacheFolder(MapExposerClient.dimensionOf(level))?.plain()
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
    internal inline fun <T> whileOpen(folder: Path, use: (storage: Any) -> T): T? = synchronized(JMChunkCache.INSTANCE) {
        opened()?.takeIf { it.second == folder }?.let {
            if (neverOpened == folder) neverOpened = null
            toldNotOpened.remove(folder)
            use(it.first)
        }
    }

    /** Where chunks go: JourneyMap's own open cache, or the folder's files; nowhere any more once [stopped]. */
    internal class Target(val place: Place, private val minBuild: Int, private val maxBuild: Int, private val stopped: () -> Boolean) {
        private val folder = place.folder
        private val registries = place.registries
        private val builder = JourneyMapCacheChunkBuilder(registries, minBuild, maxBuild, ::topOf)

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
                for (i in kinds.indices) JMChunkCache.INSTANCE.getMemOnly(ChunkPos(InRegion.x(rx, i), InRegion.z(rz, i)))?.let { kinds[i] = kindOf(it) }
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

        /** Chunk [index] of region ([rx], [rz]) with the columns of [added] that [keep] allows over [base]'s ([JourneyMapCacheChunkBuilder.build]), marked [mark]. */
        fun build(
            rx: Int, rz: Int, index: Int, base: JourneyMapChunkCache.Chunk?, added: SharedTerrain.SharedChunk?, keep: (Int) -> Boolean, mark: IntArray,
            forDayMap: Boolean = false,
        ): JMChunkSnapshot? {
            val make = construct ?: return null
            val built = builder.build(base, added, keep, evenIfEmpty = mark === WITHDRAWN, forDayMap) ?: return null
            val bottom = built.light[0] ?: DataLayer().also { built.light[0] = it }
            for (m in MARK_AT.indices) bottom.set(MARK_AT[m][0], 0, MARK_AT[m][1], mark[m])
            return make.newInstance(ChunkPos(InRegion.x(rx, index), InRegion.z(rz, index)), built.sections, minBuild shr 4, minBuild, maxBuild, heightsOf(built.surface), built.light)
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
        private fun topOf(state: BlockState?): JourneyMapGroundUnder.Top = if (state == null) JourneyMapGroundUnder.Top.NONE else tops.getOrPut(state) {
            val block = BlockMD.get(state)
            when {
                !block.isIgnore && !block.hasFlag(BlockFlag.NoTopo) && !block.hasAnyFlag(BlockMD.FlagsPlantAndCrop) -> JourneyMapGroundUnder.Top.GROUND
                state.`is`(BlockTags.LEAVES) || state.`is`(BlockTags.LOGS) -> JourneyMapGroundUnder.Top.TREE
                else -> JourneyMapGroundUnder.Top.PLANT
            }
        }

        private val tops = HashMap<BlockState, JourneyMapGroundUnder.Top>()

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

        private fun indexOf(chunk: JMChunkSnapshot): Int = InRegion.index(chunk.chunkPos.x, chunk.chunkPos.z)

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

    /** Chunks left waiting for JourneyMap to write before more are put: well under the 1024 it holds. */
    private const val MOST_WAITING = 512

    private const val SETTLE_WAIT_S = 15L

    /** For JourneyMap to open the cache of a dimension you just came into. */
    private const val OPEN_WAIT_S = 15L

    /** Your dimension's folder is asked for again after this. */
    private const val HERE_NS = 500_000_000L
}
