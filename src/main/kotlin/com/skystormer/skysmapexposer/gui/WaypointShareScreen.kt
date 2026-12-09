package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.ShareableWaypoint
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.ChatShare
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.widgetVisible
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Picks waypoints to share: every one of a dimension, from all its sets (the one you are in to
 * start with; the line under the title goes to the next), a page at a time, narrowed by a search
 * box; click a row to tick it. "Share with…" then picks the player
 * ([ShareScreen]) and sends them in chat ([ChatShare.shareWaypoints]).
 *
 * The waypoints are whichever map's are installed ([com.skystormer.skysmapexposer.MapAdapter.myWaypoints]).
 */
class WaypointShareScreen(
    private val parent: Screen?,
    private var dimensionId: String,
    private var entries: List<ShareableWaypoint>,
) : Screen(Component.translatable("skysmapexposer.screen.share_waypoints")) {

    private val picked: MutableSet<ShareableWaypoint> = Collections.newSetFromMap(IdentityHashMap())
    private var search: EditBox? = null
    private val rows = ArrayList<Button>()
    private val pages = Pages()
    private var shown: List<ShareableWaypoint> = entries
    private var pageLabel: StringWidget? = null
    private var previous: Button? = null
    private var nextPage: Button? = null
    private var shareButton: Button? = null

    override fun init() {
        val width = minOf(WIDTH, this.width - 32)
        val left = (this.width - width) / 2
        var y = maxOf(8, this.height / 2 - (ROWS * (ROW + GAP) + 122) / 2)
        val sets = entries.map { it.set }.distinct().size
        val name = Ui.dimensionName(dimensionId) ?: dimensionId

        addRenderableWidget(StringWidget(left, y, width, font.lineHeight, title, font))
        y += font.lineHeight + GAP
        // The dimension's waypoints, any of the three, wherever you are: click for the next.
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.in", entries.size, name, if (sets > 1) Ui.text("skysmapexposer.screen.from_sets", sets) else "")) { nextDimension() }
            .bounds(left, y, width, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.shows_waypoints_next_overworld"))).build())
        y += ROW + GAP * 2

        val box = EditBox(font, left, y, width, ROW, Component.translatable("skysmapexposer.screen.search"))
        box.setHint(Component.translatable("skysmapexposer.screen.search_waypoints"))
        box.setValue(search?.value ?: "")
        box.setResponder { pages.page = 0; fill() }
        search = box
        addRenderableWidget(box)
        y += ROW + GAP

        val third = (width - GAP * 2) / 3
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.tick_all")) { picked.addAll(shown); fill() }
            .bounds(left, y, third, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.ticks_every_waypoint_search"))).build())
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.untick_all")) { picked.clear(); fill() }
            .bounds(left + third + GAP, y, third, ROW).build())
        previous = addRenderableWidget(Button.builder(Component.literal("<")) { pages.page--; fill() }
            .bounds(left + (third + GAP) * 2, y, (third - GAP) / 2, ROW).build())
        nextPage = addRenderableWidget(Button.builder(Component.literal(">")) { pages.page++; fill() }
            .bounds(left + (third + GAP) * 2 + (third - GAP) / 2 + GAP, y, third - (third - GAP) / 2 - GAP, ROW).build())
        y += ROW + GAP * 2

        rows.clear()
        repeat(ROWS) { i ->
            val row = Button.builder(Component.empty()) { toggle(i) }.bounds(left, y, width, ROW).build()
            rows.add(row)
            addRenderableWidget(row)
            y += ROW + GAP
        }
        pageLabel = addRenderableWidget(StringWidget(left, y, width, font.lineHeight, Component.empty(), font))
        y += font.lineHeight + GAP * 2

        val half = (width - GAP) / 2
        shareButton = addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.share_with")) { next() }.bounds(left, y, half, ROW).build())
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL) { onClose() }.bounds(left + half + GAP, y, width - half - GAP, ROW).build())
        setInitialFocus(box)
        fill()
    }

    /** The waypoints of the next of the Overworld, the Nether and the End; none where the map has none for it yet. */
    private fun nextDimension() {
        val next = DIMENSIONS[(DIMENSIONS.indexOf(dimensionId) + 1) % DIMENSIONS.size]
        dimensionId = next
        entries = MapMods.adapter?.myWaypoints(next)?.second.orEmpty()
        picked.clear()
        pages.page = 0
        rebuildWidgets()
    }

    private fun toggle(row: Int) {
        val entry = shown.getOrNull(pages.page * ROWS + row) ?: return
        if (!picked.add(entry)) picked.remove(entry)
        fill()
    }

    private fun fill() {
        val wanted = search?.value?.trim()?.lowercase().orEmpty()
        shown = entries.filter { wanted.isEmpty() || wanted in it.name.lowercase() || wanted in it.set.lowercase() }
        val onPage = pages.of(shown, ROWS)
        rows.forEachIndexed { i, row ->
            val entry = onPage.getOrNull(i)
            row.widgetVisible = entry != null
            row.active = entry != null
            row.message = Component.literal(if (entry == null) "" else (if (entry in picked) "§a☑ " else "§7☐ ") + "§r" + entry.label)
            row.setTooltip(entry?.let { SafeTooltip.of(Ui.text("skysmapexposer.screen.set", it.set)) })
        }
        if (shown.isEmpty()) {
            rows.first().apply {
                widgetVisible = true
                active = false
                message = Component.literal(if (entries.isEmpty()) Ui.text("skysmapexposer.screen.you_have_no_waypoints") else Ui.text("skysmapexposer.screen.none_by_that_name"))
            }
        }
        pageLabel?.message = Component.translatable("skysmapexposer.screen.page_ticked", pages.page + 1, pages.count, picked.size)
        previous?.active = pages.hasPrevious
        nextPage?.active = pages.hasNext
        shareButton?.active = picked.isNotEmpty()
        shareButton?.message = Component.literal(if (picked.isEmpty()) Ui.text("skysmapexposer.screen.share_with") else Ui.text("skysmapexposer.screen.share_what_with", picked.size))
    }

    private fun next() {
        // In the order they are listed, not the order they were ticked.
        val chosen = entries.filter { it in picked }.map { it.waypoint }
        Ui.open(ShareScreen(this, Ui.plural("skysmapexposer.screen.share_waypoints_with", chosen.size), parent,
            everyone = { ChatShare.shareWaypointsWithEveryone(dimensionId, chosen) }) { name ->
            ChatShare.shareWaypoints(name, dimensionId, chosen)
        })
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (!pages.scroll(scrollY)) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
        fill()
        return true
    }

    override fun onClose() {
        Ui.open(parent)
    }

    private companion object {
        const val WIDTH = 240
        const val ROWS = 8
        const val ROW = 20
        const val GAP = 4
        val DIMENSIONS = listOf(Config.OVERWORLD, Config.NETHER, Config.END)
    }
}
