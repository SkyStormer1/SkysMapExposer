package com.skystormer.skysmapexposer.pins.journeymap

import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.journeymap.JourneyMapMenuLayout
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.pins.PlayerMotion
import com.skystormer.skysmapexposer.levelKey
import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ModTexture
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.MinimapMarkers
import com.skystormer.skysmapexposer.pins.PinDrawing
import com.skystormer.skysmapexposer.Ui
import journeymap.api.v2.client.IClientAPI
import journeymap.api.v2.client.display.DisplayType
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
//? if >=26.4 {
/*import com.mojang.blaze3d.systems.RenderSystem
import net.minecraft.client.renderer.texture.ExternalTextureProvider
import net.minecraft.client.renderer.texture.TextureResources
*///?} else {
import net.minecraft.client.renderer.texture.DynamicTexture
//?}
import net.minecraft.core.BlockPos
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import java.awt.geom.Point2D
import java.util.UUID
import kotlin.math.abs

/**
 * BlueMap's markers, outlines and players, and pings, as JourneyMap overlays: the same pins
 * [MapPins] gives Xaero's maps, by the same settings.
 *
 * Nothing is rebuilt per frame or per tick. Each overlay is kept under a key made from its
 * dimension and what it shows, so a marker that comes back unchanged from BlueMap's next refresh is
 * left alone, and a player who moves keeps their overlay and only gets a new position. Overlays only
 * change when their data does: each remembers its [Look], and is given a new picture, size or words
 * only when those differ. Everything is dropped on leaving a world ([forget]).
 *
 * What a pin is drawn with, and what hovering it says, are every map's ([MapPins.picture],
 * [MapPins.describe]); this only turns them into JourneyMap's.
 */
internal object JourneyMapPins {

    /** An overlay shown; a player's or ring's with the newest report of the [player], for [movePlayers]. */
    private class Shown(val overlay: Overlay, var player: Markers.Player? = null, var look: Look? = null) {
        /** The ping this is the beam of ([beam]). */
        var beamOf: Markers.Ping? = null
    }

    /**
     * What a marker overlay is dressed in: its picture, or the [placeholder] colour's square while
     * there is none, at [size], with its [title] on hover and, for a player, the [label] by the head.
     */
    private data class Look(
        val picture: MapPins.Picture?,
        val placeholder: Int,
        val size: Double,
        val title: String = "",
        val label: String? = null,
    ) {
        /** Whether [other] draws the same image: JourneyMap takes a new one only when the overlay is shown again. */
        fun sameImage(other: Look?) = other != null && picture == other.picture && placeholder == other.placeholder && size == other.size
    }

    private val shown = HashMap<String, Shown>()

    /** Markers shown with the placeholder while their icon loads, by key. */
    private val awaitingIcon = HashMap<String, Markers.Point>()

    private class Input(val dimension: String?, val pins: List<Markers.Pin>, val outlines: List<Markers.Outline>?) {
        fun matches(previous: Input?) =
            previous != null && dimension == previous.dimension && pins === previous.pins && outlines === previous.outlines
    }

    /** The settings the overlays are drawn by: when one changes, every overlay is looked at again at once. */
    private data class Style(
        val minimapPlayers: Config.MinimapPlayers,
        val markerScale: Float,
        val worldScale: Float,
        val minimapScale: Float,
        val minimapMarkerScale: Float,
        val minimapReach: Int,
        /** Roughly where you are: which markers the minimap has, and how big, goes by how near they are ([MinimapMarkers]). */
        val near: Pair<Int, Int>?,
        val goneTo: java.util.UUID?,
    )

    private var lastWorld: Input? = null
    private var lastMinimap: Input? = null
    private var lastStyle: Style? = null

    /**
     * Client thread, every tick: brings the overlays up to date with whatever changed. Players only
     * for a map that shows them now ([MapPins.pinsFor]): the full-screen map while you are on it, the
     * minimap while it is up with heads on.
     */
    fun tick(api: IClientAPI, worldDimension: String?, minimapDimension: String) {
        val mapHeads = JourneyMapAdapter.onTheMap(Minecraft.getInstance().gui.screen())
        val minimapHeads = Config.minimapPlayers == Config.MinimapPlayers.ALWAYS && api.getUIState(Context.UI.Minimap)?.active == true
        val same = minimapDimension == worldDimension
        val world = Input(worldDimension, MapPins.pinsFor(worldDimension, mapHeads || same && minimapHeads), MapPins.outlinesFor(worldDimension))
        // A minimap the marker filter is kept off shows more than the map does, even of the same dimension.
        val alone = MarkerFilter.active && !Config.filterMinimap
        val minimap = if (same && !alone) world
        else Input(minimapDimension, MapPins.pinsFor(minimapDimension, minimapHeads || same && mapHeads, filtered = !alone), MapPins.outlinesFor(minimapDimension))
        val style = Style(Config.minimapPlayers, Config.worldMapMarkerScale, Config.playerHeadScale, Config.minimapHeadScale, Config.minimapMarkerScale, Config.minimapShrinkChunks,
            Minecraft.getInstance().player?.let { (it.blockX shr NEAR_SHIFT) to (it.blockZ shr NEAR_SHIFT) }, MapPins.goneTo)
        if (!world.matches(lastWorld) || !minimap.matches(lastMinimap) || style != lastStyle) {
            val wanted = HashSet<String>()
            when {
                minimap === world -> update(api, wanted, world, BOTH)
                // One overlay per pin: both maps' where the full-screen map has it too, else the minimap's alone.
                same -> update(api, wanted, minimap, BOTH, onMap = world.pins.mapTo(HashSet()) { pinKey(minimapDimension, it) })
                else -> {
                    update(api, wanted, world, FULLSCREEN)
                    update(api, wanted, minimap, MINIMAP)
                }
            }
            for (old in shown.keys - wanted) {
                shown.remove(old)?.let { api.remove(it.overlay); heads.remove(it.overlay); JourneyMapEdge.remove(it.overlay) }
                awaitingIcon.remove(old)
            }
            lastWorld = world
            lastMinimap = minimap
            lastStyle = style
        }
        movePlayers()
        if (PlayerPings.showing) flashBeams()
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

    /** Whether a head is drawn for the player [uuid], so JourneyMap's radar leaves them off ([MapPins.drawsPlayer]). */
    @JvmStatic
    fun drawsPlayer(client: Minecraft, minimap: Boolean, uuid: UUID): Boolean =
        JourneyMapAdapter.api != null && MapMods.adapter === JourneyMapAdapter &&
            MapPins.drawsPlayer(client.level?.let(MapExposerClient::dimensionOf), minimap, uuid)

    /**
     * Takes everything this mod has drawn off JourneyMap. Kind by kind: JourneyMap's removal of all
     * that is a mod's takes the waypoints it saved for you too, out of JourneyMap's file as well.
     */
    fun removeDrawn(api: IClientAPI) {
        for (kind in listOf(DisplayType.Marker, DisplayType.Polygon, DisplayType.Image)) api.removeAll(JourneyMapAdapter.MOD_ID, kind)
    }

    /** Leaving a world: JourneyMap is told to drop ours ([JourneyMapAdapter.leave]); this lets go of them. */
    fun forget() {
        shown.clear()
        heads.clear()
        JourneyMapEdge.clear()
        awaitingIcon.clear()
        lastWorld = null
        lastMinimap = null
        lastStyle = null
    }

    /** "12 markers, 1 outline, 3 players, 0 pings" on JourneyMap for the dimension it shows, for `/mapexposer`. */
    fun summary(): String {
        val counts = shown.filter { (key, entry) ->
            dimensionOf(key) == lastWorld?.dimension && Context.UI.Fullscreen in entry.overlay.activeUIs
        }.keys.groupingBy { it.substringBefore('|') }.eachCount()
        return listOf(
            Ui.plural("skysmapexposer.jm.markers_count", counts["point"] ?: 0),
            Ui.plural("skysmapexposer.jm.outlines_count", counts["outline"] ?: 0),
            Ui.plural("skysmapexposer.jm.players_count", counts["player"] ?: 0),
            Ui.plural("skysmapexposer.jm.pings_count", counts["ping"] ?: 0),
        ).joinToString()
    }

    /** Shows [input] on [uis]; with [onMap], the pins not in it (by [pinKey]) only on the minimap. */
    private fun update(api: IClientAPI, wanted: MutableSet<String>, input: Input, uis: Array<Context.UI>, onMap: Set<String>? = null) {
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
                is Markers.Point -> {
                    // One for each map, as each has its own size; the minimap's only near you.
                    val pinKey = pinKey(dimension, pin)
                    if (Context.UI.Fullscreen in uis && (onMap == null || pinKey in onMap)) point(api, wanted, pinKey, dimension, key, pin, Context.UI.Fullscreen)
                    if (Context.UI.Minimap in uis && MinimapMarkers.inRange(pin)) point(api, wanted, "$pinKey|${Context.UI.Minimap}", dimension, key, pin, Context.UI.Minimap)
                }
                is Markers.Ping -> {
                    val pinKey = pinKey(dimension, pin)
                    val look = lookOf(pin, sizeOf(pin, Context.UI.Fullscreen))
                    keep(api, wanted, pinKey, if (onMap == null || pinKey in onMap) uis else MINIMAP, look) { pinOverlay(dimension, key, pin, imageOf(look)) }
                    shown[pinKey]?.let { JourneyMapEdge.keep(it.overlay, pin, look.size) }
                    if (Context.UI.Fullscreen in uis && (onMap == null || pinKey in onMap)) beam(api, wanted, dimension, key, pin, Context.UI.Fullscreen)
                    if (Context.UI.Minimap in uis) beam(api, wanted, dimension, key, pin, Context.UI.Minimap)
                }
            }
        }
    }

    /**
     * The beam that rises from the head of [ping], as on Xaero's maps ([PinDrawing.beam]): a marker of its own right above it, one
     * for each map, as the minimap's is shorter. All share one picture; how lit it is goes by JourneyMap's opacity ([flashBeams]).
     */
    private fun beam(api: IClientAPI, wanted: MutableSet<String>, dimensionId: String, dimension: ResourceKey<Level>, ping: Markers.Ping, ui: Context.UI) {
        val head = sizeOf(ping, Context.UI.Fullscreen)
        val height = if (ui == Context.UI.Minimap) MINIMAP_BEAM else BEAM
        // The size is in the key: JourneyMap keeps the picture it was first shown with.
        val key = "$BEAM_KIND$dimensionId|${ping.uuid}|${ping.startedAt}|$ui|$head"
        keep(api, wanted, key, arrayOf(ui)) {
            val image = MapImage(beamTexture, 1, PinDrawing.BEAM_STEPS).setDisplayWidth(BEAM_WIDTH).setDisplayHeight(height)
                .setAnchorX(BEAM_WIDTH / 2).setAnchorY(height + head / 2).setOpacity(PlayerPings.brightness(ping))
            MarkerOverlay(JourneyMapAdapter.MOD_ID, blockOf(ping), image).also {
                it.setDimension(dimension)
                it.setDisplayOrder(PING_ORDER - 1)
            }
        }
        shown[key]?.let {
            it.beamOf = ping
            JourneyMapEdge.keep(it.overlay, ping, head)
        }
    }

    /** Client thread, every tick: each beam as lit as its ping is now. */
    private fun flashBeams() {
        for (entry in shown.values) {
            val ping = entry.beamOf ?: continue
            (entry.overlay as? MarkerOverlay)?.icon?.setOpacity(PlayerPings.brightness(ping))
            entry.overlay.flagForRerender()
        }
    }

    private fun point(
        api: IClientAPI, wanted: MutableSet<String>, key: String, dimensionId: String, dimension: ResourceKey<Level>, pin: Markers.Point, ui: Context.UI,
    ) {
        val look = lookOf(pin, sizeOf(pin, ui))
        keep(api, wanted, key, arrayOf(ui), look) { pinOverlay(dimensionId, dimension, pin, imageOf(look)) }
        if (look.picture == null && pin.icon?.endsWith(".png", ignoreCase = true) == true) awaitingIcon[key] = pin
    }

    /**
     * Shows the overlay for [key], made by [make] (already wearing [look]'s image) the first time;
     * either way it is [wanted]. One already shown is only given what changed ([restyle]), and a
     * player's keeps their newest report ([player]).
     */
    private inline fun keep(
        api: IClientAPI, wanted: MutableSet<String>, key: String, uis: Array<Context.UI>,
        look: Look? = null, player: Markers.Player? = null, make: () -> Overlay,
    ) {
        wanted.add(key)
        val existing = shown[key]
        if (existing == null) {
            val overlay = make().setActiveUIs(*uis)
            if (look != null && overlay is MarkerOverlay) dress(overlay, look, iconSet = true)
            if (show(api, overlay)) shown[key] = Shown(overlay, player, look)
            return
        }
        if (player != null) existing.player = player
        val active = existing.overlay.activeUIs
        val sameUis = active.size == uis.size && uis.all { it in active }
        if (!sameUis) existing.overlay.setActiveUIs(*uis)
        restyle(api, existing, look, reshow = !sameUis)
    }

    /**
     * Gives [entry] [look] where it differs from what it wears. A new picture or size, or [reshow],
     * shows it again, which is how JourneyMap takes one; new words only need drawing again.
     */
    private fun restyle(api: IClientAPI, entry: Shown, look: Look?, reshow: Boolean = false) {
        val before = entry.look
        val overlay = entry.overlay
        if (look != null && look != before && overlay is MarkerOverlay) {
            dress(overlay, look, iconSet = look.sameImage(before))
            entry.look = look
        }
        if (reshow || look != null && !look.sameImage(before)) show(api, overlay)
        else if (look != before) overlay.flagForRerender()
    }

    /** Puts [look] on [overlay]: its image unless that is [iconSet] already, its title, and a player's label above the head. */
    private fun dress(overlay: MarkerOverlay, look: Look, iconSet: Boolean) {
        if (!iconSet) overlay.setIcon(imageOf(look))
        overlay.setTitle(look.title)
        look.label?.let {
            overlay.setLabel(it)
            overlay.textProperties.setOffsetY((look.size / 2).toInt() + LABEL_GAP)
        }
    }

    /** A player has an overlay per surface so each map can use its own head scale. */
    private fun player(
        api: IClientAPI, wanted: MutableSet<String>, dimensionId: String, dimension: ResourceKey<Level>,
        player: Markers.Player, ui: Context.UI,
    ) {
        val key = "player|$dimensionId|${player.uuid}|$ui"
        val size = sizeOf(player, ui)
        // Their name shows by the head only while you are locked on to them.
        val look = lookOf(player, size, label = if (LockedPlayers.isLocked(player.uuid)) player.label else "")
        keep(api, wanted, key, arrayOf(ui), look, player) { playerOverlay(key, dimensionId, dimension, player, imageOf(look)) }
        if (ui == Context.UI.Minimap) shown[key]?.let { JourneyMapEdge.keep(it.overlay, player, size) }
        if (ui == Context.UI.Fullscreen && player.uuid == MapPins.goneTo) ring(api, wanted, dimensionId, dimension, player, size)
    }

    /**
     * The Go to outline round [player]'s head ([MapPins.goneTo]), as on Xaero's map: a ring just
     * outside a head [size] across, under it, following them as the head does ([movePlayers]).
     */
    private fun ring(api: IClientAPI, wanted: MutableSet<String>, dimensionId: String, dimension: ResourceKey<Level>, player: Markers.Player, size: Double) {
        val key = "$RING_KIND$dimensionId|${player.uuid}"
        val look = Look(MapPins.Picture(ringTexture, 0, 0, RING, RING, RING, RING), 0, size * RING / (RING - 2 * RING_EDGE))
        keep(api, wanted, key, FULLSCREEN, look, player) {
            MarkerOverlay(JourneyMapAdapter.MOD_ID, blockOf(player), imageOf(look)).also {
                it.setDimension(dimension)
                it.setDisplayOrder(PLAYER_ORDER - 1)
            }
        }
    }

    private fun show(api: IClientAPI, overlay: Overlay): Boolean = try {
        api.show(overlay)
        true
    } catch (e: Exception) {
        Log.warn("JourneyMap would not show {}: {}", overlay.title, e.toString())
        false
    }

    // ---- making overlays ----

    /** A marker's or ping's overlay, wearing [image]; players have overlays of their own ([playerOverlay]). */
    private fun pinOverlay(dimensionId: String, dimension: ResourceKey<Level>, pin: Markers.Pin, image: MapImage): Overlay {
        val overlay = MarkerOverlay(JourneyMapAdapter.MOD_ID, blockOf(pin), image)
        overlay.setDimension(dimension)
        overlay.setDisplayOrder(if (pin is Markers.Ping) PING_ORDER else POINT_ORDER)
        overlay.setOverlayListener(PinMenu(pinKey(dimensionId, pin), pin, dimensionId))
        return overlay
    }

    private fun playerOverlay(
        key: String, dimensionId: String, dimension: ResourceKey<Level>, player: Markers.Player, image: MapImage,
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

    /** [pin]'s [Look] at [size]: its picture ([MapPins.picture]) and what hovering it says ([MapPins.describe]). */
    private fun lookOf(pin: Markers.Pin, size: Double, label: String? = null) =
        Look(MapPins.picture(pin), MapPins.placeholder(pin), size, MapPins.describe(pin), label)

    /** [look]'s picture as JourneyMap's image, or its placeholder's square, [Look.size] across and centred. */
    private fun imageOf(look: Look): MapImage =
        (look.picture?.let { MapImage(it.texture, it.x, it.y, it.width, it.height, 0xFFFFFF, 1f) } ?: dot(look.placeholder and 0xFFFFFF))
            .setDisplayWidth(look.size).setDisplayHeight(look.size).centerAnchors()

    /**
     * How big [pin] is drawn on [ui], in JourneyMap's units: a marker by that map's marker size, and on the minimap
     * smaller with distance, as big beside a head there as on Xaero's (in half units, as each change is a new picture); a head by that map's head size, a ping by the world map's head size.
     */
    private fun sizeOf(pin: Markers.Pin, ui: Context.UI): Double = when {
        pin is Markers.Point && ui == Context.UI.Minimap ->
            Math.round(2 * MARKER_SIZE * MinimapMarkers.scaleFor(pin) / MinimapMarkers.NEAREST * Config.minimapMarkerScale) / 2.0
        pin is Markers.Point -> MARKER_SIZE * Config.worldMapMarkerScale
        pin is Markers.Player && ui == Context.UI.Minimap -> HEAD_SIZE * Config.minimapHeadScale
        else -> HEAD_SIZE * Config.playerHeadScale
    }

    /** Markers whose icon has loaded since they were shown get it now, not at BlueMap's next refresh. */
    private fun giveIcons(api: IClientAPI) {
        val iterator = awaitingIcon.entries.iterator()
        while (iterator.hasNext()) {
            val (key, point) = iterator.next()
            val entry = shown[key]
            val look = entry?.look
            if (look == null) { iterator.remove(); continue }
            val picture = MapPins.picture(point) ?: continue
            restyle(api, entry, look.copy(picture = picture))
            iterator.remove()
        }
    }

    /** The Go to ring's picture: a dark edge, then the rainbow ([PinDrawing.rainbow]), see-through inside. Painted again each tick, so it flows. */
    //? if >=26.4 {
    /*// 26.4 has no DynamicTexture: the picture is kept here, and written again to the texture made from it.
    private val ringPixels by lazy { NativeImage(RING, RING, true) }

    private val ring: TextureResources by lazy {
        TextureResources.from2dImage({ "skysmapexposer go to ring" }, ringPixels).also {
            Minecraft.getInstance().textureManager.registerProvider(RING_ID, ExternalTextureProvider(it))
        }
    }
    *///?} else {
    private val ring: DynamicTexture by lazy {
        DynamicTexture({ "skysmapexposer go to ring" }, NativeImage(RING, RING, true)).also {
            Minecraft.getInstance().textureManager.register(RING_ID, it)
        }
    }
    //?}

    private val ringTexture: Identifier get() = ring.let { RING_ID }

    private fun paintRing() {
        //? if >=26.4 {
        /*val image = ringPixels
        *///?} else {
        val image = ring.pixels
        //?}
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
        //? if >=26.4 {
        /*image.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), ring.texture())
        *///?} else {
        ring.upload()
        //?}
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
        ModTexture("skysmapexposer dot", image).register(location)
        location
    }

    /** A beam's colour, paler towards the top ([PinDrawing.beamShare]); a pixel for each step. */
    private val beamTexture: Identifier by lazy {
        val image = NativeImage(1, PinDrawing.BEAM_STEPS, false)
        for (step in 0 until PinDrawing.BEAM_STEPS) image.setPixel(0, PinDrawing.BEAM_STEPS - 1 - step, PinDrawing.beamColour(PinDrawing.beamShare(step)))
        val location = Identifier.fromNamespaceAndPath("skysmapexposer", "journeymap_ping_beam")
        ModTexture("skysmapexposer ping beam", image).register(location)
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
    private const val BEAM_KIND = "beam|"

    /** How far a ping's beam rises above its head on each map, and how wide it is: as much beside a head as on Xaero's. */
    private const val BEAM = 58.0
    private const val MINIMAP_BEAM = 40.0
    private const val BEAM_WIDTH = 5.0
    private const val MARKER_SIZE = 16.0
    private const val HEAD_SIZE = 16.0
    /** Markers on the minimap are looked at again each time you have gone 32 blocks. */
    private const val NEAR_SHIFT = 5
    /** Moved less than this since the last tick (blocks): not drawn again. */
    private const val HEAD_STILL_BLOCKS = 0.02
    /** Between the top of a player's head and the middle of their name above it. */
    private const val LABEL_GAP = 7
    private const val MAX_STROKE = 8f

    private const val OUTLINE_ORDER = 100
    private const val POINT_ORDER = 200
    private const val PLAYER_ORDER = 300
    private const val PING_ORDER = 400
}
