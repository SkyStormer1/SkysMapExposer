package com.skystormer.skysmapexposer.overlay.journeymap

import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.PictureUploads
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.REGION
import journeymap.api.v2.common.Context
import java.util.concurrent.Executors

/**
 * Pictures of one [kind] over JourneyMap's maps, made from biomes kept by region: the biome tint
 * ([com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapBiomes]) and the guesses on its biome
 * map ([com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapGuessMap]). One per region close
 * up, a pixel per block; zoomed out, one per square of regions at a coarser pixel, so there are
 * never more than [MAX_SHOWN]. Made on [threads] of their own; what goes in them, and when one is
 * made again, is the layer's to say. [what] they are of, for the log. Client thread only.
 */
internal class JourneyMapSquarePictures(private val kind: String, private val what: String, threads: Int) {

    /** [group] by [group] regions of a dimension from region (`x * group`, `z * group`): one picture's worth, [side] pixels across. */
    data class Square(val dimension: String, val x: Int, val z: Int, val layer: Int?, val group: Int, val side: Int) {
        val span: Int get() = REGION * group

        /** Each of its regions. */
        inline fun forEachRegion(action: (regionX: Int, regionZ: Int) -> Unit) {
            for (dz in 0 until group) for (dx in 0 until group) action(x * group + dx, z * group + dz)
        }
    }

    /**
     * A square on one of the maps, from biomes of [stamp] in the colours of [version], made at
     * [madeAt]; no [picture] where there is nothing to show, or nothing could be read.
     */
    class Up(val stamp: Long, val version: Int, val picture: JourneyMapRegionPicture?, val madeAt: Long = System.currentTimeMillis())

    private val shown = HashMap<Pair<Square, Context.UI>, Up>()

    /** Pictures being made off the client thread. */
    private val building = HashSet<Pair<Square, Context.UI>>()

    private val builder by lazy {
        Executors.newFixedThreadPool(threads, daemonThreads("SkysMapExposer JourneyMap $kind pictures", Thread.NORM_PRIORITY - 1))
    }

    /** Bumped on leaving, so a picture meant for the last world is thrown away when it arrives. */
    private var generation = 0

    operator fun get(square: Square, ui: Context.UI): Up? = shown[square to ui]

    fun isBuilding(square: Square, ui: Context.UI): Boolean = square to ui in building

    fun anyOn(ui: Context.UI): Boolean = shown.keys.any { it.second == ui }

    /**
     * The squares over [bounds] (left, top, right, bottom), nearest the middle first: a region each
     * close up, more regions each the further out; a pixel per block close up, where blocks show,
     * half that once more than a few pictures are up.
     */
    fun squares(dimension: String, layer: Int?, bounds: DoubleArray): List<Square> {
        var group = 1
        fun count(group: Int) = Squares(bounds, REGION * group).count
        while (group < MAX_GROUP && count(group) > MAX_SHOWN) group *= 2
        val side = if (group == 1 && count(1) <= FINE_SHOWN) REGION else REGION / 2
        return Squares(bounds, REGION * group).nearestFirst().map { (x, z) -> Square(dimension, x, z, layer, group, side) }
    }

    /**
     * Takes down [ui]'s pictures not in [wanted] any more. Another zoom's, or as sharp as another, stay until this zoom's over
     * them are up, so zooming never blanks the map. Up or [neverMade]: a square whose biomes are too
     * far out to be read is never made, and waiting for it left the last zoom's pictures up for good.
     */
    fun retire(ui: Context.UI, wanted: List<Square>, neverMade: (Square) -> Boolean = { false }) {
        val first = wanted.firstOrNull() ?: return
        val wantedSet = wanted.toHashSet()
        val allUp by lazy(LazyThreadSafetyMode.NONE) { wanted.all { shown[it to ui] != null || neverMade(it) } }
        shown.keys.filter { (square, onUi) -> onUi == ui && square !in wantedSet && (goesAtOnce(square, first) || allUp) }.forEach(::remove)
    }

    /** Whether [square] has nothing to stand in for on the way to squares like [wanted]: moved off the screen, or of another dimension. */
    internal fun goesAtOnce(square: Square, wanted: Square): Boolean =
        square.dimension != wanted.dimension || (square.group == wanted.group && square.side == wanted.side)

    /**
     * [square]'s picture on [ui] made by [make] off the client thread (null for nothing to show),
     * then put up in place of the old one, unless it is out of date by then ([current]).
     */
    fun build(square: Square, ui: Context.UI, stamp: Long, version: Int, current: () -> Boolean, make: () -> NativeImage?) {
        val key = square to ui
        val generation = generation
        building.add(key)
        builder.execute {
            val image = try {
                make()
            } catch (e: Exception) {
                Log.warn("Could not make the {} of {}: {}", what, square, e.toString())
                null
            }
            // Put up within the shared per-tick budget, as the terrain pictures are.
            PictureUploads.add {
                if (generation != this.generation) {
                    image?.close()
                    return@add
                }
                building.remove(key)
                // Colours changed meanwhile: made again from the new ones next tick.
                if (!current()) {
                    image?.close()
                    return@add
                }
                remove(key)
                shown[key] = Up(stamp, version, image?.let { JourneyMapRegionPicture.show(kind, square.x * square.span, square.z * square.span, square.span / square.side, it, ui) })
            }
        }
    }

    /** [square] on [ui] has nothing to show, from biomes of [stamp]. */
    fun putNothing(square: Square, ui: Context.UI, stamp: Long, version: Int) {
        remove(square to ui)
        shown[square to ui] = Up(stamp, version, null)
    }

    private fun remove(key: Pair<Square, Context.UI>) {
        val gone = shown.remove(key)?.picture ?: return
        gone.remove()
    }

    fun clear(ui: Context.UI) {
        shown.keys.filter { it.second == ui }.forEach(::remove)
    }

    /** [ui]'s pictures of [dimension], for [JourneyMapPictures] to draw. */
    fun on(ui: Context.UI, dimension: String): List<JourneyMapRegionPicture> =
        shown.mapNotNull { (key, up) -> up.picture.takeIf { key.second == ui && key.first.dimension == dimension } }

    /** How many regions [ui]'s pictures are over. */
    fun regionsOn(ui: Context.UI): Int = shown.entries.filter { it.key.second == ui && it.value.picture != null }.sumOf { it.key.first.group * it.key.first.group }

    /** Leaving a world: JourneyMap drops our overlays; this frees the pictures. */
    fun forget() {
        generation++
        shown.values.forEach { it.picture?.release() }
        shown.clear()
        building.clear()
    }

    private companion object {
        const val MAX_SHOWN = 64

        /** At most this many regions on screen get a pixel per block. */
        const val FINE_SHOWN = 16
        const val MAX_GROUP = 32
    }
}
