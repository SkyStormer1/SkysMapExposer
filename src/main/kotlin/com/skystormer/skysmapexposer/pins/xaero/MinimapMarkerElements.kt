package com.skystormer.skysmapexposer.pins.xaero

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PinDrawing
import com.skystormer.skysmapexposer.pins.PlayerPings
import net.minecraft.client.Minecraft
import xaero.common.HudMod
import xaero.common.graphics.CustomRenderTypes
import xaero.common.graphics.renderer.multitexture.MultiTextureRenderTypeRenderer
import xaero.common.graphics.renderer.multitexture.MultiTextureRenderTypeRendererProvider
import xaero.hud.minimap.element.render.MinimapElementGraphics
import xaero.hud.minimap.element.render.MinimapElementReader
import xaero.hud.minimap.element.render.MinimapElementRenderInfo
import xaero.hud.minimap.element.render.MinimapElementRenderLocation
import xaero.hud.minimap.element.render.MinimapElementRenderProvider
import xaero.hud.minimap.element.render.MinimapElementRenderer
import xaero.lib.client.graphics.XaeroBufferProvider

/**
 * BlueMap's markers and players on Xaero's minimap, through the minimap's own element system, drawn
 * over the minimap the way its waypoints are.
 *
 * Markers within [Config.minimapShrinkChunks] are shown, smaller the further away they are, so a
 * server's hundreds of markers do not crowd the minimap's edge.
 *
 * Players come from BlueMap, which knows where everyone is, so a zoomed out minimap keeps showing
 * them after they leave your render distance and Xaero's own radar loses them. Which ones appear is
 * [Config.minimapPlayers], and they keep their size at any distance, because a head shrunk to a few
 * pixels tells you nothing. An ordinary one is drawn only while it falls inside the minimap, so the
 * whole server is not stacked around the edge; one you have locked on to is pinned to the edge like
 * a waypoint, so you can always see which way they are. So is a ping ([PlayerPings]) while it flashes.
 *
 * Only touched when Xaero's Minimap is installed.
 */
object MinimapMarkerElements {

    class Context {
        var pins: List<Markers.Pin> = emptyList()
        var next = 0
        var iconRenderer: MultiTextureRenderTypeRenderer? = null
    }

    class Provider : MinimapElementRenderProvider<Markers.Pin, Context>() {
        override fun begin(location: MinimapElementRenderLocation, context: Context) {
            // The same dimension Xaero's own minimap terrain uses, which is the world map's
            // current one rather than the one you are standing in: that is what MinimapOverlay
            // draws under these pins, so following anything else would put them out of step.
            val showPlayers = playersShown()
            val all = MarkerElements.pinsForWorldMap(showPlayers, Config.filterMinimap)
            val now = System.currentTimeMillis()
            // Which are in range changes as you move, so they are looked at again each second, and at
            // once when the pins change; not every frame.
            if (all !== shownFrom || showPlayers != showedPlayers || now - shownAt >= REFILTER_MS) {
                shown = all.filter(::shows)
                shownFrom = all
                shownAt = now
                showedPlayers = showPlayers
            }
            context.pins = shown
            context.next = 0
        }

        private var shown: List<Markers.Pin> = emptyList()
        private var shownFrom: List<Markers.Pin>? = null
        private var shownAt = 0L
        private var showedPlayers = false

        override fun hasNext(location: MinimapElementRenderLocation, context: Context): Boolean = context.next < context.pins.size

        override fun getNext(location: MinimapElementRenderLocation, context: Context): Markers.Pin = context.pins[context.next++]

        override fun end(location: MinimapElementRenderLocation, context: Context) {
            context.pins = emptyList()
        }
    }

    class Reader : MinimapElementReader<Markers.Pin, Context>() {
        override fun isHidden(pin: Markers.Pin, context: Context): Boolean = false
        override fun getRenderX(pin: Markers.Pin, context: Context, partialTicks: Float): Double = MarkerElements.at(pin, partialTicks, 0)
        override fun getRenderY(pin: Markers.Pin, context: Context, partialTicks: Float): Double = MarkerElements.at(pin, partialTicks, 1)
        override fun getRenderZ(pin: Markers.Pin, context: Context, partialTicks: Float): Double = MarkerElements.at(pin, partialTicks, 2)
        override fun getInteractionBoxLeft(pin: Markers.Pin, context: Context, partialTicks: Float): Int = -halfOf(pin)
        override fun getInteractionBoxRight(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin)
        override fun getInteractionBoxTop(pin: Markers.Pin, context: Context, partialTicks: Float): Int = -halfOf(pin)
        override fun getInteractionBoxBottom(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin)
        override fun getRenderBoxLeft(pin: Markers.Pin, context: Context, partialTicks: Float): Int = -halfOf(pin)
        override fun getRenderBoxRight(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin)
        override fun getRenderBoxTop(pin: Markers.Pin, context: Context, partialTicks: Float): Int =
            -halfOf(pin) - if (pin is Markers.Ping) (BEAM_HEIGHT * sizeOf(pin)).toInt() else 0
        override fun getRenderBoxBottom(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin)
        override fun getLeftSideLength(pin: Markers.Pin, minecraft: Minecraft): Int = minecraft.font.width(pin.label) + 9
        override fun getMenuName(pin: Markers.Pin): String = pin.label
        override fun getFilterName(pin: Markers.Pin): String = pin.label
        override fun getMenuTextFillLeftPadding(pin: Markers.Pin): Int = 0
        override fun getRightClickTitleBackgroundColor(pin: Markers.Pin): Int = 0xFF2A4A6A.toInt()
        override fun shouldScaleBoxWithOptionalScale(): Boolean = true
    }

    class Renderer(reader: Reader, provider: Provider, context: Context) :
        MinimapElementRenderer<Markers.Pin, Context>(reader, provider, context) {

        override fun shouldRender(location: MinimapElementRenderLocation): Boolean =
            (Config.showMarkers || playersShown() || PlayerPings.showing) &&
                (location == MinimapElementRenderLocation.OVER_MINIMAP || location == MinimapElementRenderLocation.IN_MINIMAP)

        override fun preRender(info: MinimapElementRenderInfo, buffers: XaeroBufferProvider, renderers: MultiTextureRenderTypeRendererProvider) {
            context.iconRenderer = renderers.getRenderer(CustomRenderTypes.GUI_NEAREST)
        }

        override fun postRender(info: MinimapElementRenderInfo, buffers: XaeroBufferProvider, renderers: MultiTextureRenderTypeRendererProvider) {
            context.iconRenderer?.let(renderers::draw)
            context.iconRenderer = null
            buffers.endBatch()
        }

        override fun renderElement(
            pin: Markers.Pin, highlighted: Boolean, outOfBounds: Boolean, depth: Double, scale: Float,
            partialX: Double, partialY: Double, info: MinimapElementRenderInfo, graphics: MinimapElementGraphics, buffers: XaeroBufferProvider,
        ): Boolean {
            // Xaero pins whatever falls outside the minimap to its edge. Only a locked player earns
            // that; the rest would ring the minimap with the whole server.
            if (outOfBounds && pin is Markers.Player && !LockedPlayers.isLocked(pin.uuid)) return false
            val pose = graphics.pose()
            pose.pushPose()
            pose.translate(partialX, partialY, 0.0)
            val size = sizeOf(pin)
            pose.scale(scale * size, scale * size, 1f)
            if (pin is Markers.Ping) PinDrawing.beam(pin, HALF, BEAM_HEIGHT) { x1, y1, x2, y2, colour -> graphics.fill(x1, y1, x2, y2, colour) }
            val icon = MarkerElements.iconFor(pin)
            val renderer = context.iconRenderer
            if (icon != null && renderer != null) {
                PinDrawing.quad(renderer.begin(icon.view), pose.last().pose(), icon, 12f)
            } else {
                graphics.fill(-HALF + 2, -HALF + 2, HALF - 2, HALF - 2, 0xFF000000.toInt())
                graphics.fill(-HALF + 3, -HALF + 3, HALF - 3, HALF - 3, MarkerElements.dotColour(pin))
            }
            pose.popPose()
            return true
        }
    }

    /** Whether the minimap is showing any players at all at the moment. */
    fun playersShown(): Boolean = Config.showPlayers && Config.minimapPlayers != Config.MinimapPlayers.OFF

    /** Whether a head is drawn for the player [uuid] at [location], so Xaero's own icon for them is left off ([MapPins.drawsPlayer]). */
    @JvmStatic
    fun drawsPlayerOn(location: MinimapElementRenderLocation, uuid: java.util.UUID): Boolean {
        val minimap = when (location) {
            MinimapElementRenderLocation.IN_MINIMAP, MinimapElementRenderLocation.OVER_MINIMAP -> true
            MinimapElementRenderLocation.WORLD_MAP, MinimapElementRenderLocation.WORLD_MAP_MENU -> false
            else -> return false
        }
        return MapPins.drawsPlayer(MarkerElements.worldMapDimension(), minimap, uuid)
    }

    /** Whether [pin] belongs on the minimap: a nearby marker, a mirrored player, or a ping. */
    fun shows(pin: Markers.Pin): Boolean = when (pin) {
        is Markers.Point -> Config.showMarkers && inRange(pin)
        is Markers.Player -> playersShown()
        is Markers.Ping -> true
    }

    /**
     * How big a pin is drawn on the minimap, as a multiple of its world map size. Markers shrink
     * with distance; players keep their size, since the point of them is to be read far away.
     */
    fun sizeOf(pin: Markers.Pin): Float = when (pin) {
        is Markers.Player, is Markers.Ping -> PLAYER * Config.minimapHeadScale
        is Markers.Point -> scaleFor(pin) * Config.minimapMarkerScale
    }

    /** Half a pin's box, in the element's own units, matching what [sizeOf] will draw. */
    private fun halfOf(pin: Markers.Pin): Int = (HALF * sizeOf(pin)).toInt().coerceAtLeast(2)

    /**
     * How far from you, in blocks, a marker is. Asked a dozen times per pin per frame (each box edge
     * goes through [sizeOf]), so a plain square root rather than the slower, overflow-safe `hypot`.
     */
    private fun distanceTo(pin: Markers.Pin): Double? {
        val player = Minecraft.getInstance().player ?: return null
        val dx = pin.x - player.x
        val dz = pin.z - player.z
        return Math.sqrt(dx * dx + dz * dz)
    }

    /** Whether a marker is close enough to show on the minimap at all: within [Config.minimapShrinkChunks]. */
    fun inRange(pin: Markers.Pin): Boolean {
        val distance = distanceTo(pin) ?: return true
        return distance <= Config.minimapShrinkChunks * 16.0
    }

    /**
     * How big a marker is drawn on the minimap, inside it or pinned to its edge alike: largest
     * ([NEAREST]) when you are standing on it, then only smaller with distance, down to [FARTHEST]
     * at [Config.minimapShrinkChunks]. Beyond that it is not shown ([inRange]).
     */
    fun scaleFor(pin: Markers.Pin): Float {
        val distance = distanceTo(pin) ?: return NEAREST
        val t = (distance / (Config.minimapShrinkChunks * 16.0)).coerceIn(0.0, 1.0).toFloat()
        return NEAREST + t * (FARTHEST - NEAREST)
    }

    /** A marker's size when you are standing on it, relative to the world map's. */
    const val NEAREST = 0.5f

    /** A marker's size at the edge of its range, relative to the world map's. */
    const val FARTHEST = 0.2f

    /** A player's head on the minimap, relative to the world map's, at any distance. */
    const val PLAYER = 0.5f

    fun register(): Boolean {
        val handler = HudMod.INSTANCE?.minimap?.overMapRendererHandler ?: return false
        handler.add(Renderer(Reader(), Provider(), Context()))
        return true
    }

    private const val HALF = MarkerElements.HALF

    /** How far a ping's beam rises above its head, before a pin's size is applied. */
    private const val BEAM_HEIGHT = 40

    /** How often the minimap looks again at which pins are in range. */
    private const val REFILTER_MS = 1_000L
}
