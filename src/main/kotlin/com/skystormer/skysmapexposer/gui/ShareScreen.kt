package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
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
    private val parent: Screen?,
    title: String,
    private val after: Screen? = parent,
    private val everyone: (() -> String)? = null,
    private val share: (String) -> String,
) : Screen(Component.literal(title)) {

    private var search: EditBox? = null
    private val list = PageRows(Pages())
    private val pages get() = list.pages
    private var pageLabel: StringWidget? = null

    override fun init() {
        val width = minOf(WIDTH, this.width - 32)
        val left = (this.width - width) / 2
        // Everything but the rows, as laid out below: the title, the search line, "Everyone in
        // chat", the page line and Cancel.
        val fixed = (font.lineHeight + GAP * 2) + (ROW + GAP * 2) + (if (everyone != null) ROW + GAP else 0) + (font.lineHeight + GAP * 2) + ROW
        val count = Pages.rowsThatFit(height, fixed, ROW, GAP, ROWS)
        var y = Pages.top(height, fixed, count, ROW, GAP)

        addRenderableWidget(StringWidget(left, y, width, font.lineHeight, title, font))
        y += font.lineHeight + GAP * 2
        val arrows = ROW + GAP
        val box = EditBox(font, left, y, width - arrows * 2, ROW, Component.translatable("skysmapexposer.screen.search"))
        box.setHint(Component.translatable("skysmapexposer.screen.search_players"))
        box.setValue(search?.value ?: "")
        box.setResponder { pages.page = 0; fill() }
        search = box
        addRenderableWidget(box)
        list.previous = addRenderableWidget(Button.builder(Component.literal("<")) { turn(-1) }.bounds(left + width - arrows * 2 + GAP, y, ROW, ROW).build())
        list.next = addRenderableWidget(Button.builder(Component.literal(">")) { turn(1) }.bounds(left + width - arrows + GAP, y, ROW, ROW).build())
        y += ROW + GAP * 2
        everyone?.let { toAll ->
            addRenderableWidget(Button.builder(Component.translatable("skysmapexposer.screen.everyone_in_chat")) { done(toAll()) }.bounds(left, y, width, ROW)
                .tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.posts_them_in_chat"))).build())
            y += ROW + GAP
        }
        list.rows.clear()
        repeat(count) {
            list.rows.add(addRenderableWidget(Button.builder(Component.empty()) { button -> pick(button.message.string) }.bounds(left, y, width, ROW).build()))
            y += ROW + GAP
        }
        pageLabel = addRenderableWidget(StringWidget(left, y, width, font.lineHeight, Component.empty(), font))
        y += font.lineHeight + GAP * 2
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL) { onClose() }.bounds(left, y, width, ROW).build())
        setInitialFocus(box)
        fill()
    }

    private fun turn(by: Int) {
        pages.page += by
        fill()
    }

    /** This page of the players whose names have the search in them; the spare rows hide. */
    private fun fill() {
        val wanted = search?.value?.trim()?.lowercase().orEmpty()
        val names = ChatShare.others().filter { wanted in it.lowercase() }
        val empty = if (wanted.isEmpty()) Ui.text("skysmapexposer.screen.nobody_else_on_server") else Ui.text("skysmapexposer.screen.nobody_by_that_name")
        list.show(names, empty, { it })
        pageLabel?.message = Component.literal(Ui.plural("skysmapexposer.screen.page_players", names.size, pages.page + 1, pages.count))
    }

    private fun pick(name: String) = done(share(name))

    private fun done(said: String) {
        Ui.open(after)
        Ui.tell(said)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (!pages.scroll(scrollY)) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
        fill()
        return true
    }

    override fun onClose() {
        Ui.open(parent)
    }

    companion object {
        private const val WIDTH = 200
        /** Rows at most: fewer when the screen is short. */
        private const val ROWS = 6
        private const val ROW = 20
        private const val GAP = 4

        /** Picks who gets [waypoint] of [dimension]: a player, or everyone in chat; back to [parent] after. */
        fun forWaypoint(parent: Screen?, dimension: String, waypoint: ShareFormat.SharedWaypoint): ShareScreen =
            ShareScreen(parent, Ui.text("skysmapexposer.screen.share_what_with", waypoint.name), everyone = { ChatShare.shareWaypointsWithEveryone(dimension, listOf(waypoint)) }) { name ->
                ChatShare.shareWaypoints(name, dimension, listOf(waypoint))
            }

        /** A BlueMap marker or player as a waypoint to share, named and coloured as saving it makes one. */
        fun forPin(parent: Screen?, dimension: String, pin: Markers.Pin): ShareScreen = forWaypoint(parent, dimension, WaypointRules.waypointOf(pin))
    }
}
