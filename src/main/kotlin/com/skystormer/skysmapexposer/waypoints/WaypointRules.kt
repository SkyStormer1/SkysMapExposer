package com.skystormer.skysmapexposer.waypoints

import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.sharing.ShareFormat

/**
 * What a waypoint made by this mod looks like, whichever map keeps it: its colour, its initials,
 * and where its counterpart in the other dimension is. Colours are Xaero's 21 by number, which is
 * also how shared waypoints carry them ([ShareFormat.SharedWaypoint.color]).
 */
object WaypointRules {

    /**
     * Xaero's waypoint colours in its own order: Minecraft's 16 chat colours, then magenta, light
     * blue, lime, pink and brown. The number is the index here.
     */
    val RGB = intArrayOf(
        0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA, 0xFFAA00, 0xAAAAAA,
        0x555555, 0x5555FF, 0x55FF55, 0x55FFFF, 0xFF0000, 0xFF55FF, 0xFFFF55, 0xFFFFFF,
        0xC74EBD, 0x3AB3DA, 0x80C71F, 0xF38BAA, 0x835432,
    )

    private val BY_ICON = mapOf(
        "white" to 15, "orange" to 6, "magenta" to 16, "lightblue" to 17, "yellow" to 14, "lime" to 18,
        "pink" to 19, "gray" to 8, "lightgray" to 7, "cyan" to 3, "purple" to 5, "blue" to 9,
        "brown" to 20, "green" to 2, "red" to 12, "black" to 0, "shop" to 6,
    )

    private const val AQUA = 11

    /**
     * The height given to a place whose height is not known (a chat position without one, Xaero's
     * `~`), wherever one is needed: JourneyMap's waypoints and its chat form, which must have a
     * height (64, as JourneyMap reads Xaero's `~`), and a ping in another dimension. Xaero's map
     * keeps such a waypoint without a height instead.
     */
    const val UNKNOWN_Y = 64

    /**
     * [pin] as a waypoint: its block ([Markers.Pin.blockX]), its label and initials, and its colour
     * ([colourFor]). The one way a pin becomes a waypoint, whether saved on either map or shared, so
     * all three agree.
     */
    fun waypointOf(pin: Markers.Pin): ShareFormat.SharedWaypoint = ShareFormat.SharedWaypoint(
        pin.label, initials(pin.label), pin.blockX, pin.blockY, pin.blockZ, true, colourFor(pin),
    )

    /**
     * Saves [pin] as a waypoint ([waypointOf]), the same on every map: unless [has] says you already
     * have it (same name and place), it goes in through [add]. What to tell you; a failure is logged
     * and said ([attempt]).
     */
    inline fun savePin(pin: Markers.Pin, has: (ShareFormat.SharedWaypoint) -> Boolean, add: (ShareFormat.SharedWaypoint) -> Unit): String =
        attempt(Ui.text("skysmapexposer.waypoint.save", pin.label)) {
            val w = waypointOf(pin)
            if (has(w)) {
                Ui.text("skysmapexposer.waypoint.already_waypoint", pin.label)
            } else {
                add(w)
                Ui.text("skysmapexposer.waypoint.saved_as_waypoint", pin.label)
            }
        }

    /** A marker's colour: banners in the banner's colour, shops gold, everything else aqua. */
    fun colourFor(pin: Markers.Pin): Int {
        return BY_ICON[(pin as? Markers.Point)?.let(::iconName)] ?: AQUA
    }

    /** The name of [point]'s icon file, without underscores: banner plugins write both `light_blue.png` and `lightblue.png`. */
    fun iconName(point: Markers.Point): String? =
        point.icon?.substringAfterLast('/')?.substringBeforeLast('.')?.lowercase()?.replace("_", "")

    /** How many of [RGB] are chat colours, which came first: the others are not read everywhere. */
    const val CHAT_COLOURS = 16

    /** The colour number nearest [rgb] among the first [count], for waypoints from a map that has any colour. */
    fun nearest(rgb: Int, count: Int = RGB.size): Int = (0 until count).minBy { i ->
        val c = RGB[i]
        val dr = ((c shr 16) and 0xFF) - ((rgb shr 16) and 0xFF)
        val dg = ((c shr 8) and 0xFF) - ((rgb shr 8) and 0xFF)
        val db = (c and 0xFF) - (rgb and 0xFF)
        dr * dr + dg * dg + db * db
    }

    /**
     * Two letters for [label]: the first of its first two words, or the first two of a one-word
     * label, as capitals. Words are letters and digits of any script ("Ärger Höhle" is "ÄH", "Дом"
     * is "ДО"); each letter is capitalised alone, the same in every language, so it stays one letter.
     * A label with no letter or digit at all (only symbols) gets "B", for BlueMap, whose markers
     * were the only waypoints this mod made when the rule was written.
     *
     * Xaero shows `§` colour codes in waypoint names and initials (checked in game), so the name
     * keeps them and the initials take the colour the label starts with; the codes themselves are
     * never taken for letters (`§cShop` is a red "SH", not "CS").
     */
    fun initials(label: String): String {
        val leading = FORMAT_CODE_AT_START.find(label)?.value ?: ""
        val words = label.replace(FORMAT_CODE, "").split(NOT_LETTERS).filter { it.isNotEmpty() }
        return leading + when {
            words.size >= 2 -> capitals(words[0], 1) + capitals(words[1], 1)
            words.size == 1 -> capitals(words[0], 2)
            else -> "B"
        }
    }

    /** [given] initials, or [label]'s own ([initials]) where there are none. */
    fun initialsOr(given: String, label: String): String = given.ifEmpty { initials(label) }

    /** The first [count] letters of [word] as capitals, by code point, so a letter outside the basic plane stays whole. */
    private fun capitals(word: String, count: Int): String {
        val points = word.codePoints().limit(count.toLong()).map(Character::toUpperCase).toArray()
        return String(points, 0, points.size)
    }

    private val FORMAT_CODE = Regex("§.")
    private val FORMAT_CODE_AT_START = Regex("^(§.)+")
    private val NOT_LETTERS = Regex("[^\\p{L}\\p{N}]+")

    /**
     * How far out your arrow goes on the full-screen map of [shown] while you are in [here], where
     * [Config.otherDimensionArrow] lets it show there: 8 for the Overworld seen from the Nether, an
     * eighth the other way round; null anywhere else (the End, or a dimension of its own).
     */
    fun arrowScale(here: String?, shown: String?): Double? = when {
        !Config.otherDimensionArrow -> null
        here == Config.NETHER && shown == Config.OVERWORLD -> Config.NETHER_SCALE.toDouble()
        here == Config.OVERWORLD && shown == Config.NETHER -> 1.0 / Config.NETHER_SCALE
        else -> null
    }

    /**
     * The scale of [dimension] (an id) as the maps place waypoints: blocks of the Overworld one of its
     * blocks stands for, [Config.NETHER_SCALE] in the Nether and 1 anywhere else.
     */
    @JvmStatic
    fun scaleOf(dimension: String?): Double = if (dimension == Config.NETHER) Config.NETHER_SCALE.toDouble() else 1.0

    /** "Nether" for the Overworld and "Overworld" for the Nether: the dimensions with a counterpart. */
    fun counterpartName(dimension: String?): String? = when (dimension) {
        Config.OVERWORLD -> Ui.text("skysmapexposer.dimension.nether")
        Config.NETHER -> Ui.text("skysmapexposer.dimension.overworld")
        else -> null
    }

    /** Height of a waypoint put in the Nether from the Overworld: on the bedrock roof, where Nether highways run. */
    const val NETHER_Y = 128

    /** Block ([x], [z]) of [dimension] in the other one, as x, y (null if unknown) and z. */
    fun counterpart(x: Int, z: Int, dimension: String): Triple<Int, Int?, Int> =
        if (dimension == Config.OVERWORLD) Triple(Math.floorDiv(x, Config.NETHER_SCALE), NETHER_Y, Math.floorDiv(z, Config.NETHER_SCALE))
        else Triple(x * Config.NETHER_SCALE, null, z * Config.NETHER_SCALE)

    /** [counterpart], written as the waypoint will have it. */
    fun counterpartCoordinates(x: Int, z: Int, dimension: String): String =
        counterpart(x, z, dimension).let { (cx, cy, cz) -> if (cy == null) "$cx, $cz" else "$cx, $cy, $cz" }

    /** What [action] answers; if it fails, it is logged and the answer says it could not [what] ("save Spawn"). */
    inline fun attempt(what: String, action: () -> String): String = try {
        action()
    } catch (e: Throwable) {
        Log.error("Could not $what", e)
        Ui.text("skysmapexposer.waypoint.could_not", what, e.said)
    }

    /**
     * Adds [waypoints] from [from], leaving out those [has] says you already have (same name and
     * place), each through [add]; then, if any went in, [save]s. [into] says where they went.
     */
    fun addMissing(
        from: String, waypoints: List<ShareFormat.SharedWaypoint>, into: String,
        has: (ShareFormat.SharedWaypoint) -> Boolean, add: (ShareFormat.SharedWaypoint) -> Unit, save: () -> Unit = {},
    ): MapAdapter.WaypointsAdded {
        var count: Int? = null
        val said = attempt(Ui.text("skysmapexposer.waypoint.add_waypoints", from)) {
            var added = 0
            for (w in waypoints) {
                if (has(w)) continue
                add(w)
                added++
            }
            if (added > 0) {
                save()
                Log.info("Added {} of {}'s waypoints to the {}", added, from, into)
            }
            count = added
            val skipped = waypoints.size - added
            if (added == 0) Ui.text("skysmapexposer.waypoint.you_already_have_all", waypoints.size, from)
            else Ui.text("skysmapexposer.waypoint.added_waypoints", added, from, into) +
                if (skipped > 0) Ui.text("skysmapexposer.waypoint.you_already_had", skipped) else ""
        }
        return MapAdapter.WaypointsAdded(said, count)
    }

    /** What a counterpart waypoint for this block would be, for the menu's tooltip. */
    fun counterpartTip(x: Int, z: Int, dimension: String): String =
        if (dimension == Config.OVERWORLD) Ui.text("skysmapexposer.waypoint.nether_roof_tip", counterpartCoordinates(x, z, dimension))
        else Ui.text("skysmapexposer.waypoint.height_unknown_tip", counterpartCoordinates(x, z, dimension))
}

/** One of your waypoints, offered to share, and the set or group the map keeps it in. */
class ShareableWaypoint(val set: String, val waypoint: ShareFormat.SharedWaypoint) {
    val name: String get() = waypoint.name
    val label: String get() = "$name  ${waypoint.x}, ${if (waypoint.yIncluded) "${waypoint.y}, " else ""}${waypoint.z}"
}
