package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.pins.MarkerFilter
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/**
 * BlueMap's markers and your waypoints as a list, like the player list: what the filter lets in
 * ([MarkerFilter]), to show on the map, save or copy.
 *
 * It is the same filter as the Find markers panel's ([FindPanel]), so searching here also changes
 * what the maps show, and types and colours picked there hold here. Opened from that panel's List
 * button; the mouse wheel turns the pages.
 */
class MarkerListScreen(parent: Screen?) : ListScreen(parent, Component.translatable("skysmapexposer.find.title"), rowButtons = 3, buttonWidth = 40) {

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

    private var allDimensions = false
    private var sort = Sort.NEAREST
    private var together = false

    /** What the rows last stood for ([refreshRows]). */
    private var shown: List<Any?> = emptyList()

    private lateinit var heading: StringWidget
    private lateinit var search: EditBox
    private lateinit var clear: Button

    override val listWidth get() = minOf(WIDTH, width - 16)

    override fun init() {
        val (title, y) = heading(Component.empty())
        heading = title

        val half = (listWidth - GAP) / 2
        search = searchBox(left, y, half, ROW, "skysmapexposer.find.search", "skysmapexposer.find.search_hint", MarkerFilter.rules.search, maxLength = 40) {
            MarkerFilter.rules = MarkerFilter.rules.copy(search = it)
            changed()
        }
        val quarter = (listWidth - half - GAP * 2) / 2
        cycle(
            left + half + GAP, y, quarter, "skysmapexposer.screen.dimension", listOf(false, true), allDimensions,
            { Component.translatable(if (it) "skysmapexposer.screen.all_dimensions" else "skysmapexposer.find.maps_dimension") },
        ) { allDimensions = it; changed() }
        cycle(
            left + half + GAP * 2 + quarter, y, listWidth - half - GAP * 2 - quarter, "skysmapexposer.find.sort", Sort.entries, sort, { Component.literal(it.label) },
        ) { sort = it; changed() }

        val footer = placeRows(y)
        val fifth = (listWidth - GAP * 4) / 5
        fun at(i: Int) = left + (fifth + GAP) * i
        pageButtons(footer, fifth)
        cycle(
            at(3), footer, fifth, "skysmapexposer.find.together", listOf(false, true), together,
            { Component.translatable(if (it) "skysmapexposer.find.together" else "skysmapexposer.find.each") },
        ) { together = it; changed() }.setTooltip(SafeTooltip.of(Ui.text("skysmapexposer.find.together_tip")))
        clear = addRenderableWidget(
            Button.builder(Component.translatable("skysmapexposer.find.clear_all")) {
                MarkerFilter.clear()
                // Its responder shows the whole list again.
                search.value = ""
                changed()
            }.bounds(at(4), footer, listWidth - (at(4) - left), ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.find.clear_tip"))).build()
        )
        doneButton(footer)
        showPage()
    }

    /** The filter, the order or the dimensions changed: back to the first page. */
    private fun changed() {
        pages.page = 0
        showPage()
    }

    private fun dimensions(): List<String> {
        val here = listOfNotNull(MapMods.shownDimension())
        return if (allDimensions) (here + listOf(Config.OVERWORLD, Config.NETHER, Config.END)).distinct() else here
    }

    private fun rowsOf(dimension: String): List<Row> {
        val you = MarkerFilter.you(dimension)
        val found = MarkerFilter.matching(dimension).map { Row(it, you?.let { at -> MarkerFilter.distance(it, at) }, 1) }
        // Nearest first already, so the first of each name is the nearest.
        return if (!together) found else found.groupBy { MarkerFilter.plain(it.item.name) to it.item.kind }.values.map { Row(it[0].item, it[0].distance, it.size) }
    }

    /** New markers, a waypoint saved, or a walk: without [force], the rows are only made again when they differ. */
    override fun refreshRows(force: Boolean) {
        val dimensions = dimensions()
        val all = dimensions.flatMap(::rowsOf).sortedWith(sort.order)
        val visible = pages.of(all, rows)
        val total = dimensions.sumOf { MarkerFilter.all(it).size }
        val signature = visible.flatMap { listOf(it.item, it.count) } + listOf(pages.page, pages.count, all.size, total, MarkerFilter.rules)
        if (!force && signature == shown) {
            // As you walk only the distances change.
            if (visible.isEmpty()) return
            val cells = visible.map(::cells)
            val columns = widest(visible.map { it.name }, cells).columns(textWidth)
            for ((index, row) in rowTexts.withIndex()) {
                row.cells = cells[index]
                row.columns = columns
            }
            return
        }
        shown = signature

        heading.message = Component.translatable(
            "skysmapexposer.find.heading", Ui.number(dimensions.sumOf { MarkerFilter.matching(it).size }), Ui.number(total),
        )
        clearRows()
        clear.active = MarkerFilter.active
        if (all.isEmpty()) {
            val why = if (MarkerFilter.active) "skysmapexposer.find.nothing_matches" else "skysmapexposer.find.nothing_here"
            return noRows(Component.translatable(why))
        }

        val cells = visible.associateWith(::cells)
        // Measured over this page only: one very long shop name elsewhere would squeeze every page.
        val widest = widest(visible.map { it.name }, cells.values)
        val columns = widest.columns(textWidth)
        for ((index, entry) in visible.withIndex()) {
            val item = entry.item
            rowText(
                index, { graphics, x, top, size -> FindPanel.picture(graphics, item, x, top, size) }, entry.name, cells.getValue(entry),
                columns, twoLines = widest.inFull > textWidth, FindPanel.describe(item),
            )
            rowButton(index, 0, Ui.text("skysmapexposer.screen.go"), Ui.text("skysmapexposer.find.go_tip")) { goTo(item.dimension, item.x, item.z, item.name, null) }
            rowButton(
                index, 1, Ui.text("skysmapexposer.find.save"), Ui.text("skysmapexposer.find.save_tip"),
                active = item.point != null && MapMods.adapter?.waypointsUnavailable() == null,
            ) { item.point?.let { point -> MapMods.adapter?.saveWaypoint(point, item.dimension)?.let(Ui::say) } }
            rowButton(index, 2, Ui.text("skysmapexposer.find.copy"), Ui.text("skysmapexposer.find.copy_tip")) { Ui.copy(item.x, item.y, item.z, item.dimension) }
        }
    }

    private fun cells(entry: Row) = ListRowWidget.Cells(
        FindPanel.coordinates(entry.item),
        entry.distance?.let { Ui.number(it.toInt()) + Ui.text("skysmapexposer.screen.metres_away") }.orEmpty(),
        if (allDimensions) Ui.nameOf(entry.item.dimension) else "",
    )

    private companion object {
        const val WIDTH = 460
    }
}
