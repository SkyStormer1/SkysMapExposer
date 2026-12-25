package com.skystormer.skysmapexposer.gui

import me.shedaniel.clothconfig2.api.AbstractConfigEntry
import me.shedaniel.clothconfig2.api.Tooltip
import me.shedaniel.clothconfig2.gui.entries.IntegerSliderEntry
import me.shedaniel.math.Point
import net.minecraft.client.Minecraft

/**
 * Keeps Cloth Config's hover tooltips from covering sliders and other controls on this mod's
 * settings screen:
 * - While hovering or dragging a slider control (or its Reset button), the tooltip is suppressed so
 *   the player can clearly read the slider value and drag handle.
 * - Otherwise, the tooltip is anchored cleanly **below** the hovered row (or **above** it when near
 *   the bottom edge of the screen), rather than directly under the cursor over the widget itself.
 *
 * Wired by `ClothTooltipMixin` and `ClothScreenTooltipMixin` (both optional); every other mod's
 * Cloth Config screen is left untouched.
 */
object SettingsTooltip {

    data class RowBounds(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val controlColumn: Int,
        val rtl: Boolean,
    )

    private var activeRow: RowBounds? = null

    /**
     * Whether [entry] should submit its tooltip right now. Also remembers its row bounds for
     * [reposition], which Cloth Config calls immediately after on the same frame.
     */
    @JvmStatic
    fun shouldShow(
        entry: AbstractConfigEntry<*>,
        mouseX: Int,
        mouseY: Int,
        x: Int,
        y: Int,
        entryWidth: Int,
        entryHeight: Int,
    ): Boolean {
        if (!SettingsScreen.isShown()) return true
        val minecraft = Minecraft.getInstance()
        val column = SettingsColumn.of(entry, entryWidth)
        val rtl = minecraft.font.isBidirectional
        if (entry is IntegerSliderEntry) {
            val dragging = minecraft.gui.screen()?.isDragging == true
            if (dragging || isOverControlColumn(mouseX, x, entryWidth, column, rtl)) {
                activeRow = null
                return false
            }
        }
        activeRow = RowBounds(x, y, entryWidth, entryHeight, column, rtl)
        return true
    }

    /**
     * Moves [tooltip] cleanly below (or above, near the bottom edge) the last hovered row so it
     * never obscures the row's slider, toggle, selector, text box, or Reset button.
     */
    @JvmStatic
    fun reposition(tooltip: Tooltip): Tooltip {
        if (!SettingsScreen.isShown()) return tooltip
        val row = activeRow ?: return tooltip
        activeRow = null
        val lines = tooltip.text
        if (lines.isEmpty()) return tooltip
        val minecraft = Minecraft.getInstance()
        val font = minecraft.font
        val boxWidth = lines.maxOf { font.width(it) } + 8
        val boxHeight = lines.size * 10 + 8
        val point = anchorPoint(
            row = row,
            boxWidth = boxWidth,
            boxHeight = boxHeight,
            screenWidth = minecraft.window.guiScaledWidth,
            screenHeight = minecraft.window.guiScaledHeight,
        )
        return Tooltip.of(Point(point.first, point.second), *lines.toTypedArray())
    }

    /** Pure hit-test: whether [mouseX] lies inside the row's right-hand (or RTL left-hand) control column. */
    fun isOverControlColumn(mouseX: Int, rowX: Int, rowWidth: Int, controlColumn: Int, rtl: Boolean): Boolean =
        if (rtl) mouseX < rowX + controlColumn else mouseX >= rowX + rowWidth - controlColumn

    /**
     * Computes the `(x, y)` anchor passed to vanilla's tooltip renderer, which draws the tooltip
     * box starting at `(anchorX + 12, anchorY - 12)`. Places the box cleanly below [row], flipping
     * above it if there is not enough room below.
     */
    fun anchorPoint(row: RowBounds, boxWidth: Int, boxHeight: Int, screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
        val gap = 4
        val belowTop = row.y + row.height + gap
        val boxTop = if (belowTop + boxHeight <= screenHeight - 4) {
            belowTop
        } else {
            maxOf(4, row.y - gap - boxHeight)
        }
        val preferredLeft = row.x + 8
        val clampedLeft = preferredLeft.coerceIn(4, maxOf(4, screenWidth - boxWidth - 4))
        // Compensate for vanilla's (+12, -12) tooltip offset.
        return (clampedLeft - 12) to (boxTop + 12)
    }
}
