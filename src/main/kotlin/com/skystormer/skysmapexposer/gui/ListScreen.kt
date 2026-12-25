package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.XaeroCamera
import com.skystormer.skysmapexposer.pins.MapPins
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.CycleButton
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import java.util.UUID

/**
 * A list over a dark background: a heading, a search line, rows of text with [rowButtons] buttons
 * [buttonWidth] wide beside each, and a line of buttons and Done below. The player list
 * ([PlayerListScreen]) and the marker list ([MarkerListScreen]).
 *
 * It looks again once a second while it is open. Making the rows anew restarts a hovered tooltip
 * and drops keyboard focus, so that is only done when what they stand for changed; new text alone
 * is written into the rows as they are ([rowTexts]).
 */
abstract class ListScreen(parent: Screen?, title: Component, private val rowButtons: Int, private val buttonWidth: Int) : PagedScreen(parent, title) {

    /** The widgets of the list itself, replaced on every change without touching the search box. */
    private val rowWidgets = ArrayList<AbstractWidget>()
    /** The text part of each row on show, in order, to write new text into without rebuilding them. */
    protected val rowTexts = ArrayList<ListRowWidget>()
    protected var rowsTop = 0
        private set
    /** How many rows a page has. */
    protected var rows = 0
        private set
    private var ticks = 0

    private lateinit var pageLabel: StringWidget
    private lateinit var previous: Button
    private lateinit var next: Button

    protected abstract val listWidth: Int
    protected val left get() = width / 2 - listWidth / 2
    /** What a row's buttons take, with the gaps before them. */
    protected val buttonsWidth get() = (buttonWidth + GAP) * rowButtons
    /** The width of a row's text, beside its buttons. */
    protected val textWidth get() = listWidth - buttonsWidth - GAP

    /** Looks again at what there is to list; with [force], the rows are made anew even if they stand for the same. */
    protected abstract fun refreshRows(force: Boolean)

    override fun showPage() = refreshRows(force = true)

    /** Once a second, as often as BlueMap is asked ([com.skystormer.skysmapexposer.pins.PlayerMotion.BLUEMAP_EVERY_MS]). */
    override fun tick() {
        super.tick()
        if (++ticks % 20 == 0) refreshRows(force = false)
    }

    // The parts of the screen, from the top down

    /** The heading; returns it and where the search line goes. */
    protected fun heading(text: Component): Pair<StringWidget, Int> =
        addRenderableWidget(StringWidget(left, TOP, listWidth, font.lineHeight, text, font)) to TOP + font.lineHeight + GAP * 2

    /** A button that goes round [values], saying only [text] of the one it is on; [name] (a key) is for the narrator. */
    protected fun <T : Any> cycle(x: Int, y: Int, width: Int, name: String, values: List<T>, value: T, text: (T) -> Component, changed: (T) -> Unit): CycleButton<T> =
        addRenderableWidget(
            CycleButton.builder(text, value).withValues(values).displayOnlyValue()
                .create(x, y, width, ROW, Component.translatable(name)) { _, to -> changed(to) }
        )

    /** Leaves room for as many rows as fit below the search line at [searchY]; returns where the footer starts. */
    protected fun placeRows(searchY: Int): Int {
        rowsTop = searchY + ROW + GAP * 2
        val footer = (ROW + GAP) * 2 + GAP * 2
        // Fixed: the heading and search above the rows (not the top margin, which Pages adds) and the footer.
        rows = Pages.rowsThatFit(height, rowsTop - TOP + footer, ROW, GAP)
        return rowsTop + rows * (ROW + GAP) + GAP
    }

    /** The arrows and the page between them, in the first three places of the footer at [y], each [size] wide. */
    protected fun pageButtons(y: Int, size: Int) {
        previous = arrow(-1, left, y, size, ROW)
        pageLabel = addRenderableWidget(StringWidget(left + size + GAP, y + 6, size, font.lineHeight, Component.empty(), font))
        next = arrow(1, left + (size + GAP) * 2, y, size, ROW)
    }

    /** Done, below the footer at [footerY]. */
    protected fun doneButton(footerY: Int) {
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE) { onClose() }.bounds(left, footerY + ROW + GAP, listWidth, ROW).build())
    }

    // The rows

    /** Takes the rows away to make them anew, and says which page it is. */
    protected fun clearRows() {
        rowWidgets.forEach(::removeWidget)
        rowWidgets.clear()
        rowTexts.clear()
        pageLabel.message = Component.literal("${pages.page + 1} / ${pages.count}")
        previous.active = pages.hasPrevious
        next.active = pages.hasNext
    }

    /** Where the row at [index] on the page is. */
    private fun rowY(index: Int) = rowsTop + index * (ROW + GAP)

    /** [why] there are no rows, in their place. */
    protected fun noRows(why: Component) = row(StringWidget(left, rowsTop + 6, listWidth, font.lineHeight, why, font))

    /** The text of the row at [index] on the page, after those before it. */
    protected fun rowText(
        index: Int, picture: (GuiGraphicsExtractor, Int, Int, Int) -> Unit, name: String, cells: ListRowWidget.Cells,
        columns: IntArray, twoLines: Boolean, tip: String, colour: Int = NAME,
    ) {
        val text = ListRowWidget(left, rowY(index), textWidth, ROW, picture, name, cells, colour, columns, twoLines = twoLines)
        text.setTooltip(SafeTooltip.of(tip))
        row(text)
        rowTexts.add(text)
    }

    /** Button number [place] of the row at [index] on the page. */
    protected fun rowButton(index: Int, place: Int, label: String, tip: String, active: Boolean = true, width: Int = buttonWidth, onPress: () -> Unit) {
        val x = left + listWidth - buttonsWidth + (buttonWidth + GAP) * place
        val button = Button.builder(Component.literal(label)) { onPress() }.bounds(x, rowY(index), width, ROW).tooltip(SafeTooltip.of(tip)).build()
        button.active = active
        row(button)
    }

    private fun row(widget: AbstractWidget) {
        rowWidgets.add(addRenderableWidget(widget))
    }

    /** The widest name, coordinates and distance of some rows. */
    protected class Widest(private val name: Int, private val coordinates: Int, private val end: Int) {
        /** The row width that shows them all in full. */
        val inFull: Int get() = ListRowWidget.widthFor(name, coordinates, end)

        /** The column widths for them in a row [rowWidth] wide. */
        fun columns(rowWidth: Int): IntArray = ListRowWidget.columns(name, coordinates, end, rowWidth)
    }

    /** Measures rows, at least one, by their [names] and [cells]. */
    protected fun widest(names: Iterable<String>, cells: Iterable<ListRowWidget.Cells>) =
        Widest(names.maxOf { font.width(it) }, cells.maxOf { font.width(it.coordinates) }, cells.maxOf { font.width(it.end) })

    /**
     * Shows a place on the world map, switching the map to its [dimension] when it is showing
     * another one. The map puts that back when you leave it, so a look at someone in the Nether
     * does not quietly leave your map (and on Xaero's, your minimap) stuck there. [name] is what is
     * there, and [player] who, if it is one.
     */
    protected fun goTo(dimension: String, x: Int, z: Int, name: String, player: UUID?) {
        if (MapPins.goTo(dimension, x, z, parent, player)) {
            // Only step back to a map that was already open. When it was not, Go to has just
            // opened one, and closing this list would put whatever was behind it back on top.
            if (parent is XaeroCamera) onClose()
        } else {
            Ui.tell(Ui.text("skysmapexposer.screen.could_not_open_world", name))
        }
    }

    /**
     * A dark panel behind everything, so the text reads over any background. In a world the game is
     * only darkened, not blurred: the blur is built the first time a screen asks for it, and Xaero's
     * map never does, so a list was often first and froze the game for a moment when opened.
     */
    //? if >=26.4 {
    /*override fun extractBackground(graphics: GuiGraphicsExtractor) {
        if (minecraft.level == null) super.extractBackground(graphics) else extractTransparentBackground(graphics)
    *///?} else {
    override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (minecraft.level == null) super.extractBackground(graphics, mouseX, mouseY, partialTick) else extractTransparentBackground(graphics)
    //?}
        graphics.fill(left - 6, 2, left + listWidth + 6, height - 2, PANEL)
    }

    protected companion object {
        const val ROW = 20
        const val GAP = 2
        /** Where the heading starts, from the top of the screen. */
        private const val TOP = 6
        // ARGB: these are drawn straight onto the screen, not put in a Component.
        const val NAME = 0xFFFFFFFF.toInt()
        private const val PANEL = 0xC0101010.toInt()
    }
}
