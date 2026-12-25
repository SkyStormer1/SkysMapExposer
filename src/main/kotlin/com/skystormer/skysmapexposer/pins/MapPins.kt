package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.serverdata.FarPlayers
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.resources.Identifier
import java.util.UUID

/** What every map shows as pins: BlueMap's markers and players, and pings, by the settings. */
object MapPins {

    /**
     * The player the last Go to was for ([goTo]). Their head on the full-screen map has a moving
     * rainbow outline ([PinDrawing.rainbow]) until you leave the map ([tick]), so they stand out from
     * everyone around them.
     */
    var goneTo: UUID? = null
        private set

    /**
     * Go to on whichever map is installed ([MapAdapter.goTo]): [x], [z] of [dimension] shown on its
     * full-screen map, opened over [from] if needed, with [player]'s head outlined ([goneTo]) when
     * the Go to is for one. False if it can't.
     */
    fun goTo(dimension: String, x: Int, z: Int, from: Screen?, player: UUID?): Boolean {
        val adapter = MapMods.adapter ?: return false
        val before = goneTo
        goneTo = player
        // A Go to that did not happen outlines nobody new: the map did not move to them.
        return adapter.goTo(dimension, x, z, from).also { if (!it) goneTo = before }
    }

    /** Client thread, every tick: the Go to outline is for one look at the map, so it goes once you leave it. */
    fun tick(screen: Screen?) {
        val adapter = MapMods.adapter ?: return
        if (goneTo != null && !adapter.goToUnderWay && !adapter.onTheMap(screen)) goneTo = null
    }

    /** BlueMap's outlines for [dimension], if they are shown; null if none. */
    fun outlinesFor(dimension: String?): List<Markers.Outline>? {
        if (dimension == null || !Config.showOutlines) return null
        val session = Session.current ?: return null
        val map = session.server.markersFor(dimension) ?: return null
        return session.markers.of(map)?.outlines
    }

    /**
     * Whether the map draws a head for the player [uuid] in [dimension] ([minimap] or the world map),
     * so the map's own radar should leave them off: one icon per player, never two. Players BlueMap
     * and Map Sync do not list (or with players switched off there) keep the radar's own.
     */
    @JvmStatic
    fun drawsPlayer(dimension: String?, minimap: Boolean, uuid: UUID): Boolean {
        if (!Config.showPlayers || minimap && Config.minimapPlayers != Config.MinimapPlayers.ALWAYS) return false
        pinsFor(dimension)
        return byDimension[Kept(dimension ?: return false, withPlayers = true, filtered = true)]?.playerIds?.contains(uuid) == true
    }

    /**
     * The markers and players BlueMap has for [dimension], in that dimension's own coordinates;
     * the players only [withPlayers]. BlueMap is asked for them every second meanwhile, so a map
     * asks for them only while it shows them: the full-screen map open, a minimap showing heads.
     *
     * Asked for every frame, so the list is kept and only rebuilt when what it is made from
     * changes. Markers and players are each replaced by a new list when read again, so comparing
     * them by identity is enough; another dimension or a switch turned off gives another list or none.
     *
     * Markers go through the filter ([MarkerFilter]) unless not [filtered], for a minimap told to
     * leave it alone ([Config.filterMinimap]).
     */
    fun pinsFor(dimension: String?, withPlayers: Boolean = true, filtered: Boolean = true): List<Markers.Pin> {
        if (dimension == null) return emptyList()
        val session = Session.current
        // Pings need no BlueMap, so a server without one still gets them.
        val snapshot = snapshot(dimension)
        val filter = if (filtered && snapshot != null) MarkerFilter.stamp(dimension) else null
        // The server's players, then BlueMap's, then friends from Sky's Map Sync.
        val players = if (!Config.showPlayers || !withPlayers) null
            else FarPlayers.players(session, dimension).takeIf { it.isNotEmpty() }
        val pings = PlayerPings.pinsIn(dimension)
        val me = Minecraft.getInstance().player?.uuid
        val key = Kept(dimension, withPlayers, filtered)
        val previous = byDimension[key]
        if (previous != null && snapshot === previous.snapshot && players === previous.players &&
            pings === previous.pings && me == previous.me && filter == previous.filter
        ) return previous.pins
        val built = ArrayList<Markers.Pin>()
        snapshot?.let { built.addAll(if (filter == null) it.points else MarkerFilter.filter(it.points, dimension)) }
        players?.filterTo(built) { it.uuid != me }
        built.addAll(pings)
        val playerIds = built.mapNotNullTo(HashSet()) { (it as? Markers.Player)?.uuid }
        byDimension[key] = CachedPins(snapshot, players, pings, me, filter, built, playerIds)
        return built
    }

    private class CachedPins(
        val snapshot: Markers.Snapshot?,
        val players: List<Markers.Player>?,
        val pings: List<Markers.Ping>,
        val me: UUID?,
        val filter: MarkerFilter.Stamp?,
        val pins: List<Markers.Pin>,
        val playerIds: Set<UUID>,
    )

    /** BlueMap's markers and outlines for [dimension], if markers are shown; null if none. */
    fun snapshot(dimension: String): Markers.Snapshot? {
        if (!Config.showMarkers) return null
        val session = Session.current ?: return null
        return session.markers.of(session.server.markersFor(dimension) ?: return null)
    }

    /** Which list: by dimension, with players or not, filtered or not, so a map asking for one does not undo another's each frame. */
    private data class Kept(val dimension: String, val withPlayers: Boolean, val filtered: Boolean)

    private val byDimension = HashMap<Kept, CachedPins>()

    /**
     * A picture a pin is drawn with, whichever map draws it: the [width]×[height] patch at ([x], [y])
     * of [texture], which is [textureWidth]×[textureHeight] in all. Each map only turns it into its
     * own kind of image.
     */
    data class Picture(
        val texture: Identifier,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val textureWidth: Int,
        val textureHeight: Int,
    )

    /**
     * What [pin] is drawn with, or null while there is nothing yet: then each map draws a plain
     * square of [placeholder]'s colour. A marker has its BlueMap icon. A player has their head as
     * BlueMap draws it; until that has downloaded, or for a Map Sync friend BlueMap has not listed,
     * the face from the skin the game has for them; failing that, BlueMap's Steve. A ping has its
     * sender's face from their skin. Client thread.
     */
    fun picture(pin: Markers.Pin): Picture? {
        val markers = Session.current?.markers
        return when (pin) {
            is Markers.Point -> markers?.icon(pin.icon)
            is Markers.Player -> markers?.head(pin) ?: PinDrawing.face(pin.uuid) ?: markers?.steve()
            is Markers.Ping -> PinDrawing.face(pin.uuid)
        }
    }

    /** The colour (ARGB) of the square a pin with no [picture] is drawn as: aqua for a marker, white for a player or ping. */
    fun placeholder(pin: Markers.Pin): Int = when (pin) {
        is Markers.Point -> 0xFF55FFFF.toInt()
        is Markers.Player, is Markers.Ping -> 0xFFFFFFFF.toInt()
    }

    /** [pin]'s label and [details]: what hovering it says, on a map that takes plain text. */
    fun describe(pin: Markers.Pin): String = pin.label + details(pin)

    /**
     * What hovering [pin] says under its label, each line starting a new one: what it is, the block
     * it is in, and what right-clicking it offers. Xaero's map and JourneyMap's both open the same
     * menu there ([com.skystormer.skysmapexposer.MapMenu.forPin]), so the hint holds on either.
     */
    fun details(pin: Markers.Pin): String = when (pin) {
        is Markers.Point -> Ui.text("skysmapexposer.xaero.right_click_save_as", pin.set, pin.blockX, pin.blockY, pin.blockZ)
        is Markers.Player -> Ui.text("skysmapexposer.xaero.player", pin.blockX, pin.blockY, pin.blockZ) +
            Ui.text(if (LockedPlayers.isLocked(pin.uuid)) "skysmapexposer.xaero.locked_on_right_click" else "skysmapexposer.xaero.right_click_lock_on")
        // A ping's pin stands on the block pinged, which is the height chat gave.
        is Markers.Ping -> Ui.text("skysmapexposer.xaero.ping_right_click_save", pin.blockX, pin.blockY - 1, pin.blockZ)
    }

    fun forget() {
        byDimension.clear()
        goneTo = null
        PlayerMotion.forget()
    }
}
