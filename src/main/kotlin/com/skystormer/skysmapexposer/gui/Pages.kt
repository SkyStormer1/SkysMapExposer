package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.widgetVisible
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.network.chat.Component

/**
 * Where a list shown a page at a time is: which page, out of how many, kept within them as the
 * list changes, and the mouse wheel turning them. The player list, both share pickers and the
 * menu editor page the same way.
 */
internal class Pages {
    var page = 0
    var count = 1
        private set

    /** The [perPage] of [items] on the page shown, the page first kept within those there are now. */
    fun <T> of(items: List<T>, perPage: Int): List<T> {
        count = maxOf(1, (items.size + perPage - 1) / perPage)
        page = page.coerceIn(0, count - 1)
        return items.drop(page * perPage).take(perPage)
    }

    val hasPrevious: Boolean get() = page > 0
    val hasNext: Boolean get() = page < count - 1

    /**
     * The wheel: down a notch for the next page, up for the one before; false if it did not turn
     * (already on the first or last), so the screen leaves the wheel be and redraws nothing.
     */
    fun scroll(scrollY: Double): Boolean {
        if (scrollY == 0.0) return false
        val to = (page + if (scrollY < 0) 1 else -1).coerceIn(0, count - 1)
        if (to == page) return false
        page = to
        return true
    }

    companion object {
        /**
         * How many rows [row] tall, [gap] apart, fit on a screen [height] tall beside [fixed] of its
         * other widgets and a margin of 8 above and below: at least 2, at most [most]. So a list
         * never runs off the bottom of a short screen (Auto GUI scale is about 240 tall).
         */
        fun rowsThatFit(height: Int, fixed: Int, row: Int, gap: Int, most: Int = Int.MAX_VALUE): Int =
            ((height - MARGIN * 2 - fixed) / (row + gap)).coerceIn(2, maxOf(2, most))

        /** Where a list of [rows] and [fixed] of other widgets starts, to sit in the middle of a screen [height] tall. */
        fun top(height: Int, fixed: Int, rows: Int, row: Int, gap: Int): Int = maxOf(MARGIN, height / 2 - (rows * (row + gap) + fixed) / 2)

        private const val MARGIN = 8
    }
}

/**
 * The rows of a list picked from a page at a time, as both share pickers have it: one button per
 * row, the arrows that turn the page, and the note shown on the first row when there is nothing.
 */
internal class PageRows(val pages: Pages) {
    val rows = ArrayList<Button>()
    var previous: Button? = null
    var next: Button? = null

    /** How many rows a page has. */
    val perPage: Int get() = rows.size

    /**
     * Shows this page of [items] ([text] on each row, with [tooltip]); the spare rows hide, and
     * with no items at all the first row says [empty]. Returns the items on the page.
     */
    fun <T> show(items: List<T>, empty: String, text: (T) -> String, tooltip: (T) -> Tooltip? = { null }): List<T> {
        val onPage = pages.of(items, perPage)
        rows.forEachIndexed { i, row ->
            val item = onPage.getOrNull(i)
            row.widgetVisible = item != null
            row.active = item != null
            row.message = Component.literal(item?.let(text) ?: "")
            row.setTooltip(item?.let(tooltip))
        }
        if (items.isEmpty()) {
            rows.firstOrNull()?.apply {
                widgetVisible = true
                active = false
                message = Component.literal(empty)
            }
        }
        previous?.active = pages.hasPrevious
        next?.active = pages.hasNext
        return onPage
    }
}
