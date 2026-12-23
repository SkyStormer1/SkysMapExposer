package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.client.Minecraft
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import com.skystormer.skysmapexposer.terrain.TerrainFill.DEFAULT_SURFACE_BYTES
import com.skystormer.skysmapexposer.terrain.TerrainFill.HYBRID_3D_RADIUS
import com.skystormer.skysmapexposer.terrain.FillPieces.discoverSurfaceTiles
import com.skystormer.skysmapexposer.terrain.TerrainFill.noneChosen
import com.skystormer.skysmapexposer.terrain.TerrainFill.radius

/** Before a fill: whether BlueMap has tiles to fill from ([check]), and a guess at how much it would download. */
internal object FillEstimate {

    /**
     * What [check] found of a map: null [problem] when it can be filled from, with the middle size of
     * the tiles tried (one huge build must not make every tile look that big). [keep] only for what
     * BlueMap itself said: BlueMap out of reach is asked again on the next check.
     */
    internal class Checked(val problem: String?, val typicalBytes: Long, val gzipped: Boolean = true, val keep: Boolean = true)

    private fun middle(sizes: List<Int>): Long = sizes.sorted()[sizes.size / 2].toLong()

    /** [e] from asking about [map]: BlueMap's own answer that it has nothing usable is [none]; anything else is no answer to go by. */
    private fun failedCheck(map: String, e: Exception, none: Checked): Checked {
        if (e is BlueMap.NoHires || e is BlueMap.ReplyTooBig) {
            Log.info("Terrain fill: BlueMap map '{}' has nothing usable to fill from: {}", map, e.toString())
            return none
        }
        Log.info("Terrain fill: could not ask BlueMap about map '{}': {}", map, e.toString())
        return Checked(Ui.text("skysmapexposer.fill.could_not_ask", map, e.message ?: e.javaClass.simpleName), 0, keep = false)
    }

    private val checked = ConcurrentHashMap<String, Checked>()
    private var checkedFor: Session? = null

    internal fun checkedHere(session: Session): MutableMap<String, Checked> {
        if (checkedFor !== session) {
            checked.clear()
            checkedFor = session
        }
        return checked
    }

    fun knownProblem(source: Config.TerrainFillSource = Config.terrainFillSource): String? {
        val session = Session.current ?: return null
        val level = Minecraft.getInstance().level ?: return null
        val map = session.server.markersFor(level.dimension().identifier().toString()) ?: return null
        return checkedHere(session)["$map:${source.name}"]?.problem
    }

    class Estimate(val text: String)

    /** Checks BlueMap has tiles to fill from, and guesses how much a fill would download, off the client thread. */
    fun check(source: Config.TerrainFillSource = Config.terrainFillSource, done: (problem: String?, estimate: Estimate?) -> Unit) {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val player = minecraft.player ?: return done(Ui.text("skysmapexposer.fill.join_world_first"), null)
        val session = Session.current ?: return done(Ui.text("skysmapexposer.common.no_bluemap"), null)
        val map = session.server.markersFor(level.dimension().identifier().toString())
            ?: return done(Ui.text("skysmapexposer.fill.no_bluemap_map_set"), null)
        noneChosen()?.let { return done(it, null) }
        val chosen = FillTarget.chosen()
        val x = player.blockX
        val z = player.blockZ
        val blocks = radius
        val cacheKey = "$map:${source.name}"
        val known = checkedHere(session)
        background("SkysMapExposer terrain check") {
            val answer = known[cacheKey] ?: when (source) {
                Config.TerrainFillSource.SURFACE -> findSurfaceTiles(session, map, x, z)
                Config.TerrainFillSource.DETAILED_3D, Config.TerrainFillSource.HYBRID -> findHiresTiles(session, map, x, z, blocks)
            }
            val estimate = if (answer.problem != null) null else when (source) {
                Config.TerrainFillSource.SURFACE -> estimateSurface(session, map, x, z, blocks, answer.typicalBytes, chosen)
                Config.TerrainFillSource.DETAILED_3D -> estimate3D(session, map, x, z, blocks, answer.typicalBytes, answer.gzipped, chosen)
                Config.TerrainFillSource.HYBRID -> estimateHybrid(session, map, x, z, blocks, answer.typicalBytes, answer.gzipped, chosen)
            }
            minecraft.execute {
                if (checkedFor === session && answer.keep) known[cacheKey] = answer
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
                val scan = CoarseScan.scan(layout, x, z, { false }, CoarseScan.fromBlueMap(session.blueMap, map, layout))
                for ((tx, tz) in scan?.finest.orEmpty().take(4)) {
                    session.blueMap.tile(map, 1, tx, tz)?.let { sizes.add(it.size) }
                }
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, middle(sizes))
        } catch (e: Exception) {
            failedCheck(map, e, noTerrain)
        }
    }

    private fun findHiresTiles(session: Session, map: String, x: Int, z: Int, blocks: Int): Checked {
        val noTerrain = Checked(Ui.text("skysmapexposer.fill.bluemap_map_has_no", map), 0)
        return try {
            val layout = session.blueMap.hiresLayout(map)
            val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
            val sampleRadius = if (blocks == 0) HYBRID_3D_RADIUS else blocks
            val surfaceSample = lowres?.let { discoverSurfaceTiles(session.blueMap, map, it, x, z, sampleRadius) }?.tiles
            val candidates = ArrayList<Pair<Int, Int>>()
            if (!surfaceSample.isNullOrEmpty()) {
                val list = surfaceSample.sortedBy { (lx, lz) -> abs(lx * lowres.tileSize - x) + abs(lz * lowres.tileSize - z) }
                val step = max(1, list.size / MAX_CHECK_SAMPLES)
                var i = 0
                while (i < list.size && candidates.size < MAX_CHECK_SAMPLES) {
                    val (lx, lz) = list[i]
                    val bx = lx * lowres.tileSize + lowres.tileSize / 2
                    val bz = lz * lowres.tileSize + lowres.tileSize / 2
                    candidates += layout.tileX(bx) to layout.tileZ(bz)
                    i += step
                }
            }
            // Those around you too, should none of the spread ones have a 3D tile.
            val cx = layout.tileX(x)
            val cz = layout.tileZ(z)
            val around = (0..CHECK_RINGS).flatMap { CoarseScan.ring(it) }.map { (dx, dz) -> (cx + dx) to (cz + dz) }
            val sizes = ArrayList<Int>()
            var gzipCount = 0
            for ((i, at) in (candidates + around).withIndex()) {
                if (sizes.size >= MAX_CHECK_SAMPLES || (i >= candidates.size && sizes.isNotEmpty())) break
                val bytes = session.blueMap.hiresTile(map, at.first, at.second) ?: continue
                sizes.add(bytes.size)
                if (isGzip(bytes)) gzipCount++
            }
            if (sizes.isEmpty()) noTerrain else Checked(null, middle(sizes), gzipped = gzipCount > 0)
        } catch (e: Exception) {
            failedCheck(map, e, noTerrain)
        }
    }

    private fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()

    /** [CoarseScan.fromBlueMap], each tile read once: the estimate looks at the same few twice. */
    private fun coarsestOnce(session: Session, map: String, layout: BlueMap.MapLayout): (Int, Int) -> BitSet? {
        val fetch = CoarseScan.fromBlueMap(session.blueMap, map, layout)
        val read = HashMap<Pair<Int, Int>, BitSet?>()
        return { tx, tz -> val key = tx to tz; if (key in read) read[key] else fetch(tx, tz).also { read[key] = it } }
    }

    /** The surface tiles a guess counts under; null when BlueMap could not say, so everything counts rather than the check left hanging. */
    private fun discoverForEstimate(
        session: Session, map: String, layout: BlueMap.MapLayout?, x: Int, z: Int, blocks: Int, coarsest: ((Int, Int) -> BitSet?)?,
    ): SurfaceDiscovery? {
        if (layout == null || coarsest == null) return null
        return runCatching { discoverSurfaceTiles(session.blueMap, map, layout, x, z, blocks, coarsest) }.getOrNull()
    }

    private fun areaConfirmLine(blocks: Int, download: String, warning: String, extra: String = ""): String =
        if (blocks == 0) Ui.text("skysmapexposer.fill.confirm_full", download, warning) + extra
        else Ui.text("skysmapexposer.fill.confirm", blocks, download, warning) + extra

    private fun fallbackNote(discovery: SurfaceDiscovery?): String = when {
        discovery == null -> ""
        discovery.usedFallbackRadius -> " " + Ui.text("skysmapexposer.fill.full_fallback_note", HYBRID_3D_RADIUS)
        discovery.limited -> " " + Ui.text("skysmapexposer.fill.scan_limited_note")
        else -> ""
    }

    private fun estimateSurface(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        typicalBytes: Long,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val layout = runCatching { session.blueMap.layout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val discovery = discoverForEstimate(session, map, layout, x, z, blocks, CoarseScan.fromBlueMap(session.blueMap, map, layout))
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val size = discovery.tiles.size * typicalBytes
        val download = if (discovery.tiles.isEmpty()) Ui.text("skysmapexposer.fill.no_rendered_tiles_there")
        else Ui.text("skysmapexposer.fill.about_surface_tiles", discovery.tiles.size, SharedTerrain.size(size))
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery)))
    }

    private fun countHiresTiles(
        hires: BlueMap.HiresLayout,
        lowres: BlueMap.MapLayout?,
        renderedTiles: Set<Pair<Int, Int>>?,
        x: Int,
        z: Int,
        blocks: Int,
        coarsest: ((Int, Int) -> BitSet?)?,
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
                for (hx in hires.tileX(tx0)..hires.tileX(tx1)) {
                    for (hz in hires.tileZ(tz0)..hires.tileZ(tz1)) coveredHires.add(hx to hz)
                }
            }
            // Only 3D tiles over land BlueMap drew, off its coarsest pixels (about 25 blocks each), not all of any
            // 500-block tile with land in it. Everything counts if that would take too many downloads or fails.
            if (blocks == 0 || coarsest == null) return coveredHires.size
            if (Squares(x - blocks, z - blocks, x + blocks, z + blocks, lowres.tileBlocks(lowres.lodCount)).count > MAX_ESTIMATE_READS) return coveredHires.size
            val edge = hires.tileSize
            val drawn = runCatching { CoarseScan.coverage(lowres, x - blocks - edge, z - blocks - edge, x + blocks + edge, z + blocks + edge, coarsest) }.getOrNull()
                ?: return coveredHires.size
            return coveredHires.count { (hx, hz) ->
                val left = hires.blockX(hx)
                val top = hires.blockZ(hz)
                drawn.any(left, top, left + edge - 1, top + edge - 1)
            }
        }
        val span = if (blocks == 0) HYBRID_3D_RADIUS else blocks
        return (hires.tileX(x + span) - hires.tileX(x - span) + 1) * (hires.tileZ(z + span) - hires.tileZ(z - span) + 1)
    }

    private fun estimate3D(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        typicalBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val coarsest = lowres?.let { coarsestOnce(session, map, it) }
        val discovery = discoverForEstimate(session, map, lowres, x, z, blocks, coarsest)
        val count = countHiresTiles(hires, lowres, discovery?.tiles, x, z, blocks, coarsest)
        val size = count * typicalBytes
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.plural("skysmapexposer.fill.about_tiles", count, SharedTerrain.size(size)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery)))
    }

    private fun estimateHybrid(
        session: Session,
        map: String,
        x: Int,
        z: Int,
        blocks: Int,
        typicalHiresBytes: Long,
        gzipped: Boolean,
        chosen: List<String>,
    ): Estimate {
        val warning = Ui.text("skysmapexposer.fill.this_cant_be_undone", chosen.joinToString(Ui.text("skysmapexposer.fill.list_and")))
        val hires = runCatching { session.blueMap.hiresLayout(map) }.getOrNull()
            ?: return Estimate(areaConfirmLine(blocks, Ui.text("skysmapexposer.fill.unknown_download_size"), warning))
        val lowres = runCatching { session.blueMap.layout(map) }.getOrNull()
        val coarsest = lowres?.let { coarsestOnce(session, map, it) }
        val discovery = discoverForEstimate(session, map, lowres, x, z, blocks, coarsest)
        val radius3d = if (blocks == 0) HYBRID_3D_RADIUS else minOf(blocks, HYBRID_3D_RADIUS)
        val count3d = countHiresTiles(hires, lowres, discovery?.tiles, x, z, radius3d, coarsest)
        val outerSurface = if (lowres != null && discovery != null && (blocks == 0 || blocks > HYBRID_3D_RADIUS)) {
            discovery.tiles.count { (lx, lz) ->
                abs(lx * lowres.tileSize + lowres.tileSize / 2 - x) > HYBRID_3D_RADIUS ||
                    abs(lz * lowres.tileSize + lowres.tileSize / 2 - z) > HYBRID_3D_RADIUS
            }
        } else 0
        val size = count3d * typicalHiresBytes + outerSurface * DEFAULT_SURFACE_BYTES
        val gzipNote = if (gzipped) "" else Ui.text("skysmapexposer.fill.uncompressed_note")
        val download = Ui.text("skysmapexposer.fill.about_hybrid", count3d, outerSurface, SharedTerrain.size(size)) + gzipNote
        return Estimate(areaConfirmLine(blocks, download, warning, fallbackNote(discovery)))
    }

    /** BlueMap's coarsest tiles a fill's size guess reads at most to leave out land BlueMap never drew; past this it counts every 3D tile. */
    private const val MAX_ESTIMATE_READS = 48
    private const val CHECK_RINGS = 2
    private const val MAX_CHECK_SAMPLES = 12
}
