package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.XaeroCamera
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.MarkerFilter
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.CycleButton
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component

/**
 * BlueMap's markers and your waypoints as a list, like the player list: what the filter lets in
 * ([MarkerFilter]), to show on the map, save or copy.
 *
 * It is the same filter as the Find markers panel's ([FindPanel]), so searching here also changes
 * what the maps show, and types and colours picked there hold here. Opened from that panel's List
 * button; the mouse wheel turns the pages.
 */
class MarkerListScreen(private val parent: Screen?) : Screen(Component.translatable("skysmapexposer.find.title")) {

    private enum class Sort(private val key: String, val order: Comparator<Row>) {
        NEAREST("skysmapexposer.find.sort_nearest", compareBy({ it.distance ?: Double.MAX_VALUE }, { it.item.name.lowercase() })),
        NAME("skysmapexposer.find.sort_name", compareBy({ it.item.name.lowercase() }, { it.distance ?: Double.MAX_VALUE })),
        COLOUR("skysmapexposer.find.sort_colour", compareBy({ it.item.dye?.ordinal ?: Int.MAX_VALUE }, { it.item.name.lowercase() })),
        TYPE("skysmapexposer.find.sort_type", compareBy({ it.item.kind }, { it.item.name.lowercase() })),
        ;

        val label: String get() = Ui.text(key)
    }

    /** A line of the list: the nearest of [count] with the same name, or one alone. [distance] is null in a dimension that yours has no place in. */
    private class Row(val item: MarkerFilter.Item, val distance: Double?, val count: Int) {
        val name: String get() = if (count > 1) Ui.text("skysmapexposer.find.several", item.name, count) else item.name
    }

    private val pages = Pages()
    private var allDimensions = false
    private var sort = Sort.NEAREST
    private var together = false

    /** The widgets of the list itself, replaced on every change without touching the search box. */
    private val rowWidgets = ArrayList<AbstractWidget>()
    private val rowTexts = ArrayList<ListRowWidget>()
    private var rowsTop = 0
    private var rows = 0
    private var shown: List<Any?> = emptyList()
    private var ticks = 0

    private lateinit var heading: StringWidget
    private lateinit var search: EditBox
    private lateinit var pageLabel: StringWidget
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var clear: Button

    private val listWidth get() = minOf(WIDTH, width - 16)
    private val left get() = width / 2 - listWidth / 2
    /** A row's text, beside its three buttons. */
    private val textWidth get() = listWidth - (BUTTON + GAP) * 3

    override fun init() {
        var y = TOP
        heading = addRenderableWidget(StringWidget(left, y, listWidth, font.lineHeight, Component.empty(), font))
        y += font.lineHeight + GAP * 2

        val half = (listWidth - GAP) / 2
        search = addRenderableWidget(EditBox(font, left, y, half, ROW, Component.translatable("skysmapexposer.find.search")))
        search.setHint(Component.translatable("skysmapexposer.find.search_hint"))
        search.setMaxLength(40)
        search.value = MarkerFilter.rules.search
        search.setResponder { MarkerFilter.rules = MarkerFilter.rules.copy(search = it); changed() }
        val quarter = (listWidth - half - GAP * 2) / 2
        addRenderableWidget(
            CycleButton.builder<Boolean>({ Component.translatable(if (it) "skysmapexposer.screen.all_dimensions" else "skysmapexposer.find.maps_dimension") }, allDimensions)
                .withValues(listOf(false, true)).displayOnlyValue()
                .create(left + half + GAP, y, quarter, ROW, Component.translatable("skysmapexposer.screen.dimension")) { _, all -> allDimensions = all; changed() }
        )
        addRenderableWidget(
            CycleButton.builder<Sort>({ Component.literal(it.label) }, sort)
                .withValues(Sort.entries).displayOnlyValue()
                .create(left + half + GAP * 2 + quarter, y, listWidth - half - GAP * 2 - quarter, ROW, Component.translatable("skysmapexposer.find.sort")) { _, to -> sort = to; changed() }
        )
        y += ROW + GAP * 2

        rowsTop = y
        val footer = (ROW + GAP) * 2 + GAP * 2
        rows = Pages.rowsThatFit(height, rowsTop - TOP + footer, ROW, GAP)
        y = rowsTop + rows * (ROW + GAP) + GAP

        val fifth = (listWidth - GAP * 4) / 5
        fun at(i: Int) = left + (fifth + GAP) * i
        previous = addRenderableWidget(Button.builder(Component.literal("<")) { pages.page--; refreshRows() }.bounds(at(0), y, fifth, ROW).build())
        pageLabel = addRenderableWidget(StringWidget(at(1), y + 6, fifth, font.lineHeight, Component.empty(), font))
        next = addRenderableWidget(Button.builder(Component.literal(">")) { pages.page++; refreshRows() }.bounds(at(2), y, fifth, ROW).build())
        addRenderableWidget(
            CycleButton.builder<Boolean>({ Component.translatable(if (it) "skysmapexposer.find.together" else "skysmapexposer.find.each") }, together)
                .withValues(listOf(false, true)).displayOnlyValue()
                .create(at(3), y, fifth, ROW, Component.translatable("skysmapexposer.find.together")) { _, to -> together = to; changed() }
        ).setTooltip(SafeTooltip.of(Ui.text("skysmapexposer.find.together_tip")))
        clear = addRenderableWidget(
            Button.builder(Component.translatable("skysmapexposer.find.clear_all")) {
                MarkerFilter.clear()
                // Its responder shows the whole list again.
                search.value = ""
                changed()
            }.bounds(at(4), y, listWidth - (at(4) - left), ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.find.clear_tip"))).build()
        )
        y += ROW + GAP
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE) { onClose() }.bounds(left, y, listWidth, ROW).build())
        refreshRows()
    }

    /** The filter, the order or the dimensions changed: back to the first page. */
    private fun changed() {
        pages.page = 0
        refreshRows()
    }

    /** New markers, a waypoint saved, or a walk: looked at once a second, and the rows only made again when they differ. */
    override fun tick() {
        super.tick()
        if (++ticks % 20 == 0) refreshRows(onlyIfChanged = true)
    }

    /** The dimension the map shows, else the one you are in. */
    private fun mapDimension(): String? = MapMods.adapter?.shownDimension() ?: minecraft.level?.let(MapExposerClient::dimensionOf)

    private fun dimensions(): List<String> {
        val here = listOfNotNull(mapDimension())
        return if (allDimensions) (here + listOf(Config.OVERWORLD, Config.NETHER, Config.END)).distinct() else here
    }

    private fun rowsOf(dimension: String): List<Row> {
        val you = MarkerFilter.you(dimension)
        val found = MarkerFilter.matching(dimension).map { Row(it, you?.let { at -> MarkerFilter.distance(it, at) }, 1) }
        // Nearest first already, so the first of each name is the nearest.
        return if (!together) found else found.groupBy { MarkerFilter.plain(it.item.name) to it.item.kind }.values.map { Row(it[0].item, it[0].distance, it.size) }
    }

    private fun refreshRows(onlyIfChanged: Boolean = false) {
        val dimensions = dimensions()
        val all = dimensions.flatMap(::rowsOf).sortedWith(sort.order)
        val visible = pages.of(all, rows)
        val signature = visible.flatMap { listOf(it.item, it.count) } + listOf(pages.page, pages.count, all.size, MarkerFilter.rules)
        if (onlyIfChanged && signature == shown) {
            // As you walk only the distances change: written into the rows as they are, or a tooltip would start again and the keyboard's place be lost each second.
            for ((index, row) in rowTexts.withIndex()) row.cells = cells(visible[index])
            return
        }
        shown = signature

        heading.message = Component.translatable(
            "skysmapexposer.find.heading", Ui.number(dimensions.sumOf { MarkerFilter.matching(it).size }), Ui.number(dimensions.sumOf { MarkerFilter.all(it).size }),
        )
        rowWidgets.forEach(::removeWidget)
        rowWidgets.clear()
        rowTexts.clear()
        pageLabel.message = Component.literal("${pages.page + 1} / ${pages.count}")
        previous.active = pages.hasPrevious
        next.active = pages.hasNext
        clear.active = MarkerFilter.active
        if (all.isEmpty()) {
            val why = if (MarkerFilter.active) "skysmapexposer.find.nothing_matches" else "skysmapexposer.find.nothing_here"
            row(StringWidget(left, rowsTop + 6, listWidth, font.lineHeight, Component.translatable(why), font))
            return
        }

        val cells = visible.associateWith(::cells)
        // Measured over this page only: one very long shop name elsewhere would squeeze every page.
        val columns = ListRowWidget.columns(
            visible.maxOf { font.width(it.name) }, cells.values.maxOf { font.width(it.coordinates) }, cells.values.maxOf { font.width(it.end) }, textWidth - GAP,
        )
        val needed = ListRowWidget.widthFor(visible.maxOf { font.width(it.name) }, cells.values.maxOf { font.width(it.coordinates) }, cells.values.maxOf { font.width(it.end) })
        var y = rowsTop
        for (entry in visible) {
            val item = entry.item
            val text = ListRowWidget(
                left, y, textWidth - GAP, ROW, { graphics, x, top, size -> FindPanel.picture(graphics, item, x, top, size) },
                entry.name, cells.getValue(entry), NAME, columns, twoLines = needed > textWidth - GAP,
            )
            text.setTooltip(SafeTooltip.of(FindPanel.describe(item)))
            row(text)
            rowTexts.add(text)
            var x = left + textWidth
            rowButton("skysmapexposer.screen.go", "skysmapexposer.find.go_tip", x, y) { goTo(item) }
            x += BUTTON + GAP
            rowButton("skysmapexposer.find.save", "skysmapexposer.find.save_tip", x, y, active = item.point != null && MapMods.adapter?.waypointsUnavailable() == null) {
                item.point?.let { point -> MapMods.adapter?.saveWaypoint(point, item.dimension)?.let(Ui::say) }
            }
            x += BUTTON + GAP
            rowButton("skysmapexposer.find.copy", "skysmapexposer.find.copy_tip", x, y) { Ui.copy(item.x, item.y, item.z, item.dimension) }
            y += ROW + GAP
        }
    }

    private fun cells(entry: Row) = ListRowWidget.Cells(
        FindPanel.coordinates(entry.item),
        entry.distance?.let { Ui.number(it.toInt()) + Ui.text("skysmapexposer.screen.metres_away") }.orEmpty(),
        if (allDimensions) Ui.dimensionName(entry.item.dimension) ?: entry.item.dimension else "",
    )

    private fun rowButton(key: String, tipKey: String, x: Int, y: Int, active: Boolean = true, onPress: () -> Unit) {
        val button = Button.builder(Component.translatable(key)) { onPress() }.bounds(x, y, BUTTON, ROW).tooltip(SafeTooltip.of(Ui.text(tipKey))).build()
        button.active = active
        row(button)
    }

    private fun row(widget: AbstractWidget) {
        rowWidgets.add(addRenderableWidget(widget))
    }

    private fun goTo(item: MarkerFilter.Item) {
        if (MapPins.goTo(item.dimension, item.x, item.z, parent, null)) {
            // As the player list does: back to a map that was already open.
            if (parent is XaeroCamera) onClose()
        } else {
            Ui.tell(Ui.text("skysmapexposer.screen.could_not_open_world", item.name))
        }
    }

    /** A dark panel behind everything; in a world the game is darkened, not blurred, as the player list explains. */
    //? if >=26.4 {
    /*override fun extractBackground(graphics: GuiGraphicsExtractor) {
        if (minecraft.level == null) super.extractBackground(graphics) else extractTransparentBackground(graphics)
    *///?} else {
    override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (minecraft.level == null) super.extractBackground(graphics, mouseX, mouseY, partialTick) else extractTransparentBackground(graphics)
    //?}
        graphics.fill(left - 6, 2, left + listWidth + 6, height - 2, PANEL)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (pages.scroll(scrollY)) {
            refreshRows()
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
    }

    override fun onClose() {
        minecraft.gui.setScreen(parent)
    }

    companion object {
        private const val WIDTH = 460
        private const val BUTTON = 40
        private const val NAME = 0xFFFFFFFF.toInt()
        private const val PANEL = 0xC0101010.toInt()
        private const val ROW = 20
        private const val GAP = 2
        private const val TOP = 6
    }
}
