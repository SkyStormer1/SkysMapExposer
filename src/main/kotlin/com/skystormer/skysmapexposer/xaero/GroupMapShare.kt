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
 * Your Xaero map for Sky's Group Sync, which swaps it with friends through its room: it reads the
 * chunks a friend asks for, and writes friends' chunks into yours, only where you have never mapped
 * anything, each region backed up first (as a shared map file is added, with an undo).
 *
 * Only the dimension the world map is on, any of its cave layers, through Xaero's own map in memory:
 * Xaero loads and saves its files itself, so its files are never written here.
 *
 * Shared in Fabric's object share under [KEY] as a `Map<String, Any>`; keep the names and shapes the
 * same in both mods:
 * - `shown`: `Supplier<String?>`, the dimension and layer on the world map, `"minecraft:overworld|layer"`.
 * - `visits`: `Function<String, Map<Long, LongArray>?>`, the chunks of a dimension you loaded yourself
 *   by region ([com.skystormer.skysmapexposer.VisitLog.regions]); null when this server is not set up here.
 * - `read`: `BiFunction<String, LongArray, CompletableFuture<ByteArray?>>`, given `"dimension|layer"`
 *   and chunk keys ([chunkKey]) of one region, those of them your map has, packed as in a `.smemap`
 *   file (empty if none); null if it cannot now (another dimension shown, or busy).
 * - `write`: `BiFunction<String, List<ByteArray>, CompletableFuture<String?>>`, given
 *   `"dimension|layer|regionX|regionZ"` and friends' packed chunks of that region, newest first:
 *   null once writing has started, or why it could not (busy, another dimension shown, unreadable).
 * - `writeAway`: the same as `write`, for a dimension Xaero's map is not on ([AwayWriter]): null once
 *   written, "here" if Xaero's map is on it after all (use `write`), "busy" to try again later.
 *
 * Calls may come from any thread; the work is done on the client thread, a little each tick.
 */
object GroupMapShare {
    const val KEY = "skysmapexposer:group_map"

    private class Asked(val dimension: String, val layer: Int, val regionX: Int, val regionZ: Int, val keys: Set<Long>, val answer: CompletableFuture<ByteArray?>)

    private val waiting = java.util.concurrent.ConcurrentLinkedQueue<Asked>()
    private var reading: Pair<Asked, TerrainFormat.RegionReader>? = null

    fun register() {
        FabricLoader.getInstance().objectShare.put(KEY, mapOf<String, Any>(
            "shown" to Supplier<String?> { onClient { XaeroWriter.shown().first?.let { "${it.dimensionId}|${it.layer}" } } },
            "visits" to Function<String, Map<Long, LongArray>?> { dimension -> onClient { Session.current?.visits?.regions(dimension) } },
            "read" to BiFunction<String, LongArray, CompletableFuture<ByteArray?>> { at, keys -> read(at, keys) },
            "write" to BiFunction<String, List<ByteArray>, CompletableFuture<String?>> { at, batches -> write(at, batches) },
            "writeAway" to BiFunction<String, List<ByteArray>, CompletableFuture<String?>> { at, batches -> write(at, batches, away = true) },
        ))
    }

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
        val current = reading ?: run {
            val next = waiting.poll() ?: return
            val shown = XaeroWriter.shown().first
            if (shown == null || shown.dimensionId != next.dimension || BlueMapDownload.running || TerrainFiles.busy) {
                next.answer.complete(null)
                return
            }
            val me = Minecraft.getInstance().player?.gameProfile?.name() ?: "?"
            val (reader, _) = TerrainFormat.RegionReader.forRegions(me, listOf(next.regionX to next.regionZ), next.layer) { cx, cz -> chunkKey(cx, cz) in next.keys }
            if (reader == null) {
                next.answer.complete(null)
                return
            }
            (next to reader).also { reading = it }
        }
        val (asked, reader) = current
        reader.budget = BUDGET
        when (val step = reader.next()) {
            is Step.Waiting -> {}
            is Step.Failed -> finish(current, null)
            is Step.Done -> finish(current, ByteArray(0))
            is Step.Ready -> finish(current, try { step.bytes } catch (e: Exception) { null })
        }
        if (asked.answer.isDone && reading === current) reading = null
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
                Log.warn("Group Sync map: a friend's chunks could not be read; left out: {}", e.toString())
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
                    summary = null,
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
    }

    private fun <T> onClient(work: () -> T): T? {
        val client = Minecraft.getInstance()
        if (client.isSameThread) return work()
        return try {
            CompletableFuture.supplyAsync(work, client).get(10, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            null
        }
    }

    private const val BUDGET = 1_000_000L
    private const val MOST_WAITING = 8
}
