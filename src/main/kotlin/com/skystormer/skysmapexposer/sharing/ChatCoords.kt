package com.skystormer.skysmapexposer.sharing

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Offers
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Style
import java.util.Optional

/**
 * Positions written in chat as JourneyMap's Chat Position writes them,
 * `[name:"Base", x:-368, y:64, z:544, dim:minecraft:overworld]` (the name optional), so they can go
 * between players of either map: Copy coordinates puts them on the clipboard in this form ([format]),
 * JourneyMap makes them clickable in its players' chat itself, and this does the same for Xaero's
 * ([decorate]): click to show one on the world map, or its [+] to save it as a waypoint.
 */
object ChatCoords {

    /** A position from chat; [y] null where it gave none (JourneyMap's form without one, Xaero's `~`). [colour] is a waypoint's, by number. */
    class Position(val name: String?, val x: Int, val y: Int?, val z: Int, val dimension: String, val colour: Int = 0)

    /** [x], [y], [z] of [dimension] in JourneyMap's chat form, with [name] if given; a height the map does not know is written as [WaypointRules.UNKNOWN_Y]. */
    fun format(name: String?, x: Int, y: Int?, z: Int, dimension: String): String = buildString {
        append('[')
        if (!name.isNullOrBlank()) append("name:\"").append(name.replace("\"", "")).append("\", ")
        append("x:").append(x).append(", y:").append(y ?: WaypointRules.UNKNOWN_Y).append(", z:").append(z).append(", dim:").append(dimension).append(']')
    }

    /**
     * [waypoint] of [dimension] as Xaero's Minimap shares one in chat, a line Xaero's Minimap, JourneyMap
     * and Diorama all read and offer to add, so players without this mod get it too.
     *
     * In it a `-` stands for a `_`. Xaero writes one of a name's own as `^min^`, which JourneyMap shows as it is, so a
     * [HYPHEN] goes in its place: it looks the same on every map. A `_` as it is reads the same everywhere. Diorama turns
     * away a line that differs in how it ends, in the dimension's name or with a colour Xaero added later, so those are as
     * in Xaero's first lines.
     */
    fun xaeroLine(dimension: String, waypoint: ShareFormat.SharedWaypoint): String {
        fun safe(text: String) = ShareFormat.clean(text).replace(":", "^col^").replace('-', HYPHEN)
        val where = when (dimension) {
            Config.OVERWORLD -> "overworld"
            Config.NETHER -> "the-nether"
            Config.END -> "the-end"
            else -> "dim%" + dimension.replace("-", "^min^").replace(':', '$').replace('/', '%')
        }
        val colour = if (waypoint.color < WaypointRules.CHAT_COLOURS) waypoint.color else WaypointRules.nearest(WaypointRules.RGB[waypoint.color.coerceAtMost(WaypointRules.RGB.lastIndex)], WaypointRules.CHAT_COLOURS)
        val initials = WaypointRules.initialsOr(ShareFormat.clean(waypoint.initials), ShareFormat.clean(waypoint.name)).take(MAX_INITIALS)
        val y = if (waypoint.yIncluded) waypoint.y.toString() else "~"
        fun line(name: String) = "xaero-waypoint:${safe(name)}:${safe(initials)}:${waypoint.x}:$y:${waypoint.z}:$colour:false:0:Internal-$where-waypoints"
        // The name cut short where needed, so the line and a "msg <player> " before it stay within the
        // game's 256 characters a message: a longer one gets you disconnected. Diorama takes no more of a name either.
        var name = waypoint.name
        while (name.isNotEmpty() && (line(name).length > MAX_LINE || safe(name).length > MAX_NAME)) name = name.dropLast(1)
        // Too long even without one, for a dimension with a very long name: the shorter form, which says where it is.
        return line(name).takeIf { it.length <= MAX_LINE } ?: format(null, waypoint.x, waypoint.y.takeIf { waypoint.yIncluded }, waypoint.z, dimension)
    }

    /** Positions in chat lately, by the number their click asks for. Client thread. */
    private val offered = Offers<Position>(KEEP, byUse = true)

    /**
     * For `ChatComponentMixin`: [message] with each position in it clickable, when Xaero's map is the
     * one here (JourneyMap does this itself for its players); unchanged if it has none.
     */
    @JvmStatic
    fun decorate(message: Component): Component {
        if (!Config.chatPositions || MapMods.journeyMap || !MapMods.xaeroWorldMap) return message
        return try {
            decorated(message) ?: message
        } catch (e: Throwable) {
            Log.warn("Could not make the coordinates in a chat line clickable: {}", e.toString())
            message
        }
    }

    private fun decorated(message: Component): Component? {
        val text = message.string
        if (!text.contains("x:")) return null
        val found = PATTERN.findAll(text).mapNotNull { match -> parse(match.groupValues[1])?.let { match.range to it } }.toList()
        if (found.isEmpty()) return null
        // The line as its styled pieces; each position in it is shown as [shown] instead of its raw text.
        val pieces = ArrayList<Pair<Style, String>>()
        //? if >=26.4 {
        /*message.visitUnbounded({ style, piece -> pieces.add(style to piece); Optional.empty<Unit>() }, Style.EMPTY)
        *///?} else {
        message.visit({ style, piece -> pieces.add(style to piece); Optional.empty<Unit>() }, Style.EMPTY)
        //?}
        val out = Component.empty()
        var at = 0
        for ((style, piece) in pieces) {
            var start = 0
            while (start < piece.length) {
                val global = at + start
                val inside = found.indexOfFirst { (range, _) -> global in range }
                val end = if (inside >= 0) minOf(piece.length, found[inside].first.last + 1 - at)
                else found.map { it.first.first - at }.filter { it > start }.minOrNull()?.coerceAtMost(piece.length) ?: piece.length
                when {
                    inside < 0 -> out.append(Component.literal(piece.substring(start, end)).withStyle(style))
                    global == found[inside].first.first -> out.append(shown(found[inside].second))
                }
                start = end
            }
            at += piece.length
        }
        return out
    }

    /**
     * How a position in chat looks for Xaero's players: a diamond in its dimension's colour, its name,
     * its coordinates and dimension, one click target, the details on hover.
     */
    private fun shown(position: Position): Component {
        val id = offered.add(position)
        val dimension = Ui.nameOf(position.dimension)
        val colour = when (position.dimension) {
            Config.NETHER -> ChatFormatting.RED
            Config.END -> ChatFormatting.LIGHT_PURPLE
            else -> ChatFormatting.GREEN
        }
        val y = position.y ?: "~"
        fun hover(action: String) = Component.empty()
            .append(Component.literal(position.name ?: Ui.text("skysmapexposer.chat.position")).withStyle(ChatFormatting.BOLD))
            .append(Component.translatable("skysmapexposer.chat.in", position.x, y, position.z, dimension).withStyle(ChatFormatting.GRAY))
            .append(Component.literal("\n\n$action").withStyle(ChatFormatting.YELLOW))
        val line = Component.empty().withStyle {
            it.withClickEvent(ClickEvent.RunCommand("/mapexposer chatpos $id")).withHoverEvent(HoverEvent.ShowText(hover(Ui.text("skysmapexposer.chat.click_show_on_world"))))
        }
            .append(Component.literal("◆ ").withStyle(colour))
        position.name?.let { line.append(Component.literal("$it ").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)) }
        line.append(Component.literal("${position.x}, $y, ${position.z}").withStyle(ChatFormatting.AQUA, ChatFormatting.UNDERLINE))
            .append(Component.literal(" $dimension").withStyle(ChatFormatting.GRAY))
        val save = Component.literal(" [+]").withStyle {
            it.withColor(ChatFormatting.GREEN).withClickEvent(ClickEvent.RunCommand("/mapexposer chatpos $id save"))
                .withHoverEvent(HoverEvent.ShowText(hover(Ui.text("skysmapexposer.chat.click_save_as_waypoint"))))
        }
        return Component.empty().append(line).append(save)
    }

    /**
     * The chat buttons for a ping or a shared waypoint at ([x], [y], [z]) of [dimension] ([y] null when not known),
     * after [add], which keeps it. [name] is what their tips call it.
     *
     * - **[Temp waypoint]**, with [temporary]: a temporary waypoint there, called [name] where the map lets
     *   it be named, in that dimension's waypoints wherever you are; gone when you leave.
     * - **[Go to]**: shows it on the map, switching dimension if need be, as clicking a position in chat does.
     */
    fun placeButtons(add: Component, name: String, x: Int, y: Int?, z: Int, dimension: String, temporary: Boolean = true): Component {
        val command = "/mapexposer chatpos ${offered.add(Position(name, x, y, z, dimension))}"
        return ChatButton.row(
            add,
            if (temporary) ChatButton.of(Ui.text("skysmapexposer.chat.temp_waypoint"), "$command temp", Ui.text("skysmapexposer.chat.puts_temporary_waypoint_on", name)) else null,
            ChatButton.of(Ui.text("skysmapexposer.chat.go_to"), command, Ui.text("skysmapexposer.chat.shows_on_the_map", name)),
        )
    }

    /** `/mapexposer chatpos <id> temp`: a temporary waypoint on the position clicked. What to tell you. */
    fun temporary(id: Int): String {
        val position = offered[id] ?: return Ui.text("skysmapexposer.chat.that_position_from_earlier")
        val adapter = MapMods.adapter ?: return Ui.text("skysmapexposer.chat.no_map_mod_put")
        return adapter.setTemporary(position.dimension, position.name ?: "${position.x}, ${position.z}", position.x, position.y, position.z)
    }

    /** A position clicked, to show on the map once the chat screen the click came from has had its way. */
    private var toShow: Position? = null

    /**
     * `/mapexposer chatpos <id> [save]`: the position clicked, shown on the world map, or with [save]
     * saved as a waypoint; one without a height is saved without one (Xaero's map keeps it so;
     * JourneyMap gives it [WaypointRules.UNKNOWN_Y]). What to tell you.
     */
    fun clicked(id: Int, save: Boolean): String? {
        val position = offered[id] ?: return Ui.text("skysmapexposer.chat.that_position_from_earlier")
        val adapter = MapMods.adapter ?: return Ui.text("skysmapexposer.chat.no_map_mod_put")
        if (!save) {
            // The game puts the chat screen back once a command clicked in it has run, which closed
            // the map opened from it at once: opened on the next tick instead ([tick]).
            toShow = position
            return null
        }
        val name = position.name ?: "${position.x}, ${position.z}"
        val waypoint = ShareFormat.SharedWaypoint(name, WaypointRules.initials(name), position.x, position.y ?: WaypointRules.UNKNOWN_Y, position.z, position.y != null, position.colour)
        val result = adapter.addWaypoints(position.dimension, "chat", listOf(waypoint))
        val where = Ui.nameOf(position.dimension)
        val added = result.added ?: return result.said
        return if (added > 0) Ui.text("skysmapexposer.chat.saved_as_waypoint_in", name, where) else Ui.text("skysmapexposer.chat.you_already_have_as", name, where)
    }

    /**
     * ([x], [z]) of [dimension], clicked in chat, shown on the map on the next tick, once the chat
     * screen the click came from has had its way: for JourneyMap's own chat links (`JourneyMapChat`).
     */
    fun show(dimension: String, x: Int, z: Int) {
        toShow = Position(null, x, null, z, dimension)
    }

    /** Client thread, each tick: the world map opened on a position clicked in chat. */
    fun tick() {
        val position = toShow ?: return
        toShow = null
        // Chat closed first: the map would otherwise put it back when it closes, as it does for
        // the player list a Go to there came from.
        if (Minecraft.getInstance().gui.screen() is net.minecraft.client.gui.screens.ChatScreen) Ui.open(null)
        val shown = MapPins.goTo(position.dimension, position.x, position.z, null, null)
        if (!shown) Ui.tell(Ui.text("skysmapexposer.chat.map_cant_show_that"))
    }

    /**
     * The first position in [text], in JourneyMap's chat form or Xaero's shared-waypoint line, with
     * its coordinates exactly as written. JourneyMap's own reader converts them to the dimension you
     * are in, which sent an Overworld position clicked from the Nether to an eighth of it.
     */
    fun read(text: String): Position? {
        PATTERN.find(text)?.let { return parse(it.groupValues[1]) }
        val at = text.indexOf("xaero-waypoint:")
        if (at < 0) return null
        // xaero-waypoint:name:initials:x:y:z:colour:…:…:Internal-<dimension>-waypoints, written as [xaeroLine] says.
        val parts = text.substring(at).trim().split(':')
        if (parts.size < 10) return null
        val x = parts[3].toIntOrNull() ?: return null
        val z = parts[5].toIntOrNull() ?: return null
        val where = parts.drop(9).joinToString(":").substringAfter('-').removeSuffix("-waypoints")
        val dimension = when (where) {
            "overworld" -> Config.OVERWORLD
            "the_nether", "the-nether" -> Config.NETHER
            "the_end", "the-end" -> Config.END
            // This mod's older versions left the dim% out, and wrote the rest as it is.
            else -> (if (where.startsWith("dim%")) plain(where.removePrefix("dim%")).replace('%', '/') else where).replace('$', ':').takeIf { ':' in it }
        } ?: MapExposerClient.here() ?: return null
        return Position(plain(parts[1]).ifBlank { null }, x, parts[4].toIntOrNull(), z, dimension)
    }

    /** [text] of Xaero's line as it was before Xaero wrote it: a `-` in it is a `_`. */
    private fun plain(text: String) = text.replace("^ast^", "*").replace("^col^", ":").replace("-", "_").replace("^min^", "-").replace(HYPHEN, '-')

    /**
     * The inside of one bracketed position: `key:value` pairs split at commas outside quotes; x and z
     * needed, the rest optional (no y as a height not known, the dimension as yours), as JourneyMap reads them.
     */
    private fun parse(inside: String): Position? {
        val values = HashMap<String, String>()
        for (pair in inside.split(COMMA_OUTSIDE_QUOTES)) {
            val colon = pair.indexOf(':')
            if (colon <= 0) return null
            values[pair.substring(0, colon).trim().lowercase()] = pair.substring(colon + 1).trim()
        }
        val x = values["x"]?.toIntOrNull() ?: return null
        val z = values["z"]?.toIntOrNull() ?: return null
        val y = values["y"]?.toIntOrNull()
        val dimension = values["dim"]?.takeIf { it.isNotBlank() }
            ?: MapExposerClient.here() ?: return null
        val written = values["name"].orEmpty()
        val name = written.trim('"', '\'').let { if (written.startsWith('"')) it else it.map { sign -> LOOK_ALIKES[sign] ?: sign }.joinToString("") }.takeIf { it.isNotBlank() }
        val colour = values["color"]?.removePrefix("#")?.toIntOrNull(16)?.let { WaypointRules.nearest(it) } ?: 0
        return Position(name, x, y, z, if (':' in dimension) dimension else "minecraft:$dimension", colour)
    }

    /** What VoxelMap and Diorama write in a name without quotes for the signs that would end it. */
    private val LOOK_ALIKES = mapOf('\uFE50' to ',', '\uFE55' to ':', '\u27E6' to '[', '\u27E7' to ']')

    /** A comma not inside double quotes. */
    private val COMMA_OUTSIDE_QUOTES = Regex(""",(?=(?:[^"]*"[^"]*")*[^"]*$)""")

    /** A bracketed list of `key:value` pairs with an x in it. */
    private val PATTERN = Regex("""\[((?:[^\[\]"]|"[^"]*")*?\bx\s*:\s*-?\d+(?:[^\[\]"]|"[^"]*")*?)]""")

    private const val KEEP = 200

    /** How long a name may be in Xaero's line, its signs written out, for Diorama to read it. */
    private const val MAX_NAME = 160

    /** Looks like a `-`, and means nothing in Xaero's line. */
    private const val HYPHEN = '\u2010'

    /** Longest shared line: the game's 256 characters, less "msg ", a 16-letter player name and a space. */
    private const val MAX_LINE = 256 - 21
    private const val MAX_INITIALS = 3
}
