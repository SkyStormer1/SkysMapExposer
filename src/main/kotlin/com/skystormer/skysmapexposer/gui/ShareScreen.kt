package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component

/**
 * Picks who to share with: everyone else on the server, a page at a time (the arrows or the
 * scroll wheel; as many rows as fit the screen), narrowed by a search box; or, given [everyone],
 * everyone at once in chat. Picking
 * hands the name to [share] (or calls [everyone]), goes to [after] (the map) and says what it said;
 * Cancel goes back to [parent].
 */
class ShareScreen(
    parent: Screen?,
    title: String,
    private val after: Screen? = parent,
    private val everyone: (() -> String)? = null,
    private val share: (String) -> String,
) : PickerScreen(parent, Component.literal(title), widest = 200, most = 6) {

    /** The names on the page shown, a row each. */
    private var onPage: List<String> = emptyList()

    override fun init() {
        // Everything but the rows, as laid out below: the title, the search line, "Everyone in
        // chat", the page line and Cancel.
        val fixed = (font.lineHeight + GAP * 2) + (ROW + GAP * 2) + (if (everyone != null) ROW + GAP else 0) + (font.lineHeight + GAP * 2) + ROW
        var y = start(fixed) + font.lineHeight + GAP * 2
        val arrows = ROW + GAP
        val box = search(y, listWidth - arrows * 2, "skysmapexposer.screen.search_players")
        list.previous = arrow(-1, left + listWidth - arrows * 2 + GAP, y, ROW, ROW)
        list.next = arrow(1, left + listWidth - arrows + GAP, y, ROW, ROW)
        y += ROW + GAP * 2
        everyone?.let { toAll ->
            addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.everyone_in_chat")) { done(toAll()) }.bounds(left, y, listWidth, ROW)
                .tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.posts_them_in_chat"))).build())
            y += ROW + GAP
        }
        y = rows(y) { i -> onPage.getOrNull(i)?.let { done(share(it)) } }
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL) { onClose() }.bounds(left, y, listWidth, ROW).build())
        setInitialFocus(box)
        showPage()
    }

    /** This page of the players whose names have the search in them; the spare rows hide. */
    override fun showPage() {
        val typed = wanted
        val names = ChatShare.others().filter { typed in it.lowercase() }
        val empty = if (typed.isEmpty()) Ui.text("skysmapexposer.screen.nobody_else_on_server") else Ui.text("skysmapexposer.screen.nobody_by_that_name")
        onPage = list.show(names, empty, { it })
        pageLine(Component.literal(Ui.plural("skysmapexposer.screen.page_players", names.size, pages.page + 1, pages.count)))
    }

    private fun done(said: String) {
        Ui.open(after)
        Ui.tell(said)
    }

    companion object {
        /** Picks who gets [waypoint] of [dimension]: a player, or everyone in chat; back to [parent] after. */
        fun forWaypoint(parent: Screen?, dimension: String, waypoint: ShareFormat.SharedWaypoint): ShareScreen =
            ShareScreen(parent, Ui.text("skysmapexposer.screen.share_what_with", waypoint.name), everyone = { ChatShare.shareWaypointsWithEveryone(dimension, listOf(waypoint)) }) { name ->
                ChatShare.shareWaypoints(name, dimension, listOf(waypoint))
            }

        /** A BlueMap marker or player as a waypoint to share, named and coloured as saving it makes one. */
        fun forPin(parent: Screen?, dimension: String, pin: Markers.Pin): ShareScreen = forWaypoint(parent, dimension, WaypointRules.waypointOf(pin))
    }
}
