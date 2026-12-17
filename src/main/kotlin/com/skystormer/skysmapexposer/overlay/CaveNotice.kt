package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component

/**
 * Says why BlueMap's terrain is missing while the full-screen map shows caves: BlueMap only has the
 * surface, so nothing of it is drawn there. A line on the map while it does ([line]), and once a visit
 * a line in chat with a button that switches that map to the surface ([MapAdapter.showSurface]) and
 * one that stops the chat line for good ([Config.caveNotice]). The chat line waits until the map is
 * closed, as chat is hidden behind it.
 *
 * Not for the Nether: there BlueMap's map of the inside is drawn over the cave map, which is right.
 */
object CaveNotice {

    val LINE get() = Ui.text("skysmapexposer.chat.cave_line")

    /** How long [line] stays up after the map last showed caves; long enough to bridge a missed frame. */
    private const val LINE_MILLIS = 1_500L

    @Volatile private var seenAt = 0L
    @Volatile private var seenDimension: String? = null
    private var told = false

    /** The line for the top of the full-screen map, while it shows caves. */
    fun line(): String? = LINE.takeIf { System.currentTimeMillis() - seenAt < LINE_MILLIS }

    /**
     * Each tick: notes the full-screen map showing caves where BlueMap would draw the surface (in a
     * dimension without a roof), and once back in the game after it did, says so in chat, once a visit.
     * Not with the Terrain switch off ([Config.enabled]): then no BlueMap terrain is wanted anyway.
     */
    fun tick(client: Minecraft) {
        val session = Session.current
        val adapter = MapMods.adapter
        if (Config.enabled && session != null && adapter != null && adapter.fullMapOpen(client.gui.screen())) {
            adapter.cavesShown(session)?.takeUnless { SeaFloor.hasCeiling(it) }?.let { dimension ->
                seenDimension = dimension
                seenAt = System.currentTimeMillis()
            }
        }
        if (told || client.gui.screen() != null) return
        val dimension = seenDimension ?: return
        val player = client.player ?: return
        told = true
        if (!Config.caveNotice) return
        val name = Ui.dimensionName(dimension) ?: dimension
        player.sendSystemMessage(
            Component.translatable("skysmapexposer.chat.cave_notice", name)
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.show_surface"), "/mapexposer surface $dimension", Ui.text("skysmapexposer.chat.switches_full_screen_maps", name)))
                .append(Component.literal(" "))
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.dont_tell_me_again"), "/mapexposer cavenotice off", Ui.text("skysmapexposer.chat.line_at_top_map")))
        )
    }

    /** On joining or leaving a world: a new visit, told again. */
    fun forget() {
        told = false
        seenDimension = null
        seenAt = 0L
    }
}
