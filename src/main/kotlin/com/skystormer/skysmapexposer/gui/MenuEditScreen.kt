package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.MenuLayout
import com.skystormer.skysmapexposer.MenuLayout.Entry
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/**
 * Edit menu…: the map's right-click menu laid out your way ([MenuLayout]), for [map] (one layout
 * for each map mod). The lines at the top switched on or off; the menu's items in order, put in
 * groups, or hidden under More, which is laid out the same way. Every change is saved at once and
 * shows the next time the menu opens.
 */
class MenuEditScreen(private val parent: Screen?, private val map: String) : Screen(Component.translatable("skysmapexposer.screen.edit_menu")) {

    private var layout = withAll(MenuLayout.get(map))

    /** Which list is shown: the menu, or More. */
    private var showingMore = false
    private val pages = Pages()

    private sealed interface Line {
        class Item(val id: String, val group: Entry.Group?, val index: Int, val count: Int) : Line
        class Group(val group: Entry.Group, val index: Int, val count: Int) : Line
        data object Empty : Line
    }

    override fun init() {
        val width = minOf(WIDTH, this.width - 16)
        val left = (this.width - width) / 2
        var y = 6
        val mapName = if (map == MenuLayout.XAERO) Ui.text("skysmapexposer.screen.xaeros_world_map") else Ui.text("skysmapexposer.screen.journeymap")
        addRenderableWidget(StringWidget(left, y, width, font.lineHeight, Component.translatable("skysmapexposer.screen.edit_menu_title", mapName), font))
        y += font.lineHeight + GAP

        // The lines at the top, each switched on or off.
        val lines = MenuLayout.headerLines(map)
        val each = (width - GAP * (lines.size - 1)) / lines.size
        lines.forEachIndexed { i, (id, name) ->
            val on = layout.header[id] != false
            addRenderableWidget(Button.builder(Component.literal((if (on) "§a☑ " else "§7☐ ") + "§r" + shortHeader(id))) {
                change(layout.copy(header = layout.header + (id to !on)))
            }.bounds(left + i * (each + GAP), y, each, ROW).tooltip(SafeTooltip.of(Ui.text(if (on) "skysmapexposer.screen.top_item_hide" else "skysmapexposer.screen.top_item_show", name))).build())
        }
        y += ROW + GAP * 2

        // The menu or More, and a new group in the one shown.
        val third = (width - GAP * 2) / 3
        val moreCount = count(layout.more)
        addRenderableWidget(Button.builder(Component.literal(if (!showingMore) Ui.text("skysmapexposer.screen.menu_heading") else Ui.text("skysmapexposer.screen.menu"))) { showingMore = false; pages.page = 0; rebuildWidgets() }
            .bounds(left, y, third, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.what_right_click_menu"))).build())
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.more", if (showingMore) "§e§n" else "", moreCount)) { showingMore = true; pages.page = 0; rebuildWidgets() }
            .bounds(left + third + GAP, y, third, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.what_you_hid_still"))).build())
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.new_group")) { newGroup() }
            .bounds(left + (third + GAP) * 2, y, width - (third + GAP) * 2, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.group_in_this_list"))).build())
        y += ROW + GAP * 2

        // The rows of the list shown, a page at a time.
        val footer = ROW * 2 + GAP * 3
        val rowsPerPage = maxOf(3, (this.height - y - footer) / (ROW + GAP))
        val all = lines()
        for (line in pages.of(all, rowsPerPage)) {
            addLine(line, left, y, width)
            y += ROW + GAP
        }
        if (all.isEmpty()) {
            addRenderableWidget(StringWidget(left, y + 6, width, font.lineHeight,
                Component.literal(if (showingMore) Ui.text("skysmapexposer.screen.nothing_hidden") else Ui.text("skysmapexposer.screen.everything_hidden")), font))
        }

        // Pages, reset and done, along the bottom.
        val bottom = this.height - ROW - GAP
        val quarter = (width - GAP * 3) / 4
        addRenderableWidget(Button.builder(Component.literal("<")) { pages.page--; rebuildWidgets() }.bounds(left, bottom - ROW - GAP, quarter / 2 - 2, ROW).build()).active = pages.hasPrevious
        addRenderableWidget(Button.builder(Component.literal(">")) { pages.page++; rebuildWidgets() }.bounds(left + quarter / 2 + 2, bottom - ROW - GAP, quarter / 2 - 2, ROW).build()).active = pages.hasNext
        addRenderableWidget(StringWidget(left + quarter + GAP, bottom - ROW - GAP + 6, width - quarter - GAP, font.lineHeight,
            Component.translatable("skysmapexposer.screen.page_changes_show_next", pages.page + 1, pages.count), font))
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.reset_default")) {
            MenuLayout.reset(map)
            layout = withAll(MenuLayout.get(map))
            rebuildWidgets()
        }.bounds(left, bottom, (width - GAP) / 2, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.puts_this_maps_menu"))).build())
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.done")) { onClose() }.bounds(left + (width - GAP) / 2 + GAP, bottom, width - (width - GAP) / 2 - GAP, ROW).build())
    }

    private fun addLine(line: Line, left: Int, y: Int, width: Int) {
        val buttons = ARROW * 2 + GROUP + FLIP + GAP * 4
        val labelWidth = width - buttons
        var x = left + labelWidth + GAP
        fun button(text: String, w: Int, tip: String?, active: Boolean = true, onPress: () -> Unit) {
            val b = Button.builder(Component.literal(text)) { onPress() }.bounds(x, y, w, ROW)
            if (tip != null) b.tooltip(SafeTooltip.of(tip))
            addRenderableWidget(b.build()).active = active
            x += w + GAP
        }
        val flipText = if (showingMore) Ui.text("skysmapexposer.screen.show") else Ui.text("skysmapexposer.screen.hide")
        when (line) {
            is Line.Empty -> addRenderableWidget(StringWidget(left + INDENT, y + 6, width - INDENT, font.lineHeight,
                Component.translatable("skysmapexposer.screen.empty_group"), font))
            is Line.Group -> {
                val box = EditBox(font, left, y, labelWidth, ROW, Component.translatable("skysmapexposer.screen.group_name"))
                box.setMaxLength(24)
                box.setValue(line.group.name)
                box.setResponder { name -> rename(line.group.id, name) }
                addRenderableWidget(box)
                button("↑", ARROW, Ui.text("skysmapexposer.screen.move_group_up"), line.index > 0) { moveTop(line.index, -1) }
                button("↓", ARROW, Ui.text("skysmapexposer.screen.move_group_down"), line.index < line.count - 1) { moveTop(line.index, 1) }
                button(Ui.text("skysmapexposer.screen.ungroup"), GROUP, Ui.text("skysmapexposer.screen.its_items_go_back")) { ungroup(line.group.id) }
                button(flipText, FLIP, if (showingMore) Ui.text("skysmapexposer.screen.whole_group_back_onto") else Ui.text("skysmapexposer.screen.whole_group_under_more")) { flipGroup(line.group.id) }
            }
            is Line.Item -> {
                val indent = if (line.group != null) INDENT else 0
                val name = MenuLayout.name(map, line.id)
                addRenderableWidget(StringWidget(left + indent + 4, y + 6, labelWidth - indent - 4, font.lineHeight,
                    Component.literal((if (line.group != null) "§7└ §r" else "") + name), font))
                button("↑", ARROW, Ui.text("skysmapexposer.screen.move_up"), line.index > 0) { if (line.group != null) moveIn(line.group.id, line.index, -1) else moveTop(line.index, -1) }
                button("↓", ARROW, Ui.text("skysmapexposer.screen.move_down"), line.index < line.count - 1) { if (line.group != null) moveIn(line.group.id, line.index, 1) else moveTop(line.index, 1) }
                val groups = groupsShown()
                val groupText = line.group?.name?.let { "▸ $it" } ?: Ui.text("skysmapexposer.screen.no_group")
                button(groupText, GROUP, if (groups.isEmpty()) Ui.text("skysmapexposer.screen.make_group_with_new") else Ui.text("skysmapexposer.screen.click_for_next_group"), groups.isNotEmpty()) { nextGroup(line.id, line.group) }
                button(flipText, FLIP, if (showingMore) Ui.text("skysmapexposer.screen.back_onto_menu") else Ui.text("skysmapexposer.screen.under_more_off_menu")) { flip(line.id) }
            }
        }
    }

    // The list shown and what is done to it

    private fun shown(): List<Entry> = if (showingMore) layout.more else layout.menu

    private fun withShown(list: List<Entry>) = if (showingMore) layout.copy(more = list) else layout.copy(menu = list)

    private fun groupsShown() = shown().filterIsInstance<Entry.Group>()

    private fun lines(): List<Line> {
        val list = shown()
        val out = ArrayList<Line>()
        list.forEachIndexed { i, entry ->
            when (entry) {
                is Entry.Item -> out += Line.Item(entry.id, null, i, list.size)
                is Entry.Group -> {
                    out += Line.Group(entry, i, list.size)
                    if (entry.items.isEmpty()) out += Line.Empty
                    entry.items.forEachIndexed { j, id -> out += Line.Item(id, entry, j, entry.items.size) }
                }
            }
        }
        return out
    }

    private fun change(next: Layout) {
        layout = next
        MenuLayout.set(map, next)
        rebuildWidgets()
    }

    private fun <T> List<T>.swapped(i: Int, j: Int): List<T> = toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t }

    private fun moveTop(i: Int, by: Int) = change(withShown(shown().swapped(i, i + by)))

    private fun moveIn(groupId: String, i: Int, by: Int) = change(withShown(shown().map {
        if (it is Entry.Group && it.id == groupId) it.copy(items = it.items.swapped(i, i + by)) else it
    }))

    private fun without(list: List<Entry>, id: String): List<Entry> = list.filterNot { it is Entry.Item && it.id == id }
        .map { if (it is Entry.Group) it.copy(items = it.items - id) else it }

    /** [id] into the next group of the list shown, after the last one back out where its group was. */
    private fun nextGroup(id: String, from: Entry.Group?) {
        val groups = groupsShown()
        val next = if (from == null) groups.firstOrNull() else groups.getOrNull(groups.indexOfFirst { it.id == from.id } + 1)
        val list = without(shown(), id).toMutableList()
        if (next == null) {
            val at = list.indexOfFirst { it.id == from?.id }
            list.add(at + 1, Entry.Item(id))
        } else {
            list.replaceAll { if (it is Entry.Group && it.id == next.id) it.copy(items = it.items + id) else it }
        }
        change(withShown(list))
    }

    private fun flip(id: String) = moveAcross(without(shown(), id), Entry.Item(id))

    private fun flipGroup(groupId: String) {
        val group = shown().firstOrNull { it.id == groupId } ?: return
        moveAcross(shown().filterNot { it.id == groupId }, group)
    }

    /** The list shown becomes [rest], and [moved] goes to the end of the other one (the menu or More). */
    private fun moveAcross(rest: List<Entry>, moved: Entry) {
        val there = (if (showingMore) layout.menu else layout.more) + moved
        change(if (showingMore) layout.copy(more = rest, menu = there) else layout.copy(menu = rest, more = there))
    }

    private fun ungroup(groupId: String) = change(withShown(shown().flatMap {
        if (it is Entry.Group && it.id == groupId) it.items.map { id -> Entry.Item(id) } else listOf(it)
    }))

    /** Renamed as you type: saved, without making the rows again (which would take the typing away). */
    private fun rename(groupId: String, name: String) {
        layout = withShown(shown().map { if (it is Entry.Group && it.id == groupId) it.copy(name = name.ifBlank { Ui.text("skysmapexposer.screen.group") }) else it })
        MenuLayout.set(map, layout)
    }

    private fun newGroup() {
        val taken = (layout.menu + layout.more).map { it.id }.toSet()
        val id = generateSequence(1) { it + 1 }.map { "g$it" }.first { it !in taken }
        change(withShown(shown() + Entry.Group(id, Ui.text("skysmapexposer.screen.new_group_name"), emptyList())))
    }

    private fun count(list: List<Entry>) = list.sumOf { if (it is Entry.Group) it.items.size else 1 }

    private fun shortHeader(id: String) = when (id) {
        "title" -> Ui.text("skysmapexposer.screen.title_label")
        "chunk" -> Ui.text("skysmapexposer.screen.chunk_label")
        "distance" -> Ui.text("skysmapexposer.screen.distance_label")
        else -> Ui.text("skysmapexposer.screen.coords")
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (!pages.scroll(scrollY)) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
        rebuildWidgets()
        return true
    }

    override fun onClose() {
        Ui.open(parent)
    }

    private companion object {
        const val WIDTH = 380
        const val ROW = 20
        const val GAP = 4
        const val ARROW = 20
        const val GROUP = 92
        const val FLIP = 44
        const val INDENT = 12
    }

    /** [layout] with every item known for the map placed somewhere: one not in it goes at the end of the menu, as on the menu itself. */
    private fun withAll(layout: Layout): Layout {
        val placed = (layout.menu + layout.more).flatMap { if (it is Entry.Group) it.items else listOf(it.id) }.toSet()
        val missing = MenuLayout.knownIds(map).filter { it !in placed }
        return if (missing.isEmpty()) layout else layout.copy(menu = layout.menu + missing.map { Entry.Item(it) })
    }
}

private typealias Layout = MenuLayout.Layout
