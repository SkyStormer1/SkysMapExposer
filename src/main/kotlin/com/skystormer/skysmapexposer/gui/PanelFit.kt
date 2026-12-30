package com.skystormer.skysmapexposer.gui

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * How the panels on the map ([DockPanel]) fit their content, at any size and any GUI scale: the text
 * sets the least a button takes, the buttons the least a panel takes, and room to spare goes the
 * other way, from the panel to its rows and buttons.
 *
 * Text is only drawn at sizes where each of its dots is a whole number of the screen's pixels. At
 * others some of its lines come out thinner than the rest, or not at all.
 */
internal object PanelFit {

    /** Height of a line of text, the tails of letters such as g and y included. */
    const val TEXT = 8

    /** The least a row takes: the text, a dot of its button above and below it, and one between buttons. */
    const val ROW = TEXT + 4

    /** Beside the text of a button, on each side. */
    private const val BESIDE = 2

    /** The size nearest to [size] at which text is even, with [guiScale] pixels to a GUI unit. */
    fun textScale(size: Float, guiScale: Int): Float {
        val pixels = maxOf(1, guiScale)
        return maxOf(1, (size * pixels).roundToInt()).toFloat() / pixels
    }

    /** The smallest size a panel can have, of [least] or more: text can't be smaller than a pixel to a dot. */
    fun smallest(least: Float, guiScale: Int): Float = maxOf(least, 1f / maxOf(1, guiScale))

    /** How high a row is on a panel of [size] whose text is drawn at [textScale], in the text's units. */
    fun row(size: Float, textScale: Float): Int = maxOf(ROW, (ROW * size / textScale).roundToInt())

    /**
     * The least width a panel of [size] needs for content [natural] of the text's units wide, at the panel's size:
     * what panels docked together share, whatever size each draws its text at.
     */
    fun natural(natural: Int, size: Float, guiScale: Int): Int = ceil(natural * textScale(size, guiScale) / size - A_HAIR).toInt()

    /** How high [rows] rows are on a panel of [size], with [edges] of the text's units around them, in GUI units. */
    fun height(rows: Int, edges: Int, size: Float, guiScale: Int): Int {
        val text = textScale(size, guiScale)
        return ceil((rows * row(size, text) + edges) * text - A_HAIR).toInt()
    }

    /** Where text goes in a row [row] high, from its top. */
    fun textTop(row: Int): Int = (row - TEXT) / 2

    /** How many of the text's units [width] GUI units are. 100 / (2 / 3) is 150, not just under it. */
    fun units(width: Int, textScale: Float): Int = floor(width / textScale + A_HAIR).toInt()

    /** Less than any size differs by, so a size that comes out just over or under a whole number counts as it. */
    private const val A_HAIR = 0.001f

    /** The least a button takes for text [text] wide. The font counts the gap after the last letter too. */
    fun button(text: Int): Int = text - 1 + BESIDE * 2

    /** Where text [text] wide starts in a button [width] wide, to have as much room on each side. */
    fun textLeft(text: Int, width: Int): Int = maxOf(0, (width - (text - 1)) / 2)

    /** A button in a row: where it starts, and how wide it is. */
    data class Box(val left: Int, val width: Int) {
        operator fun contains(x: Double) = x >= left && x < left + width
    }

    /** Buttons at least [least] wide, [gap] apart and from both ends, sharing a row [room] wide evenly. */
    fun across(least: List<Int>, room: Int, gap: Int): List<Box> {
        if (least.isEmpty()) return emptyList()
        val spare = maxOf(0, room - acrossLeast(least, gap))
        var left = gap
        return least.mapIndexed { i, width ->
            Box(left, width + spare / least.size + if (i < spare % least.size) 1 else 0).also { left += it.width + gap }
        }
    }

    /**
     * [across] for the rows of one panel, which are drawn every frame but seldom change: each is worked out
     * again only when its buttons need another width or the panel has another.
     */
    class Rows(private val gap: Int) {
        private class Row(val least: List<Int>, val room: Int, val boxes: List<Box>)

        private val rows = ArrayDeque<Row>()

        /** How often a row was worked out, for the tests. */
        internal var made = 0
            private set

        fun across(least: List<Int>, room: Int): List<Box> {
            rows.firstOrNull { it.room == room && it.least == least }?.let { return it.boxes }
            made++
            if (rows.size == KEPT) rows.removeFirst()
            return across(least, room, gap).also { rows += Row(least, room, it) }
        }
    }

    /** More rows of buttons than a panel has. */
    private const val KEPT = 4

    /** The least a row of buttons takes: [across] with nothing to spare. */
    fun acrossLeast(least: List<Int>, gap: Int): Int = least.sum() + gap * (least.size + 1)
}
