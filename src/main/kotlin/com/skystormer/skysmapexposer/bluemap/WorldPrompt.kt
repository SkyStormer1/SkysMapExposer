package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.terrain.FarStores
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import java.util.UUID

/**
 * In a world of a server that has no BlueMap set, while another of its worlds does: one line in chat, once a game for each world.
 * The BlueMap set for the server is not used there until you say so, as its land would go onto the wrong world's map.
 *
 * - **[Same BlueMap]** uses the server's as it is, for when it is the same world after all: Xaero tells worlds apart by
 *   their spawn, which can be moved.
 * - **[Set up]** opens the settings, which have a group for this world.
 * - **[Not this world]** stops the line for it for good ([Config.setupDeclined]).
 *
 * Off with [Config.setupPrompt], like [SetupPrompt].
 */
object WorldPrompt {

    private val told = HashSet<String>()

    /** The line said last: [world] of [address], null for the main one. */
    private class Line(val address: String, val world: String?) {
        val token: String = UUID.randomUUID().toString()
    }

    private var line: Line? = null

    fun askAgain() = told.clear()

    fun left() {
        line = null
    }

    /** You came to another world of the server at [address], or to it. Client thread. */
    fun look(address: String?) {
        val said = line
        line = null
        val server = Config.serverFor(address)
        if (!Config.setupPrompt || address == null || server == null) return
        val world = Worlds.here()
        if (!isUnset(server, world)) return
        // Still the one it was said of, as you came through a portal: its buttons go on working.
        if (said != null && said.address == address && said.world == world) return Unit.also { line = said }
        val key = keyOf(address, world)
        if (key in Config.setupDeclined || !told.add(key)) return
        val new = Line(address, world)
        line = new
        val buttons = listOfNotNull(
            world?.takeIf { hasMaps(server) }?.let { ChatButton.of(Ui.text("skysmapexposer.chat.world_same"), "/mapexposer setup same ${new.token}", Ui.text("skysmapexposer.chat.world_same_tip")) },
            ChatButton.of(Ui.text("skysmapexposer.chat.set_up"), "/mapexposer setup", Ui.text("skysmapexposer.chat.world_set_up_tip")),
            ChatButton.of(Ui.text("skysmapexposer.chat.not_this_world"), "/mapexposer setup notworld ${new.token}", Ui.text("skysmapexposer.chat.not_this_world_tip")),
        )
        val moved = world != null && Minecraft.getInstance().level?.let(FarStores::hasMainsSeed) == true
        Ui.notice(Component.translatable(if (moved) "skysmapexposer.chat.world_prompt_moved" else "skysmapexposer.chat.world_prompt", address).append(ChatButton.row(*buttons.toTypedArray())))
    }

    /** Whether [world] of [server] has nothing set. The main one (null) only where the BlueMap was found from another world. */
    internal fun isUnset(server: Config.Server, world: String?): Boolean =
        if (world != null) world !in server.worlds else server.worlds.isNotEmpty() && server.maps.isEmpty()

    /** Whether the main world of [server] has a map another could use too. Not where the BlueMap was found from another world. */
    internal fun hasMaps(server: Config.Server): Boolean = server.maps.values.any { it.isNotBlank() }

    /** What [world] of the server at [address] is called among [Config.setupDeclined]. */
    private fun keyOf(address: String, world: String?): String = "${Config.normalise(address)} ${world ?: "main"}"

    /** The line whose buttons have [token], if you are still where it was said. */
    private fun lineFor(token: String): Line? = line?.takeIf {
        it.token == token && MapExposerClient.addressOf(Minecraft.getInstance()) == it.address && !Worlds.waiting && Worlds.here() == it.world
    }

    /** `/mapexposer setup same`: the server's BlueMap goes for this world too. */
    fun same(token: String): String {
        val said = lineFor(token) ?: return Ui.text("skysmapexposer.chat.setup_expired")
        val server = Config.serverFor(said.address)
        val world = said.world
        if (server == null || world == null || !isUnset(server, world) || !hasMaps(server)) return Ui.text("skysmapexposer.chat.setup_expired")
        val same = Config.Server(emptyList(), server.url, server.maps, server.off, server.coverBefore)
        if (!Config.saveServers(Config.servers.map { if (it === server) server.with(world, same) else it })) return Ui.text("skysmapexposer.chat.setup_save_failed")
        line = null
        Session.settingsChanged(said.address)
        return Ui.text("skysmapexposer.chat.world_same_done")
    }

    /** `/mapexposer setup notworld`: no more line for this world. */
    fun decline(token: String): String {
        val said = lineFor(token) ?: return Ui.text("skysmapexposer.chat.setup_expired")
        if (!Config.saveDeclined(keyOf(said.address, said.world))) return Ui.text("skysmapexposer.chat.setup_save_failed")
        line = null
        return Ui.text("skysmapexposer.chat.not_this_world_done")
    }
}
