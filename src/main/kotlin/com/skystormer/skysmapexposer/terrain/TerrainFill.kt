package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.BiomeGuide
import com.skystormer.skysmapexposer.BlockGuesser
import com.skystormer.skysmapexposer.BlueMap
import com.skystormer.skysmapexposer.BlueMapPicture
import com.skystormer.skysmapexposer.CoarseScan
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.LowresSource
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.SharedTerrain
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.lruMap
import net.minecraft.client.Minecraft
import net.minecraft.core.Holder
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

/**
 * Experimental: fills Bobby, Voxy and Distant Horizons with terrain rebuilt from BlueMap, around
 * where you stand (or the whole BlueMap map when [radius] is 0), in the chunks they have nothing
 * for (plus upgrading BlueMap-synced surface chunks to 3D when a 3D source is chosen).
 *
 * Uses [Config.terrainFillSource]:
 *  - [Config.TerrainFillSource.HYBRID] (default, VSS-like): full 3D `.prbm` geometry (with deep
 *    cave filtering + surface shell) up to [HYBRID_3D_RADIUS] blocks / [HYBRID_3D_CHUNK_CAP]
 *    chunks, and improved lowres surface horizon beyond that for gigantic worlds (~4–6 GB RocksDB).
 *  - [Config.TerrainFillSource.DETAILED_3D]: full 3D `.prbm` everywhere in the chosen area.
 *  - [Config.TerrainFillSource.SURFACE]: compact 1:1 lowres surface shell only.
 */
object TerrainFill {

    /** Sizes offered, in blocks from you to the edge; `0` means the whole BlueMap map. */
    val RADII = listOf(500, 1000, 2000, 4000, 5000, 0)
    var radius = 2000

    /** Radius and chunk budget for the 3D core in [Config.TerrainFillSource.HYBRID] mode. */
    const val HYBRID_3D_RADIUS = 5_000
    const val HYBRID_3D_CHUNK_CAP = 400_000

    private const val BATCH = 4
    private const val MAX_TILE_BYTES = 32 * 1024 * 1024
    private const val CHECK_RINGS = 2
    private const val MAX_CHECK_SAMPLES = 12
    private const val LOGGED_FAILURES = 5
    private const val MAX_RECENT_HIRES = 24
    private const val MAX_DECODED_LOWRES = 16

    private class Job(
        val session: Session,
        val map: String,
        val dimension: String,
        val centre: ChunkPos,
        /** `0` means fill every rendered chunk BlueMap has. */
        val radiusChunks: Int,
        val source: Config.TerrainFillSource,
        val factory: PalettedContainerFactory,
        val registries: net.minecraft.core.RegistryAccess,
        val standingBiome: Holder<Biome>,
        val vanillaColors: (BlockState) -> Int,
        val textureBlocks: TextureBlocks?,
        val minY: Int,
        val height: Int,
        val targets: List<FillTarget>,
    ) {
        @Volatile var cancelled = false
        @Volatile var finished = false
        @Volatile var failed = false
        @Volatile var progressValue = 0f
        @Volatile var message = Ui.text("skysmapexposer.fill.starting")
        val sent = LinkedHashMap<String, Int>().also { m -> targets.forEach { m[it.name] = 0 } }
        val progress = FillProgress(targets, Ui.dimensionName(dimension) ?: dimension)
        var endedAt = 0L
    }

    @Volatile
    private var job: Job? = null

    val running: Boolean get() = job?.let { !it.finished } ?: false

    /** Small in-memory LRU of recently fetched 3D tiles so downloads don't re-fetch boundary tiles or bloat disk. */
    private val recentHires = lruMap<String, ByteArray>(MAX_RECENT_HIRES)

    fun status(): String? {
        val current = job ?: return null
        if (current.finished && System.currentTimeMillis() - current.endedAt > 60_000L) return null
        return current.message
    }

    /** Progress snapshot for the top-of-screen Vanilla bossbar while a forced fill runs. */
    fun bossBarSnapshot(): ProgressBossBar.Snapshot? {
        val current = job ?: return null
        val active = !current.finished && !current.cancelled
        val dim = Ui.dimensionName(current.dimension) ?: current.dimension
        val pct = (current.progressValue.coerceIn(0f, 1f) * 100).toInt()
        val title = if (active) Ui.text("skysmapexposer.bossbar.fill", dim, pct) else current.message
        return ProgressBossBar.Snapshot(
            title = title,
            fraction = current.progressValue,
            active = active,
            done = current.finished && !current.cancelled && !current.failed,
            failed = current.failed,
            endedAt = current.endedAt,
        )
    }

    fun cancel() {
        val current = job ?: return
        current.cancelled = true
        current.failed = true
        current.endedAt = System.currentTimeMillis()
    }

    /** Leaving the world: nothing more can be handed over. */
    fun forget() {
        val current = job
        current?.cancelled = true
        current?.targets?.forEach { runCatching { it.close() } }
        job = null
    }

    private class Checked(val problem: String?, val averageBytes: Long, val gzipped: Boolean = true)

    private val checked = HashMap<String, Checked>()
    private var checkedFor: Session? = null

    private fun checkedHere(session: Session): HashMap<String, Checked> {
        if (checkedFor !== session) {
            checked.clear()
            checkedFor = session
            synchronized(recentHires) { recentHires.clear() }
        }
        return checked
    }

    fun knownProblem(): String? {
        val session = Session.current ?: return null
        val level = Minecraft.getInstance().level ?: return null
        val map = session.server.markersFor(level.dimension().identifier().toString()) ?: return null
        return checkedHere(session)["$map:${Config.terrainFillSource.name}"]?.problem
    }

    class Estimate(val text: String)

    fun check(done: (problem: String?, estimate: Estimate?) -> Unit) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val player = minecraft.player ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val session = Session.current ?: return done(Ui.text("skysmapexposer.fill.this_server_has_no"), null)
        val map = session.server.markersFor(level.dimension().identifier().toString())
            ?: return done(Ui.text("skysmapexposer.fill.no_bluemap_map_set"), null)
        val chosen = FillTarget.chosen()
        if (chosen.isEmpty()) return done(Ui.text("skysmapexposer.fill.switch_on_at_least"), null)
        val x = player.blockX
        val z = player.blockZ
        val blocks = radius
        val source = Config.terrainFillSource
        val cacheKey = "$map:${source.name}"
        val known = checkedHere(session)
        background("SkysMapExposer terrain check") {
            val answer = known[cacheKey] ?: when (source) {
                Config.TerrainFillSource.SURFACE -> findSurfaceTiles(session, map, x, z)
                Config.TerrainFillSource.DETAILED_3D, Config.TerrainFillSource.HYBRID -> findHiresTiles(session, map, x, z, blocks)
            }
            val estimate = if (answer.problem != null) null else when (source) {
                Config.TerrainFillSource.SURFACE -> estimateSurface(session, map, x, z, blocks, answer.averageBytes, chosen)
                Config.TerrainFillSource.DETAILED_3D -> estimate3D(session, map, x, z, blocks, answer.averageBytes, answer.gzipped, chosen)
                Config.TerrainFillSource.HYBRID -> estimateHybrid(session, map, x, z, blocks, answer.averageBytes, answer.gzipped, chosen)
            }
            minecraft.execute {
                if (checkedFor === session) known[cacheKey] = answer
                done(answer.problem, estimate)
            }
        }
    }

    private fun findSurfaceTiles(session: Session, map: String, x: Int, z: Int): Checked {
        val noTerrain = Checked(Ui.text("skysmapexposer.fill.bluemap_map_has_no_surface", map), 0)
        return try {
            val layout = session.blueMap.layout(map)
            val cx = Math.floorDiv(x, layout.tileSize)
            val cz = Math.floorDiv(z, layout.tileSize)
            val sizes = ArrayList<Int>()
            for (ring in 0..CHECK_RINGS) {
                for ((dx, dz) in CoarseScan.ring(ring)) {
                    session.blueMap.tile(map, 1, cx + dx, cz + dz)?.let { sizes.add(it.size) }
                    if (sizes.size >= 4) break
                }
                if (sizes.size >= 4) break
            }
            if (sizes.isEmpty() && layout.lodCount > 1) {
                val scan = CoarseScan.scan(layout, x, z, { false }) { tx, tz -> session.blueMap.tile(map, layout.lodCount, tx, tz) }
                for ((tx, tz) in scan?.finest.orEmpty().take(4)) {
                    session.blueMap.tile(map, 1, tx, tz)?.let { sizes.add(it.size) }
                }
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, sizes.average().toLong())
        } catch (e: Exception) {
            Log.info("Terrain fill: BlueMap map '{}' has no usable surface tiles: {}", map, e.toString())
            noTerrain
        }
    }

    private fun findHiresTiles(session: Session, map: String, x: Int, z: Int, blocks: Int): Checked {
        val noTerrain = Checked(Ui.text("skysmapexposer.fill.bluemap_map_has_no", map), 0)
        return try {
            val layout = session.blueMap.hiresLayout(map)
            val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
            val sampleRadius = if (blocks == 0) HYBRID_3D_RADIUS else blocks
            val surfaceSample = lowres?.let { discoverSurfaceTiles(session.blueMap, map, it, x, z, sampleRadius) }
            val candidates = ArrayList<Pair<Int, Int>>()
            if (!surfaceSample.isNullOrEmpty()) {
                val list = surfaceSample.sortedBy { (lx, lz) -> abs(lx * lowres.tileSize - x) + abs(lz * lowres.tileSize - z) }
                val step = max(1, list.size / MAX_CHECK_SAMPLES)
                var i = 0
                while (i < list.size && candidates.size < MAX_CHECK_SAMPLES) {
                    val (lx, lz) = list[i]
                    val bx = lx * lowres.tileSize + lowres.tileSize / 2
                    val bz = lz * lowres.tileSize + lowres.tileSize / 2
                    candidates += layout.tileOf(bx, layout.offsetX) to layout.tileOf(bz, layout.offsetZ)
                    i += step
                }
            }
            if (candidates.isEmpty()) {
                val cx = layout.tileOf(x, layout.offsetX)
                val cz = layout.tileOf(z, layout.offsetZ)
                for (ring in 0..CHECK_RINGS) {
                    for ((dx, dz) in CoarseScan.ring(ring)) candidates += (cx + dx) to (cz + dz)
                }
            }

            val sizes = ArrayList<Int>()
            var gzipCount = 0
            for ((hx, hz) in candidates) {
                val bytes = fetchHiresCached(session, map, hx, hz) ?: continue
                sizes.add(bytes.size)
                if (isGzip(bytes)) gzipCount++
                if (sizes.size >= MAX_CHECK_SAMPLES) break
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, sizes.average().toLong(), gzipped = gzipCount > 0)
        } catch (e: Exception) {
            Log.info("Terrain fill: BlueMap map '{}' has no usable 3D tiles: {}", map, e.toString())
            noTerrain
        }
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

    private fun estimateSurface(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        averageBytes: Long,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val layout = runCatching { session.blueMap.layout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val tiles = discoverSurfaceTiles(session.blueMap, map, layout, x, z, blocks)
        val size = tiles.size * averageBytes
        val download = if (tiles.isEmpty()) Ui.text("skysmapexposer.fill.no_rendered_tiles_there")
        else Ui.text("skysmapexposer.fill.about_surface_tiles", tiles.size, SharedTerrain.size(size))
        return Estimate(areaConfirmLine(blocks, download, warning))
    }

    private fun countHiresTiles(
        hires: BlueMap.HiresLayout,
        lowres: BlueMap.MapLayout?,
        renderedTiles: Set<Pair<Int, Int>>?,
        x: Int,
        z: Int,
        blocks: Int,
    ): Int {
        if (lowres != null && renderedTiles != null) {
            val coveredHires = HashSet<Pair<Int, Int>>()
            val minBx = if (blocks == 0) Int.MIN_VALUE else x - blocks
            val maxBx = if (blocks == 0) Int.MAX_VALUE else x + blocks
            val minBz = if (blocks == 0) Int.MIN_VALUE else z - blocks
            val maxBz = if (blocks == 0) Int.MAX_VALUE else z + blocks
            for ((lx, lz) in renderedTiles) {
                val tx0 = maxOf(lx * lowres.tileSize, minBx)
                val tx1 = minOf((lx + 1) * lowres.tileSize - 1, maxBx)
                val tz0 = maxOf(lz * lowres.tileSize, minBz)
                val tz1 = minOf((lz + 1) * lowres.tileSize - 1, maxBz)
                if (tx0 > tx1 || tz0 > tz1) continue
                for (hx in hires.tileOf(tx0, hires.offsetX)..hires.tileOf(tx1, hires.offsetX)) {
                    for (hz in hires.tileOf(tz0, hires.offsetZ)..hires.tileOf(tz1, hires.offsetZ)) {
                        coveredHires.add(hx to hz)
                    }
                }
            }
            return coveredHires.size
        }
        val span = if (blocks == 0) HYBRID_3D_RADIUS else blocks
        val nx = hires.tileOf(x + span, hires.offsetX) - hires.tileOf(x - span, hires.offsetX) + 1
        val nz = hires.tileOf(z + span, hires.offsetZ) - hires.tileOf(z - span, hires.offsetZ) + 1
        return nx * nz
    }

    private fun estimate3D(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        averageBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val renderedTiles = lowres?.let { discoverSurfaceTiles(session.blueMap, map, it, x, z, blocks) }
        val count = countHiresTiles(hires, lowres, renderedTiles, x, z, blocks)
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.text("skysmapexposer.fill.about_tiles", count, SharedTerrain.size(count * averageBytes)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning))
    }

    private fun estimateHybrid(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        averageHiresBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val rendered = lowres?.let { discoverSurfaceTiles(session.blueMap, map, it, x, z, blocks) }
        val radius3d = if (blocks == 0) HYBRID_3D_RADIUS else minOf(blocks, HYBRID_3D_RADIUS)
        val raw3dCount = countHiresTiles(hires, lowres, rendered, x, z, radius3d)
        val max3dTiles = HYBRID_3D_CHUNK_CAP / 4
        val count3d = raw3dCount.coerceAtMost(max3dTiles)
        val surfaceAvg = findSurfaceTiles(session, map, x, z).averageBytes.coerceAtLeast(32_000L)
        val surfaceCount = if (rendered != null && (blocks == 0 || blocks > HYBRID_3D_RADIUS)) {
            rendered.count { (lx, lz) ->
                val cx = lx * lowres.tileSize + lowres.tileSize / 2
                val cz = lz * lowres.tileSize + lowres.tileSize / 2
                abs(cx - x) > HYBRID_3D_RADIUS || abs(cz - z) > HYBRID_3D_RADIUS
            }
        } else 0
        val totalBytes = count3d * averageHiresBytes + surfaceCount * surfaceAvg
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.text("skysmapexposer.fill.about_hybrid_tiles", count3d, surfaceCount, SharedTerrain.size(totalBytes)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning))
    }

    private fun areaConfirmLine(blocks: Int, download: String, warning: String): String =
        if (blocks == 0) Ui.text("skysmapexposer.fill.confirm_full", download, warning)
        else Ui.text("skysmapexposer.fill.confirm", blocks, download, warning)

    private fun discoverSurfaceTiles(
        blueMap: BlueMap,
        map: String,
        layout: BlueMap.MapLayout,
        centreX: Int,
        centreZ: Int,
        blocks: Int,
    ): Set<Pair<Int, Int>> {
        val scan = if (layout.lodCount > 1) {
            CoarseScan.scan(layout, centreX, centreZ, { false }) { tx, tz -> blueMap.tile(map, layout.lodCount, tx, tz) }
        } else null
        if (blocks == 0) return scan?.finest ?: emptySet()
        val minTx = Math.floorDiv(centreX - blocks, layout.tileSize)
        val maxTx = Math.floorDiv(centreX + blocks, layout.tileSize)
        val minTz = Math.floorDiv(centreZ - blocks, layout.tileSize)
        val maxTz = Math.floorDiv(centreZ + blocks, layout.tileSize)
        if (scan != null) {
            return scan.finest.filterTo(HashSet()) { (tx, tz) -> tx in minTx..maxTx && tz in minTz..maxTz }
        }
        val out = HashSet<Pair<Int, Int>>()
        for (tx in minTx..maxTx) for (tz in minTz..maxTz) out.add(tx to tz)
        return out
    }

    /** A recently fetched 3D model in memory (still used by [DetailedBlueMap] if cached during this session). */
    internal fun recentModel(session: Session, map: String, x: Int, z: Int): ByteArray? {
        if (checkedFor !== session) return null
        return synchronized(recentHires) { recentHires[hiresCacheKey(map, x, z)] }
    }

    private fun fetchHiresCached(session: Session, map: String, x: Int, z: Int): ByteArray? {
        val key = hiresCacheKey(map, x, z)
        synchronized(recentHires) { recentHires[key] }?.let { return it }
        val bytes = session.blueMap.hiresTile(map, x, z) ?: return null
        synchronized(recentHires) { recentHires[key] = bytes }
        return bytes
    }

    private fun hiresCacheKey(map: String, x: Int, z: Int): String = "$map:$x:$z"

    fun cannotStart(): String? {
        if (running) return Ui.text("skysmapexposer.fill.terrain_fill_already_running")
        val level = Minecraft.getInstance().level ?: return Ui.text("skysmapexposer.fill.join_world_first")
        val session = Session.current ?: return Ui.text("skysmapexposer.fill.this_server_has_no")
        session.server.markersFor(level.dimension().identifier().toString()) ?: return Ui.text("skysmapexposer.fill.no_bluemap_map_set")
        if (FillTarget.installed().isEmpty()) return Ui.text("skysmapexposer.fill.install_bobby_voxy_distant")
        if (FillTarget.chosen().isEmpty()) return Ui.text("skysmapexposer.fill.switch_on_at_least")
        val (targets, notes) = FillTarget.ready(level, PalettedContainerFactory.create(level.registryAccess()))
        return if (targets.isEmpty()) Ui.text("skysmapexposer.fill.nothing_fill", notes.joinToString("; ")) else null
    }

    fun start(): String {
        cannotStart()?.let { return it }
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level!!
        val player = minecraft.player ?: return Ui.text("skysmapexposer.fill.join_world_first")
        val session = Session.current!!
        val dimension = level.dimension().identifier().toString()
        val map = session.server.markersFor(dimension)!!

        val factory = PalettedContainerFactory.create(level.registryAccess())
        val (targets, notes) = FillTarget.ready(level, factory)
        if (targets.isEmpty()) return Ui.text("skysmapexposer.fill.nothing_fill", notes.joinToString("; "))

        val source = Config.terrainFillSource
        val textureBlocks = if (source != Config.TerrainFillSource.SURFACE) TextureBlocks.build(minecraft) else null
        val vanillaColors = VanillaBlockColors.build(minecraft)
        val radiusChunks = if (radius == 0) 0 else max(1, radius / 16)
        val started = Job(
            session, map, dimension, player.chunkPosition(), radiusChunks, source,
            factory, level.registryAccess(), level.getBiome(player.blockPosition()),
            vanillaColors, textureBlocks, level.minY, level.height, targets,
        )
        job = started
        background("SkysMapExposer terrain fill") { work(started) }
        val names = targets.joinToString(", ") { it.name }
        val areaLabel = if (radius == 0) Ui.text("skysmapexposer.fill.area_full") else Ui.text("skysmapexposer.fill.area_blocks", radius)
        return Ui.text("skysmapexposer.fill.filling_from_bluemap_area", names, areaLabel) +
            if (notes.isEmpty()) "" else Ui.text("skysmapexposer.fill.skipped", notes.joinToString("; "))
    }

    private fun work(job: Job) {
        val blueMap = BlueMap(job.session.server.url)
        val downloads = Executors.newFixedThreadPool(2, daemonThreads("SkysMapExposer terrain tiles"))
        try {
            when (job.source) {
                Config.TerrainFillSource.SURFACE -> workSurface(job, blueMap, downloads)
                Config.TerrainFillSource.DETAILED_3D -> workDetailed3D(job, blueMap, downloads)
                Config.TerrainFillSource.HYBRID -> workHybrid(job, blueMap, downloads)
            }
            if (!job.cancelled) job.progressValue = 1f
        } catch (e: Exception) {
            if (job.cancelled) {
                job.failed = true
                job.message = Ui.text("skysmapexposer.fill.stopped_summary", summary(job))
                Log.info("Terrain fill stopped on leaving: {}", summary(job))
            } else {
                job.failed = true
                job.message = Ui.text("skysmapexposer.fill.failed", e.message ?: e.javaClass.simpleName)
                Log.error("Terrain fill failed", e)
            }
        } finally {
            job.session.voxySyncIndex.save()
            job.progress.active.forEach { runCatching { it.afterBatch() } }
            downloads.shutdownNow()
            blueMap.close()
            job.finished = true
            job.endedAt = System.currentTimeMillis()
        }
    }

    private class Counts(var built: Int = 0, var empty: Int = 0, var asked: Int = 0, var found: Int = 0)

    private fun nowIn(): String? = Minecraft.getInstance().level?.dimension()?.identifier()?.toString()?.let(Ui::dimensionName)

    private fun collectPieceChunks(
        piece: Pair<Int, Int>,
        job: Job,
        upgradeSurfaceTo3d: Boolean,
        chunks: ArrayList<ChunkPos>,
        wanted: HashMap<ChunkPos, List<FillTarget>>,
        oldMax: HashMap<ChunkPos, Int>,
    ) {
        val r = job.radiusChunks
        val c = job.centre
        val minSectionY = Math.floorDiv(job.minY, 16)
        val progress = job.progress
        val index = job.session.voxySyncIndex
        val visits = job.session.visits
        val voxyOnly = progress.active.singleOrNull() as? VoxyTarget

        if (voxyOnly != null) {
            for (sz in piece.second * 2 until piece.second * 2 + 2) {
                for (sx in piece.first * 2 until piece.first * 2 + 2) {
                    val mask = progress.use(voxyOnly, nowIn()) { voxyOnly.wantsSectionColumn(sx, sz) } ?: continue
                    for (dz in 0..1) for (dx in 0..1) {
                        val cx = sx * 2 + dx
                        val cz = sz * 2 + dz
                        if (r > 0 && (abs(cx - c.x()) > r || abs(cz - c.z()) > r)) continue
                        val pos = ChunkPos(cx, cz)
                        val emptyInVoxy = (mask and (1 shl ((dz shl 1) or dx))) != 0
                        if (emptyInVoxy) {
                            chunks += pos
                            wanted[pos] = listOf(voxyOnly)
                        } else if (upgradeSurfaceTo3d && visits.lastSeen(job.dimension, cx, cz) == 0) {
                            val synced = index.get(job.dimension, cx, cz)
                            if (synced > 0 && !VoxySyncIndex.isHires3d(synced)) {
                                oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(synced)
                                chunks += pos
                                wanted[pos] = listOf(voxyOnly)
                            }
                        }
                    }
                }
            }
            return
        }

        for (x in piece.first * BATCH until piece.first * BATCH + BATCH) {
            for (z in piece.second * BATCH until piece.second * BATCH + BATCH) {
                if (r > 0 && (abs(x - c.x()) > r || abs(z - c.z()) > r)) continue
                val pos = ChunkPos(x, z)
                val wanting = ArrayList<FillTarget>(progress.active.size)
                for (target in progress.active.toList()) {
                    if (target is VoxyTarget && upgradeSurfaceTo3d && visits.lastSeen(job.dimension, x, z) == 0) {
                        val synced = index.get(job.dimension, x, z)
                        if (synced > 0 && !VoxySyncIndex.isHires3d(synced)) {
                            oldMax[pos] = minSectionY + VoxySyncIndex.maxSectionOffsetOf(synced)
                            wanting += target
                            continue
                        }
                    }
                    if (progress.use(target, nowIn()) { target.wants(pos) } == true) wanting += target
                }
                if (wanting.isNotEmpty()) {
                    chunks += pos
                    wanted[pos] = wanting
                }
            }
        }
    }

    private fun deliverChunks(
        job: Job,
        done: List<BuiltChunk>,
        wanted: Map<ChunkPos, List<FillTarget>>,
        oldMax: Map<ChunkPos, Int>,
        emptySection: LevelChunkSection,
        is3d: Boolean,
        hashForChunk: (ChunkPos) -> Int,
    ) {
        val progress = job.progress
        for (chunk in done) {
            val clearAbove = oldMax[chunk.pos]
            for (target in wanted[chunk.pos].orEmpty()) {
                val ok = if (target is VoxyTarget) {
                    progress.use(target, nowIn()) {
                        target.accept(chunk, clearAbove, emptySection)
                        job.session.voxySyncIndex.put(
                            job.dimension,
                            chunk.pos.x(),
                            chunk.pos.z(),
                            hashForChunk(chunk.pos),
                            chunk.maxOccupiedSection,
                            hires3d = is3d,
                        )
                    }
                } else {
                    progress.use(target, nowIn()) { target.accept(chunk) }
                }
                if (ok != null) job.sent.merge(target.name, 1, Int::plus)
            }
        }
    }

    private fun workSurface(job: Job, blueMap: BlueMap, downloads: ExecutorService) {
        job.message = Ui.text("skysmapexposer.fill.asking_bluemap_about_its")
        val layout = blueMap.layout(job.map)
        val c = job.centre
        val r = job.radiusChunks
        val renderedTiles = discoverSurfaceTiles(blueMap, job.map, layout, c.minBlockX + 8, c.minBlockZ + 8, if (r == 0) 0 else r * 16)
        if (renderedTiles.isEmpty()) {
            job.message = Ui.text("skysmapexposer.fill.nothing_build_bluemap_surface", job.map, job.targets.joinToString(", ") { it.name })
            return
        }
        val pieces = buildPiecesFromTiles(renderedTiles, layout.tileSize, c, r)
        val counts = Counts()
        runSurfacePieces(job, blueMap, downloads, layout, renderedTiles, pieces, 0, pieces.size, counts)
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = false)
    }

    private fun workDetailed3D(job: Job, blueMap: BlueMap, downloads: ExecutorService) {
        job.message = Ui.text("skysmapexposer.fill.asking_bluemap_about_its")
        val hiresLayout = blueMap.hiresLayout(job.map)
        val lowres = runCatching { blueMap.layout(job.map) }.getOrNull()
        val c = job.centre
        val r = job.radiusChunks
        val pieces = if (lowres != null) {
            val rendered = discoverSurfaceTiles(blueMap, job.map, lowres, c.minBlockX + 8, c.minBlockZ + 8, if (r == 0) 0 else r * 16)
            buildPiecesFromTiles(rendered, lowres.tileSize, c, r)
        } else {
            val effectiveR = if (r == 0) HYBRID_3D_RADIUS / 16 else r
            val list = ArrayList<Pair<Int, Int>>()
            for (bx in Math.floorDiv(c.x() - effectiveR, BATCH)..Math.floorDiv(c.x() + effectiveR, BATCH)) {
                for (bz in Math.floorDiv(c.z() - effectiveR, BATCH)..Math.floorDiv(c.z() + effectiveR, BATCH)) list += bx to bz
            }
            list.sortBy { (bx, bz) -> max(abs(bx * BATCH + BATCH / 2 - c.x()), abs(bz * BATCH + BATCH / 2 - c.z())) }
            list
        }
        val counts = Counts()
        run3dPieces(job, blueMap, downloads, hiresLayout, pieces, 0, pieces.size, counts)
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = true)
    }

    private fun workHybrid(job: Job, blueMap: BlueMap, downloads: ExecutorService) {
        job.message = Ui.text("skysmapexposer.fill.asking_bluemap_about_its")
        val hiresLayout = runCatching { blueMap.hiresLayout(job.map) }.getOrNull()
        val lowresLayout = runCatching { blueMap.layout(job.map) }.getOrNull()
        if (hiresLayout == null) {
            if (lowresLayout != null) {
                workSurface(job, blueMap, downloads)
                return
            }
            throw IOException(Ui.text("skysmapexposer.fill.bluemap_map_has_no", job.map))
        }
        if (lowresLayout == null) {
            workDetailed3D(job, blueMap, downloads)
            return
        }

        val c = job.centre
        val r = job.radiusChunks
        val renderedTiles = discoverSurfaceTiles(blueMap, job.map, lowresLayout, c.minBlockX + 8, c.minBlockZ + 8, if (r == 0) 0 else r * 16)
        if (renderedTiles.isEmpty()) {
            job.message = Ui.text("skysmapexposer.fill.nothing_build_bluemap_surface", job.map, job.targets.joinToString(", ") { it.name })
            return
        }
        val allPieces = buildPiecesFromTiles(renderedTiles, lowresLayout.tileSize, c, r)
        val radius3dChunks = HYBRID_3D_RADIUS / 16
        val max3dPieces = HYBRID_3D_CHUNK_CAP / (BATCH * BATCH)
        val pieces3d = ArrayList<Pair<Int, Int>>()
        val piecesSurface = ArrayList<Pair<Int, Int>>()
        for (piece in allPieces) {
            val midCx = piece.first * BATCH + BATCH / 2
            val midCz = piece.second * BATCH + BATCH / 2
            val in3dRadius = abs(midCx - c.x()) <= radius3dChunks && abs(midCz - c.z()) <= radius3dChunks
            if (in3dRadius && pieces3d.size < max3dPieces) pieces3d += piece
            else piecesSurface += piece
        }

        val counts = Counts()
        val total = pieces3d.size + piecesSurface.size
        if (pieces3d.isNotEmpty()) {
            run3dPieces(job, blueMap, downloads, hiresLayout, pieces3d, 0, total, counts)
        }
        if (!job.cancelled && job.progress.active.isNotEmpty() && piecesSurface.isNotEmpty()) {
            runSurfacePieces(job, blueMap, downloads, lowresLayout, renderedTiles, piecesSurface, pieces3d.size, total, counts)
        }
        finishMessage(job, counts.built, counts.empty, counts.asked, counts.found, is3d = pieces3d.isNotEmpty())
    }

    private fun run3dPieces(
        job: Job,
        blueMap: BlueMap,
        downloads: ExecutorService,
        layout: BlueMap.HiresLayout,
        pieces: List<Pair<Int, Int>>,
        offset: Int,
        totalPieces: Int,
        counts: Counts,
    ) {
        val textures = blueMap.textures(job.map)
        val biomes = BiomePicker.build(job.registries, job.dimension, job.standingBiome)
        val rebuilder = ChunkRebuilder(job.textureBlocks!!, biomes, job.factory, job.minY, job.height, filterDeepCaves = true)
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress

        for ((idx, piece) in pieces.withIndex()) {
            if (job.cancelled || progress.active.isEmpty()) break
            val step = offset + idx
            job.progressValue = step.toFloat() / max(1, totalPieces)
            val chunks = ArrayList<ChunkPos>(BATCH * BATCH)
            val wanted = HashMap<ChunkPos, List<FillTarget>>()
            val oldMax = HashMap<ChunkPos, Int>()
            collectPieceChunks(piece, job, upgradeSurfaceTo3d = true, chunks, wanted, oldMax)
            job.message = Ui.text("skysmapexposer.fill.filling_from_bluemap", step * 100 / max(1, totalPieces), summary(job))
            if (chunks.isEmpty()) continue

            val minX = chunks.minOf { it.minBlockX }; val maxX = chunks.maxOf { it.maxBlockX }
            val minZ = chunks.minOf { it.minBlockZ }; val maxZ = chunks.maxOf { it.maxBlockZ }
            val tileHashes = HashMap<Pair<Int, Int>, Int>()
            val fetches = ArrayList<Future<Pair<Pair<Int, Int>, Pair<ChunkRebuilder.Tile, Int>>?>>()
            for (tx in layout.tileOf(minX, layout.offsetX)..layout.tileOf(maxX, layout.offsetX)) {
                for (tz in layout.tileOf(minZ, layout.offsetZ)..layout.tileOf(maxZ, layout.offsetZ)) {
                    fetches += downloads.submit<Pair<Pair<Int, Int>, Pair<ChunkRebuilder.Tile, Int>>?> {
                        val key = hiresCacheKey(job.map, tx, tz)
                        val bytes = synchronized(recentHires) { recentHires[key] } ?: (blueMap.hiresTile(job.map, tx, tz) ?: return@submit null).also {
                            synchronized(recentHires) { recentHires[key] = it }
                        }
                        val faces = HiresTile.read(BlueMap.gunzipIfNeeded(bytes, MAX_TILE_BYTES))
                        val hash = VoxySyncIndex.bytesHash24(bytes)
                        (tx to tz) to (ChunkRebuilder.Tile(faces, tx * layout.tileSize + layout.offsetX, tz * layout.tileSize + layout.offsetZ) to hash)
                    }
                }
            }
            val failed = ArrayList<String>()
            val tiles = fetches.mapNotNull { fetch ->
                if (job.cancelled) return@mapNotNull null
                try {
                    fetch.get(2, TimeUnit.MINUTES)?.let { (coord, pair) ->
                        tileHashes[coord] = pair.second
                        pair.first
                    }
                } catch (e: Exception) {
                    fetch.cancel(true)
                    val cause = (e as? ExecutionException)?.cause ?: e
                    failed.add(cause.toString())
                    if (progress.unreadable + failed.size <= LOGGED_FAILURES) Log.warn("Terrain fill: skipped a BlueMap 3D tile: {}", cause.toString())
                    null
                }
            }
            if (job.cancelled) break
            counts.asked += fetches.size
            counts.found += tiles.size
            progress.batch(fetches.size, failed)
            if (progress.hopeless) {
                throw IOException(Ui.text("skysmapexposer.fill.every_bluemap_3d_tile", progress.firstReasons().firstOrNull()))
            }

            val done = rebuilder.build(chunks, tiles, textures)
            counts.empty += chunks.size - done.size
            deliverChunks(job, done, wanted, oldMax, emptySection, is3d = true) { pos ->
                val hx = layout.tileOf(pos.minBlockX + 8, layout.offsetX)
                val hz = layout.tileOf(pos.minBlockZ + 8, layout.offsetZ)
                tileHashes[hx to hz] ?: 1
            }
            counts.built += done.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            while (!job.cancelled && progress.active.toList().any { target -> progress.use(target, nowIn()) { target.busy() } == true }) Thread.sleep(250)
        }
    }

    private fun runSurfacePieces(
        job: Job,
        blueMap: BlueMap,
        downloads: ExecutorService,
        layout: BlueMap.MapLayout,
        renderedTiles: Set<Pair<Int, Int>>,
        pieces: List<Pair<Int, Int>>,
        offset: Int,
        totalPieces: Int,
        counts: Counts,
    ) {
        val tileSize = layout.tileSize
        val guesser = BlockGuesser(job.registries, job.dimension, job.vanillaColors)
        val guide = if (Config.guessBiomes) BiomeGuide.forDimension(job.dimension) else null
        val builder = SurfaceChunkBuilder(guesser, guide, job.factory, job.registries, tileSize, job.minY, job.height, job.standingBiome)
        val emptySection = LevelChunkSection(job.factory.createForBlockStates(), job.factory.createForBiomes())
        val progress = job.progress

        val tileCache = lruMap<Pair<Int, Int>, BlueMapPicture.Tile?>(MAX_DECODED_LOWRES)
        val lowresSource = LowresSource(tileSize, hasSea = job.dimension == Config.OVERWORLD) { tx, tz ->
            if (tx to tz !in renderedTiles) return@LowresSource null
            synchronized(tileCache) {
                if (tileCache.containsKey(tx to tz)) return@LowresSource tileCache[tx to tz]
            }
            val bytes = blueMap.tile(job.map, 1, tx, tz)
            val decoded = bytes?.let { BlueMapPicture.decode(tx, tz, tileSize, it) }
            synchronized(tileCache) { tileCache[tx to tz] = decoded }
            decoded
        }

        for ((idx, piece) in pieces.withIndex()) {
            if (job.cancelled || progress.active.isEmpty()) break
            val step = offset + idx
            job.progressValue = step.toFloat() / max(1, totalPieces)
            val chunks = ArrayList<ChunkPos>(BATCH * BATCH)
            val wanted = HashMap<ChunkPos, List<FillTarget>>()
            val oldMax = HashMap<ChunkPos, Int>()
            collectPieceChunks(piece, job, upgradeSurfaceTo3d = false, chunks, wanted, oldMax)
            job.message = Ui.text("skysmapexposer.fill.filling_from_bluemap", step * 100 / max(1, totalPieces), summary(job))
            if (chunks.isEmpty()) continue

            val minX = chunks.minOf { it.minBlockX } - 1
            val maxX = chunks.maxOf { it.maxBlockX } + 1
            val minZ = chunks.minOf { it.minBlockZ } - 1
            val maxZ = chunks.maxOf { it.maxBlockZ } + 1
            val neededTiles = BlueMapPicture.tilesOver(minX, minZ, maxX, maxZ, tileSize).filter { it in renderedTiles }
            val missingTiles = neededTiles.filter { key -> synchronized(tileCache) { !tileCache.containsKey(key) } }
            val fetches = missingTiles.map { (tx, tz) ->
                (tx to tz) to downloads.submit<BlueMapPicture.Tile?> {
                    val bytes = blueMap.tile(job.map, 1, tx, tz) ?: return@submit null
                    BlueMapPicture.decode(tx, tz, tileSize, bytes)
                }
            }
            val failed = ArrayList<String>()
            for ((key, fetch) in fetches) {
                if (job.cancelled) break
                try {
                    val decoded = fetch.get(2, TimeUnit.MINUTES)
                    synchronized(tileCache) { tileCache[key] = decoded }
                    if (decoded != null) counts.found++
                } catch (e: Exception) {
                    fetch.cancel(true)
                    val cause = (e as? ExecutionException)?.cause ?: e
                    failed.add(cause.toString())
                    if (progress.unreadable + failed.size <= LOGGED_FAILURES) Log.warn("Terrain fill: skipped a BlueMap surface tile: {}", cause.toString())
                }
            }
            if (job.cancelled) break
            counts.asked += fetches.size
            progress.batch(fetches.size, failed)
            if (progress.hopeless) {
                throw IOException(Ui.text("skysmapexposer.fill.every_bluemap_3d_tile", progress.firstReasons().firstOrNull()))
            }

            val done = builder.build(chunks, lowresSource)
            counts.empty += chunks.size - done.size
            deliverChunks(job, done, wanted, oldMax, emptySection, is3d = false) { pos ->
                val tx = Math.floorDiv(pos.minBlockX + 8, tileSize)
                val tz = Math.floorDiv(pos.minBlockZ + 8, tileSize)
                val tile = synchronized(tileCache) { tileCache[tx to tz] }
                if (tile != null) VoxySyncIndex.chunkHash24(tile, pos.x(), pos.z()) else 1
            }
            counts.built += done.size
            progress.active.toList().forEach { target -> progress.use(target, nowIn()) { target.afterBatch() } }
            while (!job.cancelled && progress.active.toList().any { target -> progress.use(target, nowIn()) { target.busy() } == true }) Thread.sleep(250)
        }
    }

    private fun finishMessage(job: Job, built: Int, empty: Int, asked: Int, found: Int, is3d: Boolean) {
        val progress = job.progress
        job.message = if (!job.cancelled && progress.active.isEmpty()) {
            job.failed = true
            Ui.text("skysmapexposer.fill.stopped_no_mod_can", summary(job), progress.afterword())
        } else if (!job.cancelled && asked > 0 && found == 0 && progress.unreadable == 0) {
            val key = if (is3d) "skysmapexposer.fill.nothing_build_bluemap_map" else "skysmapexposer.fill.nothing_build_bluemap_surface"
            Ui.text(key, job.map, job.targets.joinToString(", ") { it.name })
        } else {
            (if (job.cancelled) Ui.text("skysmapexposer.fill.stopped") else Ui.text("skysmapexposer.fill.done")) + summary(job) +
                (if (empty > 0) Ui.text("skysmapexposer.fill.chunks_bluemap_never_drew", empty) else "") + progress.afterword()
        }
        Log.info("Terrain fill ({}): {} chunks built; {}; {} of {} BlueMap tiles found for map '{}'", job.source, built, summary(job), found, asked, job.map)
    }

    private fun buildPiecesFromTiles(
        tiles: Set<Pair<Int, Int>>,
        tileSize: Int,
        centre: ChunkPos,
        radiusChunks: Int,
    ): List<Pair<Int, Int>> {
        val out = HashSet<Pair<Int, Int>>()
        val blockBatch = BATCH * 16
        for ((tx, tz) in tiles) {
            val bx0 = Math.floorDiv(tx * tileSize, blockBatch)
            val bx1 = Math.floorDiv((tx + 1) * tileSize - 1, blockBatch)
            val bz0 = Math.floorDiv(tz * tileSize, blockBatch)
            val bz1 = Math.floorDiv((tz + 1) * tileSize - 1, blockBatch)
            for (bx in bx0..bx1) for (bz in bz0..bz1) {
                if (radiusChunks > 0) {
                    val minCx = bx * BATCH
                    val maxCx = minCx + BATCH - 1
                    val minCz = bz * BATCH
                    val maxCz = minCz + BATCH - 1
                    if (maxCx < centre.x() - radiusChunks || minCx > centre.x() + radiusChunks ||
                        maxCz < centre.z() - radiusChunks || minCz > centre.z() + radiusChunks
                    ) continue
                }
                out.add(bx to bz)
            }
        }
        return out.sortedBy { (bx, bz) -> max(abs(bx * BATCH + BATCH / 2 - centre.x()), abs(bz * BATCH + BATCH / 2 - centre.z())) }
    }

    private fun summary(job: Job): String =
        job.sent.entries.joinToString(", ") { Ui.text("skysmapexposer.fill.chunks", it.value, it.key) }
}
