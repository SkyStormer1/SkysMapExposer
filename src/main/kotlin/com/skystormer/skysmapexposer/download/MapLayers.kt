package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Ui
import java.nio.file.Path

/** Which of Xaero's layers BlueMap's picture belongs in ([XaeroWriter.blueMapLayer]); no Minecraft or Xaero classes, for tests. */
object MapLayers {

    /** Xaero's layer number for the surface. */
    const val SURFACE = Int.MAX_VALUE

    /**
     * Whether [layer] is one Xaero's map can have: the surface, or a cave layer. Xaero numbers a
     * cave layer by the height it starts at, in 16-block steps (`caveStart >> 4`, or `caveStart`
     * itself at [Int.MIN_VALUE]); a world's heights reach no further than ±2032, so neither does a
     * layer's start. Anything else, read from a file, would make a folder of that name.
     */
    fun validLayer(layer: Int): Boolean = layer == SURFACE || layer == Int.MIN_VALUE || layer in -128..127

    /** The highest block of cave [layer]. */
    fun topOf(layer: Int): Int = layer * 16 + 15

    /**
     * The layer a map draws now in the dimension you are in, with its region files in [folder]. Xaero looks for the ground
     * from [start] down, [depth] blocks deep: from the top of the world where [start] is [Int.MIN_VALUE] (its "Full" cave
     * mode). [ignoresHeightmaps] is its setting of that name.
     */
    class Drawn(val layer: Int, val folder: Path, val start: Int = SURFACE, val depth: Int = 0, val ignoresHeightmaps: Boolean = false)

    /**
     * What a BlueMap map of a dimension with a ceiling (the Nether) shows. Most servers leave
     * BlueMap drawing the roof; some cut it off at a height to show the inside. The two belong in
     * different layers of Xaero's map: the roof in its surface, the inside in its cave layers.
     */
    enum class View { ROOF, INSIDE }

    /**
     * Heights from which ground counts as the roof: the Nether's roof is bedrock up to y 127, and
     * nothing inside reaches this high but the odd pillar. A map cut off to show the inside stops
     * below it.
     */
    const val ROOF_FROM = 120

    /** What a map shows, from the heights of the ground in its tiles; null with none to go by. */
    fun viewOf(heights: IntArray): View? = when {
        heights.isEmpty() -> null
        heights.count { it >= ROOF_FROM } * 2 >= heights.size -> View.ROOF
        else -> View.INSIDE
    }

    /**
     * The layer BlueMap's picture is drawn over while Xaero shows [shownLayer], or null if none.
     * Without a ceiling, the surface only: BlueMap has nothing for caves. With one, the roof goes
     * over the surface and the inside over the cave layer on screen, and nothing while it is not
     * yet known which the map shows ([view] null), so neither is ever covered with the other.
     */
    fun blueMapLayer(shownLayer: Int, hasCeiling: () -> Boolean, view: () -> View?): Int? {
        if (!hasCeiling()) return SURFACE.takeIf { shownLayer == SURFACE }
        return when (view()) {
            View.ROOF -> SURFACE.takeIf { shownLayer == SURFACE }
            View.INSIDE -> shownLayer.takeIf { shownLayer != SURFACE }
            null -> null
        }
    }

    /** Why BlueMap map [mapId]'s picture is not drawn over the layer shown, when [blueMapLayer] gives none. */
    fun notShownReason(mapId: String, hasCeiling: Boolean, view: View?): String = when {
        !hasCeiling -> Ui.text("skysmapexposer.overlay.surface_only")
        view == null -> Ui.text("skysmapexposer.overlay.checking_view", mapId)
        view == View.ROOF -> Ui.text("skysmapexposer.overlay.shows_roof", mapId)
        else -> Ui.text("skysmapexposer.overlay.shows_inside", mapId)
    }

    /**
     * Where a download goes while Xaero shows [shownLayer]: the layer, and a note for the player.
     * A null layer means not at all, and the note says why.
     */
    fun downloadLayer(shownLayer: Int, hasCeiling: Boolean, view: View?): Pair<Int?, String?> = when {
        // Caves elsewhere: BlueMap has only the surface, so that is where it goes.
        !hasCeiling -> SURFACE to null
        view == null -> null to Ui.text("skysmapexposer.layers.still_checking_view")
        view == View.ROOF -> SURFACE to if (shownLayer == SURFACE) null else
            Ui.text("skysmapexposer.layers.roof_goes_to_roof_layer")
        shownLayer == SURFACE -> null to
            Ui.text("skysmapexposer.layers.inside_not_roof")
        else -> shownLayer to null
    }

    /**
     * As above, for every map: [view] (which BlueMap's map shows, found by fetching its tiles) is
     * asked only with a ceiling, as without one the answer is never used.
     */
    fun downloadLayer(shownLayer: Int, hasCeiling: Boolean, view: () -> View?): Pair<Int?, String?> =
        downloadLayer(shownLayer, hasCeiling, if (hasCeiling) view() else null)
}
