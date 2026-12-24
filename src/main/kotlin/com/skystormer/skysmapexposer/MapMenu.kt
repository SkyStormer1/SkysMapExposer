package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.serverdata.FarPlayers
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.download.DownloadOffer
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.gui.PlayerListScreen
import com.skystormer.skysmapexposer.gui.ShareScreen
import com.skystormer.skysmapexposer.gui.WaypointShareScreen
import com.skystormer.skysmapexposer.overlay.CaveNotice
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.pins.MapShapes
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.sharing.TerrainSave
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome

/**
 * What this mod adds to the full-screen map, made once for every map: the entries on its right-click
 * menu ([forMap]) and on a marker's or player's ([forPin]), and the lines at its top ([lines]). Each
 * map only draws them its own way. Xaero's greys out an entry that can't do anything just now and
 * says why when it is hovered; JourneyMap's menu can do neither, so there such an entry is left out.
 */
object MapMenu {

    /**
     * One entry. [id] is what [MenuLayout] knows it by, [label] what it says; [tip] what it does, or
     * [why] it can't just now (null when it can). [title] heads its tooltip; [bare] is what a menu
     * with no tooltips says instead, where [label] alone would not say enough. [action] gets the
     * screen it was picked on.
     */
    class Entry(
        val id: String,
        val label: String,
        val tip: String? = null,
        val why: String? = null,
        val title: String = label.removeSuffix("…"),
        val bare: String = label,
        val action: (Screen?) -> Unit,
    ) {
        /** For a menu with tooltips: what it is, then, in grey, why it can't just now or what it does. Empty when neither needs saying. */
        val tooltip: List<String> get() = (why ?: tip)?.let { listOf(title, "§7$it") }.orEmpty()
    }

    /**
     * A right-click on the map: block ([x], [y], [z]) of [dimension] ([y] null where the map has no
     * height), the chunks [picked] by dragging with the right button held (null after a plain click),
     * and the [biome] the map shows there.
     */
    class Click(val x: Int, val y: Int?, val z: Int, val dimension: String?, val picked: ShareFormat.Area?, val biome: ResourceKey<Biome>?)

    /** The map's own menu, for [click]. */
    fun forMap(click: Click): List<Entry> {
        val map = MapMods.adapter ?: return emptyList()
        val x = click.x
        val z = click.z
        val where = click.dimension
        val entries = ArrayList<Entry>()
        entries += Entry("copy", Ui.text("skysmapexposer.menu.copy_coordinates")) { Ui.copy(x, click.y, z, where) }
        entries += saveEntry(map, click.picked, click.dimension)
        entries += Entry(
            "sharewp", Ui.text("skysmapexposer.menu.share_waypoints"), Ui.text("skysmapexposer.menu.share_waypoints_tip"),
            map.waypointsUnavailable() ?: if (ChatShare.sending) Ui.text("skysmapexposer.menu.busy_sharing") else null,
            title = Ui.text("skysmapexposer.menu.share_waypoints_with_player"),
        ) { parent ->
            // The picker starts on the dimension you are in and goes on to the others, so it opens even with none here.
            val (dimension, mine) = map.myWaypoints() ?: return@Entry Ui.tell(Ui.text("skysmapexposer.cmd.no_waypoints_share_your"))
            Ui.open(WaypointShareScreen(parent, dimension, mine))
        }
        if (where != null) {
            val to = PlayerPings.recipients()
            entries += Entry(
                "ping", Ui.text("skysmapexposer.menu.ping_here"), Ui.text("skysmapexposer.menu.ping_tip", to.joinToString()),
                if (to.isEmpty()) Ui.text("skysmapexposer.menu.nobody_to_ping") else null, title = Ui.text("skysmapexposer.menu.ping_this_spot"),
            ) { PlayerPings.sendFromMap(where, x, z, click.y).show() }
            // Xaero's menu is 150 wide at every GUI scale and cuts off anything longer, so the name is short and the tooltip says the rest.
            WaypointRules.counterpartName(where)?.let { other ->
                entries += Entry(
                    "counter", Ui.text("skysmapexposer.menu.temp_waypoint", other), WaypointRules.counterpartTip(x, z, where),
                    map.waypointsUnavailable(), title = Ui.text("skysmapexposer.menu.temporary_waypoint_in", other),
                ) { Ui.say(map.setCounterpart(x, z, where)) }
            }
        }
        click.biome?.let { biome ->
            val name = BiomePicks.nameOf(biome)
            entries += Entry("highlight", Ui.text(if (BiomePicks.isPicked(biome)) "skysmapexposer.menu.stop_highlighting" else "skysmapexposer.menu.highlight_named", name)) {
                BiomePicks.toggle(biome)
            }
        }
        if (BiomePicks.any) entries += Entry("clearhighlights", Ui.text("skysmapexposer.menu.clear_biome_highlights")) { BiomePicks.clear() }
        val busy = RegionJob.busy()
        // The server can send players without a BlueMap. Downloads read BlueMap, and the season is set per BlueMap server, so those are only worth offering on a server that has one.
        if (Session.current != null || FarPlayers.fromServer) entries += Entry("players", Ui.text("skysmapexposer.menu.players_item")) { parent -> Ui.open(PlayerListScreen(parent)) }
        if (Session.current != null) {
            val what = click.picked?.let { Ui.text("skysmapexposer.menu.chunks_picked", it.width, it.height) } ?: Ui.text("skysmapexposer.menu.this_region")
            entries += Entry("download", Ui.text("skysmapexposer.menu.download_bluemap_item"), Ui.text("skysmapexposer.menu.download_tip", what), busy) {
                DownloadOffer.offer(x, z, click.picked, where)
            }
            entries += clearEntry(ClearRules.Kind.OLD_SEASON, "season", Ui.text("skysmapexposer.menu.clear_old_season"), Ui.text("skysmapexposer.menu.takes_your_map_from"), busy, where)
        }
        entries += clearEntry(ClearRules.Kind.BORDER, "border", Ui.text("skysmapexposer.menu.clear_past_border"), Ui.text("skysmapexposer.menu.takes_your_map_beyond"), busy, where)
        return entries
    }

    /**
     * "Save terrain file": the chunks [picked], or all of the dimension's map after a plain click;
     * every block, to send however you like. While one is saving, "Stop saving" in its place.
     */
    private fun saveEntry(map: MapAdapter, picked: ShareFormat.Area?, dimension: String?): Entry {
        if (TerrainSave.busy) {
            return Entry("save", Ui.text("skysmapexposer.menu.stop_saving"), Ui.text("skysmapexposer.menu.nothing_kept"), title = Ui.text("skysmapexposer.menu.stop_saving_terrain_file")) {
                Ui.tell(TerrainSave.cancel())
            }
        }
        val what = picked?.let { Ui.text("skysmapexposer.menu.your_map", Ui.text("skysmapexposer.menu.these_chunks", it.width, it.height)) }
            ?: Ui.text("skysmapexposer.menu.all_this_dimensions_map")
        return Entry(
            "save", Ui.text("skysmapexposer.menu.save_terrain_file_item"), Ui.text("skysmapexposer.menu.save_terrain_tip", what),
            title = Ui.text("skysmapexposer.menu.save_terrain_file"),
            bare = Ui.text(if (picked != null) "skysmapexposer.menu.save_terrain_file_area" else "skysmapexposer.menu.save_terrain_file_whole"),
        ) { parent -> SharedTerrain.confirmSave(parent ?: return@Entry) { confirmed -> map.saveTerrain(picked, confirmed, dimension) } }
    }

    /**
     * "Clear …": closes the map and says in chat what would go off [dimension]'s map, the one clicked
     * on, with the button to go ahead. Nothing is taken off the map from here.
     */
    private fun clearEntry(kind: ClearRules.Kind, id: String, label: String, tip: String, busy: String?, dimension: String?) = Entry(id, label, tip, busy) {
        Ui.open(null)
        ClearRules.preview(kind, dimension = dimension) { Ui.tell(it) }
    }

    /** A marker's, ping's or player's menu, [pin] being in [dimension]'s coordinates. */
    fun forPin(pin: Markers.Pin, dimension: String?): List<Entry> {
        val map = MapMods.adapter ?: return emptyList()
        val entries = ArrayList<Entry>()
        if (pin is Markers.Player) {
            val locked = LockedPlayers.isLocked(pin.uuid)
            entries += Entry("lock", Ui.text(if (locked) "skysmapexposer.pin.unlock" else "skysmapexposer.pin.lock_on", pin.label)) { LockedPlayers.set(pin, !locked) }
            val trusted = PlayerPings.isTrusted(pin.uuid)
            entries += Entry("trust", Ui.text(if (trusted) "skysmapexposer.screen.untrust" else "skysmapexposer.screen.trust")) { PlayerPings.setTrusted(pin.uuid, !trusted) }
            if (trusted) {
                val pinged = PlayerPings.isPingedTo(pin.uuid)
                entries += Entry("pingto", Ui.text(if (pinged) "skysmapexposer.screen.unping" else "skysmapexposer.screen.ping")) { PlayerPings.setPingedTo(pin.uuid, !pinged) }
            }
        }
        if (dimension != null) {
            // Into the pin's own dimension's waypoints, wherever you are, as shared waypoints and Go to's are.
            val noWaypoints = map.waypointsUnavailable()
            entries += Entry("wp", Ui.text("skysmapexposer.pin.save_as_waypoint"), why = noWaypoints) { Ui.say(map.saveWaypoint(pin, dimension)) }
            entries += Entry("tmp", Ui.text("skysmapexposer.pin.set_temporary_waypoint"), why = noWaypoints) {
                Ui.say(map.setTemporary(dimension, pin.label, pin.blockX, pin.blockY, pin.blockZ))
            }
        }
        if (pin is Markers.Point) {
            // A fresh filter each: "only" means only, whatever was being searched for.
            MarkerFilter.dyeOf(pin)?.let { dye ->
                entries += Entry("onlycolour", Ui.text("skysmapexposer.pin.only_colour", dye.label)) { MarkerFilter.rules = MarkerFilter.Rules(dyes = setOf(dye)) }
            }
            val kind = MarkerFilter.kindOf(pin)
            entries += Entry("onlytype", Ui.text("skysmapexposer.pin.only_type", kind.label)) { MarkerFilter.rules = MarkerFilter.Rules(kinds = setOf(kind)) }
            if (MarkerFilter.active) entries += Entry("clearfilter", Ui.text("skysmapexposer.pin.show_all")) { MarkerFilter.clear() }
        }
        entries += Entry("copy", Ui.text("skysmapexposer.menu.copy_coordinates")) { Ui.copy(pin.x, pin.y, pin.z, dimension, pin.label) }
        if (dimension != null) {
            entries += Entry("share", Ui.text("skysmapexposer.menu.share")) { parent -> Ui.open(ShareScreen.forPin(parent, dimension, pin)) }
            if (MapShapes.canAddOn(map)) entries += Entry("shape", Ui.text("skysmapexposer.pin.add_shape_here")) { MapShapes.addOn(pin, dimension) }
        }
        return entries
    }

    /**
     * The lines at the top of the full-screen map: how a download, clear, terrain file or the map's
     * preparation is going, else why BlueMap's terrain is not drawn over caves; and the biomes highlighted,
     * as many as fit in half of [width] (the width the lines are drawn across, in the font's units: the
     * middle of the map), so a long list never runs off the
     * screen or over the map bar's corner.
     */
    fun lines(width: Int): List<String> {
        val font = Minecraft.getInstance().font
        return listOfNotNull(
            RegionJob.status() ?: TerrainSave.status() ?: MapPrep.status() ?: CaveNotice.line(),
            BiomePicks.highlightedLine { font.width(it) + 8 <= width / 2 },
        ).filter { it.isNotBlank() }
    }

    /** [lines] down from [top], centred on [middle], each on a dark strip: for a map with no style of its own for them. */
    fun draw(graphics: GuiGraphicsExtractor, lines: List<String>, middle: Int, top: Int) {
        val font = Minecraft.getInstance().font
        for ((i, line) in lines.withIndex()) {
            val y = top + i * LINE
            val half = font.width(line) / 2 + 4
            graphics.fill(middle - half, y, middle + half, y + LINE - 1, 0xA0000000.toInt())
            graphics.centeredText(font, line, middle, y + 2, 0xFFFFFFFF.toInt())
        }
    }

    private const val LINE = 13
}
