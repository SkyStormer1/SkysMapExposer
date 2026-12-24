package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PinDrawing
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.serverdata.FarPlayers
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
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
class PlayerListScreen(parent: Screen?) : ListScreen(parent, Component.translatable("skysmapexposer.screen.players"), rowButtons = 4, buttonWidth = BUTTON) {

    /** One player, and the dimension they were found in. */
    private class Row(val dimension: String, val player: Markers.Player)

    private var query = ""
    private var allDimensions = false

    /** What the row widgets last stood for ([refreshRows]), so they are only rebuilt when that changed. */
    private var shown = ""
    /** The rows on show, kept current by [refreshRows] so a row's buttons act on where its player is now. */
    private var onShow: List<Row> = emptyList()

    private lateinit var unlockAll: Button

    /** As wide as the rows need ([wanted]), at least [MIN_WIDTH] where it fits, never wider than the screen. */
    override val listWidth get() = minOf(maxOf(MIN_WIDTH, wanted), width - 16)
    /** The width that shows every name, position and distance in full, worked out on opening. */
    private var wanted = 0

    override fun init() {
        wanted = players().takeIf { it.isNotEmpty() }?.let { all -> widest(all.associateWith(::text)).inFull + GAP + buttonsWidth } ?: 0
        val session = Session.current
        val said = when {
            session == null -> Ui.text("skysmapexposer.screen.players")
            else -> Ui.text("skysmapexposer.screen.players_on", session.server.addresses.firstOrNull() ?: session.server.url)
        }
        val (_, y) = heading(Component.literal(said))

        val half = (listWidth - GAP) / 2
        searchBox(left, y, half, ROW, "skysmapexposer.screen.search", "skysmapexposer.screen.search_names", query, maxLength = 64) {
            query = it
            pages.page = 0
            showPage()
        }
        cycle(
            left + half + GAP, y, listWidth - half - GAP, "skysmapexposer.screen.dimension", listOf(false, true), allDimensions,
            { Component.literal(if (it) Ui.text("skysmapexposer.screen.all_dimensions") else Ui.text("skysmapexposer.screen.my_dimension")) },
        ) { all ->
            allDimensions = all
            pages.page = 0
            // Rows say their dimension too now, so the list is measured again.
            rebuildWidgets()
        }

        val footer = placeRows(y)
        val quarter = (listWidth - GAP * 3) / 4
        pageButtons(footer, quarter)
        unlockAll = addRenderableWidget(
            Button.builder(Component.translatable("skysmapexposer.screen.unlock_all")) {
                LockedPlayers.locks.clear()
                Ui.say(Ui.text("skysmapexposer.screen.unlocked_everyone"))
                showPage()
            }.bounds(left + (quarter + GAP) * 3, footer, listWidth - (quarter + GAP) * 3, ROW)
                .tooltip(SafeTooltip.of(Ui.text("skysmapexposer.screen.stop_following_every_player")))
                .build()
        )
        doneButton(footer)
        showPage()
    }

    /** The players this list shows: matching the search, in the chosen dimensions, nearest first. */
    private fun players(): List<Row> {
        val session = Session.current
        val here = MapExposerClient.here()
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

    override fun refreshRows(force: Boolean) {
        val players = players()
        val visible = pages.of(players, rows)
        onShow = visible
        // Go to moves the open world map, or opens one; either way only for the dimension it shows.
        val mapDimension = MapMods.adapter?.shownDimension() ?: MapExposerClient.here()
        val texts = players.associateWith(::text)
        // Who, in what order, on which page, and every state a button or tooltip shows.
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
                if (cells.coordinates != row.cells.coordinates) row.setTooltip(SafeTooltip.of(rowTip(entry, cells)))
                row.cells = cells
                row.columns = columns
            }
            return
        }
        shown = signature

        clearRows()
        unlockAll.active = LockedPlayers.count() > 0

        if (players.isEmpty()) return noRows(Component.literal(emptyText()))

        val columns = columns(texts)
        for ((index, entry) in visible.withIndex()) {
            val player = entry.player
            val locked = LockedPlayers.isLocked(player.uuid)
            val cells = texts.getValue(entry)
            rowText(
                index, { graphics, x, top, size -> PinDrawing.face(graphics, player.uuid, x, top, size) }, player.label, cells,
                columns, twoLines = wanted > listWidth, rowTip(entry, cells), if (locked) LOCKED else NAME,
            )

            rowButton(
                index, 0, Ui.text("skysmapexposer.screen.go"),
                Ui.text("skysmapexposer.screen.their_head_gets_rainbow", if (entry.dimension == mapDimension) Ui.text("skysmapexposer.screen.zoom_world_map_in", player.label)
                else Ui.text("skysmapexposer.screen.switch_world_map_zoom", Ui.nameOf(entry.dimension), player.label)),
            ) { onShow[index].let { goTo(it.dimension, it.player.blockX, it.player.blockZ, it.player.label, it.player.uuid) } }

            val trusted = PlayerPings.isTrusted(player.uuid)
            stateButton(
                index, 1, if (trusted) Ui.text("skysmapexposer.screen.untrust") else Ui.text("skysmapexposer.screen.trust"),
                if (trusted) Ui.text("skysmapexposer.screen.stop_taking_pings_from", player.label)
                else Ui.text("skysmapexposer.screen.take_pings_from_ping", player.label),
            ) { PlayerPings.setTrusted(player.uuid, !trusted) }

            val pinged = PlayerPings.isPingedTo(player.uuid)
            stateButton(
                index, 2, if (pinged) Ui.text("skysmapexposer.screen.unping") else Ui.text("skysmapexposer.screen.ping"),
                when {
                    !trusted -> Ui.text("skysmapexposer.screen.trust_first_send_them", player.label)
                    pinged && !PlayerPings.trustsMe(player.uuid) -> Ui.text("skysmapexposer.screen.pings_wait_until_they_trust", player.label)
                    pinged -> Ui.text("skysmapexposer.screen.stop_sending_your_pings", player.label)
                    else -> Ui.text("skysmapexposer.screen.send_your_pings_by", player.label)
                },
                active = trusted,
            ) { PlayerPings.setPingedTo(player.uuid, !pinged) }

            stateButton(
                index, 3, if (locked) Ui.text("skysmapexposer.screen.unlock") else Ui.text("skysmapexposer.screen.lock"),
                if (locked) Ui.text("skysmapexposer.screen.stop_following", player.label)
                else Ui.text("skysmapexposer.screen.follow_their_pin_keeps", player.label),
                // To the very end of the list.
                width = BUTTON + GAP,
            ) { LockedPlayers.set(onShow[index].player, !locked) }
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
    private fun columns(texts: Map<Row, ListRowWidget.Cells>): IntArray = widest(texts).columns(textWidth)

    private fun widest(texts: Map<Row, ListRowWidget.Cells>) = widest(texts.keys.map { it.player.label }, texts.values)

    /** A row's tooltip: who, where, in which dimension, and whether you are locked on to them. */
    private fun rowTip(entry: Row, cells: ListRowWidget.Cells) =
        Ui.text("skysmapexposer.screen.player_tip", entry.player.label, cells.coordinates, Ui.nameOf(entry.dimension)) +
            if (LockedPlayers.isLocked(entry.player.uuid)) Ui.text("skysmapexposer.screen.locked_on_their_head") else Ui.text("skysmapexposer.screen.not_locked_on")

    /** A [rowButton] that changes something the rows show, so they are made again after it. */
    private fun stateButton(index: Int, place: Int, label: String, tip: String, active: Boolean = true, width: Int = BUTTON, onPress: () -> Unit) =
        rowButton(index, place, label, tip, active, width) {
            onPress()
            showPage()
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
        val dimension = if (allDimensions) Ui.nameOf(entry.dimension) else ""
        return ListRowWidget.Cells(coordinates, distance, dimension)
    }

    /** Whole blocks from you to them, when you are in their dimension. */
    private fun distanceTo(entry: Row): Double? {
        val player = minecraft.player ?: return null
        if (MapExposerClient.here() != entry.dimension) return null
        return hypot(entry.player.x - player.x, entry.player.z - player.z)
    }

    private companion object {
        const val MIN_WIDTH = 420
        const val BUTTON = 44
        /** The name of a player you are locked on to; ARGB, as it is drawn straight onto the screen. */
        const val LOCKED = 0xFF55FF55.toInt()
    }
}
