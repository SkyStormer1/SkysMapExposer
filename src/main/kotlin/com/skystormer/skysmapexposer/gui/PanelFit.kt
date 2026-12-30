package com.skystormer.skysmapexposer.gui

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

    /** Where text goes in a row [row] high, from its top. */
    fun textTop(row: Int): Int = (row - TEXT) / 2

    /** How many of the text's units [width] GUI units are. A hair more, as 100 / (2 / 3) is just under 150. */
    fun units(width: Int, textScale: Float): Int = floor(width / textScale + 0.001f).toInt()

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
