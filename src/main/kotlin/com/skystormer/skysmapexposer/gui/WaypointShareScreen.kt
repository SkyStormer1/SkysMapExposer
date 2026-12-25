package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.waypoints.ShareableWaypoint
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Picks waypoints to share: every one of a dimension, from all its sets (the one you are in to
 * start with; the line under the title goes to the next), a page at a time (as many rows as fit
 * the screen), narrowed by a search box; click a row to tick it. "Share with…" then picks the player
 * ([ShareScreen]) and sends them in chat ([ChatShare.shareWaypoints]).
 *
 * The waypoints are whichever map's are installed ([com.skystormer.skysmapexposer.MapAdapter.myWaypoints]).
 */
class WaypointShareScreen(
    parent: Screen?,
    private var dimensionId: String,
    private var entries: List<ShareableWaypoint>,
) : PickerScreen(parent, Component.translatable("skysmapexposer.screen.share_waypoints"), widest = 240, most = 8) {

    private val picked: MutableSet<ShareableWaypoint> = Collections.newSetFromMap(IdentityHashMap())
    /** The waypoints the search lets in, and those of them on the page shown, a row each. */
    private var shown: List<ShareableWaypoint> = entries
    private var onPage: List<ShareableWaypoint> = emptyList()
    private var shareButton: Button? = null

    override fun init() {
        // Everything but the rows, as laid out below: the title, the dimension line, the search box,
        // the tick and page buttons, the page line and Share/Cancel.
        val fixed = (font.lineHeight + GAP) + (ROW + GAP * 2) + (ROW + GAP) + (ROW + GAP * 2) + (font.lineHeight + GAP * 2) + ROW
        val sets = entries.map { it.set }.distinct().size
        val name = Ui.nameOf(dimensionId)

        var y = start(fixed) + font.lineHeight + GAP
        // The dimension's waypoints, any of the three, wherever you are: click for the next.
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.in", entries.size, name, if (sets > 1) Ui.text("skysmapexposer.screen.from_sets", sets) else "")) { nextDimension() }
            .bounds(left, y, listWidth, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.shows_waypoints_next_overworld"))).build())
        y += ROW + GAP * 2

        val box = search(y, listWidth, "skysmapexposer.screen.search_waypoints")
        y += ROW + GAP

        val third = (listWidth - GAP * 2) / 3
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.tick_all")) { picked.addAll(shown); showPage() }
            .bounds(left, y, third, ROW).tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.ticks_every_waypoint_search"))).build())
        addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.untick_all")) { picked.clear(); showPage() }
            .bounds(left + third + GAP, y, third, ROW).build())
        list.previous = arrow(-1, left + (third + GAP) * 2, y, (third - GAP) / 2, ROW)
        list.next = arrow(1, left + (third + GAP) * 2 + (third - GAP) / 2 + GAP, y, third - (third - GAP) / 2 - GAP, ROW)
        y += ROW + GAP * 2

        y = rows(y, ::toggle)
        val half = (listWidth - GAP) / 2
        shareButton = addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.share_with")) { next() }.bounds(left, y, half, ROW).build())
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL) { onClose() }.bounds(left + half + GAP, y, listWidth - half - GAP, ROW).build())
        setInitialFocus(box)
        showPage()
    }

    /** The waypoints of the next of the Overworld, the Nether and the End; none where the map has none for it yet. */
    private fun nextDimension() {
        val next = Config.nextDimension(dimensionId)
        dimensionId = next
        entries = MapMods.adapter?.myWaypoints(next)?.second.orEmpty()
        picked.clear()
        pages.page = 0
        rebuildWidgets()
    }

    private fun toggle(row: Int) {
        val entry = onPage.getOrNull(row) ?: return
        if (!picked.add(entry)) picked.remove(entry)
        showPage()
    }

    override fun showPage() {
        val typed = wanted
        shown = entries.filter { typed.isEmpty() || typed in it.name.lowercase() || typed in it.set.lowercase() }
        val empty = if (entries.isEmpty()) Ui.text("skysmapexposer.screen.you_have_no_waypoints") else Ui.text("skysmapexposer.screen.none_by_that_name")
        onPage = list.show(shown, empty, { entry -> (if (entry in picked) "§a☑ " else "§7☐ ") + "§r" + entry.label }) { SafeTooltip.of(Ui.text("skysmapexposer.screen.set", it.set)) }
        pageLine(Component.translatable("skysmapexposer.screen.page_ticked", pages.page + 1, pages.count, picked.size))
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
}
