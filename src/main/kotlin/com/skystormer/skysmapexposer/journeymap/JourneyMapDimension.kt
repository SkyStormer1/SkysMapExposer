package com.skystormer.skysmapexposer.journeymap

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.Ui
import journeymap.client.ui.UIManager
import journeymap.client.ui.fullscreen.Fullscreen
import net.minecraft.client.gui.screens.Screen
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.overlay.SeaFloor
import journeymap.api.v2.client.fullscreen.IFullscreen
import journeymap.api.v2.client.util.UIState
import journeymap.api.v2.common.Context
import net.minecraft.client.Minecraft
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level

/**
 * Showing another dimension on JourneyMap's full-screen map, as Xaero's own dimension button does
 * on its map: picked here, kept through JourneyMap's refreshes by `MapStateMixin`, and put back to
 * yours once you leave the map, as on Xaero's.
 */
object JourneyMapDimension {

    /** The dimension the full-screen map is switched to, or null for the one you are in. */
    @Volatile
    var chosen: ResourceKey<Level>? = null
        private set

    /**
     * The dimension the full-screen map shows: the one picked ([chosen]), else yours, which it opens
     * on. What the rest of the mod is told ([JourneyMapAdapter.shownDimension]): unlike JourneyMap's
     * own account of a map ([of]), it holds while the map is closed for a moment (its right-click
     * menu, the player list).
     */
    fun shown(): ResourceKey<Level>? = chosen ?: Minecraft.getInstance().level?.dimension()

    /** The dimension one of JourneyMap's maps shows by its own account, [state], as an id; null if it does not say. */
    fun of(state: UIState?): String? = state?.dimension?.identifier()?.toString()

    /** For `MapStateMixin`: the dimension JourneyMap's full-screen map should keep showing. */
    @JvmStatic
    fun keep(actual: ResourceKey<Level>): ResourceKey<Level> = chosen ?: actual

    /** Whether the full-screen map shows a dimension other than the one you are in: your arrow and radar are left off it. */
    @JvmStatic
    fun showingOther(): Boolean {
        val picked = chosen ?: return false
        return picked != Minecraft.getInstance().level?.dimension()
    }

    /**
     * For `FullscreenSelfMixin`: how far out your arrow goes on the other dimension's map shown
     * ([WaypointRules.arrowScale]), or null to leave it off. JourneyMap places it at your own
     * coordinates whatever the map shows, so they are scaled by this first.
     */
    @JvmStatic
    fun arrowScale(): Double? {
        val shown = chosen ?: return null
        return WaypointRules.arrowScale(Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf), shown.identifier().toString())
    }

    /** How deep the render thread is in JourneyMap's work for the full-screen map: drawing it, its Chat Position key. */
    private var shownDepth = 0

    /** For `FullscreenShownMixin`: entering and leaving that work. */
    @JvmStatic
    fun enterShown() {
        shownDepth++
    }

    @JvmStatic
    fun leaveShown() {
        if (shownDepth > 0) shownDepth--
    }

    /**
     * The dimension the full-screen map shows while JourneyMap draws it or writes its Chat Position,
     * if another than yours; else null. There, waypoints go by it rather than by where you are
     * (`WaypointShownMixin`, `WaypointScaleMixin`): which waypoints show, and at whose scale.
     */
    @JvmStatic
    fun shownForWaypoints(): ResourceKey<Level>? {
        val minecraft = Minecraft.getInstance()
        if (!minecraft.isSameThread) return null
        scaleOf?.let { return it }
        // JourneyMap's waypoint editor, opened from the map, edits a waypoint of the dimension shown.
        if (shownDepth == 0 && minecraft.gui.screen()?.javaClass?.name != WAYPOINT_EDITOR) return null
        return shownOther()
    }

    /** The dimension the full-screen map shows if another than yours, else null: for waypoints made on it (`WaypointCreateMixin`). */
    @JvmStatic
    fun shownOther(): ResourceKey<Level>? = chosen?.takeIf { showingOther() }

    /** The dimension [inScaleOf] reads waypoints as, while it runs. */
    private var scaleOf: ResourceKey<Level>? = null

    /** [block] with JourneyMap's waypoints read as in [dimension] (`WaypointScaleMixin`), wherever you are. Client thread. */
    fun <T> inScaleOf(dimension: ResourceKey<Level>, block: () -> T): T {
        val before = scaleOf
        scaleOf = dimension
        try {
            return block()
        } finally {
            scaleOf = before
        }
    }

    /** Switches [map] to [dimension]; your own dimension clears the choice. */
    fun show(map: IFullscreen, dimension: ResourceKey<Level>) {
        val player = Minecraft.getInstance().player
        val here = player?.level()?.dimension()
        chosen = if (dimension == here) null else dimension
        // A dimension with a roof opens on its cave map, as JourneyMap itself shows the Nether.
        val roofed = SeaFloor.hasCeiling(dimension.identifier().toString())
        val type = if (roofed) Context.MapType.Underground else Context.MapType.Day
        // A cave map needs a height to slice at: in your own dimension where you are, as JourneyMap
        // shows it (on the Nether's roof, the roof); from another, the Nether's middle.
        val slice = if (!roofed) null else if (dimension == here) player.blockY shr 4 else ROOFED_SLICE
        map.updateMapType(type, slice, dimension)
    }

    /**
     * After you left the map with another dimension shown ([forget]): [map] back on yours, the way
     * the toggle switches, so JourneyMap's map type and its tiles change together. Leaving it to
     * JourneyMap's own refresh switched only part of it, showing one dimension's tiles at the
     * other's coordinates until the map was toggled again.
     */
    fun restore(map: IFullscreen) {
        val here = Minecraft.getInstance().player?.level()?.dimension() ?: return
        if (map.uiState?.dimension != here) show(map, here)
    }

    /** The next of the Overworld, the Nether and the End after the one [map] shows; nothing is said, as on Xaero's map. */
    fun showNext(map: IFullscreen) = show(map, levelKey(Config.nextDimension(of(map.uiState))))

    /** Leaving a world: back to your own dimension, next time JourneyMap refreshes the map, and nothing waits any more. */
    fun forget() {
        chosen = null
        pending = null
        pendingDimension = null
        backTo = null
        backToShown = false
    }

    // ---- Go to ----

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

    /** Switches [map] to [dimension] if it is showing another. */
    private fun showIfOther(map: IFullscreen, dimension: String) {
        if (of(map.uiState) == dimension) return
        show(map, levelKey(dimension))
    }

    /**
     * Moves the full-screen map to ([x], [z]) of [dimension]: back to the open map [from] if that
     * is it, otherwise opened (JourneyMap's own way of opening it) and moved once it is up.
     */
    fun goTo(dimension: String, x: Int, z: Int, from: Screen?): Boolean {
        val map = JourneyMapMapMenus.fullscreen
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
            if (JourneyMapMapMenus.pixelsPerBlock(state) >= MapAdapter.GO_TO_ZOOM) return
            map.zoomIn()
        }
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
        if (chosen == null) return
        if (JourneyMapAdapter.onTheMap(client.gui.screen()) || pending != null) return
        chosen = null
        // Coming back to your own dimension goes to you, as on Xaero's map.
        backToYou = true
    }

    /** The full-screen map is up, as [map], on every frame it draws: what was waiting for it is done. */
    fun mapShown(map: IFullscreen) {
        if (backTo != null) backToShown = true
        if (backToYou) {
            backToYou = false
            restore(map)
            Minecraft.getInstance().player?.let { map.centerOn(it.x, it.z) }
        }
        pending?.let { (x, z) ->
            pending = null
            pendingDimension?.let { showIfOther(map, it) }
            pendingDimension = null
            moveTo(map, x, z)
        }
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

    /** Whether the map should go to you when it next opens: it has just come back to your dimension. */
    @Volatile
    var backToYou = false

    private const val WAYPOINT_EDITOR = "journeymap.client.ui.waypointmanager.waypoint.WaypointEditor"

    /** The cave slice (16 blocks a slice) a roofed dimension opens on: y 64 to 79. */
    private const val ROOFED_SLICE = 4

    private const val ZOOM_STEPS = 8
}
