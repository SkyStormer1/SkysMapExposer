package com.skystormer.skysmapexposer.pins.journeymap

import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapMenuLayout
import com.skystormer.skysmapexposer.journeymap.JourneyMapMenus
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.pins.PlayerMotion
import com.skystormer.skysmapexposer.levelKey
import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PinDrawing
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.client.display.IOverlayListener
import journeymap.api.v2.client.display.MarkerOverlay
import journeymap.api.v2.client.display.Overlay
import journeymap.api.v2.client.display.PolygonOverlay
import journeymap.api.v2.client.fullscreen.ModPopupMenu
import journeymap.api.v2.client.model.MapImage
import journeymap.api.v2.client.model.MapPolygon
import journeymap.api.v2.client.model.ShapeProperties
import journeymap.api.v2.client.util.UIState
import journeymap.api.v2.common.Context
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.core.BlockPos
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import java.awt.geom.Point2D
import kotlin.math.abs

/**
 * BlueMap's markers, outlines and players, and pings, as JourneyMap overlays: the same pins
 * [MapPins] gives Xaero's maps, by the same settings.
 *
 * Nothing is rebuilt per frame or per tick. Each overlay is kept under a key made from its
 * dimension and what it shows, so a marker that comes back unchanged from BlueMap's next refresh is
 * left alone, and a player who moves keeps their overlay and only gets a new position. Overlays only
 * change when their data does; everything is dropped on leaving a world ([forget]).
 */
internal object JourneyMapPins {

    private class Shown(val overlay: Overlay, var player: Markers.Player? = null)

    private val shown = HashMap<String, Shown>()

    /** Markers shown with the dot while their icon loads, by key and icon path. */
    private val awaitingIcon = HashMap<String, String>()

    private class Input(val dimension: String?, val pins: List<Markers.Pin>, val outlines: List<Markers.Outline>?) {
        fun matches(previous: Input?) =
            previous != null && dimension == previous.dimension && pins === previous.pins && outlines === previous.outlines
    }

    private data class PlayerStyle(val minimapPlayers: Config.MinimapPlayers, val worldScale: Float, val minimapScale: Float, val goneTo: java.util.UUID?)

    private var lastWorld: Input? = null
    private var lastMinimap: Input? = null
    private var lastPlayerStyle: PlayerStyle? = null

    /**
     * Client thread, every tick: brings the overlays up to date with whatever changed. Players only
     * for a map that shows them now ([MapPins.pinsFor]): the full-screen map while you are on it, the
     * minimap while it is up with heads on.
     */
    fun tick(api: IClientAPI, worldDimension: String?, minimapDimension: String) {
        val mapHeads = JourneyMapMenus.onTheMap(Minecraft.getInstance().gui.screen())
        val minimapHeads = Config.minimapPlayers == Config.MinimapPlayers.ALWAYS && api.getUIState(Context.UI.Minimap)?.active == true
        val same = minimapDimension == worldDimension
        val world = Input(worldDimension, MapPins.pinsFor(worldDimension, mapHeads || same && minimapHeads), MapPins.outlinesFor(worldDimension))
        val minimap = if (same) world
        else Input(minimapDimension, MapPins.pinsFor(minimapDimension, minimapHeads), MapPins.outlinesFor(minimapDimension))
        val playerStyle = PlayerStyle(Config.minimapPlayers, Config.playerHeadScale, Config.minimapHeadScale, MapPins.goneTo)
        if (!world.matches(lastWorld) || !minimap.matches(lastMinimap) || playerStyle != lastPlayerStyle) {
            val wanted = HashSet<String>()
            update(api, wanted, world, if (minimap === world) BOTH else FULLSCREEN)
            if (minimap !== world) update(api, wanted, minimap, MINIMAP)
            for (old in shown.keys - wanted) {
                shown.remove(old)?.let { api.remove(it.overlay); heads.remove(it.overlay) }
                awaitingIcon.remove(old)
            }
            lastWorld = world
            lastMinimap = minimap
            lastPlayerStyle = playerStyle
        }
        movePlayers()
        if (awaitingIcon.isNotEmpty()) giveIcons(api)
        if (MapPins.goneTo != null && shown.keys.any { it.startsWith(RING_KIND) }) paintRing()
    }

    /**
     * Heads move every tick ([PlayerMotion]): near you with the game's own position, further away
     * carried on between BlueMap's. JourneyMap is given the block, and [exactPoint] the exact
     * position within it, so a head does not step a block at a time.
     */
    private fun movePlayers() {
        for ((key, entry) in shown) {
            val player = entry.player ?: continue
            val overlay = entry.overlay as? MarkerOverlay ?: continue
            // Once a tick, so the tick's newest position (1). The frame's partial tick is, here, the
            // small and uneven fraction just past the tick: heads would trail a tick and step unevenly.
            val at = PlayerMotion.position(player, dimensionOf(key), 1f)
            val before = heads.put(overlay, at)
            val block = BlockPos.containing(at[0], at[1], at[2])
            val newBlock = block != overlay.point
            if (newBlock) overlay.setPoint(block)
            if (newBlock || before == null || moved(before, at)) overlay.flagForRerender()
        }
    }

    private fun moved(a: DoubleArray, b: DoubleArray) =
        abs(a[0] - b[0]) > HEAD_STILL_BLOCKS || abs(a[2] - b[2]) > HEAD_STILL_BLOCKS

    /** Players' heads' exact positions (x, y, z), for JourneyMap to draw them at (`HeadPointMixin`). */
    private val heads = java.util.IdentityHashMap<Overlay, DoubleArray>()

    /** The exact position to draw [overlay] at, if it is a player's head; else null (its block). Render thread. */
    @JvmStatic
    fun exactPoint(overlay: Any?): DoubleArray? = heads[overlay]

    /** Leaving a world: JourneyMap is told to drop ours ([JourneyMapAdapter.leave]); this lets go of them. */
    fun forget() {
        shown.clear()
        heads.clear()
        awaitingIcon.clear()
        lastWorld = null
        lastMinimap = null
        lastPlayerStyle = null
    }

    /** "12 markers, 1 outline, 3 players, 0 pings" on JourneyMap for the dimension it shows, for `/mapexposer`. */
    fun summary(): String {
        val counts = shown.filter { (key, entry) ->
            dimensionOf(key) == lastWorld?.dimension && Context.UI.Fullscreen in entry.overlay.activeUIs
        }.keys.groupingBy { it.substringBefore('|') }.eachCount()
        return listOf("point" to "marker", "outline" to "outline", "player" to "player", "ping" to "ping")
            .joinToString { (kind, name) -> (counts[kind] ?: 0).let { "$it $name" + if (it == 1) "" else "s" } }
    }

    private fun update(api: IClientAPI, wanted: MutableSet<String>, input: Input, uis: Array<Context.UI>) {
        val dimension = input.dimension ?: return
        val key = runCatching { levelKey(dimension) }.getOrNull() ?: return
        input.outlines?.forEach { outline -> keep(api, wanted, outlineKey(dimension, outline), uis) { outlineOverlay(key, outline) } }
        for (pin in input.pins) {
            when (pin) {
                is Markers.Player -> {
                    if (Context.UI.Fullscreen in uis) player(api, wanted, dimension, key, pin, Context.UI.Fullscreen)
                    if (Context.UI.Minimap in uis && Config.minimapPlayers == Config.MinimapPlayers.ALWAYS) {
                        player(api, wanted, dimension, key, pin, Context.UI.Minimap)
                    }
                }
                else -> keep(api, wanted, pinKey(dimension, pin), uis) { pinOverlay(dimension, key, pin) }
            }
        }
    }

    /** Shows the overlay for [key] unless it already is; either way it is [wanted]. */
    private inline fun keep(api: IClientAPI, wanted: MutableSet<String>, key: String, uis: Array<Context.UI>, make: () -> Overlay) {
        wanted.add(key)
        val existing = shown[key]
        if (existing != null && existing.overlay.activeUIs.size == uis.size &&
            uis.all { it in existing.overlay.activeUIs }
        ) return
        val overlay = (existing?.overlay ?: make()).setActiveUIs(*uis)
        if (show(api, overlay)) shown[key] = Shown(overlay)
    }

    /** A player has an overlay per surface so each map can use its own head scale. */
    private fun player(
        api: IClientAPI, wanted: MutableSet<String>, dimensionId: String, dimension: ResourceKey<Level>,
        player: Markers.Player, ui: Context.UI,
    ) {
        val key = "player|$dimensionId|${player.uuid}|$ui"
        wanted.add(key)
        val existing = shown[key]
        val size = HEAD_SIZE * if (ui == Context.UI.Minimap) Config.minimapHeadScale else Config.playerHeadScale
        val icon = faceOf(player).setDisplayWidth(size).setDisplayHeight(size).centerAnchors()
        val overlay = existing?.overlay as? MarkerOverlay ?: playerOverlay(key, dimensionId, dimension, player, ui, icon)
        overlay.setPoint(blockOf(player)).setIcon(icon)
        overlay.setTitle(player.label)
        overlay.setLabel(if (LockedPlayers.isLocked(player.uuid)) player.label else "")
        overlay.textProperties.setOffsetY((size / 2).toInt() + LABEL_GAP)
        if (show(api, overlay)) shown[key] = Shown(overlay, player)
        if (ui == Context.UI.Fullscreen && player.uuid == MapPins.goneTo) ring(api, wanted, dimensionId, dimension, player, size)
    }

    /**
     * The Go to outline round [player]'s head ([MapPins.goneTo]), as on Xaero's map: a ring just
     * outside a head [size] across, under it, following them as the head does ([movePlayers]).
     */
    private fun ring(api: IClientAPI, wanted: MutableSet<String>, dimensionId: String, dimension: ResourceKey<Level>, player: Markers.Player, size: Double) {
        val key = "$RING_KIND$dimensionId|${player.uuid}"
        wanted.add(key)
        val across = size * RING / (RING - 2 * RING_EDGE)
        val image = MapImage(ringTexture, RING, RING).setDisplayWidth(across).setDisplayHeight(across).centerAnchors()
        val overlay = shown[key]?.overlay as? MarkerOverlay ?: MarkerOverlay(JourneyMapAdapter.MOD_ID, blockOf(player), image).also {
            it.setDimension(dimension)
            it.setDisplayOrder(PLAYER_ORDER - 1)
            it.setActiveUIs(Context.UI.Fullscreen)
        }
        overlay.setIcon(image)
        if (show(api, overlay)) shown[key] = Shown(overlay, player)
    }

    private fun show(api: IClientAPI, overlay: Overlay): Boolean = try {
        api.show(overlay)
        true
    } catch (e: Exception) {
        Log.warn("JourneyMap would not show {}: {}", overlay.title, e.toString())
        false
    }

    // ---- making overlays ----

    private fun pinOverlay(dimensionId: String, dimension: ResourceKey<Level>, pin: Markers.Pin): Overlay {
        // Players have overlays of their own ([playerOverlay]); a ping shows its sender's face.
        val image = if (pin is Markers.Point) {
            iconOf(pin) ?: dot(POINT_COLOUR).also {
                if (pin.icon?.endsWith(".png", ignoreCase = true) == true) awaitingIcon[pinKey(dimensionId, pin)] = pin.icon
            }
        } else faceOf((pin as Markers.Ping).uuid)
        val size = if (pin is Markers.Point) MARKER_SIZE * Config.worldMapMarkerScale else HEAD_SIZE * Config.playerHeadScale
        image.setDisplayWidth(size).setDisplayHeight(size).centerAnchors()
        val overlay = MarkerOverlay(JourneyMapAdapter.MOD_ID, blockOf(pin), image)
        overlay.setDimension(dimension)
        overlay.setTitle(if (pin is Markers.Ping) Ui.text("skysmapexposer.jm.pinged_here", pin.label) else pin.label)
        overlay.setDisplayOrder(if (pin is Markers.Ping) PING_ORDER else POINT_ORDER)
        overlay.setOverlayListener(PinMenu(pinKey(dimensionId, pin), pin, dimensionId))
        return overlay
    }

    private fun playerOverlay(
        key: String, dimensionId: String, dimension: ResourceKey<Level>, player: Markers.Player, ui: Context.UI, image: MapImage,
    ): MarkerOverlay {
        val overlay = MarkerOverlay(JourneyMapAdapter.MOD_ID, blockOf(player), image)
        overlay.setDimension(dimension)
        // Above the head, as on Xaero's map: white on a see-through dark strip. JourneyMap centres a
        // label on its marker unless told otherwise, which put the name over the face.
        overlay.textProperties
            .setColor(0xFFFFFF)
            .setBackgroundColor(0x000000)
            .setBackgroundOpacity(0.6f)
            .setFontShadow(true)
            .setScale(1f)
        overlay.setDisplayOrder(PLAYER_ORDER)
        overlay.setActiveUIs(ui)
        overlay.setOverlayListener(PinMenu(key, player, dimensionId))
        return overlay
    }

    /**
     * A BlueMap outline. JourneyMap draws closed shapes only, so an open line goes out and back
     * along itself, with no fill. No title: JourneyMap shows a polygon's title wherever the mouse
     * is inside it, which for a world border is the whole map.
     */
    private fun outlineOverlay(dimension: ResourceKey<Level>, outline: Markers.Outline): Overlay {
        val corners = ArrayList<BlockPos>(outline.points.size / 2)
        for (i in 0 until outline.points.size / 2) {
            corners.add(BlockPos.containing(outline.points[i * 2].toDouble(), 0.0, outline.points[i * 2 + 1].toDouble()))
        }
        if (!outline.closed && corners.size > 2) corners.addAll(corners.subList(1, corners.size - 1).reversed())
        val properties = ShapeProperties()
            .setStrokeColor(outline.colour and 0xFFFFFF)
            .setStrokeOpacity(((outline.colour ushr 24) and 0xFF) / 255f)
            .setStrokeWidth(outline.width.coerceIn(1f, MAX_STROKE))
            .setFillOpacity(0f)
        val overlay = PolygonOverlay(JourneyMapAdapter.MOD_ID, dimension, properties, MapPolygon(corners))
        overlay.setDisplayOrder(OUTLINE_ORDER)
        return overlay
    }

    /** Right-clicking a marker, ping or player ([key]): [MapMenu]'s entries, for the player as they are now. */
    private class PinMenu(private val key: String, private val pin: Markers.Pin, private val dimension: String) : IOverlayListener {
        override fun onOverlayMenuPopup(state: UIState, mouse: Point2D.Double, block: BlockPos, menu: ModPopupMenu) {
            val now = shown[key]?.player ?: pin
            // A player's label shows whether they are locked on, so the overlays are looked at again.
            JourneyMapMenuLayout.add(menu, MapMenu.forPin(now, dimension), after = { lastWorld = null }) { Minecraft.getInstance().gui.screen() }
        }
    }

    // ---- pictures ----

    private fun iconOf(point: Markers.Point): MapImage? {
        val (location, width, height) = Session.current?.markers?.iconLocation(point.icon) ?: return null
        return MapImage(location, width, height)
    }

    /** Markers whose icon has loaded since they were shown get it now. */
    private fun giveIcons(api: IClientAPI) {
        val markers = Session.current?.markers ?: return
        val iterator = awaitingIcon.entries.iterator()
        while (iterator.hasNext()) {
            val (key, path) = iterator.next()
            val overlay = shown[key]?.overlay as? MarkerOverlay
            if (overlay == null) { iterator.remove(); continue }
            val (location, width, height) = markers.iconLocation(path) ?: continue
            val size = MARKER_SIZE * Config.worldMapMarkerScale
            overlay.setIcon(MapImage(location, width, height).setDisplayWidth(size).setDisplayHeight(size).centerAnchors())
            // JourneyMap takes a changed picture only when the overlay is shown again; until then it
            // goes on drawing the placeholder it set up first.
            show(api, overlay)
            iterator.remove()
        }
    }

    /** A player's face from their skin (the patch the tab list uses), or a plain dot until it arrives. */
    private fun faceOf(uuid: java.util.UUID): MapImage =
        PinDrawing.skin(uuid)?.let { MapImage(it, 8, 8, 8, 8, 0xFFFFFF, 1f) } ?: dot(PLAYER_COLOUR)

    private fun faceOf(player: Markers.Player): MapImage {
        val (location, width, height) = Session.current?.markers?.playerIconLocation(player) ?: return faceOf(player.uuid)
        return MapImage(location, width, height)
    }

    /** The Go to ring's picture: a dark edge, then the rainbow ([PinDrawing.rainbow]), see-through inside. Painted again each tick, so it flows. */
    private val ring: DynamicTexture by lazy {
        DynamicTexture({ "skysmapexposer go to ring" }, NativeImage(RING, RING, true)).also {
            Minecraft.getInstance().textureManager.register(RING_ID, it)
        }
    }

    private val ringTexture: Identifier get() = ring.let { RING_ID }

    private fun paintRing() {
        val image = ring.pixels
        val last = RING - 1f
        for (y in 0 until RING) for (x in 0 until RING) {
            val edge = minOf(x, y, RING - 1 - x, RING - 1 - y)
            // Clockwise from the top-left corner, a quarter of the way round the colours a side, as on Xaero's map.
            val around = when (edge) {
                y -> x / last
                RING - 1 - x -> 1 + y / last
                RING - 1 - y -> 2 + (last - x) / last
                else -> 3 + (last - y) / last
            } / 4f
            image.setPixel(x, y, if (edge == 0) 0xFF000000.toInt() else if (edge < RING_EDGE) PinDrawing.rainbow(around) else 0)
        }
        ring.upload()
    }

    /** A square with a dark edge, tinted [colour]: what Xaero's map draws for a pin with no picture. */
    private fun dot(colour: Int): MapImage = MapImage(dotTexture, DOT, DOT).setColor(colour)

    private val dotTexture: Identifier by lazy {
        val image = NativeImage(DOT, DOT, false)
        for (y in 0 until DOT) for (x in 0 until DOT) {
            val edge = x == 0 || y == 0 || x == DOT - 1 || y == DOT - 1
            image.setPixel(x, y, if (edge) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
        }
        val location = Identifier.fromNamespaceAndPath("skysmapexposer", "journeymap_dot")
        Minecraft.getInstance().textureManager.register(location, DynamicTexture({ "skysmapexposer dot" }, image))
        location
    }

    // ---- keys and places ----

    // Keys: kind, dimension, then what is shown.
    private fun pinKey(dimension: String, pin: Markers.Pin): String = when (pin) {
        is Markers.Point -> "point|$dimension|${pin.set}|${pin.label}|${pin.x}|${pin.y}|${pin.z}|${pin.icon}"
        is Markers.Ping -> "ping|$dimension|${pin.uuid}|${pin.startedAt}"
        is Markers.Player -> "player|$dimension|${pin.uuid}"
    }

    private fun outlineKey(dimension: String, outline: Markers.Outline): String =
        "outline|$dimension|${outline.label}|${outline.colour}|${outline.width}|${outline.closed}|${outline.points.contentHashCode()}"

    private fun dimensionOf(key: String): String = key.substringAfter('|').substringBefore('|')

    private fun blockOf(pin: Markers.Pin) = BlockPos.containing(pin.x, pin.y, pin.z)

    private val FULLSCREEN = arrayOf(Context.UI.Fullscreen)
    private val MINIMAP = arrayOf(Context.UI.Minimap)
    private val BOTH = arrayOf(Context.UI.Fullscreen, Context.UI.Minimap)

    private const val DOT = 8
    /** The Go to ring's picture, pixels a side, and its edge and colour band together, so its hole is [RING] - 2 × [RING_EDGE]. */
    private const val RING = 22
    private const val RING_EDGE = 3
    private const val RING_KIND = "ring|"
    private val RING_ID: Identifier = Identifier.fromNamespaceAndPath("skysmapexposer", "journeymap_go_to_ring")
    private const val MARKER_SIZE = 16.0
    private const val HEAD_SIZE = 16.0
    /** Moved less than this since the last tick (blocks): not drawn again. */
    private const val HEAD_STILL_BLOCKS = 0.02
    /** Between the top of a player's head and the middle of their name above it. */
    private const val LABEL_GAP = 7
    private const val MAX_STROKE = 8f
    private const val POINT_COLOUR = 0x55FFFF
    private const val PLAYER_COLOUR = 0xFFFFFF

    private const val OUTLINE_ORDER = 100
    private const val POINT_ORDER = 200
    private const val PLAYER_ORDER = 300
    private const val PING_ORDER = 400
}
