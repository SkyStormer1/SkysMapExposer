package com.skystormer.skysmapexposer.pins.xaero

import com.skystormer.skysmapexposer.waypoints.xaero.Waypoints
import com.skystormer.skysmapexposer.xaero.MapMenus
import com.skystormer.skysmapexposer.xaero.MapView
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PinDrawing
import com.skystormer.skysmapexposer.pins.PlayerMotion
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.fabricmc.loader.api.FabricLoader
import com.skystormer.skysmapexposer.gui.ShareScreen
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.util.Util
import xaero.lib.client.graphics.XaeroBufferProvider
import xaero.lib.client.gui.widget.Tooltip
import xaero.map.WorldMapSession
import xaero.map.element.MapElementGraphics
import xaero.map.element.render.ElementReader
import xaero.map.element.render.ElementRenderInfo
import xaero.map.element.render.ElementRenderLocation
import xaero.map.element.render.ElementRenderProvider
import xaero.map.element.render.ElementRenderer
import xaero.map.graphics.CustomRenderTypes
import xaero.map.graphics.renderer.multitexture.MultiTextureRenderTypeRenderer
import xaero.map.graphics.renderer.multitexture.MultiTextureRenderTypeRendererProvider
import xaero.map.gui.IRightClickableElement
import xaero.map.gui.dropdown.rightclick.RightClickOption
import java.awt.Color
import kotlin.math.floor

/**
 * BlueMap's markers and players as pins on Xaero's world map, through Xaero's own element system —
 * the one its waypoints and tracked players use — so they can be hovered for their name and
 * right-clicked like anything else on the map. They are drawn only on the world map (and, from
 * [MinimapMarkerElements], on the minimap), never in the world.
 */
object MarkerElements {

    /** What the world map's pins need between [ElementRenderer.preRender] and `postRender`. */
    class Context(
        /** Players' and pings' heads, or BlueMap's markers: the two are separate renderers, so the heads can go on top. */
        val players: Boolean,
    ) {
        /** What this frame draws; [Provider.end] empties it, and [Provider.begin] sets it again from [filtered]. */
        var pins: List<Markers.Pin> = emptyList()
        /** This renderer's share of [pinsFrom], kept across frames so it is filtered only when that changes. */
        var filtered: List<Markers.Pin> = emptyList()
        /** The list [filtered] was made from. */
        var pinsFrom: List<Markers.Pin>? = null
        var next = 0
        var iconRenderer: MultiTextureRenderTypeRenderer? = null
    }

    /** The dimension Xaero's world map is showing, which need not be the one you are standing in. */
    fun worldMapDimension(): String? =
        WorldMapSession.getCurrentSession()?.mapProcessor?.mapWorld?.currentDimension?.dimId?.identifier()?.toString()

    /**
     * The pins for the dimension Xaero's world map is showing, or none. The minimap uses these too:
     * Xaero draws its minimap terrain from the same `currentDimension`, so the pins follow it
     * rather than the dimension you happen to be standing in.
     */
    fun pinsForWorldMap(): List<Markers.Pin> = MapPins.pinsFor(worldMapDimension())

    /** Coordinate [axis] (0 x, 1 y, 2 z) to draw [pin] at: a player where [PlayerMotion] puts them, anything else where it is. */
    fun at(pin: Markers.Pin, partialTicks: Float, axis: Int): Double =
        if (pin is Markers.Player) {
            PlayerMotion.position(pin, worldMapDimension(), partialTicks)[axis]
        } else {
            when (axis) {
                0 -> pin.x
                1 -> pin.y
                else -> pin.z
            }
        }

    class Provider : ElementRenderProvider<Markers.Pin, Context>() {
        override fun begin(location: ElementRenderLocation, context: Context) {
            if (location != ElementRenderLocation.WORLD_MAP) {
                context.filtered = emptyList()
                context.pinsFrom = null
            } else {
                val all = pinsForWorldMap()
                if (all !== context.pinsFrom) {
                    context.filtered = all.filter { (it !is Markers.Point) == context.players }
                    context.pinsFrom = all
                }
            }
            context.pins = context.filtered
            context.next = 0
        }

        override fun hasNext(location: ElementRenderLocation, context: Context): Boolean = context.next < context.pins.size

        override fun getNext(location: ElementRenderLocation, context: Context): Markers.Pin = context.pins[context.next++]

        override fun end(location: ElementRenderLocation, context: Context) {
            context.pins = emptyList()
        }
    }

    class Reader : ElementReader<Markers.Pin, Context, Renderer>() {
        override fun isHidden(pin: Markers.Pin, context: Context): Boolean = false
        override fun getRenderX(pin: Markers.Pin, context: Context, partialTicks: Float): Double = at(pin, partialTicks, 0)
        override fun getRenderZ(pin: Markers.Pin, context: Context, partialTicks: Float): Double = at(pin, partialTicks, 2)
        override fun getRenderY(pin: Markers.Pin, context: Context, partialTicks: Float): Double = at(pin, partialTicks, 1)
        override fun hasYCoordinate(): Boolean = true
        // Xaero only hovers, labels and right-clicks elements that say they can be; the default is no.
        override fun isInteractable(location: ElementRenderLocation, pin: Markers.Pin): Boolean =
            location == ElementRenderLocation.WORLD_MAP
        override fun getInteractionBoxLeft(pin: Markers.Pin, context: Context, partialTicks: Float): Int = -halfOf(pin)
        override fun getInteractionBoxRight(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin)
        override fun getInteractionBoxTop(pin: Markers.Pin, context: Context, partialTicks: Float): Int = -halfOf(pin)
        override fun getInteractionBoxBottom(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin)
        override fun getRenderBoxLeft(pin: Markers.Pin, context: Context, partialTicks: Float): Int = -halfOf(pin) - 1
        override fun getRenderBoxRight(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin) + 1
        // A ping's beam rises out of its box, and has to stay drawn with its top in the box's reach.
        override fun getRenderBoxTop(pin: Markers.Pin, context: Context, partialTicks: Float): Int =
            -halfOf(pin) - 1 - if (pin is Markers.Ping) BEAM_HEIGHT else 0
        override fun getRenderBoxBottom(pin: Markers.Pin, context: Context, partialTicks: Float): Int = halfOf(pin) + 1
        override fun getLeftSideLength(pin: Markers.Pin, minecraft: Minecraft): Int = minecraft.font.width(pin.label) + 9
        override fun getMenuName(pin: Markers.Pin): String = pin.label
        override fun getFilterName(pin: Markers.Pin): String = pin.label
        override fun getMenuTextFillLeftPadding(pin: Markers.Pin): Int = 0
        override fun getRightClickTitleBackgroundColor(pin: Markers.Pin): Int = TITLE_BACKGROUND
        override fun shouldScaleBoxWithOptionalScale(): Boolean = true
        override fun isRightClickValid(pin: Markers.Pin): Boolean = true

        override fun getTooltip(pin: Markers.Pin, context: Context, overMenu: Boolean): Tooltip = Tooltip(describe(pin))

        override fun getRightClickOptions(pin: Markers.Pin, target: IRightClickableElement): ArrayList<RightClickOption> {
            val options = ArrayList<RightClickOption>()
            options.add(object : RightClickOption(pin.label, 0, target) {
                override fun onAction(screen: net.minecraft.client.gui.screens.Screen) {}
            })
            if (pin is Markers.Player) {
                val locks = Session.current?.locks
                val locked = locks?.isLocked(pin.uuid) == true
                options.add(
                    MapMenus.option(if (locked) Ui.text("skysmapexposer.xaero.unlock", pin.label) else Ui.text("skysmapexposer.xaero.lock_on", pin.label), options.size, target) {
                        LockedPlayers.toggle(pin)
                    }.setActive(locks != null)
                )
                val trusted = PlayerPings.isTrusted(pin.uuid)
                options.add(
                    MapMenus.option(if (trusted) Ui.text("skysmapexposer.xaero.stop_trusting") else Ui.text("skysmapexposer.xaero.trust_for_pings"), options.size, target) {
                        PlayerPings.setTrusted(pin.uuid, !trusted)
                    }
                )
                if (trusted) {
                    val pinged = PlayerPings.isPingedTo(pin.uuid)
                    options.add(
                        MapMenus.option(if (pinged) Ui.text("skysmapexposer.xaero.stop_sending_pings") else Ui.text("skysmapexposer.xaero.send_my_pings"), options.size, target) {
                            PlayerPings.setPingedTo(pin.uuid, !pinged)
                        }
                    )
                }
            }
            options.add(
                MapMenus.option(Ui.text("skysmapexposer.xaero.save_as_waypoint"), options.size, target) { Waypoints.save(pin) }
                    .setActive(Waypoints.available())
            )
            options.add(
                MapMenus.option(Ui.text("skysmapexposer.xaero.set_temporary_waypoint"), options.size, target) { Waypoints.setTemporary(pin) }
                    .setActive(Waypoints.available())
            )
            // Pins are read from the BlueMap of the dimension the map is showing, so that is the
            // dimension their coordinates are in.
            options.add(
                MapMenus.option(Ui.text("skysmapexposer.xaero.copy_coordinates"), options.size, target) {
                    Ui.copy(pin.x, pin.y, pin.z, worldMapDimension(), pin.label)
                }
            )
            worldMapDimension()?.let { dimension ->
                options.add(MapMenus.option(Ui.text("skysmapexposer.xaero.share"), options.size, target) { parent -> Ui.open(ShareScreen.forPin(parent, dimension, pin)) })
            }
            if (FabricLoader.getInstance().isModLoaded("skysmapshapes")) {
                options.add(MapMenus.option(Ui.text("skysmapexposer.xaero.add_shape_here"), options.size, target) { addShape(pin) })
            }
            return options
        }
    }

    /**
     * Sky's Map Shapes' add window, for a shape centred on [pin] and named after it, in the
     * dimension the map is showing. Found by name, so that mod is never needed to build or run this one.
     */
    private fun addShape(pin: Markers.Pin) {
        val say = { message: String -> Minecraft.getInstance().player?.sendOverlayMessage(Component.literal(message)) }
        try {
            val dimension = worldMapDimension() ?: return
            val opened = Class.forName("com.skystormer.skysmapshapes.ShapesApi")
                .getMethod("openNewShape", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
                .invoke(null, dimension, floor(pin.x).toInt(), floor(pin.y).toInt(), floor(pin.z).toInt(), pin.label) as Boolean
            if (!opened) say(Ui.text("skysmapexposer.xaero.skys_map_shapes_could"))
        } catch (e: Throwable) {
            Log.error("Could not open Sky's Map Shapes for ${pin.label}", e)
            say(Ui.text("skysmapexposer.xaero.this_needs_newer_skys"))
        }
    }

    class Renderer(context: Context, provider: Provider, reader: Reader) :
        ElementRenderer<Markers.Pin, Context, Renderer>(context, provider, reader) {

        // Xaero renders elements in two passes, shadows first ("pre"); both go through here.
        override fun shouldRender(location: ElementRenderLocation, pre: Boolean): Boolean =
            location == ElementRenderLocation.WORLD_MAP && (Config.showMarkers || Config.showPlayers || PlayerPings.showing)

        /**
         * Xaero divides an element's position by the dimension scale, because its own waypoints are
         * stored in the coordinates of the dimension you are standing in and have to be converted
         * to the one the map is showing. These pins are already read from the BlueMap of the
         * dimension being shown, so there is nothing to convert — and letting Xaero convert them
         * anyway threw every marker and head eight times too far out whenever the map was switched
         * to a dimension other than the one you were in.
         */
        override fun shouldBeDimScaled(): Boolean = false

        /**
         * Xaero draws its renderers from the lowest order up and hovers the last one drawn under
         * the mouse. Its own waypoints and tracked players are 200, so at the default 0 they sat on
         * top of players' heads and took the right-click meant for locking on. Heads go above them;
         * BlueMap's markers stay below, so your own waypoints still win over those.
         */
        override fun getOrder(): Int = if (context.players) 300 else 0

        override fun preRender(info: ElementRenderInfo, buffers: XaeroBufferProvider, renderers: MultiTextureRenderTypeRendererProvider, pre: Boolean) {
            context.iconRenderer = renderers.getRenderer(CustomRenderTypes.GUI_NEAREST)
        }

        override fun postRender(info: ElementRenderInfo, buffers: XaeroBufferProvider, renderers: MultiTextureRenderTypeRendererProvider, pre: Boolean) {
            context.iconRenderer?.let(renderers::draw)
            context.iconRenderer = null
            buffers.endBatch()
        }

        override fun renderElementShadow(
            pin: Markers.Pin, hovered: Boolean, scale: Float, partialX: Double, partialY: Double,
            info: ElementRenderInfo, graphics: MapElementGraphics, buffers: XaeroBufferProvider, renderers: MultiTextureRenderTypeRendererProvider,
        ) {
        }

        override fun renderElement(
            pin: Markers.Pin, hovered: Boolean, depth: Double, scale: Float, partialX: Double, partialY: Double,
            info: ElementRenderInfo, graphics: MapElementGraphics, buffers: XaeroBufferProvider, renderers: MultiTextureRenderTypeRendererProvider,
        ): Boolean {
            val pose = graphics.pose()
            pose.pushPose()
            pose.translate(partialX, partialY, 0.0)
            pose.scale(scale, scale, 1f)
            val half = halfOf(pin)
            val icon = iconFor(pin)
            // Drawn first and a little bigger than the face, which is batched and lands on top.
            if (pin is Markers.Player && pin.uuid == MapView.highlighted) rainbowOutline(graphics, half)
            if (pin is Markers.Ping) PinDrawing.beam(pin, half, BEAM_HEIGHT) { x1, y1, x2, y2, colour -> graphics.fill(x1, y1, x2, y2, colour) }
            val renderer = context.iconRenderer
            if (icon != null && renderer != null) {
                PinDrawing.quad(renderer.begin(icon.view), pose.last().pose(), icon, sizeOf(pin))
            } else {
                graphics.fill(-half + 2, -half + 2, half - 2, half - 2, 0xFF000000.toInt())
                graphics.fill(-half + 3, -half + 3, half - 3, half - 3, dotColour(pin))
            }
            if (hovered) {
                val font = Minecraft.getInstance().font
                val width = font.width(pin.label)
                graphics.fill(-width / 2 - 2, -half - 12, width / 2 + 2, -half - 1, 0x99000000.toInt())
                graphics.drawCenteredString(font, pin.label, 0, -half - 10, 0xFFFFFFFF.toInt())
            }
            pose.popPose()
            return true
        }
    }

    /**
     * A ring [OUTLINE] wide around a square of half-size [half], in small pieces whose colours run
     * through the rainbow around it and drift with time, so the ring looks like it is flowing.
     */
    private fun rainbowOutline(graphics: MapElementGraphics, half: Int) {
        val outer = half + OUTLINE
        val side = outer * 2
        val pieces = maxOf(4, side / 2)
        val shift = (Util.getMillis() % WAVE_MILLIS) / WAVE_MILLIS.toFloat()
        // A thin dark edge round the ring, so it reads over light and dark map alike. Only round
        // the face, never across it: Xaero may flush these after the face is drawn.
        graphics.fill(-outer - 1, -outer - 1, outer + 1, -half, OUTLINE_EDGE)
        graphics.fill(-outer - 1, half, outer + 1, outer + 1, OUTLINE_EDGE)
        graphics.fill(-outer - 1, -half, -half, half, OUTLINE_EDGE)
        graphics.fill(half, -half, outer + 1, half, OUTLINE_EDGE)
        // Clockwise from the top-left corner. Each side carries on a quarter of the way round the
        // colour wheel from where the last one ended, so the hues flow unbroken round the ring.
        for (i in 0 until pieces) {
            val start = -outer + side * i / pieces
            val end = -outer + side * (i + 1) / pieces
            fun hue(sideIndex: Int): Int {
                val around = (sideIndex + i / pieces.toFloat()) / 4f
                return Color.HSBtoRGB((around - shift + 1f) % 1f, OUTLINE_SATURATION, 1f)
            }
            graphics.fill(start, -outer, end, -outer + OUTLINE, hue(0))
            graphics.fill(outer - OUTLINE, start, outer, end, hue(1))
            graphics.fill(-end, outer - OUTLINE, -start, outer, hue(2))
            graphics.fill(-outer, -end, -outer + OUTLINE, -start, hue(3))
        }
    }

    /** Registers with Xaero's world map. Safe to call again; does nothing once done. */
    fun register(): Boolean {
        val handler = xaero.map.WorldMap.mapElementRenderHandler ?: return false
        handler.add(Renderer(Context(players = false), Provider(), Reader()))
        handler.add(Renderer(Context(players = true), Provider(), Reader()))
        return true
    }

    fun describe(pin: Markers.Pin): Component = when (pin) {
        is Markers.Point -> Component.literal(pin.label).append(
            Component.translatable("skysmapexposer.xaero.right_click_save_as", pin.set, pin.x.toInt(), pin.y.toInt(), pin.z.toInt())
                .withStyle { it.withColor(0xAAAAAA) }
        )
        is Markers.Player -> Component.literal(pin.label).append(
            Component.literal(
                Ui.text("skysmapexposer.xaero.player", pin.x.toInt(), pin.y.toInt(), pin.z.toInt()) +
                    if (LockedPlayers.isLocked(pin.uuid)) Ui.text("skysmapexposer.xaero.locked_on_right_click") else Ui.text("skysmapexposer.xaero.right_click_lock_on")
            ).withStyle { it.withColor(0xAAAAAA) }
        )
        is Markers.Ping -> Component.literal(pin.label).append(
            // A ping's pin stands on the block pinged, which is the height chat gave.
            Component.translatable("skysmapexposer.xaero.ping_right_click_save", pin.x.toInt(), pin.y.toInt() - 1, pin.z.toInt())
                .withStyle { it.withColor(0xAAAAAA) }
        )
    }

    /** A pin's picture: the BlueMap icon for a marker, the face from the skin for a player. */
    fun iconFor(pin: Markers.Pin): PinDrawing.Icon? = when (pin) {
        is Markers.Point -> Session.current?.markers?.icon(pin.icon)?.let { (view, width, height) ->
            PinDrawing.Icon(view, 0f, 0f, 1f, 1f, width, height)
        }
        is Markers.Player -> Session.current?.markers?.playerIconDrawing(pin) ?: PinDrawing.face(pin.uuid)
        is Markers.Ping -> PinDrawing.face(pin.uuid)
    }

    fun dotColour(pin: Markers.Pin): Int = when (pin) {
        is Markers.Player, is Markers.Ping -> 0xFFFFFFFF.toInt()
        is Markers.Point -> 0xFF55FFFF.toInt()
    }

    /**
     * How big a pin is drawn on the world map, in the element's units: players' faces start at 20,
     * markers at 12, each times its own size setting.
     */
    fun sizeOf(pin: Markers.Pin): Float =
        if (pin is Markers.Point) 12f * Config.worldMapMarkerScale else 20f * Config.playerHeadScale

    fun halfOf(pin: Markers.Pin): Int = (sizeOf(pin) / 2).toInt().coerceAtLeast(2)

    const val HALF = 6
    /** How far a ping's beam rises above its head on the world map, in the element's units. */
    private const val BEAM_HEIGHT = 72
    private const val OUTLINE = 2
    private const val OUTLINE_EDGE = 0xFF000000.toInt()
    private const val OUTLINE_SATURATION = 0.8f
    /** How long the rainbow takes to go once round the outline. */
    private const val WAVE_MILLIS = 1500L
    private const val TITLE_BACKGROUND = 0xFF2A4A6A.toInt()
}
