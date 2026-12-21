package com.skystormer.skysmapexposer.biomes.xaero

import com.skystormer.skysmapexposer.biomes.DownloadedGuesses
import com.skystormer.skysmapexposer.overlay.xaero.Backfill
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.HookErrors
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.Minecraft
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import org.joml.Matrix4f
import org.joml.Vector3f
import xaero.lib.XaeroLib
import xaero.map.MapProcessor
import xaero.map.common.config.option.WorldMapProfiledConfigOptions
import xaero.map.graphics.CustomRenderTypes
import xaero.map.region.texture.RegionTexture
import java.lang.ref.WeakReference
import java.nio.file.Path

/**
 * Tints the world map wherever Xaero has recorded one of the biomes picked in the [gui.MapBar].
 *
 * Xaero keeps the biome of every pixel of its map alongside the picture (it is what names the
 * biome under the mouse), for each 64-block square of the regions it has in memory. That is read
 * here as it stands, so the tint covers what Xaero has loaded.
 *
 * Drawn into Xaero's colour-overlay buffer from just after the first of its two terrain passes
 * (`GuiMapMixin`), so it lies over all terrain, BlueMap's included, and under the borders, shapes
 * and markers that other code adds to that buffer or draws after it.
 *
 * Where Xaero has no biome (chunks never explored, regions it has not loaded, under BlueMap's
 * overlay), the biomes guessed for the overlay ([OverlayBiomes]) stand in, on the surface: asked
 * for here, for the regions on screen Xaero has gaps in or has not loaded, and coarse for those
 * far out, whether or not anything is picked, as they also name the biome under the mouse
 * ([hoverLine]).
 *
 * Each 64-pixel square is turned into as few rectangles as it takes and kept until Xaero redraws
 * the square, the choice of biomes changes or new guesses arrive. An error switches that map's
 * drawing off until you rejoin and is told once ([HookErrors]), as on JourneyMap. Client thread only.
 */
object BiomeHighlight {

    /**
     * A square's rectangles, and the texture they were traced from. The texture is held weakly:
     * a square once looked at stays here until [MAX_SQUARES], long after Xaero has let go of its
     * region, and holding on to the texture would keep all of Xaero's data for it in memory.
     */
    private class Square(
        val texture: WeakReference<RegionTexture<*>>?, val textureVersion: Int, val version: Int, val guessed: BiomeGrids.Grid?, val step: Int, val rects: IntArray,
    )

    /**
     * The overlay's guesses for what Xaero shows, read wherever Xaero has no biome: over a region
     * it has no file for or has not loaded (zoomed far out it never does, and BlueMap's picture is
     * drawn there instead), and over the pixels it has none for in the rest.
     */
    private class Guesses(val folder: Path, val target: Backfill.Target) {
        private val regionsKnown = target.session.regionAges.isKnown(target.regionFolder)
        private var lastRegion = Long.MIN_VALUE
        private var last: BiomeGrids.Grid? = null

        /** Whether Xaero has no file for region ([regionX], [regionZ]), so nothing of it to load. */
        fun noXaeroFile(regionX: Int, regionZ: Int): Boolean =
            regionsKnown && target.session.regionAges.minuteOf(target.regionFolder, regionX, regionZ) == 0

        /**
         * The guesses a square at block ([x], [z]) is drawn from: one region's, as a
         * square at any level Xaero draws (at most 512 blocks) lies within one region.
         */
        fun gridFor(x: Int, z: Int): BiomeGrids.Grid? = OverlayBiomes.grid(folder, BiomeGrids.regionOf(x), BiomeGrids.regionOf(z))

        /** The guess for block ([x], [z]), or null. */
        fun at(x: Int, z: Int): ResourceKey<Biome>? = BiomeGrids.atWorldBlock(x, z) { regionX, regionZ ->
            val key = packXZ(regionX, regionZ)
            if (key != lastRegion) {
                lastRegion = key
                last = OverlayBiomes.grid(folder, regionX, regionZ)
            }
            last
        }
    }

    /** The guesses for Xaero's map as it is now, or null where there are none to use (not the surface, not the overworld, no BlueMap). */
    private fun guessesFor(processor: MapProcessor): Guesses? {
        val target = Backfill.target(processor)?.takeIf { OverlayBiomes.guesses(it.dimensionId) } ?: return null
        return Guesses(OverlayBiomes.folder(target.session, target.mapId), target)
    }

    private var wantedAt = 0L

    /**
     * The time this frame has spent tracing ([rectsOf]), which stops at [TRACE_BUDGET_NS] for the
     * next frame to go on with. Only tracing counts: drawing what was traced before takes a while
     * too with many biomes picked, and counted, it left nothing for the squares furthest along.
     */
    private var tracedNs = 0L

    /**
     * Every half second, asks for the guesses of the regions on screen Xaero has gaps in, nearest
     * the middle first: regions it has no file for or has not loaded, and loaded ones with chunks
     * it never mapped; and for the rest of the screen zoomed far out, coarse.
     */
    private fun wantGuesses(processor: MapProcessor, view: MapViewport) {
        val now = System.currentTimeMillis()
        if (now - wantedAt < WANT_MILLIS) return
        wantedAt = now
        val guesses = guessesFor(processor) ?: return
        val target = guesses.target
        val onScreen = view.squares(REGION)
        if (onScreen.count > MAX_LOOKED_REGIONS) return
        // The view is centred on the camera, so its middle is where you look.
        val regions = onScreen.nearestFirst()
        // At any zoom: guesses made before are read from disk, so they show zoomed out too; beyond
        // the nearest, coarse, whatever Xaero has there, as zoomed that far out it loads none of it.
        val near = regions.take(OverlayBiomes.MAX_ON_SCREEN)
        val far = regions.drop(OverlayBiomes.MAX_ON_SCREEN)
        // Looking for gaps takes a while in a region Xaero has whole: a millisecond's worth a time, the rest in a later round.
        val until = System.nanoTime() + GAPS_BUDGET_NS
        val level = levelOnScreen(processor)
        // Only where Xaero has nothing: no file at all, or chunks it never mapped.
        val wanted = near.filter { (rx, rz) -> guesses.noXaeroFile(rx, rz) || hasGaps(processor, rx, rz, level, until) }
        OverlayBiomes.want(target.session, target.dimensionId, target.mapId, wanted, far)
    }

    /** [hasGaps]' answers, each asked again after [GAPS_MILLIS]: (when, whether). */
    private val gapsKnown = HashMap<Long, Pair<Long, Boolean>>()

    /**
     * Whether Xaero has region ([regionX], [regionZ]) with chunks it never mapped: from the region
     * itself where it is loaded, else from the coarser copy Xaero draws zoomed out ([level]), which
     * keeps biomes too. False while neither is in memory, and asked again then.
     */
    private fun hasGaps(processor: MapProcessor, regionX: Int, regionZ: Int, level: Int, until: Long): Boolean {
        val key = packXZ(regionX, regionZ)
        val now = System.currentTimeMillis()
        gapsKnown[key]?.let { (at, gaps) -> if (now - at < GAPS_MILLIS) return gaps }
        if (System.nanoTime() > until) return false
        val layer = processor.currentCaveLayer
        var gaps = false
        if (processor.getLeafMapRegion(layer, regionX, regionZ, false)?.isLoaded == true) {
            search@ for (cz in 0 until 32) for (cx in 0 until 32) {
                if (Backfill.xaeroHasNothing(processor, regionX * 32 + cx, regionZ * 32 + cz) == true) {
                    gaps = true
                    break@search
                }
            }
        } else {
            gaps = leveledGaps(processor, layer, regionX, regionZ, level) ?: return false
        }
        if (gapsKnown.size > MAX_GAPS_KNOWN) gapsKnown.clear()
        gapsKnown[key] = now to gaps
        return gaps
    }

    /**
     * Whether Xaero's coarser copy at [level] (1 to 3) of region ([regionX], [regionZ]) has chunks
     * with no biome, looking once in each chunk; null if that copy is not in memory.
     */
    private fun leveledGaps(processor: MapProcessor, layer: Int, regionX: Int, regionZ: Int, level: Int): Boolean? = try {
        if (level <= 0) {
            null
        } else {
            val leveled = leveledRegion(processor, layer, regionX shr level, regionZ shr level, level)
            if (leveled == null) {
                null
            } else {
                // The region is (8 >> level) of the leveled region's squares a side, each pixel (1 << level) blocks.
                val per = 8 shr level
                val offX = (regionX and ((1 shl level) - 1)) * per
                val offZ = (regionZ and ((1 shl level) - 1)) * per
                val stride = 16 shr level
                var gaps = false
                search@ for (cx in 0 until per) for (cz in 0 until per) {
                    val texture = leveled.getTexture(offX + cx, offZ + cz)
                    if (texture == null) {
                        gaps = true
                        break@search
                    }
                    for (px in stride / 2 until SIDE step stride) for (pz in stride / 2 until SIDE step stride) {
                        if (texture.getBiome(px, pz) == null) {
                            gaps = true
                            break@search
                        }
                    }
                }
                gaps
            }
        }
    } catch (e: RuntimeException) {
        // Xaero's threads may be rebuilding it; asked again next time.
        null
    }

    /**
     * For Xaero's world map, under its own lines at the top: the biome guessed for block ([x], [z])
     * where Xaero names none, marked as a guess; null where there is none.
     */
    @JvmStatic
    fun hoverLine(x: Int, z: Int): String? {
        val shown = runCatching {
            xaero.map.WorldMap.INSTANCE.configs.clientConfigManager.getEffective(WorldMapProfiledConfigOptions.DISPLAY_HOVERED_BIOME) as Boolean
        }.getOrDefault(true)
        if (!shown) return null
        val processor = xaero.map.WorldMapSession.getCurrentSession()?.mapProcessor ?: return null
        val guesses = guessesFor(processor) ?: return null
        // Xaero names no biome here: it has not mapped the block, or not loaded its region, as the tint has it.
        return OverlayBiomes.knownOrGuess(null) { guesses.at(x, z) }?.text
    }

    /**
     * For Xaero's world map: [line], Xaero's own biome line for block ([x], [z]), marked "(guessed)"
     * where its biome is a download's guess written into the map ([DownloadedGuesses]).
     */
    @JvmStatic
    fun ownLine(line: String, x: Int, z: Int): String {
        val processor = xaero.map.WorldMapSession.getCurrentSession()?.mapProcessor ?: return line
        // The dimension Xaero shows, which need not be the one you are in.
        val dimension = processor.mapWorld?.currentDimension?.dimId?.identifier()?.toString() ?: return line
        return OverlayBiomes.marked(line, DownloadedGuesses.isGuess(dimension, x, z))
    }

    /**
     * The biome Xaero's world map shows at block ([x], [z]), for its right-click menu: Xaero's own
     * where it has the region in memory at the level on screen, as the tint and Xaero's hover text
     * read it, else the guess the tint uses; null where there is neither.
     */
    fun biomeAt(x: Int, z: Int): ResourceKey<Biome>? = try {
        val processor = xaero.map.WorldMapSession.getCurrentSession()?.mapProcessor
        processor?.let { xaeroBiomeAt(it, levelOnScreen(it), x, z) } ?: processor?.let(::guessesFor)?.at(x, z)
    } catch (e: RuntimeException) {
        // Xaero's threads may be rebuilding it.
        null
    }

    /**
     * Xaero's own biome at block ([x], [z]) in its copy at [level], from the square and pixel the
     * tint draws it from ([drawArea]); null where that is not in memory or has no biome there.
     */
    private fun xaeroBiomeAt(processor: MapProcessor, level: Int, x: Int, z: Int): ResourceKey<Biome>? {
        val squareX = squareOf(x, level)
        val squareZ = squareOf(z, level)
        val leveled = leveledRegion(processor, processor.currentCaveLayer, Math.floorDiv(squareX, SQUARES), Math.floorDiv(squareZ, SQUARES), level)
        return leveled?.getTexture(Math.floorMod(squareX, SQUARES), Math.floorMod(squareZ, SQUARES))?.getBiome((x shr level) and (SIDE - 1), (z shr level) and (SIDE - 1))
    }

    /** The level Xaero's world map draws from just now, 0 to 3 (each pixel `1 shl level` blocks): zoomed out it lets go of the finer ones. */
    private fun levelOnScreen(processor: MapProcessor): Int = processor.mapSaveLoad.mainTextureLevel.coerceIn(0, 3)

    /** Xaero's copy at [level] of its region ([regionX], [regionZ]) (`REGION shl level` blocks a side), if its pictures are in memory. */
    private fun leveledRegion(processor: MapProcessor, layer: Int, regionX: Int, regionZ: Int, level: Int) =
        processor.getLeveledRegion(layer, regionX, regionZ, level)?.takeIf { it.hasTextures() }

    /** The square at [level] (`SIDE shl level` blocks a side) block [block] (x or z) lies in. */
    private fun squareOf(block: Int, level: Int): Int = Math.floorDiv(block, SIDE shl level)

    /** The first block (x or z) of square [square] at [level]: [squareOf] the other way. */
    private fun blockOf(square: Int, level: Int): Int = (square * SIDE) shl level

    /**
     * Remembered squares: one map per level of the world map, since each level has its own
     * squares, and one more for the minimap, which reads the finest level at its own zoom.
     */
    private val squares = Array(5) { HashMap<Long, Square>() }

    private var lastNotice = 0L

    /**
     * The picks changed, whichever map's bar or a command changed them: squares are traced again a few
     * at a frame, and until then draw their old rectangles of the biomes still picked ([stillPicked]),
     * so the other highlights never blank while one biome is taken away. Checked by [drawArea], so
     * the minimap alone keeps it up to date too.
     */
    private fun changed() {
        pickedColours = BiomePicks.all.values.toHashSet()
        squaresVersion = BiomePicks.version
    }

    private var pickedColours: Set<Int> = emptySet()

    /**
     * [rects] without those of biomes no longer picked, told by colour. Past eight picks two biomes
     * can share one, and then the one taken away shows until its square is traced again.
     */
    private fun stillPicked(rects: IntArray): IntArray {
        if ((4 until rects.size step 5).all { rects[it] in pickedColours }) return rects
        val out = ArrayList<Int>(rects.size)
        for (i in rects.indices step 5) {
            if (rects[i + 4] in pickedColours) for (j in 0 until 5) out.add(rects[i + j])
        }
        return out.toIntArray()
    }

    private var squaresVersion = 0

    /** Leaving the server: its squares are of its map. */
    fun forget() {
        squares.forEach { it.clear() }
        gapsKnown.clear()
    }

    /** The world map, from Xaero's `GuiMap`, with the matrix and origin its terrain was drawn with. */
    @JvmStatic
    fun draw(processor: MapProcessor, matrix: Matrix4f, originX: Int, originZ: Int, cameraX: Double, cameraZ: Double) {
        HookErrors.guard(HookErrors.WORLD_MAP) {
            val view = MapViewport.of(matrix, cameraX, cameraZ)
            notice(processor, view)
            wantGuesses(processor, view)
            if (!BiomePicks.any) return
            // Zoomed out, Xaero draws from coarser copies of its regions (level 1 to 3, each pixel
            // 2, 4 or 8 blocks across), which keep biomes too. Its hover text reads the level on
            // screen, and so does this: the detailed regions are let go of as the map zooms out.
            val level = levelOnScreen(processor)
            val buffer = XaeroLib.INSTANCE.client.bufferProvider.getBuffer(CustomRenderTypes.MAP_COLOR_OVERLAY)
            drawArea(processor, buffer, matrix, level, level, view.blocksPerUnit, originX, originZ, view.minX, view.maxX, view.minZ, view.maxZ)
        }
    }

    /**
     * Xaero's minimap, into its overlay buffer, which it draws over its terrain; the minimap draws
     * from the finest level. Called only from the minimap's own mixin ([com.skystormer.skysmapexposer.overlay.xaero.MinimapOverlay]),
     * whose error handling covers this, so none of this needs the minimap installed.
     */
    fun drawMinimap(
        processor: MapProcessor, buffer: VertexConsumer, matrix: Matrix4f, blocksPerUnit: Float,
        originX: Int, originZ: Int, minX: Double, maxX: Double, minZ: Double, maxZ: Double,
    ) {
        if (!BiomePicks.any || !Config.minimapBiomes) return
        drawArea(processor, buffer, matrix, 0, MINIMAP, blocksPerUnit, originX, originZ, minX, maxX, minZ, maxZ)
    }

    private fun drawArea(
        processor: MapProcessor, buffer: VertexConsumer, matrix: Matrix4f, level: Int, slot: Int, blocksPerUnit: Float,
        originX: Int, originZ: Int, minX: Double, maxX: Double, minZ: Double, maxZ: Double,
    ) {
        if (squaresVersion != BiomePicks.version) changed()
        val pixel = 1 shl level
        val region = BlueMapPicture.REGION shl level
        // Far out, a pixel on screen covers many of the level's pixels, so they are read that coarsely.
        val step = Integer.highestOneBit((blocksPerUnit / pixel).toInt().coerceIn(1, MAX_STEP))
        val layer = processor.currentCaveLayer
        val guesses = guessesFor(processor)
        tracedNs = 0L
        Squares(minX, minZ, maxX, maxZ, region).forEach { rx, rz ->
            val leveled = leveledRegion(processor, layer, rx, rz, level)
            if (leveled == null && guesses == null) return@forEach
            for (cx in 0 until SQUARES) {
                for (cz in 0 until SQUARES) {
                    val texture = leveled?.getTexture(cx, cz)
                    // A square Xaero has nothing in: guesses only, over regions it has no file for.
                    if (texture == null && guesses == null) continue
                    val squareX = rx * SQUARES + cx
                    val squareZ = rz * SQUARES + cz
                    val rects = rectsOf(slot, squareX, squareZ, texture, step, level, guesses)
                    drawRects(buffer, matrix, rects, pixel, blockOf(squareX, level) - originX, blockOf(squareZ, level) - originZ)
                }
            }
        }
        if (squares[slot].size > MAX_SQUARES) squares[slot].clear()
    }

    /**
     * Every couple of seconds, hands the biomes in the regions on screen (every 16th pixel) to
     * [BiomePicks.noticed], for those the game's own list does not have.
     */
    private fun notice(processor: MapProcessor, view: MapViewport) {
        val now = System.currentTimeMillis()
        if (now - lastNotice < NOTICE_MILLIS) return
        lastNotice = now
        val dimension = processor.mapWorld?.currentDimension?.dimId?.identifier()?.toString() ?: return
        val level = levelOnScreen(processor)
        val region = BlueMapPicture.REGION shl level
        val layer = processor.currentCaveLayer
        val seen = HashSet<ResourceKey<Biome>>()
        view.squares(region).forEach { rx, rz ->
            val leveled = leveledRegion(processor, layer, rx, rz, level) ?: return@forEach
            for (cx in 0 until SQUARES) for (cz in 0 until SQUARES) {
                val texture = leveled.getTexture(cx, cz) ?: continue
                for (x in 0 until SIDE step NOTICE_STEP) for (z in 0 until SIDE step NOTICE_STEP) {
                    texture.getBiome(x, z)?.let(seen::add)
                }
            }
        }
        BiomePicks.noticed(dimension, seen)
    }

    /**
     * [texture]'s picked biomes as rectangles `x0, z0, x1, z1, colour` within its square, in the
     * texture's own pixels, remembered.
     */
    private fun rectsOf(
        slot: Int, squareX: Int, squareZ: Int, texture: RegionTexture<*>?, step: Int, level: Int, guesses: Guesses?,
    ): IntArray {
        val key = packXZ(squareX, squareZ)
        val known = squares[slot][key]
        val textureVersion = texture?.textureVersion ?: 0
        val left = blockOf(squareX, level)
        val top = blockOf(squareZ, level)
        // Made again when the guesses of the square's own region arrive, not anyone else's.
        val guessed = guesses?.gridFor(left, top)
        // Guesses alone are one every 4 blocks (16 for a far region's): read that finely, not every pixel.
        val step = if (texture == null) maxOf(step, (4 shl (guessed?.shift ?: 0)) shr level) else step
        if (known != null && known.texture?.get() === texture && known.textureVersion == textureVersion &&
            known.version == BiomePicks.version && known.guessed === guessed && known.step == step
        ) return known.rects
        // A few milliseconds of tracing a frame; the rest in the next, the old rectangles (if any) until
        // then. Squares drawn before with the picks as they are have only the first half, so ones never
        // drawn always get their turn; after a pick change every square has the whole budget, as all are behind.
        if (tracedNs > TRACE_BUDGET_NS || (known != null && known.version == BiomePicks.version && tracedNs > TRACE_BUDGET_NS / 2)) {
            return known?.rects?.let { if (known.version == BiomePicks.version) it else stillPicked(it) } ?: NONE
        }
        val started = System.nanoTime()
        // Xaero's own biome where it has one; else the guess, over the blocks the pixel stands for.
        val rects = trace(step) { px, pz ->
            texture?.getBiome(px, pz) ?: guesses?.at(left + (px shl level), top + (pz shl level))
        }
        tracedNs += System.nanoTime() - started
        squares[slot][key] = Square(texture?.let(::WeakReference), textureVersion, BiomePicks.version, guessed, step, rects)
        return rects
    }

    /**
     * Runs of one picked biome along each row, every [step] blocks, each joined to the run straight
     * above it when the two match exactly: biomes come in patches, so this makes a few rectangles
     * where there would be thousands of pixels.
     */
    private fun trace(step: Int, biomeAt: (Int, Int) -> ResourceKey<Biome>?): IntArray {
        val cells = SIDE / step
        val out = ArrayList<Int>()
        // The rectangles still open from the row above, by their first cell: index into out.
        var open = HashMap<Int, Int>()
        for (row in 0 until cells) {
            val next = HashMap<Int, Int>()
            var col = 0
            while (col < cells) {
                val colour = biomeAt(col * step, row * step)?.let(BiomePicks::colourOf)
                if (colour == null) {
                    col++
                    continue
                }
                val start = col++
                while (col < cells && biomeAt(col * step, row * step)?.let(BiomePicks::colourOf) == colour) col++
                val above = open[start]
                if (above != null && out[above + 2] == col * step && out[above + 4] == colour) {
                    out[above + 3] = (row + 1) * step
                    next[start] = above
                } else {
                    next[start] = out.size
                    out.addAll(listOf(start * step, row * step, col * step, (row + 1) * step, colour))
                }
            }
            open = next
        }
        return out.toIntArray()
    }

    /** Draws [rects], in pixels [pixel] blocks across, with the square's corner at ([left], [top]). */
    private fun drawRects(buffer: VertexConsumer, matrix: Matrix4f, rects: IntArray, pixel: Int, left: Int, top: Int) {
        var i = 0
        while (i < rects.size) {
            val colour = rects[i + 4]
            val a = (colour ushr 24) / 255f
            val r = ((colour shr 16) and 0xFF) / 255f
            val g = ((colour shr 8) and 0xFF) / 255f
            val b = (colour and 0xFF) / 255f
            val x0 = (left + rects[i] * pixel).toFloat()
            val z0 = (top + rects[i + 1] * pixel).toFloat()
            val x1 = (left + rects[i + 2] * pixel).toFloat()
            val z1 = (top + rects[i + 3] * pixel).toFloat()
            buffer.addVertex(matrix, x0, z0, 0f).setColor(r, g, b, a)
            buffer.addVertex(matrix, x0, z1, 0f).setColor(r, g, b, a)
            buffer.addVertex(matrix, x1, z1, 0f).setColor(r, g, b, a)
            buffer.addVertex(matrix, x1, z0, 0f).setColor(r, g, b, a)
            i += 5
        }
    }

    private const val SIDE = 64

    /** Squares along a region's side, at any level. */
    private const val SQUARES = 8
    private const val MAX_STEP = 16
    private const val NOTICE_STEP = 16
    private const val NOTICE_MILLIS = 2_000L
    private const val MAX_SQUARES = 50_000
    private const val MINIMAP = 4
    private const val REGION = BlueMapPicture.REGION
    private const val WANT_MILLIS = 500L
    private const val TRACE_BUDGET_NS = 2_000_000L
    private val NONE = IntArray(0)
    private const val GAPS_MILLIS = 5_000L
    private const val GAPS_BUDGET_NS = 1_000_000L
    private const val MAX_GAPS_KNOWN = 4096

    /** Zoomed out over more regions than this, none are asked for: only the nearest [OverlayBiomes.MAX_ON_SCREEN] would be. */
    private const val MAX_LOOKED_REGIONS = 16_384
}

/**
 * How much of the world Xaero's map is showing, from its own matrix: its units are at most window
 * pixels, so measuring with the window's size never sees too little.
 */
class MapViewport(val blocksPerUnit: Float, val minX: Double, val maxX: Double, val minZ: Double, val maxZ: Double) {
    /** The squares [span] blocks wide this covers. */
    internal fun squares(span: Int) = Squares(minX, minZ, maxX, maxZ, span)

    companion object {
        fun of(matrix: Matrix4f, cameraX: Double, cameraZ: Double): MapViewport {
            val inverse = Matrix4f(matrix).invert()
            val blocksPerUnit = inverse.transformDirection(Vector3f(1f, 0f, 0f)).length().coerceAtLeast(1e-4f)
            val window = Minecraft.getInstance().window
            val halfWidth = window.width * blocksPerUnit * 0.5 + 32
            val halfHeight = window.height * blocksPerUnit * 0.5 + 32
            return MapViewport(blocksPerUnit, cameraX - halfWidth, cameraX + halfWidth, cameraZ - halfHeight, cameraZ + halfHeight)
        }

        /**
         * What is really on screen, measured in the screen's own (GUI-scaled) units: never more
         * than the map shows, where [of] is never less. For judging what Xaero should have loaded,
         * which it does only for what is on screen.
         */
        fun onScreen(matrix: Matrix4f, cameraX: Double, cameraZ: Double): MapViewport {
            val blocksPerUnit = Matrix4f(matrix).invert().transformDirection(Vector3f(1f, 0f, 0f)).length().coerceAtLeast(1e-4f)
            val window = Minecraft.getInstance().window
            val halfWidth = window.guiScaledWidth * blocksPerUnit * 0.5
            val halfHeight = window.guiScaledHeight * blocksPerUnit * 0.5
            return MapViewport(blocksPerUnit, cameraX - halfWidth, cameraX + halfWidth, cameraZ - halfHeight, cameraZ + halfHeight)
        }
    }
}
