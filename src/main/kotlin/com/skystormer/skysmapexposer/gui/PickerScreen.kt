package com.skystormer.skysmapexposer.gui

import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/**
 * A small picker in the middle of the screen, at most [widest] wide: a search box and a button for
 * each thing to pick, as many as fit but at most [most], over the page line. The share pickers,
 * [ShareScreen] and [WaypointShareScreen]. The row buttons stay as they are; a page only changes
 * what they say ([PageRows]).
 */
abstract class PickerScreen(parent: Screen?, title: Component, private val widest: Int, private val most: Int) : PagedScreen(parent, title) {

    internal val list = PageRows(pages)
    private var search: EditBox? = null
    private var pageLabel: StringWidget? = null
    private var count = 0

    protected val listWidth get() = minOf(widest, width - 32)
    protected val left get() = (width - listWidth) / 2

    /** What is searched for, in lower case; empty for everything. */
    protected val wanted: String get() = search?.value?.trim()?.lowercase().orEmpty()

    /** Settles how many rows there are beside [fixed] of other widgets, puts the title at the top, and returns where that is. */
    protected fun start(fixed: Int): Int {
        count = Pages.rowsThatFit(height, fixed, ROW, GAP, most)
        val y = Pages.top(height, fixed, count, ROW, GAP)
        addRenderableWidget(StringWidget(left, y, listWidth, font.lineHeight, title, font))
        return y
    }

    /** The search box, saying [hint] (a key) while empty; it keeps what was typed when the screen is laid out again. */
    protected fun search(y: Int, width: Int, hint: String): EditBox =
        searchBox(left, y, width, ROW, "skysmapexposer.screen.search", hint, search?.value ?: "") { pages.page = 0; showPage() }.also { search = it }

    /** The row buttons from [top] on, telling [pick] which was clicked, and the page line below them; returns where the next line goes. */
    protected fun rows(top: Int, pick: (Int) -> Unit): Int {
        var y = top
        list.rows.clear()
        repeat(count) { i ->
            list.rows.add(addRenderableWidget(Button.builder(Component.empty()) { pick(i) }.bounds(left, y, listWidth, ROW).build()))
            y += ROW + GAP
        }
        pageLabel = addRenderableWidget(StringWidget(left, y, listWidth, font.lineHeight, Component.empty(), font))
        return y + font.lineHeight + GAP * 2
    }

    /** Sets the page line. */
    protected fun pageLine(text: Component) {
        pageLabel?.message = text
    }

    protected companion object {
        const val ROW = 20
        const val GAP = 4
    }
}
