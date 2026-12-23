package com.skystormer.skysmapexposer.xaero

import xaero.map.gui.GuiMap
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.pins.xaero.XaeroPins
import com.skystormer.skysmapexposer.waypoints.WaypointRules
import com.skystormer.skysmapexposer.levelKey
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapCamera
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import xaero.map.WorldMapSession

/**
 * Sending Xaero's world map to someone in another dimension, and putting it back afterwards.
 *
 * "Go to" on a player the map is not currently showing used to be greyed out, which is a strange
 * thing for a list of everyone online to do. Instead the map is switched to their dimension the way
 * Xaero's own dimension button does it — [xaero.map.world.MapWorld.setCustomDimensionId] and then
 * `checkForWorldUpdate` — and switched back to whatever it was on once you leave the map.
 *
 * The switch is not instant: `checkForWorldUpdate` hands the work to Xaero's own thread, and moving
 * the camera before the new dimension is up would be undone. So the move is held until the map says
 * it is showing the right dimension, and dropped if that never happens ([MapAdapter.GIVE_UP_TICKS]).
 *
 * Xaero's minimap reads the same setting, so leaving the map switched would quietly change the
 * minimap too. That is why putting it back matters, and why it is put back on a tick rather than on
 * the screen closing: opening the player list closes the map screen for a moment, and that must not
 * count as leaving it.
 */
object XaeroDimension {

    /**
     * Where to send the camera once the map is showing [dimension]. [toPlayer] means "back onto
     * you", which is what returning to your own dimension wants.
     */
    private class Move(
        val dimension: String,
        val x: Int,
        val z: Int,
        val toPlayer: Boolean = false,
        val fromGoTo: Boolean = false,
    )

    private var move: Move? = null
    private var waited = 0

    /** Whether a move is still waiting for the map ([XaeroAdapter.goToUnderWay]). */
    val moving: Boolean get() = move != null

    /** What the map was set to before this mod switched it, and whether it owes a switch back. */
    private var restoreTo: ResourceKey<Level>? = null
    private var owesRestore = false

    /** The dimension the map was showing last tick, so a change to it can be noticed. */
    private var lastViewed: String? = null

    /**
     * Shows ([x], [z]) of [dimension] on the world map, switching the map to that dimension first
     * if it is showing another one. [screen] is the screen the request came from, so that an open
     * map is moved rather than a second one opened. Returns whether anything could be done.
     */
    fun goTo(dimension: String, x: Int, z: Int, screen: Screen?): Boolean {
        if (dimension == XaeroPins.worldMapDimension()) {
            move = null
            return moveTo(screen, x, z)
        }
        if (!switchTo(dimension)) return false
        // The map may not be open yet, and will not be showing the new dimension for a frame or
        // two either way, so the move waits for both.
        move = Move(dimension, x, z, fromGoTo = true)
        waited = 0
        if (screen !is MapCamera) openMap()
        return true
    }

    /**
     * Moves Xaero's world map to ([x], [z]): the open map if [screen] is it, otherwise a new one,
     * opened at that spot the way Xaero's own map key would open it. Returns whether it worked.
     */
    private fun moveTo(screen: Screen?, x: Int, z: Int): Boolean {
        if (screen is MapCamera) {
            screen.skysmapexposerCentreOn(x, z)
            screen.skysmapexposerZoomIn(MapAdapter.GO_TO_ZOOM)
            return true
        }
        return try {
            val map = newMap() ?: return false.also { Log.warn("Go to: Xaero's world map has no session yet") }
            val camera = map as Any as? MapCamera
            if (camera == null) {
                Log.warn("Go to: the world map hook is missing, so the map cannot be moved")
                return false
            }
            camera.skysmapexposerCentreOn(x, z)
            camera.skysmapexposerZoomIn(MapAdapter.GO_TO_ZOOM)
            Ui.open(map)
            true
        } catch (e: Throwable) {
            Log.error("Could not open the world map at $x, $z", e)
            false
        }
    }

    /** Opens Xaero's world map, the way its own key does. Returns whether it opened. */
    private fun openMap(): Boolean = try {
        newMap()?.also(Ui::open) != null
    } catch (e: Throwable) {
        Log.error("Could not open the world map", e)
        false
    }

    /** A new world map screen, as Xaero's own key makes one; null before you are in a world with it. */
    private fun newMap(): GuiMap? {
        val player = Minecraft.getInstance().player ?: return null
        val session = WorldMapSession.getCurrentSession() ?: return null
        return GuiMap(null, null, session.mapProcessor, player)
    }

    /** Client thread, every tick: finishes a held move, and puts the dimension back when due. */
    fun tick(minecraft: Minecraft) {
        watchDimension(minecraft)
        finishMove(minecraft)
        restoreIfLeft(minecraft)
    }

    /**
     * Puts the camera somewhere that means something whenever the map changes dimension.
     *
     * Xaero shifts the camera by your own position converted between the two dimensions' scales,
     * which lands nowhere useful in either direction: switching to the overworld from the nether
     * drops you eight times further out, on chunks nobody has mapped, and switching back drops you
     * seven times your own coordinate away from yourself. So going to a dimension you are not in
     * starts at the origin, near the world's spawn, and coming back to your own goes to you.
     */
    private fun watchDimension(minecraft: Minecraft) {
        val viewed = XaeroPins.worldMapDimension()
        val changed = viewed != null && lastViewed != null && viewed != lastViewed
        lastViewed = viewed
        if (!changed) return
        // A "Go to" is already on its way somewhere better than the origin. Any other move is
        // replaced rather than kept: toggling the dimension again before the last one has settled
        // means the older move is for a dimension that is no longer on screen, and keeping it left
        // the camera wherever Xaero's shift had dropped it.
        if (move?.fromGoTo == true) return
        // Only while you are looking at the map. Putting the dimension back when you leave it also
        // counts as a change, and that must not queue a jump for the next time it is opened.
        if (minecraft.gui.screen() !is MapCamera) return
        // Both directions need handling, and for the same reason: Xaero's shift leaves the camera
        // at a translated position that means nothing in the dimension now being shown. Coming back
        // to your own dimension goes to you; going elsewhere goes to the origin. Both ride the same
        // held move, so that they survive that shift.
        val here = minecraft.level?.let(MapExposerClient::dimensionOf)
        move = Move(viewed, 0, 0, toPlayer = viewed == here)
        waited = 0
    }

    /**
     * For `GuiMapMixin`: hide the player arrow, on another dimension's map, unless it is the
     * Overworld's or the Nether's and [Config.otherDimensionArrow] lets it show there
     * ([WaypointRules.arrowScale]); Xaero puts it where you are in that dimension's terms itself.
     */
    @JvmStatic
    fun hideArrow(): Boolean = viewingAnotherDimension() &&
        WaypointRules.arrowScale(Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf), XaeroPins.worldMapDimension()) == null

    /** For `RadarRendererMixin`: hide Xaero's entity radar on the world map. */
    @JvmStatic
    fun hideRadar(): Boolean = viewingAnotherDimension()

    /** For `MinimapElementWrapperMixin`: hide everything the minimap draws on the world map, bar waypoints. */
    @JvmStatic
    fun hideWrappedMinimapElements(): Boolean = viewingAnotherDimension()

    /** For `PlayerTrackerRendererMixin`: hide Xaero's tracked-player dots on the world map. */
    @JvmStatic
    fun hideTracker(): Boolean = viewingAnotherDimension()

    /**
     * Whether the world map is showing a dimension you are not standing in.
     *
     * Xaero draws your arrow, your waypoints and the entities around you at your own position
     * converted into whatever dimension the map shows — useful for lining a nether tunnel up with
     * the overworld, and misleading the rest of the time, because none of it is where it appears.
     */
    @JvmStatic
    fun viewingAnotherDimension(): Boolean {
        val viewed = XaeroPins.worldMapDimension() ?: return false
        val here = Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf) ?: return false
        return viewed != here
    }

    /** Nothing survives leaving the server: the next one has its own map and dimensions. */
    fun forget() {
        move = null
        restoreTo = null
        owesRestore = false
        lastViewed = null
    }

    private fun finishMove(minecraft: Minecraft) {
        val wanted = move ?: return
        if (++waited > MapAdapter.GIVE_UP_TICKS) {
            move = null
            Log.warn("The world map did not switch to {} in time, so it was not moved", wanted.dimension)
            return
        }
        val screen = minecraft.gui.screen()
        // Still in the player list, or the map is not up yet: keep waiting.
        if (screen !is MapCamera) return
        if (XaeroPins.worldMapDimension() != wanted.dimension) return
        // Jumped, not glided: Xaero's glide is a slowing animation, and over the tens of thousands
        // of blocks between two dimensions' coordinates it crawls. Once is enough: the jump also
        // tells Xaero the camera is already in this dimension, so it does not shift it afterwards
        // (see skysmapexposerJumpTo), and Xaero's own reset to you skips that shift by itself.
        if (wanted.toPlayer) screen.skysmapexposerFollowPlayer() else screen.skysmapexposerJumpTo(wanted.x, wanted.z)
        if (wanted.fromGoTo) screen.skysmapexposerZoomIn(MapAdapter.GO_TO_ZOOM)
        move = null
    }

    /**
     * Puts the dimension back once you are neither on the map nor in the player list
     * ([MapAdapter.onTheMap]). The list counts as being on the map: opening it closes the map
     * screen, and switching the dimension back at that moment would undo the thing you just asked for.
     */
    private fun restoreIfLeft(minecraft: Minecraft) {
        if (!owesRestore || move != null) return
        if (XaeroAdapter.onTheMap(minecraft.gui.screen())) return
        owesRestore = false
        val back = restoreTo
        restoreTo = null
        apply(back)
    }

    /** Switches the map to [dimension], remembering what it was on first. */
    private fun switchTo(dimension: String): Boolean {
        val world = WorldMapSession.getCurrentSession()?.mapProcessor?.mapWorld
        if (world == null) {
            Log.warn("Cannot switch the world map to {}: Xaero's world map has no session yet", dimension)
            return false
        }
        val target = keyOf(dimension) ?: return false
        // Xaero uses null for "the dimension I am actually in", and its own toggle does the same.
        val here = Minecraft.getInstance().level?.dimension()
        val wanted = if (target == here) null else target
        if (!owesRestore) {
            restoreTo = world.customDimensionId
            owesRestore = true
        }
        if (world.customDimensionId == wanted) return true
        return apply(wanted)
    }

    private fun apply(dimension: ResourceKey<Level>?): Boolean {
        return try {
            val session = WorldMapSession.getCurrentSession() ?: return false
            val world = session.mapProcessor.mapWorld ?: return false
            if (world.customDimensionId == dimension) return true
            world.customDimensionId = dimension
            session.mapProcessor.checkForWorldUpdate()
            true
        } catch (e: Throwable) {
            Log.error("Could not switch the world map's dimension", e)
            false
        }
    }

    private fun keyOf(dimension: String): ResourceKey<Level>? = try {
        levelKey(dimension)
    } catch (e: Exception) {
        Log.warn("Not a dimension id: {}", dimension)
        null
    }
}
