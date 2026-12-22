package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapTerrainSave
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.isWaterBlock
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import journeymap.client.model.block.BlockFlag
import journeymap.client.model.block.BlockMD
import journeymap.common.chunk.JMChunkCache
import journeymap.common.chunk.JMChunkSnapshot
import journeymap.common.chunk.JMChunkStorage
import net.minecraft.client.Minecraft
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import net.minecraft.world.level.levelgen.Heightmap
import java.lang.reflect.Constructor
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.BitSet
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
 * its place ([Batch.clear], [restored]), which saving leaves out; what was there is kept beside the
 * copy of the map made just then ([KEPT]), so undoing a clear, or a redo, puts it back too.
 *
 * Written through JourneyMap's own cache for the dimension it has open (the one you are in), and
 * through a cache store of its kind for any other, which JourneyMap does not have open then.
 * Hooks into JourneyMap's inner classes: if they change, this stops with a line in the log, and
 * only saving loses the downloaded and shared areas, as before.
 */
internal object JourneyMapCacheWrites {

    enum class Kind { ABSENT, REAL, ADDED, WITHDRAWN }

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

    private fun kindOf(snapshot: JMChunkSnapshot): Kind = try {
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
     * One job's writes into [dimension]'s cache, on a thread of their own, in the order handed over;
     * the chunks written are listed beside its copies in [backups] for an undo ([restored]).
     */
    class Batch(private val dimension: String, private val backups: Path) {
        private val thread = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer JourneyMap cache"))
        private var target: Target? = null
        @Volatile var written = 0
            private set
        private val waiting = AtomicInteger()

        /** Regions handed over and not yet written. */
        val pending: Int get() = waiting.get()

        /**
         * The columns of [region] that [keep] (`x * 16 + z` within each chunk, by chunk index) allows,
         * into the cache wherever it has no chunk of its own.
         */
        fun add(region: SharedTerrain.Region, keep: (chunkIndex: Int, column: Int) -> Boolean) =
            hand(region.regionX, region.regionZ) { written += putIn(it, region, ledgerIn(backups), keep) }

        /** Takes back what is in the cache of [chunks] (`z * 32 + x`) of region ([regionX], [regionZ]), cleared off the map: only this mod's. */
        fun clear(regionX: Int, regionZ: Int, chunks: BitSet) =
            hand(regionX, regionZ) { takeOut(it, regionX, regionZ, chunks, backups) }

        private fun hand(regionX: Int, regionZ: Int, write: (Target) -> Unit) {
            if (!working) return
            waiting.incrementAndGet()
            thread.execute {
                try {
                    val target = target ?: Target.of(dimension)?.also { target = it } ?: return@execute
                    synchronized(files) { target.use(write) }
                } catch (e: Throwable) {
                    stop(Ui.text("skysmapexposer.jm.writing_region", regionX, regionZ), e)
                } finally {
                    waiting.decrementAndGet()
                }
            }
        }

        /** Once everything handed over is written: the files closed, and [done] told how many chunks went in. */
        fun close(done: (Int) -> Unit) {
            thread.execute {
                try { target?.flush() } catch (e: Throwable) { Log.warn("Could not save JourneyMap's chunk cache: {}", e.toString()) }
                done(written)
            }
            thread.shutdown()
        }
    }

    /**
     * One region's writes on the calling thread, off the client's, for live sync, which has no job:
     * as [Batch.add], listed beside the copies in [backups], or nowhere if null (its region has no
     * copy there to be undone from).
     */
    fun add(dimension: String, region: SharedTerrain.Region, backups: Path?, keep: (chunkIndex: Int, column: Int) -> Boolean) {
        if (!working) return
        try {
            val target = Target.of(dimension) ?: return
            synchronized(files) { target.use { putIn(it, region, backups?.let(::ledgerIn), keep) } }
            target.flush()
        } catch (e: Throwable) {
            stop(Ui.text("skysmapexposer.jm.writing_region", region.regionX, region.regionZ), e)
        }
    }

    /**
     * The columns of [region] that [keep] allows, into [target] wherever it has no chunk of its own;
     * those that were not this mod's already are listed in [ledger]: undoing a second download of
     * the same land leaves the first's. How many chunks were written.
     */
    private fun putIn(target: Target, region: SharedTerrain.Region, ledger: Path?, keep: (chunkIndex: Int, column: Int) -> Boolean): Int {
        val kinds = target.kinds(region.regionX, region.regionZ)
        val lines = StringBuilder()
        val put = BitSet(32 * 32)
        for (index in 0 until 32 * 32) {
            val chunk = region.chunks[index] ?: continue
            if (kinds[index] == Kind.REAL) continue
            val cx = region.regionX * 32 + (index and 31)
            val cz = region.regionZ * 32 + (index shr 5)
            val snapshot = target.build(cx, cz, chunk, { keep(index, it) }, ADDED) ?: continue
            // JourneyMap may have mapped it for real since the region was read.
            if (!target.stillFree(cx, cz)) continue
            target.put(snapshot)
            put.set(index)
            if (kinds[index] != Kind.ADDED) lines.append(cx).append(' ').append(cz).append('\n')
        }
        if (put.isEmpty) return 0
        if (lines.isNotEmpty() && ledger != null) Files.writeString(ledger, lines, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        // In the files before anything reads them to draw.
        target.flush()
        JourneyMapOtherMaps.rewritten(target.server, target.dimension, region.regionX, region.regionZ, put)
        return put.cardinality()
    }

    /**
     * Takes back those of [chunks] (`z * 32 + x`) of region ([rx], [rz]) that are this mod's: each
     * becomes an empty marked one, once what it held is kept in [keepIn] ([KEPT]). One explored
     * since is left alone. How many were taken back.
     */
    private fun takeOut(target: Target, rx: Int, rz: Int, chunks: BitSet, keepIn: Path): Int {
        val kinds = target.kinds(rx, rz)
        val ours = chunks.stream().filter { kinds[it] == Kind.ADDED }.toArray()
        if (ours.isEmpty()) return 0
        val held = target.columns(rx, rz)
        val folder = keepIn.resolve(KEPT)
        Files.createDirectories(folder)
        JMChunkStorage(folder).use { kept ->
            for (index in ours) {
                val columns = held.chunks[index] ?: continue
                target.build(rx * 32 + (index and 31), rz * 32 + (index shr 5), columns, { true }, ADDED)?.let { target.write(kept, it) }
            }
            kept.flush()
        }
        val empty = SharedTerrain.SharedChunk()
        var taken = 0
        for (index in ours) {
            val cx = rx * 32 + (index and 31)
            val cz = rz * 32 + (index shr 5)
            if (!target.stillFree(cx, cz)) continue
            target.put(target.build(cx, cz, empty, { false }, WITHDRAWN, evenIfEmpty = true) ?: continue)
            taken++
        }
        target.flush()
        JourneyMapOtherMaps.changed(target.dimension, rx, rz)
        return taken
    }

    /** Whether restoring the copies in [batch] has anything to change in the cache ([restored]). */
    fun concerns(batch: Path): Boolean = Files.isRegularFile(ledgerIn(batch)) || Files.isDirectory(batch.resolve(KEPT))

    /**
     * After the copies in [from] were put back, those of before being in [before]: the chunks the
     * undone job wrote (its ledger) are taken back from [dimension]'s cache, and those it took back
     * itself ([KEPT]) are put in again; and [before] is given the same the other way round, for a
     * redo. With [only], just those regions' chunks (a restore that stopped part way put back no
     * others), and the rest stay in the ledger for a later restore. Off the client thread; how many
     * were taken back and put in.
     */
    fun restored(dimension: String, from: Path, before: Path, only: Set<Pair<Int, Int>>? = null): Pair<Int, Int> {
        if (!working) return 0 to 0
        var taken = 0
        var put = 0
        try {
            val target = Target.of(dimension) ?: return 0 to 0
            synchronized(files) {
                target.use {
                    val ledger = ledgerIn(from)
                    if (Files.isRegularFile(ledger)) {
                        val (byRegion, left) = listed(Files.readAllLines(ledger)).entries.partition { only == null || it.key in only }
                        for ((region, chunks) in byRegion) taken += takeOut(it, region.first, region.second, chunks, before)
                        if (left.isEmpty()) Files.deleteIfExists(ledger)
                        else Files.writeString(ledger, left.joinToString("") { (region, chunks) -> lines(region, chunks) })
                    }
                    val kept = from.resolve(KEPT)
                    if (Files.isDirectory(kept)) for (region in SharedTerrain.regionFiles(kept, JourneyMapChunkCache.FILE_NAME)) {
                        if (only != null && region !in only) continue
                        put += putIn(it, it.columns(region.first, region.second, kept), ledgerIn(before)) { _, _ -> true }
                    }
                }
            }
            target.flush()
        } catch (e: Throwable) {
            stop(Ui.text("skysmapexposer.jm.taking_back_undone_jobs"), e)
        }
        return taken to put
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

    /** Where [dimension]'s chunks go: JourneyMap's own open cache, or a store of the folder. */
    private class Target(
        val dimension: String,
        /** This mod's folder for the server, where what was drawn is noted ([JourneyMapOtherMaps]). */
        val server: Path?,
        private val folder: Path,
        private val registries: RegistryAccess,
        private val minBuild: Int,
        private val maxBuild: Int,
    ) {
        /**
         * Whether JourneyMap has this dimension's cache open (you are in it), asked at each use: a
         * trip through a portal during a job changes it, and its files must never have two writers.
         */
        private val open: Boolean
            get() = Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf) == dimension

        private val factory = PalettedContainerFactory.create(registries)
        private val biomes = registries.lookupOrThrow(Registries.BIOME)
        private val holders = HashMap<ResourceKey<Biome>, Holder<Biome>?>()
        private var store: JMChunkStorage? = null

        companion object {
            /** Where [dimension]'s chunks go; null, after saying so once in the log, if its build heights are not known. */
            fun of(dimension: String): Target? {
                val level = Minecraft.getInstance().level ?: return null
                val folder = JourneyMapFiles.chunkCacheFolder(dimension) ?: return null
                val open = level.dimension().identifier().toString() == dimension
                val (min, max) = (if (open) level.minY to level.maxY + 1 else heights(level.registryAccess(), folder, dimension))
                    ?: return null.also {
                        if (unknownHeights.add(dimension)) Log.warn("Not keeping downloaded and shared areas of {} in JourneyMap's chunk cache: its build heights are not known until you visit it", dimension)
                    }
                return Target(dimension, JourneyMapEdits.serverFolder(), folder, level.registryAccess(), min, max)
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
            // Only the light is needed, for the mark: the blocks are left undecoded.
            val read = JourneyMapChunkCache.readRegion(JourneyMapChunkCache.file(folder, rx, rz), registries, withLight = true)
            val kinds = Array(32 * 32) { kindOf(read[it]) }
            if (open) for (i in kinds.indices) {
                val snapshot = JMChunkCache.INSTANCE.getMemOnly(ChunkPos(rx * 32 + (i and 31), rz * 32 + (i shr 5))) ?: continue
                kinds[i] = kindOf(snapshot)
            }
            return kinds
        }

        /** False if JourneyMap now holds a chunk of its own at ([cx], [cz]) in memory. */
        fun stillFree(cx: Int, cz: Int): Boolean {
            if (!open) return true
            val held = JMChunkCache.INSTANCE.getMemOnly(ChunkPos(cx, cz)) ?: return true
            return kindOf(held) != Kind.REAL
        }

        /**
         * Chunk ([cx], [cz]) holding the columns of [chunk] that [keep] allows, marked [mark]; null
         * if none are, unless [evenIfEmpty].
         */
        fun build(cx: Int, cz: Int, chunk: SharedTerrain.SharedChunk, keep: (Int) -> Boolean, mark: IntArray, evenIfEmpty: Boolean = false): JMChunkSnapshot? {
            val make = construct ?: return null
            val count = (maxBuild - minBuild) shr 4
            val minSection = minBuild shr 4
            val biomeLayers = Array(count) { factory.createForBiomes() }
            val sections = Array(count) { LevelChunkSection(factory.createForBlockStates(), biomeLayers[it]) }
            val light = arrayOfNulls<DataLayer>(count)
            val surface = IntArray(256) { minBuild }
            val cellBiome = arrayOfNulls<Holder<Biome>>(16)
            var any = false
            fun set(x: Int, y: Int, z: Int, state: BlockState) {
                if (y < minBuild || y >= maxBuild) return
                sections[(y shr 4) - minSection].setBlockState(x, y and 15, z, state, false)
            }
            val under = GroundUnder.heights(Array(256) { i -> topOf(chunk.state[i]) }, chunk.height)
            for (x in 0 until 16) for (z in 0 until 16) {
                val i = x * 16 + z
                val state = chunk.state[i] ?: continue
                if (!keep(i)) continue
                any = true
                val ground = chunk.height[i].toInt()
                set(x, ground, z, state)
                if (under[i] != GroundUnder.NONE) set(x, under[i], z, Blocks.DIRT.defaultBlockState())
                // Over the ground, as deep as the file has it: water from the bottom, and any other
                // layer (ice, glass, leaves) a block each at the top.
                val overlays = chunk.overlays[i].orEmpty()
                var top = maxOf(ground, chunk.top[i].toInt())
                if (top == ground && overlays.isNotEmpty()) top = ground + overlays.sumOf { if (isWaterBlock(it.state)) it.opacity.coerceAtLeast(1) else 1 }
                val solid = overlays.filterNot { isWaterBlock(it.state) }
                val water = overlays.firstOrNull { isWaterBlock(it.state) }
                var y = ground + 1
                val waterTop = top - solid.size
                if (water != null) while (y <= waterTop) set(x, y++, z, water.state)
                for (layer in solid) set(x, y++, z, layer.state)
                val highest = maxOf(ground, y - 1)
                surface[x + z * 16] = (highest + 1).coerceIn(minBuild, maxBuild)
                val lit = chunk.light[i].toInt() and 15
                if (lit > 0 && highest + 1 < maxBuild) {
                    val above = highest + 1
                    (light[(above shr 4) - minSection] ?: DataLayer().also { light[(above shr 4) - minSection] = it }).set(x, above and 15, z, lit)
                }
                val cell = (x shr 2) * 4 + (z shr 2)
                if (cellBiome[cell] == null) cellBiome[cell] = chunk.biome[i]?.let(::holder)
            }
            if (!any && !evenIfEmpty) return null
            // Each 4 × 4 cell of columns gets the biome of the first column of it known, at every height.
            for (cell in 0 until 16) {
                val biome = cellBiome[cell] ?: continue
                //? if >=26.4 {
                /*// 26.4 keeps a biome per block: the cell's 4 × 4 columns, every height of each section.
                val bx = (cell shr 2) * 4
                val bz = (cell and 3) * 4
                for (layer in biomeLayers) layer.fillUnchecked(bx, 0, bz, bx + 3, 15, bz + 3, biome)
                *///?} else {
                for (layer in biomeLayers) for (by in 0 until 4) layer.set(cell shr 2, by, cell and 3, biome)
                //?}
            }
            val bottom = light[0] ?: DataLayer().also { light[0] = it }
            for (m in MARK_AT.indices) bottom.set(MARK_AT[m][0], 0, MARK_AT[m][1], mark[m])
            val heights = EnumMap<Heightmap.Types, IntArray>(Heightmap.Types::class.java)
            heights[Heightmap.Types.WORLD_SURFACE] = surface
            heights[Heightmap.Types.MOTION_BLOCKING] = surface.copyOf()
            return make.newInstance(ChunkPos(cx, cz), sections, minSection, minBuild, maxBuild, heights, light)
        }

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

        /** The chunks of region ([rx], [rz]) as columns, from the cache as it is now, or from a store of its kind in [from]. */
        fun columns(rx: Int, rz: Int, from: Path? = null): SharedTerrain.Region {
            if (from == null) flush()
            val region = SharedTerrain.Region(rx, rz)
            JourneyMapChunkCache.readRegion(JourneyMapChunkCache.file(from ?: folder, rx, rz), registries, withBlocks = true)
                .forEachIndexed { i, chunk -> region.chunks[i] = chunk?.let(JourneyMapTerrainSave::columns) }
            return region
        }

        fun write(into: JMChunkStorage, snapshot: JMChunkSnapshot) = into.write(snapshot, registries)

        fun put(snapshot: JMChunkSnapshot) {
            if (open) {
                // JourneyMap opened it since this began: this mod's own store lets go first.
                letGo()
                settle(MOST_WAITING)
                JMChunkCache.INSTANCE.put(snapshot, registries)
            } else {
                (store ?: JMChunkStorage(folder).also { store = it }).write(snapshot, registries)
            }
        }

        /** [write], then its own store let go of: held only under [files], so the files never have two writers. */
        fun use(write: (Target) -> Unit) {
            try { write(this) } finally { letGo() }
        }

        /** What was put is in the files. */
        fun flush() {
            if (open) {
                settle(0)
                JMChunkCache.INSTANCE.flush()
            }
            store?.flush()
        }

        private fun letGo() {
            val held = store ?: return
            store = null
            held.use { it.flush() }
        }

        private fun holder(key: ResourceKey<Biome>): Holder<Biome>? = holders.getOrPut(key) { biomes.get(key).orElse(null) }
    }

    /** Each chunk of region ([rx], [rz]) of [dimension] by kind, `z * 32 + x`; null if this is not working or its cache is not known. Off the client thread. */
    fun kindsIn(dimension: String, rx: Int, rz: Int): Array<Kind>? {
        if (!working) return null
        // Only read: nothing to close.
        return Target.of(dimension)?.kinds(rx, rz)
    }

    /** The ledger of a job whose backups go in [backups], listing the chunks it put in the cache. */
    private fun ledgerIn(backups: Path): Path = backups.resolve(LEDGER)

    /** Held while the cache is written: jobs, live sync and restores may each be at it, on threads of their own. */
    private val files = Any()

    private const val LEDGER = "journeymap-cache.txt"

    /** Chunks left waiting for JourneyMap to write before more are put: well under the 1024 it holds. */
    private const val MOST_WAITING = 512

    private const val SETTLE_WAIT_S = 15L

    /** The folder beside a job's copies with the chunks it took out of the cache, in files as JourneyMap's own. */
    private const val KEPT = "journeymap-cache"
}
