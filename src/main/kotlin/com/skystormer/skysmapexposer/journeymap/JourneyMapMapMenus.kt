package com.skystormer.skysmapexposer.journeymap

import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapBiomes
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapPictures
import com.skystormer.skysmapexposer.waypoints.journeymap.JourneyMapWaypoints
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMenu
import com.skystormer.skysmapexposer.OtherDimensionCoords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.gui.MapPanels
import com.skystormer.skysmapexposer.gui.ShareScreen
import journeymap.api.v2.client.event.FullscreenRenderEvent
import journeymap.api.v2.client.event.PopupMenuEvent
import journeymap.api.v2.client.fullscreen.IFullscreen
import journeymap.api.v2.client.util.UIState
import journeymap.api.v2.common.Context
import journeymap.api.v2.common.event.FullscreenEventRegistry
import journeymap.client.ui.UIManager
import journeymap.client.ui.fullscreen.Fullscreen
import journeymap.client.ui.fullscreen.menu.FullScreenPopupMenu
import net.minecraft.core.BlockPos
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/**
 * This mod's parts of JourneyMap's full-screen map, the same as on Xaero's: the right-click entries
 * (Copy coordinates, Ping here, Players…), Go to from the player list, and the line under the top
 * of the map with the other dimension's coordinates of the block under the mouse and how preparing
 * the map is going.
 *
 * It keeps only the full-screen map last seen open and a Go to waiting for it (given up after
 * [MapAdapter.GIVE_UP_TICKS], as on Xaero's), let go of on leaving a world ([forget]).
 */
internal object JourneyMapMapMenus {

    /** The full-screen map, while it is open: JourneyMap hands it over with each event. */
    private var fullscreen: IFullscreen? = null

    /** A Go to waiting for the full-screen map to open, the dimension it is for, and the ticks it has waited. */
    private var pending: Pair<Int, Int>? = null
    private var pendingDimension: String? = null
    private var waited = 0

    /** Whether a Go to is still waiting for the map to open ([JourneyMapAdapter.goToUnderWay]). */
    val goingTo: Boolean get() = pending != null

    /**
     * The screen Go to was pressed on when the map was not open (the player list, with the settings
     * behind it), put back once the map Go to opened is closed; [backToShown] once that map is up.
     */
    private var backTo: Screen? = null
    private var backToShown = false

    /** Switches [map] to [dimension] if it is showing another ([JourneyMapDimension]). */
    private fun showIfOther(map: IFullscreen, dimension: String) {
        if (JourneyMapDimension.of(map.uiState) == dimension) return
        JourneyMapDimension.show(map, levelKey(dimension))
    }

    fun register() {
        FullscreenEventRegistry.FULLSCREEN_POPUP_MENU_EVENT.subscribe(JourneyMapAdapter.MOD_ID) { guard { menu(it) } }
        FullscreenEventRegistry.WAYPOINT_POPUP_MENU_EVENT.subscribe(JourneyMapAdapter.MOD_ID) { guard { waypointMenu(it) } }
        FullscreenEventRegistry.FULLSCREEN_RENDER_EVENT.subscribe(JourneyMapAdapter.MOD_ID) { guard { render(it) } }
        JourneyMapSelection.register()
        // This mod's panels, as on Xaero's world map; also while JourneyMap's right-click menu is open,
        // which is a screen of its own over the map, so they do not vanish under it: there drawn
        // under the menu (`PopupMenuMixin`), never over it.
        ScreenEvents.AFTER_INIT.register { _, screen, _, _ ->
            when (screen) {
                is Fullscreen -> guard { MapPanels.attachTo(screen) }
                is FullScreenPopupMenu -> guard { MapPanels.showUnder(screen) }
            }
        }
        FullscreenEventRegistry.ADDON_BUTTON_DISPLAY_EVENT.subscribe(JourneyMapAdapter.MOD_ID) { event ->
            guard {
                // Xaero's map has a dimension button of its own; this is JourneyMap's, at the end of the
                // top row ([JourneyMapToolbar]), or here in the side column if that hook could not apply.
                if (!JourneyMapToolbar.inTopRow) {
                    event.themeButtonDisplay.addThemeButton(Ui.text("skysmapexposer.menu.dimension"), JourneyMapToolbar.iconFor(event.fullscreen?.uiState?.dimension)) { event.fullscreen?.let(JourneyMapDimension::showNext) }
                        .setTooltip(Ui.text("skysmapexposer.menu.shows_next_overworld_nether"))
                }
            }
        }
    }

    fun forget() {
        fullscreen = null
        pending = null
        pendingDimension = null
        backTo = null
        backToShown = false
        JourneyMapSelection.forget()
        JourneyMapDimension.forget()
    }

    /**
     * Client thread, every tick: once you leave the map, it goes back to your own dimension, as
     * Xaero's does ([JourneyMapAdapter.onTheMap] says what counts as still on it). A Go to whose map
     * never opened is given up.
     */
    fun tick(client: Minecraft) {
        // The map Go to opened over another screen has closed: back to that screen.
        if (backTo != null && backToShown && client.gui.screen() == null) {
            val screen = backTo
            backTo = null
            Ui.open(screen)
        }
        if (pending != null && ++waited > MapAdapter.GIVE_UP_TICKS) {
            Log.warn("JourneyMap's full-screen map did not open in time, so Go to was given up")
            giveUp()
        }
        if (JourneyMapDimension.chosen == null) return
        if (JourneyMapAdapter.onTheMap(client.gui.screen()) || pending != null) return
        JourneyMapDimension.forget()
        // Coming back to your own dimension goes to you, as on Xaero's map.
        JourneyMapDimension.backToYou = true
    }

    /** A Go to whose map did not open: let go of, and the screen it was pressed on put back if nothing else is up. */
    private fun giveUp() {
        pending = null
        pendingDimension = null
        val screen = backTo
        backTo = null
        backToShown = false
        if (screen != null && Minecraft.getInstance().gui.screen() == null) Ui.open(screen)
    }

    /** Right-click on a waypoint: Share, for that one waypoint, to a player picked next, as from Share waypoints. */
    private fun waypointMenu(event: PopupMenuEvent.WaypointPopupMenuEvent) {
        val waypoint = event.waypoint ?: return
        val map = event.fullscreen ?: return
        val dimension = JourneyMapDimension.of(map.uiState) ?: return
        event.popupMenu.addMenuItem(Ui.text("skysmapexposer.menu.share")) {
            val shared = JourneyMapWaypoints.shareable(waypoint, dimension)
            Ui.open(ShareScreen.forWaypoint(map.screen, dimension, shared))
        }
    }

    /**
     * Right-click on the map: the block clicked on top, copied when clicked ([MenuLayout]'s "coords"),
     * then [MapMenu]'s entries. Without JourneyMap's block under the mouse ([blockAtMouse]) only the
     * top line is left out: each entry is made again for the block JourneyMap hands it when picked.
     */
    private fun menu(event: PopupMenuEvent) {
        if (event.layer != PopupMenuEvent.Layer.FULLSCREEN) return
        val map = event.fullscreen ?: return
        fullscreen = map
        val dimension = JourneyMapDimension.of(map.uiState)
        val menu = event.popupMenu
        JourneyMapMenuLayout.begin(map.screen)
        // As Xaero's: the area dragged over with the right button ([JourneyMapSelection]), and the biome JourneyMap knows under the click.
        // Where JourneyMap has mapped nothing its height is a stand-in, so none is shown or copied there.
        fun clickAt(at: BlockPos?) = MapMenu.Click(
            at?.x ?: 0, at?.let(::mappedHeight), at?.z ?: 0, dimension, JourneyMapSelection.area, at?.let { JourneyMapBiomes.biomeAt(map.uiState, it.x, it.z)?.biome },
        )
        val at = blockAtMouse(map)
        val click = clickAt(at)
        if (at != null) JourneyMapMenuLayout.item(menu, "coords", "§6X ${at.x}  Y ${click.y ?: "?"}  Z ${at.z}") { Ui.copy(at.x, click.y, at.z, dimension) }
        JourneyMapMenuLayout.add(menu, MapMenu.forMap(click), laidOut = true, again = if (at == null) { block -> MapMenu.forMap(clickAt(block)) } else null) { map.screen }
    }

    private fun render(event: FullscreenRenderEvent) {
        val map = event.fullscreen ?: return
        fullscreen = map
        JourneyMapToolbar.refresh()
        if (backTo != null) backToShown = true
        if (JourneyMapDimension.backToYou) {
            JourneyMapDimension.backToYou = false
            JourneyMapDimension.restore(map)
            Minecraft.getInstance().player?.let { map.centerOn(it.x, it.z) }
        }
        pending?.let { (x, z) ->
            pending = null
            pendingDimension?.let { showIfOther(map, it) }
            pendingDimension = null
            moveTo(map, x, z)
        }
        val below = listOfNotNull(blockAtMouse(map)?.let { OtherDimensionCoords.forWorldMap(it.x, it.z) }).filter { it.isNotBlank() }
        // JourneyMap's own label style draws in real pixels at its full-map font scale: the width the
        // line may take is measured at that size, so it is cut where it would really reach.
        val scales = if (map is Fullscreen) themedScales() else null
        val lineWidth = scales?.let { (factor, fontScale) -> (map.screen.width * factor / fontScale).toInt() } ?: map.screen.width
        val above = MapMenu.lines(lineWidth)
        JourneyMapSelection.draw(map, event.graphics)
        if (below.isEmpty() && above.isEmpty()) return
        val drawn = map is Fullscreen && scales != null && themedTry { drawThemed(map, event.graphics, above, below, scales) } != null
        if (!drawn) MapMenu.draw(event.graphics, below + above, map.screen.width / 2, LINES_TOP)
    }

    /**
     * JourneyMap's GUI scale factor and full-map font scale, as [drawThemed] draws at; null once this
     * JourneyMap has turned out to draw its labels differently, or with a font scale of nothing.
     */
    private fun themedScales(): Pair<Double, Double>? = if (!themed) null else themedTry {
        val factor = journeymap.client.ui.component.screens.JmUI.calculateScaleFactor()
        val fontScale = journeymap.client.JourneymapClient.getInstance().fullMapProperties.fontScale.get().toDouble()
        if (fontScale > 0) factor to fontScale else null
    }

    /** [block], or null after turning JourneyMap's own label style off for good (said once) if this JourneyMap lacks what it uses. */
    private inline fun <T> themedTry(block: () -> T?): T? = try {
        block()
    } catch (e: LinkageError) {
        themed = false
        Log.warn("This JourneyMap draws its labels differently; Map Exposer's lines go at the top of its map instead: {}", e.toString())
        null
    }

    /** Whether JourneyMap's own label drawing is there to use ([drawThemed]). */
    private var themed = true

    /**
     * Map Exposer's lines drawn as JourneyMap draws its own two, in its theme's label style and its
     * full-screen font size: [top] under its line beneath the top bar (you, your position, the
     * zoom), [bottom] over its line above the bottom bar (the block under the mouse), each stacked
     * away from it. Laid out the way JourneyMap lays out its own: in its scaled drawing space, a
     * toolbar margin from the bars.
     */
    private fun drawThemed(map: Fullscreen, graphics: net.minecraft.client.gui.GuiGraphicsExtractor, top: List<String>, bottom: List<String>, scales: Pair<Double, Double>) {
        val theme = journeymap.client.io.ThemeLoader.getCurrentTheme()
        val spec = theme.fullscreen.statusLabel
        val (factor, fontScale) = scales
        val margin = theme.container.toolbar.horizontal.margin * factor
        val font = Minecraft.getInstance().font
        // One of JourneyMap's labels, top to bottom (its text and padding), and a pixel between.
        val step = journeymap.client.render.draw.DrawUtil.getLabelHeight(font, spec.shadow) * fontScale + 1
        val middle = map.width / 2.0 * factor
        val buttons = map.isButtonsVisable
        val pose = graphics.pose()
        pose.pushMatrix()
        pose.scale((1 / factor).toFloat())
        try {
            fun label(text: String, y: Double, valign: journeymap.client.render.draw.DrawUtil.VAlign) =
                journeymap.client.render.draw.DrawUtil.drawLabel(
                    graphics, Component.literal(text), spec, middle, y, journeymap.client.render.draw.DrawUtil.HAlign.Center, valign, fontScale, 0.0,
                )
            // JourneyMap's own lines show only with its buttons; without them, ours go to the edges.
            var y = map.optionsToolbarBounds?.takeIf { buttons }?.let { it.maxY + margin + step } ?: margin
            for (line in top) {
                label(line, y, journeymap.client.render.draw.DrawUtil.VAlign.Below)
                y += step
            }
            y = map.menuToolbarBounds?.takeIf { buttons }?.let { it.minY - margin - step } ?: (map.height * factor - margin)
            for (line in bottom) {
                label(line, y, journeymap.client.render.draw.DrawUtil.VAlign.Above)
                y -= step
            }
        } finally {
            pose.popMatrix()
        }
    }

    /**
     * The blocks JourneyMap's full-screen map shows now, as left, top, right, bottom: its live centre
     * and, at its live zoom ([pixelsPerBlock]), the window's size. Null until the map has been seen open.
     */
    fun shownArea(state: UIState): DoubleArray? {
        val map = fullscreen ?: return null
        val pixels = pixelsPerBlock(state).takeIf { it > 0 } ?: return null
        val window = Minecraft.getInstance().window
        val halfWide = window.width / 2.0 / pixels
        val halfHigh = window.height / 2.0 / pixels
        val x = map.getCenterBlockX(false)
        val z = map.getCenterBlockZ(false)
        return doubleArrayOf(x - halfWide, z - halfHigh, x + halfWide, z + halfHigh)
    }

    /**
     * The blocks [ui]'s map shows now, as left, top, right, bottom: the full-screen map's live
     * view ([shownArea]), or the minimap's as it last drew ([JourneyMapPictures.area]). Null until
     * it has been seen.
     */
    fun areaOf(ui: Context.UI, state: UIState): DoubleArray? =
        if (ui == Context.UI.Fullscreen) shownArea(state) else JourneyMapPictures.area

    /**
     * Window pixels a block on the full-screen map, at the zoom it shows now. JourneyMap's [UIState]
     * keeps the zoom the map opened at (its block size is zoom / 512), so the live one is asked of
     * the map itself, falling back to [state]'s if that cannot be reached.
     */
    fun pixelsPerBlock(state: UIState): Double {
        val zoom = try {
            (fullscreen as? Fullscreen)?.zoom
        } catch (e: LinkageError) {
            null
        }
        return zoom?.takeIf { it > 0 }?.let { it / 512.0 } ?: state.blockSize
    }

    /**
     * [block]'s height as JourneyMap knows it, or null where it has mapped nothing: there its block
     * under the mouse carries a stand-in height, not the ground's.
     */
    private fun mappedHeight(block: BlockPos): Int? = try {
        block.y.takeIf { journeymap.client.data.DataCache.INSTANCE.getChunkMD(block) != null }
    } catch (e: LinkageError) {
        null
    }

    /** The block under the mouse on JourneyMap's full-screen map, as JourneyMap itself works it out. */
    private fun blockAtMouse(map: IFullscreen): BlockPos? = try {
        (map as? Fullscreen)?.blockAtMouse
    } catch (e: LinkageError) {
        null
    }

    /**
     * Moves the full-screen map to ([x], [z]) of [dimension]: back to the open map [from] if that
     * is it, otherwise opened (JourneyMap's own way of opening it) and moved once it is up.
     */
    fun goTo(dimension: String, x: Int, z: Int, from: Screen?): Boolean {
        val map = fullscreen
        if (map != null && from != null && from === map.screen) {
            // Not when it is up already: opened again, it would be laid out anew and its panels' lists go back to the top.
            if (Minecraft.getInstance().gui.screen() !== from) Ui.open(from)
            showIfOther(map, dimension)
            moveTo(map, x, z)
            return true
        }
        pending = x to z
        pendingDimension = dimension
        waited = 0
        // JourneyMap opens its map only with no other screen up, so whatever Go to was pressed on is
        // closed first, and put back when the map closes.
        val current = Minecraft.getInstance().gui.screen()
        if (current != null && current !is Fullscreen) {
            backTo = current
            backToShown = false
            Ui.open(null)
        }
        // Anything JourneyMap throws here is caught: it would otherwise reach the screen Go to was pressed on.
        return try {
            UIManager.INSTANCE.getOrOpenFullscreenMap()
            true
        } catch (e: Throwable) {
            Log.error("Could not open JourneyMap's full-screen map for Go to", e)
            giveUp()
            false
        }
    }

    /** Centres [map] on ([x], [z]) and zooms in to [MapAdapter.GO_TO_ZOOM], as Xaero's Go to does; a closer zoom is kept. */
    private fun moveTo(map: IFullscreen, x: Int, z: Int) {
        map.centerOn(x.toDouble(), z.toDouble())
        val state = map.uiState ?: return
        // JourneyMap doubles its zoom a step, up to its closest.
        repeat(ZOOM_STEPS) {
            if (pixelsPerBlock(state) >= MapAdapter.GO_TO_ZOOM) return
            map.zoomIn()
        }
    }

    private inline fun guard(block: () -> Unit) = Log.guarded("Something of this mod's on JourneyMap's map failed", block)

    /** Under JourneyMap's own line of where you are, at the top of the map. */
    private const val LINES_TOP = 70

    private const val ZOOM_STEPS = 8
}
