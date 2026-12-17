package com.skystormer.skysmapexposer

import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import com.google.gson.JsonObject
import com.mojang.blaze3d.platform.NativeImage
//? if >=26.3 {
import com.mojang.renderpearl.api.textures.GpuTextureView
//?} else {
/*import com.mojang.blaze3d.textures.GpuTextureView
*///?}
import net.minecraft.client.renderer.texture.DynamicTexture
import java.awt.image.BufferedImage
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import kotlin.math.roundToInt

/**
 * BlueMap's markers for one server, read from each map's `live/markers.json` every
 * [Config.markerRefreshSeconds], so new shops and banners appear without rejoining.
 *
 * Two kinds are used:
 *  - points ("poi" markers): shops, banners, spawn. Shown as icons on the world map and minimap
 *    only, never in the world, and can be saved as waypoints.
 *  - outlines ("shape", "extrude" and "line" markers): the world border, zones. Drawn into the map
 *    itself, in the marker's own colour and line width.
 *
 * Other marker types (html, BlueMap's own player list) have no place on the map and are skipped.
 */
class Markers(private val blueMap: BlueMap, private val workers: ExecutorService) {

    /** Something drawn as a pin on the map: a marker or a player. */
    sealed class Pin(val label: String, val x: Double, val y: Double, val z: Double)

    class Point(
        val set: String,
        label: String,
        val detail: String,
        x: Double,
        y: Double,
        z: Double,
        val icon: String?,
    ) : Pin(label, x, y, z)

    /** A player BlueMap reports in this map's dimension. */
    class Player(val uuid: UUID, label: String, x: Double, y: Double, z: Double, val map: String? = null) : Pin(label, x, y, z)

    /** A spot a trusted player pinged ([PlayerPings]): their face under a flashing beam. */
    class Ping(val uuid: UUID, label: String, x: Double, y: Double, z: Double, val startedAt: Long) : Pin(label, x, y, z) {
        /** The same ping in the dimension whose coordinates are [scale] times these. */
        fun scaled(scale: Double) = Ping(uuid, label, x * scale, y, z * scale, startedAt)
    }

    /**
     * @property points x and z of each corner, in order, two floats per corner.
     * @property closed whether the last corner joins back to the first.
     * @property colour ARGB.
     */
    class Outline(val label: String, val points: FloatArray, val closed: Boolean, val colour: Int, val width: Float)

    class Snapshot(val points: List<Point>, val outlines: List<Outline>)

    private val byMap = ConcurrentHashMap<String, Snapshot>()
    private val askedAt = HashMap<String, Long>()
    private class PlayerSnapshot(val players: List<Player>, val readAt: Long = System.nanoTime())
    private val playersByMap = ConcurrentHashMap<String, PlayerSnapshot>()
    private val playersAskedAt = HashMap<String, Long>()
    private val playerRequests: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val icons = ConcurrentHashMap<String, IconSlot>()
    private val playerIcons = ConcurrentHashMap<Pair<String, UUID>, IconSlot>()

    @Volatile
    private var closed = false

    private class IconSlot {
        @Volatile
        var image: NativeImage? = null
        var texture: DynamicTexture? = null
        /** Where the texture is registered, so other maps (JourneyMap) can draw the same one. */
        var location: Identifier? = null
        @Volatile
        var retryAt = Long.MAX_VALUE
        var width = 0
        var height = 0
    }

    /** The markers of [map], as last read. Asks again when due. Client thread. */
    fun of(map: String): Snapshot? {
        val now = System.currentTimeMillis()
        val asked = askedAt[map]
        if (asked == null || now - asked > Config.markerRefreshSeconds * 1000L) {
            askedAt[map] = now
            workers.execute { read(map) }
        }
        return byMap[map]
    }

    /**
     * The players in [map]'s dimension, as BlueMap last reported them. Asked for every couple of
     * seconds, and only while something is showing them. Client thread.
     */
    fun players(map: String): List<Player> {
        val now = System.currentTimeMillis()
        val asked = playersAskedAt[map]
        if ((asked == null || now - asked > PLAYER_REFRESH_MS) && playerRequests.add(map)) {
            playersAskedAt[map] = now
            workers.execute {
                try {
                    readPlayers(map)
                } finally {
                    playerRequests.remove(map)
                }
            }
        }
        return playersByMap[map]?.takeIf { System.nanoTime() - it.readAt < PLAYER_EXPIRY_NS }?.players.orEmpty()
    }

    /** [players], or null if they were not read in the last [within] ms. Client thread. */
    fun freshPlayers(map: String, within: Long): List<Player>? {
        players(map) // asks BlueMap again when it is due
        val snapshot = playersByMap[map] ?: return null
        return snapshot.players.takeIf { (System.nanoTime() - snapshot.readAt) / 1_000_000 <= within }
    }

    private fun readPlayers(map: String) {
        try {
            val json = blueMap.players(map)
            val players = json?.getAsJsonArray("players")?.asSequence()?.take(MAX_POINTS)?.mapNotNull { element ->
                // One entry the server got wrong costs only that player.
                try {
                    val player = element.asJsonObject
                    // BlueMap lists everyone online on every map, marking those elsewhere as foreign.
                    if (player.get("foreign")?.asBoolean == true) return@mapNotNull null
                    val position = player.getAsJsonObject("position") ?: return@mapNotNull null
                    val x = position.get("x").asDouble
                    val y = position.get("y").asDouble
                    val z = position.get("z").asDouble
                    if (!onMap(x) || !onMap(y) || !onMap(z)) return@mapNotNull null
                    Player(
                        uuid = UUID.fromString(player.get("uuid").asString),
                        label = player.get("name")?.asString?.take(MAX_NAME) ?: "?",
                        x = x,
                        y = y,
                        z = z,
                        map = map,
                    )
                } catch (e: RuntimeException) {
                    null
                }
            }?.distinctBy(Player::uuid)?.toList().orEmpty()
            playersByMap[map] = PlayerSnapshot(players)
        } catch (e: Exception) {
            // Asked every couple of seconds, so said once per map; the last players known stay. Not on
            // leaving, when the session's threads are stopped part way through a reply.
            if (!closed && warned.add("players:$map")) Log.warn("Could not read BlueMap's players for {}: {}", map, e.toString())
        }
    }

    /**
     * The texture of a marker icon and its size, or null if it is not loaded (yet) or cannot be
     * (BlueMap's default icon is an SVG, which Minecraft cannot draw). Client thread.
     */
    fun icon(path: String?): Triple<GpuTextureView, Int, Int>? {
        if (path == null || !path.endsWith(".png", ignoreCase = true)) return null
        if (!icons.containsKey(path) && icons.size >= MAX_ICONS) return null
        val slot = icons.getOrPut(path) {
            IconSlot().also { slot -> workers.execute { loadIcon(path, slot) } }
        }
        return upload(slot, path)?.let { Triple(it.textureView, slot.width, slot.height) }
    }

    private fun upload(slot: IconSlot, path: String): DynamicTexture? {
        slot.texture?.let { return it }
        val image = synchronized(slot) { slot.image.also { slot.image = null } } ?: return null
        slot.width = image.width
        slot.height = image.height
        val texture = DynamicTexture({ "skysmapexposer icon $path" }, image)
        val location = Identifier.fromNamespaceAndPath("skysmapexposer", "marker_icon/${nextIcon++}")
        Minecraft.getInstance().textureManager.register(location, texture)
        slot.texture = texture
        slot.location = location
        return texture
    }

    private fun playerIcon(player: Player): IconSlot? {
        val map = player.map ?: return null
        val key = map to player.uuid
        if (!playerIcons.containsKey(key) && playerIcons.size >= MAX_ICONS) return null
        val slot = playerIcons.getOrPut(key) { IconSlot().apply { retryAt = 0 } }
        if (System.currentTimeMillis() >= slot.retryAt) {
            slot.retryAt = Long.MAX_VALUE
            workers.execute {
                try {
                    val bytes = blueMap.playerHead(map, player.uuid) ?: throw IllegalStateException("no player head")
                    loadIcon(bytes, slot)
                } catch (_: Exception) {
                    slot.retryAt = System.currentTimeMillis() + HEAD_RETRY_MS
                }
            }
        }
        return upload(slot, player.uuid.toString())?.let { slot }
    }

    fun playerIconDrawing(player: Player): PinDrawing.Icon? {
        val (view, width, height) = playerIcon(player)?.let { slot ->
            slot.texture?.let { Triple(it.textureView, slot.width, slot.height) }
        } ?: icon(STEVE) ?: return null
        return PinDrawing.Icon(view, 0f, 0f, 1f, 1f, width, height)
    }

    fun playerIconLocation(player: Player): Triple<Identifier, Int, Int>? {
        return playerIcon(player)?.let { slot -> slot.location?.let { Triple(it, slot.width, slot.height) } }
            ?: iconLocation(STEVE)
    }

    /** Where icon [path] is registered as a texture, with its size, once it is loaded. Client thread. */
    fun iconLocation(path: String?): Triple<Identifier, Int, Int>? {
        icon(path) ?: return null
        val slot = icons[path] ?: return null
        return slot.location?.let { Triple(it, slot.width, slot.height) }
    }

    /** Numbers the icons' texture names; client thread only. */
    private var nextIcon = 0

    /** Frees every icon: uploaded textures, and pictures downloaded but not yet uploaded. */
    fun close() {
        closed = true
        (icons.values.asSequence() + playerIcons.values.asSequence()).forEach { slot ->
            // Releasing the registered name closes the texture too.
            slot.location?.let { Minecraft.getInstance().textureManager.release(it) } ?: slot.texture?.close()
            synchronized(slot) {
                slot.image?.close()
                slot.image = null
            }
        }
        icons.clear()
        playerIcons.clear()
    }

    private fun loadIcon(path: String, slot: IconSlot) {
        try {
            blueMap.file(path)?.let { loadIcon(it, slot) }
        } catch (_: Exception) {
            // The marker keeps its placeholder when its icon is unavailable.
        }
    }

    private fun loadIcon(bytes: ByteArray, slot: IconSlot) {
        val decoded = shrinkIcon(BlueMap.readImage(bytes, BlueMap.MAX_ICON))
        val image = NativeImage(decoded.width, decoded.height, false)
        for (y in 0 until decoded.height) {
            for (x in 0 until decoded.width) image.setPixel(x, y, decoded.getRGB(x, y))
        }
        synchronized(slot) { if (closed) image.close() else slot.image = image }
    }

    private fun read(map: String) {
        try {
            val json = blueMap.markers(map) ?: return
            val points = ArrayList<Point>()
            val outlines = ArrayList<Outline>()
            var skipped = 0
            for ((setId, setElement) in json.entrySet()) {
                val set = setElement.asJsonObject
                val setLabel = set.get("label")?.asString ?: setId
                val markers = set.getAsJsonObject("markers") ?: continue
                for ((_, markerElement) in markers.entrySet()) {
                    // One marker the server got wrong costs only that marker.
                    try {
                        val marker = markerElement.asJsonObject
                        when (marker.get("type")?.asString) {
                            "poi" -> if (points.size < MAX_POINTS) point(setLabel, marker)?.let(points::add)
                            "shape", "extrude" -> if (outlines.size < MAX_OUTLINES) outline(marker, "shape", closed = true)?.let(outlines::add)
                            "line" -> if (outlines.size < MAX_OUTLINES) outline(marker, "line", closed = false)?.let(outlines::add)
                        }
                    } catch (e: RuntimeException) {
                        skipped++
                    }
                }
            }
            byMap[map] = Snapshot(points, outlines)
            if (skipped > 0 && warned.add(map)) Log.warn("Left out {} BlueMap marker(s) on {} that could not be read", skipped, map)
        } catch (e: Exception) {
            // Said once per map, not on every refresh; the markers already shown stay. Not on leaving.
            if (!closed && warned.add(map)) Log.warn("Could not read BlueMap's markers for {}: {}", map, e.toString())
        }
    }

    private fun point(set: String, marker: JsonObject): Point? {
        val position = marker.getAsJsonObject("position") ?: return null
        val x = position.get("x").asDouble
        val y = position.get("y").asDouble
        val z = position.get("z").asDouble
        if (!onMap(x) || !onMap(y) || !onMap(z)) return null
        return Point(
            set = set,
            label = text(marker.get("label")?.asString ?: return null),
            detail = text(marker.get("detail")?.asString ?: ""),
            x = x,
            y = y,
            z = z,
            icon = marker.get("icon")?.takeIf { !it.isJsonNull }?.asString,
        )
    }

    private fun outline(marker: JsonObject, field: String, closed: Boolean): Outline? {
        val corners = marker.getAsJsonArray(field) ?: return null
        if (corners.size() !in 2..MAX_CORNERS) return null
        val points = FloatArray(corners.size() * 2)
        corners.forEachIndexed { index, element ->
            val corner = element.asJsonObject
            val x = corner.get("x").asFloat
            val z = corner.get("z").asFloat
            if (!onMap(x.toDouble()) || !onMap(z.toDouble())) return null
            points[index * 2] = x
            points[index * 2 + 1] = z
        }
        val colour = lineColour(marker.getAsJsonObject("lineColor"))
        if (colour ushr 24 == 0) return null
        return Outline(
            label = text(marker.get("label")?.asString ?: ""),
            points = points,
            closed = closed,
            colour = colour,
            width = (marker.get("lineWidth")?.asFloat ?: 2f).takeIf { it.isFinite() }?.coerceIn(0.5f, 16f) ?: 2f,
        )
    }

    private companion object {
        const val PLAYER_REFRESH_MS = 2_000L
        const val PLAYER_EXPIRY_NS = 10_000_000_000L
        const val HEAD_RETRY_MS = 60_000L
        const val STEVE = "assets/steve.png"

        // Far more than any real server has; a reply beyond them is cut short, not trusted.
        const val MAX_POINTS = 20_000
        const val MAX_OUTLINES = 5_000
        const val MAX_CORNERS = 10_000
        const val MAX_ICONS = 512
        const val MAX_NAME = 64

        /** Read for every marker on every refresh, so made once. */
        val HTML_TAG = Regex("<[^>]*>")

        /** Within Minecraft's world border, with room to spare, and a real number. */
        fun onMap(value: Double) = value.isFinite() && value in -40_000_000.0..40_000_000.0
    }

    /** Maps whose markers could not be read, so it is said once rather than every refresh. */
    private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Marker text as a person would read it: BlueMap labels may carry HTML, and some servers' labels
     * arrive encoded twice ("TomÂ´s"), which this undoes.
     */
    private fun text(raw: String): String {
        var text = raw.replace(HTML_TAG, "").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").trim()
        if (text.contains('Ã') || text.contains('Â')) {
            val repaired = String(text.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
            if (!repaired.contains('�')) text = repaired
        }
        return text
    }
}

/** The most an icon is kept at, each way: drawn at most a few dozen pixels, a bigger one only costs video memory. */
internal const val ICON_SIDE = 64

/**
 * [image] scaled down, keeping its shape, to fit [ICON_SIDE] each way; as it is if it already fits.
 *
 * Each new pixel is the average of the old ones it covers, weighted by how much of each it covers
 * and by their opacity, so a see-through edge does not darken. Done by hand: Java's own scaling
 * starts its desktop graphics toolkit, which has no business inside the game.
 */
internal fun shrinkIcon(image: BufferedImage): BufferedImage {
    val longest = maxOf(image.width, image.height)
    if (longest <= ICON_SIDE) return image
    val width = (image.width * ICON_SIDE / longest).coerceAtLeast(1)
    val height = (image.height * ICON_SIDE / longest).coerceAtLeast(1)
    val source = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
    val sx = image.width.toDouble() / width
    val sy = image.height.toDouble() / height
    val small = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    for (y in 0 until height) {
        val y0 = y * sy
        val y1 = y0 + sy
        for (x in 0 until width) {
            val x0 = x * sx
            val x1 = x0 + sx
            var a = 0.0; var r = 0.0; var g = 0.0; var b = 0.0; var area = 0.0
            for (py in y0.toInt() until minOf(image.height, kotlin.math.ceil(y1).toInt())) {
                val wy = minOf(y1, py + 1.0) - maxOf(y0, py.toDouble())
                for (px in x0.toInt() until minOf(image.width, kotlin.math.ceil(x1).toInt())) {
                    val w = wy * (minOf(x1, px + 1.0) - maxOf(x0, px.toDouble()))
                    val argb = source[py * image.width + px]
                    val alpha = (argb ushr 24) / 255.0 * w
                    a += alpha
                    r += (argb shr 16 and 0xFF) * alpha
                    g += (argb shr 8 and 0xFF) * alpha
                    b += (argb and 0xFF) * alpha
                    area += w
                }
            }
            if (a <= 0.0) continue
            val alpha = (a / area * 255).roundToInt().coerceIn(0, 255)
            small.setRGB(x, y, (alpha shl 24) or ((r / a).roundToInt().coerceIn(0, 255) shl 16) or
                ((g / a).roundToInt().coerceIn(0, 255) shl 8) or (b / a).roundToInt().coerceIn(0, 255))
        }
    }
    return small
}

/** BlueMap's `lineColor` (r, g, b 0–255, a 0–1) as ARGB; red if there is none. */
internal fun lineColour(c: JsonObject?): Int {
    c ?: return 0xFFFF0000.toInt()
    val alpha = ((c.get("a")?.asFloat ?: 1f) * 255).toInt().coerceIn(0, 255)
    // Each clamped, as a value like 300 would otherwise spill into the next colour.
    fun channel(name: String) = c.get(name).asInt.coerceIn(0, 255)
    return (alpha shl 24) or (channel("r") shl 16) or (channel("g") shl 8) or channel("b")
}
