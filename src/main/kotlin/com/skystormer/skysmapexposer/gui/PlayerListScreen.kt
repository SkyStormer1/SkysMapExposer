package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.XaeroCamera
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PinDrawing
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.serverdata.FarPlayers
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.CycleButton
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import kotlin.math.hypot

/**
 * Everyone BlueMap can see on this server, and friends from Sky's Map Sync where BlueMap shows no
 * one, like Xaero's waypoint list: search by name, your
 * dimension or all of them, jump the world map to someone, trust them for pings, and lock on to them.
 *
 * Opened from the List button on the world map's bar, the map's right-click menu, the settings
 * screen, or `/mapexposer players`. The list refreshes itself while it is open, because people
 * move; the mouse wheel turns the pages.
 */
class PlayerListScreen(private val parent: Screen?) : Screen(Component.translatable("skysmapexposer.screen.players")) {

    /** One player, and the dimension they were found in. */
    private class Row(val dimension: String, val player: Markers.Player)

    private val pages = Pages()
    private var query = ""
    private var allDimensions = false

    /** The widgets of the list itself, replaced on every change without touching the search box. */
    private val rowWidgets = ArrayList<AbstractWidget>()
    private var rowsTop = 0
    private var rows = 0

    /** What the row widgets last stood for ([refreshRows]), so they are only rebuilt when that changed. */
    private var shown = ""
    /** The rows on show, kept current by [refreshRows] so a row's buttons act on where its player is now. */
    private var onShow: List<Row> = emptyList()
    /** The text part of each row on show, in order, to write new text into without rebuilding them. */
    private val rowTexts = ArrayList<ListRowWidget>()
    private var ticks = 0

    private lateinit var pageLabel: StringWidget
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var unlockAll: Button

    private val left get() = width / 2 - listWidth / 2
    /** As wide as the rows need ([wanted]), at least [MIN_WIDTH] where it fits, never wider than the screen. */
    private val listWidth get() = minOf(maxOf(MIN_WIDTH, wanted), width - 16)
    /** The width that shows every name, position and distance in full, worked out on opening. */
    private var wanted = 0
    /** A row's text, beside its four buttons. */
    private val textWidth get() = listWidth - (BUTTON + GAP) * 4

    override fun init() {
        wanted = players().takeIf { it.isNotEmpty() }?.let { all ->
            val cells = all.map { text(it) }
            ListRowWidget.widthFor(all.maxOf { font.width(it.player.label) }, cells.maxOf { font.width(it.coordinates) }, cells.maxOf { font.width(it.end) }) +
                GAP + (BUTTON + GAP) * 4
        } ?: 0
        var y = TOP
        val session = Session.current
        val heading = when {
            session == null -> Ui.text("skysmapexposer.screen.players")
            else -> Ui.text("skysmapexposer.screen.players_on", session.server.addresses.firstOrNull() ?: session.server.url)
        }
        addRenderableWidget(StringWidget(left, y, listWidth, font.lineHeight, Component.literal(heading), font))
        y += font.lineHeight + GAP * 2

        val half = (listWidth - GAP) / 2
        val search = EditBox(font, left, y, half, ROW, Component.translatable("skysmapexposer.screen.search"))
        search.setHint(Component.translatable("skysmapexposer.screen.search_names"))
        search.setMaxLength(64)
        search.value = query
        search.setResponder { query = it; pages.page = 0; refreshRows(force = true) }
        addRenderableWidget(search)
        addRenderableWidget(
            CycleButton.builder<Boolean>({ Component.literal(if (it) Ui.text("skysmapexposer.screen.all_dimensions") else Ui.text("skysmapexposer.screen.my_dimension")) }, allDimensions)
                .withValues(listOf(false, true))
                .displayOnlyValue()
                .create(left + half + GAP, y, listWidth - half - GAP, ROW, Component.translatable("skysmapexposer.screen.dimension")) { _, all ->
                    allDimensions = all
                    pages.page = 0
                    // Rows say their dimension too now, so the list is measured again.
                    rebuildWidgets()
                }
        )
        y += ROW + GAP * 2

        rowsTop = y
        val footer = (ROW + GAP) * 2 + GAP * 2
        // Fixed: the heading and search above the rows (not the top margin, which Pages adds) and the footer.
        rows = Pages.rowsThatFit(height, rowsTop - TOP + footer, ROW, GAP)
        y = rowsTop + rows * (ROW + GAP) + GAP

        val quarter = (listWidth - GAP * 3) / 4
        previous = addRenderableWidget(Button.builder(Component.literal("<")) { pages.page--; refreshRows(force = true) }
            .bounds(left, y, quarter, ROW).build())
        pageLabel = addRenderableWidget(StringWidget(left + quarter + GAP, y + 6, quarter, font.lineHeight, Component.empty(), font))
        next = addRenderableWidget(Button.builder(Component.literal(">")) { pages.page++; refreshRows(force = true) }
            .bounds(left + (quarter + GAP) * 2, y, quarter, ROW).build())
        unlockAll = addRenderableWidget(
            Button.builder(Component.translatable("skysmapexposer.screen.unlock_all")) {
                LockedPlayers.locks.clear()
                Ui.say(Ui.text("skysmapexposer.screen.unlocked_everyone"))
                refreshRows(force = true)
            }.bounds(left + (quarter + GAP) * 3, y, listWidth - (quarter + GAP) * 3, ROW)
                .tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.stop_following_every_player")))
                .build()
        )
        y += ROW + GAP

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE) { onClose() }.bounds(left, y, listWidth, ROW).build())

        refreshRows(force = true)
    }

    /**
     * Asks BlueMap again while the list is open, so people move and join without reopening it.
     * Once a second, as often as BlueMap is asked ([com.skystormer.skysmapexposer.pins.PlayerMotion.BLUEMAP_EVERY_MS]).
     */
    override fun tick() {
        super.tick()
        if (++ticks % 20 == 0) refreshRows(force = false)
    }

    /** The players this list shows: matching the search, in the chosen dimensions, nearest first. */
    private fun players(): List<Row> {
        val session = Session.current
        val here = myDimension()
        val me = minecraft.player?.uuid
        val words = query.trim().lowercase()
        val dimensions = if (allDimensions) (session?.server?.maps?.keys.orEmpty() + setOfNotNull(here)) else setOfNotNull(here)
        val found = ArrayList<Row>()
        for (dimension in dimensions) {
            val players = FarPlayers.players(session, dimension)
            for (player in players) {
                if (player.uuid == me) continue
                if (words.isNotEmpty() && !player.label.lowercase().contains(words)) continue
                found.add(Row(dimension, player))
            }
        }
        return found.sortedWith(
            compareBy(
                { !LockedPlayers.isLocked(it.player.uuid) },
                { it.dimension != here },
                { distanceTo(it) ?: Double.MAX_VALUE },
                { it.player.label.lowercase() },
            )
        )
    }

    private fun refreshRows(force: Boolean) {
        val players = players()
        val visible = pages.of(players, rows)
        onShow = visible
        // Go to moves the open world map, or opens one; either way only for the dimension it shows.
        val mapDimension = MapMods.adapter?.shownDimension() ?: myDimension()
        val texts = players.associateWith(::text)
        // Rebuilding the widgets restarts a hovered tooltip and drops keyboard focus, and while you
        // move the distances change every second. So they are only rebuilt when what they stand for
        // changes: who, in what order, on which page, and every state a button or tooltip shows.
        // A change of text alone is written into the rows as they are.
        val signature = visible.joinToString("|") {
            val uuid = it.player.uuid
            "$uuid/${it.dimension}/${LockedPlayers.isLocked(uuid)}${PlayerPings.isTrusted(uuid)}" +
                "${PlayerPings.isPingedTo(uuid)}${PlayerPings.trustsMe(uuid)}"
        } + "/${pages.count}/${pages.page}/$mapDimension/${LockedPlayers.count()}/${if (players.isEmpty()) emptyText() else ""}"
        if (!force && signature == shown) {
            if (players.isEmpty()) return
            val columns = columns(texts)
            for ((index, row) in rowTexts.withIndex()) {
                val entry = visible[index]
                val cells = texts.getValue(entry)
                if (cells.coordinates != row.cells.coordinates) row.setTooltip(rowTip(entry, cells))
                row.cells = cells
                row.columns = columns
            }
            return
        }
        shown = signature

        rowWidgets.forEach(::removeWidget)
        rowWidgets.clear()
        rowTexts.clear()
        pageLabel.message = Component.literal("${pages.page + 1} / ${pages.count}")
        previous.active = pages.hasPrevious
        next.active = pages.hasNext
        unlockAll.active = LockedPlayers.count() > 0

        if (players.isEmpty()) {
            row(StringWidget(left, rowsTop + 6, listWidth, font.lineHeight, Component.literal(emptyText()), font))
            return
        }

        val columns = columns(texts)
        var y = rowsTop
        for ((index, entry) in visible.withIndex()) {
            val player = entry.player
            val locked = LockedPlayers.isLocked(player.uuid)
            val rowText = texts.getValue(entry)
            val text = ListRowWidget(
                left, y, textWidth - GAP, ROW,
                { graphics, x, top, size -> PinDrawing.face(graphics, player.uuid, x, top, size) }, player.label, rowText,
                if (locked) LOCKED else NAME,
                columns,
                twoLines = wanted > listWidth,
            )
            text.setTooltip(rowTip(entry, rowText))
            row(text)
            rowTexts.add(text)

            var x = left + textWidth
            rowButton(
                Ui.text("skysmapexposer.screen.go"), x, y, BUTTON,
                Ui.text("skysmapexposer.screen.their_head_gets_rainbow", if (entry.dimension == mapDimension) Ui.text("skysmapexposer.screen.zoom_world_map_in", player.label)
                else Ui.text("skysmapexposer.screen.switch_world_map_zoom", Ui.dimensionName(entry.dimension) ?: entry.dimension, player.label)),
                refresh = false,
            ) { goTo(onShow[index]) }
            x += BUTTON + GAP

            val trusted = PlayerPings.isTrusted(player.uuid)
            rowButton(
                if (trusted) Ui.text("skysmapexposer.screen.untrust") else Ui.text("skysmapexposer.screen.trust"), x, y, BUTTON,
                if (trusted) Ui.text("skysmapexposer.screen.stop_taking_pings_from", player.label)
                else Ui.text("skysmapexposer.screen.take_pings_from_ping", player.label),
            ) { PlayerPings.setTrusted(player.uuid, !trusted) }
            x += BUTTON + GAP

            val pinged = PlayerPings.isPingedTo(player.uuid)
            rowButton(
                if (pinged) Ui.text("skysmapexposer.screen.unping") else Ui.text("skysmapexposer.screen.ping"), x, y, BUTTON,
                when {
                    !trusted -> Ui.text("skysmapexposer.screen.trust_first_send_them", player.label)
                    pinged && !PlayerPings.trustsMe(player.uuid) -> Ui.text("skysmapexposer.screen.pings_wait_until_they_trust", player.label)
                    pinged -> Ui.text("skysmapexposer.screen.stop_sending_your_pings", player.label)
                    else -> Ui.text("skysmapexposer.screen.send_your_pings_by", player.label)
                },
                active = trusted,
            ) { PlayerPings.setPingedTo(player.uuid, !pinged) }
            x += BUTTON + GAP

            rowButton(
                if (locked) Ui.text("skysmapexposer.screen.unlock") else Ui.text("skysmapexposer.screen.lock"), x, y, listWidth - (x - left),
                if (locked) Ui.text("skysmapexposer.screen.stop_following", player.label)
                else Ui.text("skysmapexposer.screen.follow_their_pin_keeps", player.label),
                active = true,
            ) { LockedPlayers.set(onShow[index].player, !locked) }
            y += ROW + GAP
        }
    }

    /** What the list says when it has nobody to show, and why. */
    private fun emptyText(): String = when {
        Session.current == null && !FarPlayers.fromServer -> Ui.text("skysmapexposer.common.no_bluemap")
        !Config.showPlayers -> Ui.text("skysmapexposer.screen.players_are_switched_off")
        query.isNotBlank() -> Ui.text("skysmapexposer.screen.nobody_here_matches", query)
        allDimensions -> Ui.text("skysmapexposer.screen.bluemap_not_reporting_anybody")
        else -> Ui.text("skysmapexposer.screen.nobody_else_in_your")
    }

    /**
     * The column widths, as wide as the widest thing going in them, measured over every player the
     * list holds rather than just this page, so paging does not shuffle them sideways.
     */
    private fun columns(texts: Map<Row, ListRowWidget.Cells>): IntArray = ListRowWidget.columns(
        texts.keys.maxOf { font.width(it.player.label) },
        texts.values.maxOf { font.width(it.coordinates) },
        texts.values.maxOf { font.width(it.end) },
        textWidth - GAP,
    )

    /** A row's tooltip: who, where, in which dimension, and whether you are locked on to them. */
    private fun rowTip(entry: Row, cells: ListRowWidget.Cells) = SafeTooltip.of(
        Ui.text("skysmapexposer.screen.player_tip", entry.player.label, cells.coordinates, Ui.dimensionName(entry.dimension) ?: entry.dimension) +
            if (LockedPlayers.isLocked(entry.player.uuid)) Ui.text("skysmapexposer.screen.locked_on_their_head") else Ui.text("skysmapexposer.screen.not_locked_on")
    )

    /**
     * One of a row's buttons, [width] wide at ([x], [y]); with [refresh], the rows are built again
     * after it, as it changed something they show.
     */
    private fun rowButton(
        label: String, x: Int, y: Int, width: Int, tooltip: String, active: Boolean = true, refresh: Boolean = true, onPress: () -> Unit,
    ) {
        val button = Button.builder(Component.literal(label)) {
            onPress()
            if (refresh) refreshRows(force = true)
        }
            .bounds(x, y, width, ROW)
            .tooltip(SafeTooltip.of(tooltip))
            .build()
        button.active = active
        row(button)
    }

    private fun row(widget: AbstractWidget) {
        rowWidgets.add(addRenderableWidget(widget))
    }

    /**
     * A row's coordinates, distance and dimension, as they are written. The locked state is not in
     * here: it is the green name and the Unlock button, because a word of varying length in front of
     * the coordinates would push them out of line, which is the whole thing the columns are for.
     */
    private fun text(entry: Row): ListRowWidget.Cells {
        val player = entry.player
        // The block they are in, as the map's hover text and a waypoint saved from them say.
        val coordinates = "${player.blockX}, ${player.blockY}, ${player.blockZ}"
        val distance = distanceTo(entry)?.let { it.toInt().toString() + Ui.text("skysmapexposer.screen.metres_away") }.orEmpty()
        val dimension = if (allDimensions) Ui.dimensionName(entry.dimension) ?: entry.dimension else ""
        return ListRowWidget.Cells(coordinates, distance, dimension)
    }

    /**
     * Shows this player on the world map, switching the map to their dimension when it is showing
     * another one. The map puts that back when you leave it, so a look at someone in the Nether
     * does not quietly leave your map (and on Xaero's, your minimap) stuck there.
     */
    private fun goTo(entry: Row) {
        if (MapPins.goTo(entry.dimension, entry.player.blockX, entry.player.blockZ, parent, entry.player.uuid)) {
            // Only step back to a map that was already open. When it was not, Go to has just
            // opened one, and closing this list would put whatever was behind it back on top.
            if (parent is XaeroCamera) onClose()
        } else {
            Ui.tell(Ui.text("skysmapexposer.screen.could_not_open_world", entry.player.label))
        }
    }

    private fun myDimension(): String? = minecraft.level?.let(MapExposerClient::dimensionOf)

    /** Whole blocks from you to them, when you are in their dimension. */
    private fun distanceTo(entry: Row): Double? {
        val player = minecraft.player ?: return null
        if (myDimension() != entry.dimension) return null
        return hypot(entry.player.x - player.x, entry.player.z - player.z)
    }

    /**
     * A dark panel behind everything, so the text reads over any background. In a world the game is
     * only darkened, not blurred: the blur is built the first time a screen asks for it, and Xaero's
     * map never does, so this list was often first and froze the game for a moment when opened.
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

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (pages.scroll(scrollY)) {
            refreshRows(force = true)
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
    }

    override fun onClose() {
        minecraft.gui.setScreen(parent)
    }

    companion object {
        private const val MIN_WIDTH = 420
        private const val BUTTON = 44
        // ARGB: these are drawn onto the screen by ListRowWidget, not put in a Component.
        private const val NAME = 0xFFFFFFFF.toInt()
        private const val LOCKED = 0xFF55FF55.toInt()
        private const val PANEL = 0xC0101010.toInt()
        private const val ROW = 20
        private const val GAP = 2
        /** Where the heading starts, from the top of the screen. */
        private const val TOP = 6
    }
}
