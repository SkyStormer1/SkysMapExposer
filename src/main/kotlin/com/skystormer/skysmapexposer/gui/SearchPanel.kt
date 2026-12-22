package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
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

    /** How wide the search box is, unscaled. */
    protected abstract fun searchWidth(): Int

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
        search.y = y + (ROW * searchRow * scale).toInt()
        search.width = (searchWidth() * scale).toInt()
        search.height = (ROW * scale).toInt()
    }

    fun scroll(amount: Double) {
        if (!open) return
        offset = (offset - Math.signum(amount).toInt()).coerceIn(0, maxOf(0, itemCount() - shownRows))
    }

    protected fun drawSearch(graphics: GuiGraphicsExtractor, lx: Int, ly: Int, partialTick: Float) {
        val top = ROW * searchRow
        graphics.fill(2, top + 1, baseWidth - 2, top + ROW, 0x40000000)
        search.drawAt(graphics, 3, top + 2, searchWidth(), lx, ly, partialTick)
    }

    /** How wide a [button] saying [label] is. */
    protected fun switchWidth(label: String) = font.width(label) + 4

    protected fun button(graphics: GuiGraphicsExtractor, label: String, left: Int, top: Int, on: Boolean, hovered: Boolean, lit: Boolean = on) {
        val fill = when {
            on && hovered -> 0x80FFFFFF.toInt()
            on -> 0x60FFFFFF
            hovered -> 0x30FFFFFF
            else -> 0x20FFFFFF
        }
        graphics.fill(left, top + 1, left + switchWidth(label), top + ROW - 1, fill)
        graphics.text(font, label, left + 2, top + 2, if (lit) WHITE else OFF, false)
    }

    protected companion object {
        const val PAD = 2
        const val BACKGROUND = 0x80000000.toInt()
        const val HOVER = 0x30FFFFFF
        const val WHITE = 0xFFFFFFFF.toInt()
        const val OFF = 0xFF9A9A9A.toInt()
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

    /** Draws the box at the panel's own units, then puts back where it is on screen for the mouse. */
    fun drawAt(graphics: GuiGraphicsExtractor, left: Int, top: Int, boxWidth: Int, mouseX: Int, mouseY: Int, partialTick: Float) {
        val sx = x
        val sy = y
        val sw = width
        val sh = height
        x = left; y = top; width = boxWidth; height = DockPanel.ROW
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
