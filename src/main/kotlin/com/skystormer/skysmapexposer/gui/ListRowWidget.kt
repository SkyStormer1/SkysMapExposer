package com.skystormer.skysmapexposer.gui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.network.chat.Component

/**
 * One line of a list, the player list's ([PlayerListScreen]) or the marker list's ([MarkerListScreen]):
 * a picture, then the name, the coordinates and how far away it is.
 *
 * The name and coordinate columns start at the same offset in every row, so that reading down the
 * list for the coordinates works — a plain run of text would shift them along by however
 * long the name above happened to be. The widths come from [columns], measured from what is
 * actually listed rather than from the longest name and coordinates Minecraft allows, so the
 * columns are only as wide as they need to be. The distance sits against the right-hand end, the
 * way a number column in a table does, instead of leaving a ragged gap before the buttons.
 *
 * A widget of its own rather than a `StringWidget`, because a string cannot draw a head and cannot
 * hold columns.
 */
class ListRowWidget(
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    /** Draws the row's picture at x, y and a size: a player's head, a marker's icon. */
    private val picture: (GuiGraphicsExtractor, Int, Int, Int) -> Unit,
    private val name: String,
    /** What the row says; changed in place as the player moves, so the row (and its tooltip) stays. */
    var cells: Cells,
    private val nameColour: Int,
    /** The column widths ([columns]), changed in place with [cells] as the widest text changes. */
    var columns: IntArray,
    /** On a screen too narrow for one line: the name and distance above, the coordinates and dimension below. */
    private val twoLines: Boolean = false,
) : AbstractWidget(x, y, width, height, Component.literal(name)) {

    /**
     * What a row says besides the name, kept apart so the two-line layout can put each piece on its
     * own line. [distance] is empty for someone in another dimension, and [dimension] is empty
     * unless the list shows every dimension.
     */
    class Cells(val coordinates: String, val distance: String, val dimension: String) {
        /** The right-hand column of the one-line layout: the distance, then the dimension. */
        val end: String = listOf(distance, dimension).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    //? if >=26.4 {
    /*override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor) {
    *///?} else {
    override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
    //?}
        val font = Minecraft.getInstance().font
        picture(graphics, this.x, this.y + (height - HEAD) / 2, HEAD)
        if (twoLines) return drawTwoLines(graphics, font)
        val textY = this.y + (height - font.lineHeight) / 2 + 1

        var left = this.x + HEAD + GAP
        graphics.text(font, clip(font, name, columns[0]), left, textY, nameColour, true)
        left += columns[0] + GAP
        graphics.text(font, clip(font, cells.coordinates, columns[1]), left, textY, DETAILS, true)

        val text = clip(font, cells.end, columns[2])
        graphics.text(font, text, this.x + width - font.width(text), textY, DETAILS, true)
    }

    /** Each line its left text and, against the right-hand end, its right text; the left one gives way first. */
    private fun drawTwoLines(graphics: GuiGraphicsExtractor, font: Font) {
        val left = this.x + HEAD + GAP
        val room = this.x + width - left
        for ((line, texts) in listOf(Triple(name, cells.distance, nameColour), Triple(cells.coordinates, cells.dimension, DETAILS)).withIndex()) {
            val (start, end, colour) = texts
            val y = this.y + 1 + line * (font.lineHeight + 1)
            val right = clip(font, end, room)
            graphics.text(font, right, this.x + width - font.width(right), y, DETAILS, true)
            val space = room - font.width(right) - if (right.isEmpty()) 0 else GAP
            graphics.text(font, clip(font, start, space), left, y, colour, true)
        }
    }

    override fun updateWidgetNarration(narration: NarrationElementOutput) {
        defaultButtonNarrationText(narration)
    }

    /** Nothing to click: the row's buttons are separate widgets beside it. */
    override fun isActive(): Boolean = false

    /**
     * An inactive widget normally asks for the "not allowed" cursor, which is not what a line of
     * text that simply has a tooltip should say. Leaving the cursor alone gives the ordinary arrow.
     * Hovering still works: the tooltip goes by `isHovered`, not by this.
     */
    override fun handleCursor(graphics: GuiGraphicsExtractor) {
    }

    private fun clip(font: Font, text: String, width: Int): String =
        if (font.width(text) <= width) text else font.plainSubstrByWidth(text, width - font.width("…")) + "…"

    companion object {
        /** The head, square, at the start of the row. */
        const val HEAD = 16

        const val GAP = 6

        /** The row width that fits [name], [coordinates] and [distance] text widths in full: [columns] then shrinks nothing. */
        fun widthFor(name: Int, coordinates: Int, distance: Int): Int = HEAD + GAP * 3 + name + coordinates + distance + 1

        /**
         * How wide to make the three text columns of a row [rowWidth] wide, given the widest name,
         * coordinates and distance that will go in them.
         *
         * They keep their measured widths when there is room, which is what stops the list being
         * mostly gap, and share what there is in proportion when there is not, so the columns still
         * line up on a narrow screen.
         */
        fun columns(name: Int, coordinates: Int, distance: Int, rowWidth: Int): IntArray {
            val room = (rowWidth - HEAD - GAP * 3).coerceAtLeast(3)
            val wanted = name + coordinates + distance
            if (wanted <= room) return intArrayOf(name, coordinates, distance)
            val shrunkName = room * name / wanted
            val shrunkCoordinates = room * coordinates / wanted
            return intArrayOf(shrunkName, shrunkCoordinates, room - shrunkName - shrunkCoordinates)
        }

        /**
         * Drawing straight onto the screen takes an ARGB colour, unlike `Component.withColor`,
         * which takes plain RGB. A colour written without its alpha here is invisible.
         */
        private const val DETAILS = 0xFFE0E0E0.toInt()
    }
}
