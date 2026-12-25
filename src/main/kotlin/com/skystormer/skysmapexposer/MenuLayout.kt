package com.skystormer.skysmapexposer

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Files

/**
 * The map's right-click menu as you lay it out (Edit menu…): which lines show at the top, the items
 * in your order, some in groups, and the ones you hid under More. One layout for each map mod, as
 * their own items differ; the arranging is the same for both ([arrange]), and each map only draws
 * the result its own way (Xaero's swaps the rows in place for a group, JourneyMap opens a sub-menu).
 *
 * Kept in `config/skysmapexposer-menu.json`. Items are known by an id that stays the same whatever
 * their label says just now; an item the layout does not know yet (a new one, another mod's) goes
 * at the end of the menu, and one that can't do anything just now is left out but keeps its place.
 */
object MenuLayout {

    const val XAERO = "xaero"
    const val JOURNEYMAP = "journeymap"

    sealed interface Entry {
        val id: String

        data class Item(override val id: String) : Entry

        data class Group(override val id: String, val name: String, val items: List<String>) : Entry
    }

    /** One map's layout: the top lines switched on or off by id, the menu, and More. */
    data class Layout(val header: Map<String, Boolean>, val menu: List<Entry>, val more: List<Entry>)

    /** A menu row, ready for a map to draw: one item, or a group of them. */
    sealed interface Node<T> {
        class Item<T>(val id: String, val value: T) : Node<T>

        class Group<T>(val name: String, val items: List<T>) : Node<T>
    }

    /** What a map's menu shows: the top lines, the menu's rows and More's (both empty of empty groups). */
    class Arranged<T>(val header: List<T>, val menu: List<Node<T>>, val more: List<Node<T>>)

    /**
     * [items] (id and whatever the map draws for it) in [map]'s layout. [header] are the lines at
     * the top, shown unless switched off. A group with nothing in it just now is left out.
     */
    fun <T> arrange(map: String, header: List<Pair<String, T>>, items: List<Pair<String, T>>): Arranged<T> {
        val layout = get(map)
        val byId = LinkedHashMap<String, T>()
        for ((id, value) in items) byId.putIfAbsent(id, value)
        val placed = HashSet<String>()
        fun nodes(list: List<Entry>): List<Node<T>> = list.mapNotNull { entry ->
            when (entry) {
                is Entry.Item -> byId[entry.id]?.let { placed += entry.id; Node.Item(entry.id, it) }
                is Entry.Group -> entry.items.mapNotNull { id -> byId[id]?.also { placed += id } }
                    .takeIf { it.isNotEmpty() }?.let { Node.Group(entry.name, it) }
            }
        }
        val menu = nodes(layout.menu)
        val more = nodes(layout.more)
        val leftover = byId.filterKeys { it !in placed }.map { (id, value) -> Node.Item(id, value) }
        // Remembered (and saved when new) so the editor can show every row the menu has had, other mods' too.
        var learned = false
        for ((id, value) in items) if (names[map]?.put(id, labelOf(value)) == null) learned = true
        if (learned) save()
        return Arranged(header.filter { (id, _) -> layout.header[id] != false }.map { it.second }, menu + leftover, more)
    }

    /**
     * The id for a row another mod (or a newer map) adds, from its [name]: a translation key where it
     * has one, else its label with any numbers taken out, so a label that shows a count or a distance
     * stays the same row.
     */
    fun otherId(map: String, name: String): String = "$map:" + name.replace(FORMAT_CODE, "").replace(DIGITS, "#").trim()

    private val FORMAT_CODE = Regex("§.")
    private val DIGITS = Regex("[0-9]+")

    /** What the editor calls an item, for one that has been on the menu or that this mod knows. */
    fun name(map: String, id: String): String =
        // The maps' own by their plain names (Xaero's put a key hint in front of some); this mod's as last labelled.
        (if (id.startsWith("x_") || id.startsWith("j_")) KNOWN[id]?.let(Ui::text) else null) ?: names[map]?.get(id) ?: KNOWN[id]?.let(Ui::text) ?: id

    /** The lines at the top that [map] has, by id, with what the editor calls them. */
    fun headerLines(map: String): List<Pair<String, String>> = if (map == XAERO) {
        listOf("title" to Ui.text("skysmapexposer.menu.title_choose_option"), "chunk" to Ui.text("skysmapexposer.menu.chunk_coordinates"), "coords" to Ui.text("skysmapexposer.menu.coordinates_click_copy"), "distance" to Ui.text("skysmapexposer.menu.distance_from_you"))
    } else {
        listOf("coords" to Ui.text("skysmapexposer.menu.coordinates_click_copy"))
    }

    /** Every id [map]'s layout mentions or the menu has shown, for the editor to list the ones not placed. */
    fun knownIds(map: String): Set<String> = names[map]?.keys.orEmpty() + defaultIds(map)

    fun get(map: String): Layout {
        load()
        return layouts[map] ?: defaults(map)
    }

    fun set(map: String, layout: Layout) {
        load()
        layouts[map] = layout
        save()
    }

    fun reset(map: String) = set(map, defaults(map))

    fun defaults(map: String): Layout = if (map == XAERO) {
        Layout(
            mapOf("title" to true, "chunk" to true, "coords" to true, "distance" to true),
            listOf(
                Entry.Item("x_wp"), Entry.Item("ping"), Entry.Item("players"),
                Entry.Group("g1", Ui.text("skysmapexposer.menu.waypoints"), listOf("x_tmp", "counter", "sharewp", "x_wpmenu")),
                Entry.Group("g2", Ui.text("skysmapexposer.menu.bluemap"), listOf("download", "save")),
                Entry.Item("x_tp"),
            ),
            listOf(
                Entry.Item("copy"), Entry.Item("x_share"), Entry.Item("x_png"), Entry.Item("x_settings"),
                Entry.Group("g3", Ui.text("skysmapexposer.menu.map_clean_up"), listOf("season", "border")),
                Entry.Group("g4", Ui.text("skysmapexposer.menu.biomes"), listOf("highlight", "clearhighlights")),
            ),
        )
    } else {
        Layout(
            mapOf("coords" to true),
            listOf(
                Entry.Item("j_wp"), Entry.Item("ping"), Entry.Item("players"),
                Entry.Group("g1", Ui.text("skysmapexposer.menu.waypoints"), listOf("j_tmp", "j_global", "counter", "sharewp", "j_showall", "j_hideall")),
                Entry.Group("g2", Ui.text("skysmapexposer.menu.bluemap"), listOf("download", "save")),
                Entry.Group("g3", Ui.text("skysmapexposer.menu.biomes"), listOf("highlight", "clearhighlights")),
                Entry.Item("j_tp"),
            ),
            listOf(
                Entry.Item("copy"), Entry.Item("j_adv"),
                Entry.Group("g4", Ui.text("skysmapexposer.menu.map_clean_up"), listOf("season", "border")),
            ),
        )
    }

    private fun defaultIds(map: String): Set<String> {
        val layout = defaults(map)
        return (layout.menu + layout.more).flatMap { if (it is Entry.Group) it.items else listOf(it.id) }.toSet()
    }

    /** Labels for the editor, from the last time each item was on the menu (they can change with what it does). */
    private val names = mapOf(XAERO to LinkedHashMap<String, String>(), JOURNEYMAP to LinkedHashMap())

    private fun labelOf(value: Any?): String = (value as? Labelled)?.menuLabel ?: value.toString()

    /** Anything a map draws for an item can say what the editor should call it. */
    interface Labelled {
        val menuLabel: String
    }

    /** Each item's name in the editor, as a key looked up when shown, so it follows the game's language. */
    private val KNOWN = mapOf(
        "x_wp" to "skysmapexposer.menu.create_waypoint", "x_tmp" to "skysmapexposer.menu.set_temporary_waypoint", "x_tp" to "skysmapexposer.menu.teleport_here",
        "x_share" to "skysmapexposer.menu.share_location_in_chat", "x_wpmenu" to "skysmapexposer.menu.open_waypoint_menu", "x_png" to "skysmapexposer.menu.export_map_as_png",
        "x_settings" to "skysmapexposer.menu.open_settings",
        "j_wp" to "skysmapexposer.menu.create_waypoint", "j_tmp" to "skysmapexposer.menu.temp_waypoint_item", "j_global" to "skysmapexposer.menu.create_global_waypoint", "j_tp" to "skysmapexposer.menu.teleport",
        "j_showall" to "skysmapexposer.menu.show_all_waypoints", "j_hideall" to "skysmapexposer.menu.hide_all_waypoints", "j_adv" to "skysmapexposer.menu.advanced_delete_region",
        "copy" to "skysmapexposer.menu.copy_coordinates", "ping" to "skysmapexposer.menu.ping_here", "players" to "skysmapexposer.menu.players_item", "counter" to "skysmapexposer.menu.other_dimension_temp_waypoint",
        "sharewp" to "skysmapexposer.menu.share_waypoints", "download" to "skysmapexposer.menu.download_bluemap_item", "save" to "skysmapexposer.menu.save_terrain_file_item",
        "highlight" to "skysmapexposer.menu.highlight_biome", "clearhighlights" to "skysmapexposer.menu.clear_biome_highlights",
        "season" to "skysmapexposer.menu.clear_old_season", "border" to "skysmapexposer.menu.clear_past_border",
    )

    // Saving

    private val layouts = HashMap<String, Layout>()
    private var loaded = false

    /** Set when the file could not be read whole nor copied aside: nothing saves over it this game. */
    private var saveBlocked = false
    private val file get() = FabricLoader.getInstance().configDir.resolve("skysmapexposer-menu.json")
    private val GSON = GsonBuilder().setPrettyPrinting().create()

    /**
     * Reads the layouts, each map's on its own and each entry on its own, so one bad part (a typo
     * made by hand) loses only itself; a label the editor cannot read loses only that label. If
     * anything was left out, the file is copied aside ([SafeFiles.keepAside]) and then saved with
     * only what was read, so the next game finds nothing to leave out and makes no further copy;
     * if even the copy fails, nothing is saved over it this game.
     */
    private fun load() {
        if (loaded) return
        loaded = true
        if (!Files.isRegularFile(file)) return
        var skipped = 0
        try {
            val root = JsonParser.parseString(Files.readString(file)).asJsonObject
            for (map in listOf(XAERO, JOURNEYMAP)) {
                try {
                    val o = root.getAsJsonObject(map) ?: continue
                    layouts[map] = Layout(header(o.getAsJsonObject("header")) { skipped++ }, entries(o.getAsJsonArray("menu")) { skipped++ }, entries(o.getAsJsonArray("more")) { skipped++ })
                } catch (e: Exception) {
                    Log.warn("Could not read your right-click menu layout for {} ({}); using the default one", map, e.toString())
                    layouts.remove(map)
                    skipped++
                }
                // Only the editor's labels: one that cannot be read is left out, never the layout.
                try {
                    root.getAsJsonObject("names")?.getAsJsonObject(map)?.entrySet()?.forEach {
                        try {
                            names[map]?.put(it.key, it.value.asString)
                        } catch (e: Exception) {
                            Log.warn("Left out a label of your right-click menu layout it could not read: {}", e.toString())
                            skipped++
                        }
                    }
                } catch (e: Exception) {
                    Log.warn("Could not read the labels of your right-click menu layout for {}: {}", map, e.toString())
                    skipped++
                }
            }
        } catch (e: Exception) {
            Log.warn("Could not read your right-click menu layout ({}); using the default one", e.toString())
            layouts.clear()
            skipped++
        }
        if (skipped == 0) return
        try {
            Log.warn("Kept your right-click menu layout as it was in {}", SafeFiles.keepAside(file))
        } catch (e: Exception) {
            Log.error("Could not copy $file aside; your right-click menu layout will not be saved this game", e)
            saveBlocked = true
            return
        }
        save()
    }

    /**
     * The top lines of [header], each read on its own: a value that is not true or false is left out
     * and [skipped] told. Not Gson's asBoolean, which reads a typed `"yes"` as false without a word.
     */
    private fun header(header: JsonObject?, skipped: () -> Unit): Map<String, Boolean> {
        val lines = LinkedHashMap<String, Boolean>()
        header?.entrySet()?.forEach { (id, value) ->
            if (value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) {
                lines[id] = value.asBoolean
            } else {
                Log.warn("Left out a top line of your right-click menu layout it could not read: {} = {}", id, value)
                skipped()
            }
        }
        return lines
    }

    /** The entries of [array], each read on its own: one that cannot be is left out, and [skipped] told. */
    private fun entries(array: JsonArray?, skipped: () -> Unit): List<Entry> = array?.mapNotNull { element ->
        try {
            val o = element.asJsonObject
            when {
                o.has("item") -> Entry.Item(o.get("item").asString)
                o.has("group") -> Entry.Group(o.get("id")?.asString ?: ("g" + o.hashCode()), o.get("group").asString, o.getAsJsonArray("items").map { it.asString })
                else -> null.also { skipped() }
            }
        } catch (e: Exception) {
            Log.warn("Left out a part of your right-click menu layout it could not read: {}", e.toString())
            skipped()
            null
        }
    }.orEmpty()

    private fun save() {
        if (saveBlocked) return
        val root = JsonObject()
        for ((map, layout) in layouts) {
            val o = JsonObject()
            o.add("header", JsonObject().apply { layout.header.forEach { (k, v) -> addProperty(k, v) } })
            o.add("menu", json(layout.menu))
            o.add("more", json(layout.more))
            root.add(map, o)
        }
        root.add("names", JsonObject().apply {
            names.forEach { (map, labels) -> add(map, JsonObject().apply { labels.forEach { (k, v) -> addProperty(k, v) } }) }
        })
        try {
            SafeFiles.write(file, GSON.toJson(root).toByteArray())
        } catch (e: Exception) {
            Log.warn("Could not save your right-click menu layout: {}", e.toString())
            Ui.tell(Ui.text("skysmapexposer.chat.menu_save_failed"))
        }
    }

    private fun json(list: List<Entry>) = JsonArray().apply {
        for (entry in list) add(JsonObject().apply {
            when (entry) {
                is Entry.Item -> addProperty("item", entry.id)
                is Entry.Group -> {
                    addProperty("group", entry.name)
                    addProperty("id", entry.id)
                    add("items", JsonArray().apply { entry.items.forEach(::add) })
                }
            }
        })
    }
}
