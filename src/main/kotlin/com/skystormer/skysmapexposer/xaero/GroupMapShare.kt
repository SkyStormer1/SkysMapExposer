package com.skystormer.skysmapexposer.xaero

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.ShareFormat.Step
import com.skystormer.skysmapexposer.SharedTerrain
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.chunkKey
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import java.util.concurrent.CompletableFuture
import java.util.function.BiFunction
import java.util.function.Function
import java.util.function.Supplier

/**
 * Your Xaero map for Sky's Map Sync, which swaps it with friends through its room: it reads the
 * chunks a friend asks for, and writes friends' chunks into yours, only where you have never mapped
 * anything, each region backed up first (as a shared map file is added, with an undo).
 *
 * The dimension the world map is on, any of its cave layers, goes through Xaero's own map in memory;
 * any other dimension through Xaero's own reader and saver on its thread ([AwayWriter]). Xaero loads
 * and saves its files itself, so its files are never written here.
 *
 * Shared in Fabric's object share under [KEY] as a `Map<String, Any>`; keep the names and shapes the
 * same in both mods:
 * - `shown`: `Supplier<String?>`, the dimension and layer on the world map, `"minecraft:overworld|layer"`.
 * - `visits`: `Function<String, Map<Long, LongArray>?>`, the chunks of a dimension you loaded yourself
 *   by region ([com.skystormer.skysmapexposer.VisitLog.regions]); null when this server is not set up here.
 * - `read`: `BiFunction<String, LongArray, CompletableFuture<ByteArray?>>`, given `"dimension|layer"`
 *   and chunk keys ([chunkKey]) of one region, those of them your map has, packed as in a `.smemap`
 *   file (empty if none); null if it cannot now (busy, or Xaero has no map of that dimension yet).
 * - `readParts`: the same as `read`, in parts of at most [PART_BYTES] each.
 * - `write`: `BiFunction<String, List<ByteArray>, CompletableFuture<String?>>`, given
 *   `"dimension|layer|regionX|regionZ"` and friends' packed chunks of that region, newest first:
 *   null once writing has started, or why it could not (busy, another dimension shown, unreadable).
 * - `writeAway`: the same as `write`, for a dimension Xaero's map is not on ([AwayWriter]): null once
 *   written, "here" if Xaero's map is on it after all (use `write`), "busy" to try again later.
 * - `files`: `Function<String, Map<Int, Map<Long, Long>>?>`, the regions your map has a file for in a
 *   dimension, by layer, to when each was last written ([layerFiles]).
 * - `present`: `BiFunction<String, Long, CompletableFuture<LongArray?>>`, given `"dimension|layer"` and
 *   a region ([chunkKey]), which of its chunks your map has, as 16 longs of bits ([present]).
 * - `quiet`: `Consumer<Boolean>`, whether fills from friends stay out of chat (Map Sync sums them up).
 *
 * Calls may come from any thread. Xaero's map is touched on the client thread, a little each tick;
 * regions are read on [TerrainFormat.RegionReader.BACKGROUND] or Xaero's own thread, and checks
 * and reads of another dimension give up after [CHECK_WAIT].
 */
object GroupMapShare {
    const val KEY = "skysmapexposer:group_map"

    private class Asked(val dimension: String, val layer: Int, val regionX: Int, val regionZ: Int, val keys: Set<Long>, val answer: CompletableFuture<ByteArray?>)

    private val waiting = java.util.concurrent.ConcurrentLinkedQueue<Asked>()
    private var reading: Pair<Asked, TerrainFormat.RegionReader>? = null

    fun register() {
        FabricLoader.getInstance().objectShare.put(KEY, mapOf<String, Any>(
            "shown" to Supplier<String?> { onClient { XaeroWriter.shown().first?.let { "${it.dimensionId}|${it.layer}" } } },
            // On Map Sync's own thread: the visit log is locked for readers there, and a long one is
            // a walk of every chunk visited, never to be done on the game's thread.
            "visits" to Function<String, Map<Long, LongArray>?> { dimension -> Session.current?.visits?.regions(dimension) },
            "read" to BiFunction<String, LongArray, CompletableFuture<ByteArray?>> { at, keys -> read(at, keys) },
            // The same, in parts of at most PART_BYTES each: one read of the region, however much is asked.
            "readParts" to BiFunction<String, LongArray, CompletableFuture<List<ByteArray>?>> { at, keys ->
                read(at, keys).thenApplyAsync({ it?.let(::split) }, TerrainFormat.RegionReader.BACKGROUND)
            },
            "write" to BiFunction<String, List<ByteArray>, CompletableFuture<String?>> { at, batches -> write(at, batches) },
            "files" to Function<String, Map<Int, Map<Long, Long>>?> { dimension -> layerFiles(dimension) },
            "present" to BiFunction<String, Long, CompletableFuture<LongArray?>> { at, region -> present(at, region) },
            "writeAway" to BiFunction<String, List<ByteArray>, CompletableFuture<String?>> { at, batches -> write(at, batches, away = true) },
            "quiet" to java.util.function.Consumer<Boolean> { quiet = it },
        ))
    }

    /** Read off the client thread ([TerrainFormat.RegionReader.background]); off only to compare, in tests. */
    @Volatile var background = true

    /** Fills from friends say nothing in chat: Sky's Map Sync sums them up itself (its setting). */
    @Volatile private var quiet = false

    /**
     * The regions your map has a file for in [dimension] (Xaero's map must be on it), by layer (the
     * surface and each cave layer), keyed as [chunkKey] keys regions, to when each was last written;
     * null when it is not on it.
     */
    private fun layerFiles(dimension: String): Map<Int, Map<Long, Long>>? {
        // The dimension shown, or any other your map has (its files are listed all the same).
        val base = onClient { XaeroWriter.shown().first?.takeIf { it.dimensionId == dimension }?.base ?: AwayWriter.folderOf(dimension) } ?: return null
        val layers = HashMap<Int, Map<Long, Long>>()
        regionFiles(XaeroWriter.layerFolder(base, XaeroWriter.SURFACE))?.let { layers[XaeroWriter.SURFACE] = it }
        try {
            val caves = base.resolve("caves")
            if (java.nio.file.Files.isDirectory(caves)) java.nio.file.Files.list(caves).use { dirs ->
                for (dir in dirs.toList().take(64)) {
                    val layer = dir.fileName.toString().toIntOrNull() ?: continue
                    regionFiles(dir)?.takeIf { it.isNotEmpty() }?.let { layers[layer] = it }
                }
            }
        } catch (e: Exception) {
            Log.warn("Map Sync map: could not list your cave layers: {}", e.toString())
        }
        return layers
    }

    private fun regionFiles(folder: java.nio.file.Path): Map<Long, Long>? = try {
        java.nio.file.Files.list(folder).use { files ->
            files.toList().mapNotNull { f ->
                // Parsed as backups parse them: a name with a number too long for one is skipped, not the whole folder.
                val name = f.fileName.toString().takeIf { MapBackup.REGION_FILE.matches(it) } ?: return@mapNotNull null
                val (x, z) = com.skystormer.skysmapexposer.Backups.regionOf(name) ?: return@mapNotNull null
                chunkKey(x, z) to java.nio.file.Files.getLastModifiedTime(f).toMillis()
            }.toMap()
        }
    } catch (e: Exception) {
        null
    }

    private class Check(val dimension: String, val layer: Int, val regionX: Int, val regionZ: Int, val answer: CompletableFuture<LongArray?>, var since: Long = 0L)

    private val checks = java.util.concurrent.ConcurrentLinkedQueue<Check>()
    private var checking: Check? = null

    /** Which chunks your map has of region [region] at [at] (`dimension|layer`), as 16 longs of bits (`z * 32 + x`). */
    private fun present(at: String, region: Long): CompletableFuture<LongArray?> {
        val answer = CompletableFuture<LongArray?>()
        val parts = at.split('|')
        val layer = parts.getOrNull(1)?.toIntOrNull()
        if (parts.size != 2 || layer == null || checks.size >= MOST_WAITING) return answer.also { it.complete(null) }
        checks.add(Check(parts[0], layer, region.toInt(), (region shr 32).toInt(), answer))
        return answer
    }

    /** Checks one region at a time: has Xaero load it, then looks which chunks it has. Client thread. */
    private fun tickChecks() {
        val check = checking ?: (checks.poll() ?: return).also { checking = it; it.since = System.currentTimeMillis() }
        fun done(bits: LongArray?) {
            checking = null
            // Whichever way the check ended: a read left behind would answer the next check, of another region.
            awayCheck = null
            check.answer.complete(bits)
        }
        val shown = XaeroWriter.shown().first
        val processor = xaero.map.WorldMapSession.getCurrentSession()?.mapProcessor
        if (shown == null || processor == null) return done(null)
        if (shown.dimensionId != check.dimension) {
            // Another dimension: its file read on Xaero's thread ([AwayWriter.startRead]), nothing written.
            val running = awayCheck ?: run {
                val bits = java.util.BitSet(1024)
                awayBits = bits
                AwayWriter.startRead(check.dimension, check.layer, check.regionX, check.regionZ) { region ->
                    TerrainFormat.chunksIn(region, bits)
                }.also { awayCheck = it }
            }
            if (!running.isDone) {
                // Xaero's thread may not take it for a while (a world starting); never hold up every
                // other check and read for it.
                if (System.currentTimeMillis() - check.since > CHECK_WAIT) done(null)
                return
            }
            val why = try { running.get() } catch (e: Exception) { "failed" }
            return done(when (why) {
                null -> awayBits.toLongArray().copyOf(16)
                "nothing" -> LongArray(16)
                else -> null
            })
        }
        val folder = XaeroWriter.layerFolder(shown.base, check.layer)
        if (!java.nio.file.Files.exists(folder.resolve(MapBackup.regionFile(check.regionX, check.regionZ)))) return done(LongArray(16))
        val region = XaeroWriter.forReading(processor, folder, check.regionX, check.regionZ, check.layer)
        if (region == null) {
            if (System.currentTimeMillis() - check.since > CHECK_WAIT) {
                // Asked to load as "being written"; take that back, or Xaero keeps its full data and saves it again.
                processor.getLeafMapRegion(check.layer, check.regionX, check.regionZ, false)?.let(XaeroWriter::release)
                return done(null)
            }
            return
        }
        val bits = java.util.BitSet(1024)
        synchronized(region) {
            TerrainFormat.chunksIn(region, bits)
        }
        XaeroWriter.release(region)
        done(bits.toLongArray().copyOf(16))
    }

    private var awayCheck: CompletableFuture<String?>? = null
    private var awayBits = java.util.BitSet(1024)

    /** Your name, for the undo history. */
    private fun me(): String = Minecraft.getInstance().player?.gameProfile?.name() ?: "?"

    private fun read(at: String, keys: LongArray): CompletableFuture<ByteArray?> {
        val answer = CompletableFuture<ByteArray?>()
        val parts = at.split('|')
        val layer = parts.getOrNull(1)?.toIntOrNull()
        if (parts.size != 2 || layer == null || keys.isEmpty() || keys.size > 1024) return answer.also { it.complete(null) }
        val rx = keys[0].toInt() shr 5
        val rz = (keys[0] shr 32).toInt() shr 5
        // All of one region.
        if (keys.any { (it.toInt() shr 5) != rx || ((it shr 32).toInt() shr 5) != rz }) return answer.also { it.complete(null) }
        if (waiting.size >= MOST_WAITING) return answer.also { it.complete(null) }
        waiting.add(Asked(parts[0], layer, rx, rz, keys.toHashSet(), answer))
        return answer
    }

    /** Reads what was asked, one at a time, within a small budget a tick. Client thread. */
    fun tick() {
        if (reading == null) tickChecks()
        if (checking != null) return
        // A region of another dimension is read on Xaero's thread ([readAway]), one at a time.
        if (away?.isDone == false) {
            if (System.currentTimeMillis() - awaySince <= CHECK_WAIT) return
            // Never answered by Xaero's thread: answered "cannot now" rather than holding up every read.
            awayAsked?.answer?.complete(null)
        }
        away = null
        awayAsked = null
        val current = reading ?: run {
            val next = waiting.poll() ?: return
            val shown = XaeroWriter.shown().first
            if (shown == null || BlueMapDownload.running || TerrainFiles.busy) {
                next.answer.complete(null)
                return
            }
            if (shown.dimensionId != next.dimension) {
                awaySince = System.currentTimeMillis()
                awayAsked = next
                away = readAway(next)
                return
            }
            val me = me()
            val (reader, _) = TerrainFormat.RegionReader.forRegions(me, listOf(next.regionX to next.regionZ), next.layer) { cx, cz -> chunkKey(cx, cz) in next.keys }
            if (reader == null) {
                next.answer.complete(null)
                return
            }
            (next to reader).also { reading = it }
        }
        val (asked, reader) = current
        reader.budget = BUDGET
        reader.background = background
        when (val step = reader.next()) {
            is Step.Waiting -> {}
            is Step.Failed -> finish(current, null)
            is Step.Done -> finish(current, ByteArray(0))
            is Step.Ready -> finish(current, try { step.bytes } catch (e: Exception) { null })
        }
        if (asked.answer.isDone && reading === current) reading = null
    }

    /** [bytes] (one region's chunks) as parts of at most about [PART_BYTES] each, every part whole on its own. */
    private fun split(bytes: ByteArray): List<ByteArray> {
        if (bytes.size <= PART_BYTES) return listOf(bytes)
        val region = try {
            val sizes = HashMap<Pair<Int, Int>, SharedTerrain.Region>()
            com.skystormer.skysmapexposer.ShareFormat.open(bytes, Int.MAX_VALUE, Int.MAX_VALUE) { batch -> SharedTerrain.readBatch(batch.input, batch.count, sizes) }
            sizes.values.singleOrNull() ?: return emptyList()
        } catch (e: Exception) {
            Log.warn("Map Sync map: could not split what was read: {}", e.toString())
            return emptyList()
        }
        val chunks = region.chunks.withIndex().filter { it.value != null }
        val pieces = (bytes.size + PART_BYTES - 1) / PART_BYTES + 1
        val each = (chunks.size + pieces - 1) / pieces
        val me = me()
        val area = com.skystormer.skysmapexposer.ShareFormat.Area(region.regionX * 32, region.regionZ * 32, region.regionX * 32 + 31, region.regionZ * 32 + 31)
        val groups = chunks.chunked(maxOf(1, each))
        return groups.mapIndexed { n, group ->
            val writer = SharedTerrain.Writer()
            for ((i, chunk) in group) writer.chunk(region.regionX * 32 + (i and 31), region.regionZ * 32 + (i shr 5), chunk!!)
            writer.pack(com.skystormer.skysmapexposer.ShareFormat.Header(me, "", 0, n, groups.size, area))
        }
    }

    private var away: CompletableFuture<*>? = null
    private var awaySince = 0L
    private var awayAsked: Asked? = null

    /**
     * [read] for a dimension Xaero's map is not on: Xaero's reader loads the region's file on its own
     * thread ([AwayWriter.startRead]), it is read there, and packed off the client thread. Client thread.
     */
    private fun readAway(next: Asked): CompletableFuture<*> {
        val base = AwayWriter.folderOf(next.dimension) ?: return CompletableFuture.completedFuture(null).also { next.answer.complete(null) }
        val folder = XaeroWriter.layerFolder(base, next.layer)
        val rx = next.regionX
        val rz = next.regionZ
        val area = com.skystormer.skysmapexposer.ShareFormat.Area(rx * 32, rz * 32, rx * 32 + 31, rz * 32 + 31)
        val collector = TerrainFormat.TerrainBody(area).also {
            it.keep = { cx, cz -> chunkKey(cx, cz) in next.keys }
            it.age = MapBackup.age(next.dimension, folder)
        }
        val me = me()
        return AwayWriter.startRead(next.dimension, next.layer, rx, rz) { region -> collector.read(region, rx, rz) }
            .thenApplyAsync({ why ->
                when (why) {
                    null -> if (collector.chunks == 0) ByteArray(0) else collector.pack(com.skystormer.skysmapexposer.ShareFormat.Header(me, next.dimension, 0, 0, 1, area))
                    "nothing" -> ByteArray(0)
                    else -> {
                        Log.info("Map Sync map: {} region {}_{} not read: {}", next.dimension, rx, rz, why)
                        null
                    }
                }
            }, TerrainFormat.RegionReader.BACKGROUND)
            .whenComplete { bytes, e -> next.answer.complete(if (e != null) null else bytes) }
    }

    private fun finish(current: Pair<Asked, TerrainFormat.RegionReader>, bytes: ByteArray?) {
        current.second.close()
        reading = null
        current.first.answer.complete(bytes)
    }

    private fun write(at: String, batches: List<ByteArray>, away: Boolean = false): CompletableFuture<String?> {
        val answer = CompletableFuture<String?>()
        val parts = at.split('|')
        val layer = parts.getOrNull(1)?.toIntOrNull()
        val rx = parts.getOrNull(2)?.toIntOrNull()
        val rz = parts.getOrNull(3)?.toIntOrNull()
        if (parts.size != 4 || layer == null || rx == null || rz == null || batches.isEmpty()) return answer.also { it.complete("bad request") }
        // Read off the client thread, strictly (a friend's bytes): newest first, each chunk from the first that has it.
        val region = SharedTerrain.Region(rx, rz)
        for (bytes in batches) {
            val read = try {
                SharedTerrain.regionOf(bytes, rx, rz)
            } catch (e: Exception) {
                Log.warn("Map Sync map: a friend's chunks could not be read; left out: {}", e.toString())
                continue
            }
            for (i in read.chunks.indices) if (region.chunks[i] == null) region.chunks[i] = read.chunks[i]
        }
        if (region.chunks.all { it == null }) return answer.also { it.complete("nothing readable") }
        if (away) {
            Minecraft.getInstance().execute {
                try {
                    AwayWriter.start(parts[0], layer, rx, rz, TerrainFormat.SharedRegion(region)).whenComplete { why, e ->
                        answer.complete(if (e != null) "failed: ${e.javaClass.simpleName}" else why)
                    }
                } catch (e: Exception) {
                    answer.complete("failed: ${e.javaClass.simpleName}")
                }
            }
            return answer
        }
        Minecraft.getInstance().execute {
            try {
                if (TerrainFiles.busy || BlueMapDownload.running) {
                    answer.complete("busy")
                    return@execute
                }
                val pixels: XaeroWriter.Pixels = TerrainFormat.SharedRegion(region)
                val started = BlueMapDownload.startLocal(
                    listOf(Triple(rx, rz) { pixels }), parts[0], layer, unexploredOnly = true,
                    title = Ui.text("skysmapexposer.group.filling_from_friends"),
                    doing = Ui.text("skysmapexposer.group.filling_from_friends"),
                    source = Ui.text("skysmapexposer.group.friends_map"),
                    // Only what was added: your own chunks are never replaced, so "updated" would always be 0.
                    summary = { t -> Ui.text("skysmapexposer.group.filled_new", "%,d".format(t.newChunks)) },
                    quiet = quiet,
                )
                answer.complete(if (started == null) BlueMapDownload.lastRefusal.ifEmpty { "busy" } else null)
            } catch (e: Exception) {
                answer.complete("failed: ${e.javaClass.simpleName}")
            }
        }
        return answer
    }

    fun leave() {
        AwayWriter.leave()
        reading?.let { finish(it, null) }
        while (true) (waiting.poll() ?: break).answer.complete(null)
        checking?.answer?.complete(null)
        checking = null
        awayCheck = null
        away = null
        awayAsked = null
        while (true) (checks.poll() ?: break).answer.complete(null)
    }

    private fun <T> onClient(work: () -> T): T? {
        val client = Minecraft.getInstance()
        // Never throws into Map Sync, on whichever thread it asks.
        if (client.isSameThread) return try { work() } catch (e: Exception) { null }
        return try {
            CompletableFuture.supplyAsync(work, client).get(10, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            null
        }
    }

    private const val BUDGET = 3_000_000L
    private const val CHECK_WAIT = 30_000L
    /** A part of an answer, packed: with sealing and text it stays well under a room message. */
    private const val PART_BYTES = 100 * 1024
    private const val MOST_WAITING = 8
}
