package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.widgetVisible
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import kotlin.math.roundToInt
import kotlin.reflect.KMutableProperty0

/**
 * One of this mod's own panels on the map: a [DockPanel] with a search box over a list, rows of
 * small buttons, and its place kept in the settings ([Place]). The bar ([MapBar.Panel]) and Find
 * markers ([FindPanel]) are both this; [MapPanels] puts them on either map.
 */
abstract class SearchPanel(screen: Screen, id: String, title: String, val search: SearchBox, private val place: Place) : DockPanel(screen, id, title) {

    /** The settings a panel is kept in. */
    class Place(
        val open: KMutableProperty0<Boolean>,
        val left: KMutableProperty0<Int>,
        val top: KMutableProperty0<Int>,
        /** The same place as a share of the room the screen leaves, 0 to 1; below 0 until first worked out. */
        val leftShare: KMutableProperty0<Double>,
        val topShare: KMutableProperty0<Double>,
        val rows: KMutableProperty0<Int>,
        val scale: KMutableProperty0<Float>,
        val extra: KMutableProperty0<Int>,
        val under: KMutableProperty0<String>,
    )

    init {
        search.setResponder { searched() }
        search.covered = ::covered
    }

    protected val font get() = Minecraft.getInstance().font

    /** How wide the labels are that were drawn before: they are asked for every frame. Made anew with the screen, so for each language and font. */
    private val widths = HashMap<String, Int>()
    private val rowsOfChips = PanelFit.Rows(PAD)

    /** [font]'s width of [label], measured once. */
    protected fun widthOf(label: String): Int {
        // Few, but for the counts in a title, which change with the filter.
        if (widths.size > MOST_WIDTHS) widths.clear()
        return widths.getOrPut(label) { font.width(label) }
    }

    // Kept as a share of the room the screen leaves (as well as in GUI units, for older
    // versions), so the panel stays in the same place on screen at every GUI scale. A place
    // saved only in GUI units (an older version) is taken as it is at the scale in use now.
    override fun savedLeft(width: Int): Int = read(place.left, place.leftShare, screen.width - width)
    override fun saveLeft(left: Int, width: Int) = write(left, place.left, place.leftShare, screen.width - width)
    override var savedTop: Int
        get() = read(place.top, place.topShare, screen.height - ROW)
        set(value) = write(value, place.top, place.topShare, screen.height - ROW)

    private fun read(units: KMutableProperty0<Int>, share: KMutableProperty0<Double>, room: Int): Int {
        if (share.get() < 0) {
            share.set(shareOf(units.get(), room))
            Config.save()
            return units.get()
        }
        return (share.get() * maxOf(0, room)).roundToInt()
    }

    private fun write(value: Int, units: KMutableProperty0<Int>, share: KMutableProperty0<Double>, room: Int) {
        units.set(value)
        share.set(shareOf(value, room))
    }

    /** [place] as a share of [room], 0 to 1. */
    private fun shareOf(place: Int, room: Int) = if (room > 0) (place.toDouble() / room).coerceIn(0.0, 1.0) else 0.0

    override var savedRows: Int by place.rows
    override var savedOpen: Boolean by place.open
    override var savedScale: Float by place.scale
    override var savedExtra: Int by place.extra
    override var savedUnder: String by place.under
    override val maxScale get() = Config.panelMaxScale
    override fun save() = Config.save()

    override val background = BACKGROUND
    override val companions: List<AbstractWidget> get() = listOf(search)

    /** Which row the search box is on, from the top, the title being 0. */
    protected abstract val searchRow: Int

    /** Whether there is anything to clear, which the Clear button at the end of the search box's row does. */
    protected abstract val clearable: Boolean

    private val clearLeft get() = baseWidth - PAD - switchWidth(CLEAR)

    /** Where text goes in a row, from its top. */
    protected val textTop get() = PanelFit.textTop(row)

    /** How wide the search box is, in the text's units. */
    private fun searchWidth() = baseWidth - 6 - (if (clearable) switchWidth(CLEAR) + PAD else 0)

    /** Whether [lx] on the search box's row is on Clear. The rest of the row is the box's, which the mouse reaches directly. */
    protected fun onClear(lx: Double) = clearable && lx >= clearLeft

    private var offset = 0
    override var scrollOffset: Int
        get() = offset
        set(value) { offset = value }

    /** The search changed: back to the top of the list. */
    protected open fun searched() {
        offset = 0
    }

    /**
     * Not over the search box: the screen hands a click only to the first widget under the
     * mouse, so the panel has to leave the box's rectangle to the box.
     */
    override fun isMouseOver(mouseX: Double, mouseY: Double): Boolean =
        super.isMouseOver(mouseX, mouseY) && !(search.widgetVisible && search.isMouseOver(mouseX, mouseY))

    override fun afterLayout() {
        // Folded, it shows no list and need not count one: the place in it is kept for when it opens.
        if (open) offset = offset.coerceIn(0, maxOf(0, itemCount() - shownRows))
        search.widgetVisible = open
        if (!open && search.isFocused) search.isFocused = false
        // Where the box is on screen, for the mouse: its row up to whatever is beside it. It is drawn by the panel.
        search.x = x + (3 * scale).toInt()
        search.y = y + (row * searchRow * scale).toInt()
        search.width = (searchWidth() * scale).toInt()
        search.height = (row * scale).toInt()
    }

    fun scroll(amount: Double) {
        if (!open) return
        offset = (offset - Math.signum(amount).toInt()).coerceIn(0, maxOf(0, itemCount() - shownRows))
    }

    /** The search box, and Clear beside it while there is something to; whether the mouse is on Clear. */
    protected fun drawSearch(graphics: GuiGraphicsExtractor, lx: Int, ly: Int, partialTick: Float): Boolean {
        val top = row * searchRow
        graphics.fill(2, top + 1, baseWidth - 2, top + row, 0x40000000)
        search.drawAt(graphics, 3, top + textTop, searchWidth(), row, lx, ly, partialTick)
        if (!clearable) return false
        val over = onRow(searchRow, lx, ly) && onClear(lx.toDouble())
        button(graphics, CLEAR, clearLeft, top, false, over, lit = true)
        return over
    }

    /** Whether ([lx], [ly]) is on row [at] of the panel, the title being 0. */
    protected fun onRow(at: Int, lx: Int, ly: Int) = lx in 0 until baseWidth && ly in row * at until row * (at + 1)

    // ---- rows of small buttons ----

    /**
     * One button of a row, made anew each time it is drawn or clicked. One that is off is written in grey unless [lit].
     * [toggles] is false for one that only opens something, whose tooltip then does not say on or off.
     */
    protected class Chip(val label: String, private val tip: String, val on: Boolean, val lit: Boolean, private val toggles: Boolean = true, val press: () -> Unit) {
        /** Its tooltip, and whether it is on. */
        val fullTip: String get() = tip + if (!toggles) "" else onOrOff(on)
    }

    protected fun chipsWidth(chips: List<Chip>) = PanelFit.acrossLeast(chips.map { switchWidth(it.label) }, PAD)

    /** Where each of [chips] is: as wide as its text needs, and an even share of what the panel has to spare. */
    private fun boxes(chips: List<Chip>) = rowsOfChips.across(chips.map { switchWidth(it.label) }, baseWidth)

    /** Which of [chips] [lx] is on, or null. */
    protected fun chipAt(chips: List<Chip>, lx: Double): Chip? = chips.getOrNull(boxes(chips).indexOfFirst { lx in it })

    /** Draws [chips] on row [at] of the panel; the one under the mouse, or null. */
    protected fun drawChips(graphics: GuiGraphicsExtractor, chips: List<Chip>, at: Int, lx: Int, ly: Int): Chip? {
        val over = if (onRow(at, lx, ly)) chipAt(chips, lx.toDouble()) else null
        chips.zip(boxes(chips)) { chip, box -> button(graphics, chip.label, box.left, row * at, chip.on, chip === over, chip.lit, box.width) }
        return over
    }

    // ---- the list ----

    /** Which row of the list the mouse is on, or -1. */
    protected fun rowUnder(lx: Int, ly: Int): Int = if (lx in 0 until baseWidth && ly >= listTop) (ly - listTop) / row else -1

    /** Which of the listed [items] a click at [ly] is on, or null. */
    protected fun <T> clicked(items: List<T>, ly: Double): T? {
        val at = ((ly - listTop) / row).toInt()
        return if (at in 0 until shownRows) items.getOrNull(at + scrollOffset) else null
    }

    /** Draws the rows of [items] on show, each by [draw] at its top, or [empty] if there are none; the one on row [hovered], or null. */
    protected fun <T : Any> drawList(graphics: GuiGraphicsExtractor, items: List<T>, hovered: Int, empty: () -> String, draw: (T, Int) -> Unit): T? {
        if (items.isEmpty()) graphics.text(font, empty(), 3, listTop + textTop, OFF, false)
        var over: T? = null
        for (i in 0 until shownRows) {
            val item = items.getOrNull(i + scrollOffset) ?: break
            val top = listTop + i * row
            if (i == hovered) {
                graphics.fill(0, top, baseWidth, top + row, HOVER)
                over = item
            }
            draw(item, top)
        }
        return over
    }

    /** A row of the list that can be picked: its square, filled with [colour] once it is, and [name]. */
    protected fun drawPick(graphics: GuiGraphicsExtractor, top: Int, name: String, colour: Int?) {
        val at = top + textTop
        if (colour != null) graphics.fill(3, at, 10, at + 7, colour) else graphics.outline(3, at, 7, 7, 0x80FFFFFF.toInt())
        graphics.text(font, font.plainSubstrByWidth(name, baseWidth - 18), 14, at, if (colour != null) WHITE else TEXT, false)
    }

    /** The least a [button] saying [label] takes. */
    protected fun switchWidth(label: String) = PanelFit.button(widthOf(label))

    /** A button [width] wide on the row at [top], with [label] in the middle of it. */
    protected fun button(
        graphics: GuiGraphicsExtractor, label: String, left: Int, top: Int, on: Boolean, hovered: Boolean, lit: Boolean = on, width: Int = switchWidth(label),
    ) {
        val fill = when {
            on && hovered -> 0x80FFFFFF.toInt()
            on -> 0x60FFFFFF
            hovered -> 0x30FFFFFF
            else -> 0x20FFFFFF
        }
        graphics.fill(left, top + 1, left + width, top + row - 1, fill)
        graphics.text(font, label, left + PanelFit.textLeft(widthOf(label), width), top + textTop, if (lit) WHITE else OFF, false)
    }

    protected companion object {
        const val PAD = 2
        private const val MOST_WIDTHS = 100
        const val BACKGROUND = 0x80000000.toInt()
        const val HOVER = 0x30FFFFFF
        const val WHITE = 0xFFFFFFFF.toInt()
        const val OFF = 0xFF9A9A9A.toInt()
        const val TEXT = 0xFFD0D0D0.toInt()

        private val CLEAR get() = Ui.text("skysmapexposer.bar.clear")

        /** What a tooltip says after what a switch is for. */
        fun onOrOff(on: Boolean): String = Ui.text(if (on) "skysmapexposer.bar.on" else "skysmapexposer.bar.off")
    }
}

/**
 * A [SearchPanel]'s search box. A real widget of the screen, so that while it has the focus Xaero knows text
 * is being typed and keeps its own keys to itself, but drawn by the panel at the panel's size.
 */
class SearchBox(nameKey: String, hintKey: String) : EditBox(Minecraft.getInstance().font, 0, 0, 0, DockPanel.ROW, Component.translatable(nameKey)) {
    var covered: (Double, Double) -> Boolean = { _, _ -> false }
    private var drawing = false

    init {
        setBordered(false)
        setHint(Component.translatable(hintKey))
        setMaxLength(40)
    }

    //? if >=26.4 {
    /*override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor) {
        if (drawing) super.extractWidgetRenderState(graphics)
    }
    *///?} else {
    override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (drawing) super.extractWidgetRenderState(graphics, mouseX, mouseY, partialTick)
    }
    //?}

    override fun isMouseOver(mouseX: Double, mouseY: Double): Boolean = super.isMouseOver(mouseX, mouseY) && !covered(mouseX, mouseY)

    /** Draws the box in the units of the panel's text, then puts back where it is on screen for the mouse. */
    fun drawAt(graphics: GuiGraphicsExtractor, left: Int, top: Int, boxWidth: Int, boxHeight: Int, mouseX: Int, mouseY: Int, partialTick: Float) {
        val sx = x
        val sy = y
        val sw = width
        val sh = height
        x = left; y = top; width = boxWidth; height = boxHeight
        drawing = true
        try {
            //? if >=26.4 {
            /*extractWidgetRenderState(graphics)
            *///?} else {
            extractWidgetRenderState(graphics, mouseX, mouseY, partialTick)
            //?}
        } finally {
            drawing = false
            x = sx; y = sy; width = sw; height = sh
        }
    }
}
