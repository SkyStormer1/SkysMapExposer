package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.gui.SettingsScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.network.chat.Component
import java.util.UUID

/**
 * Offers to link a detected BlueMap after joining an unconfigured server. Both chat buttons
 * refer to this visit's offer, so an old chat line cannot change the current server's settings.
 */
object SetupPrompt {

    private val told = HashSet<String>()
    private class Visit(val address: String) {
        val token: String = UUID.randomUUID().toString()
        var worker: Thread? = null
        var found: BlueMapDiscovery.Found? = null
    }

    private var visit: Visit? = null

    fun joined(address: String?) {
        left()
        if (!Config.setupPrompt || address == null || address == "singleplayer" || Config.serverFor(address) != null) return
        if (Config.normalise(address) in Config.setupDeclined) return
        val client = Minecraft.getInstance()
        val thisVisit = Visit(address)
        visit = thisVisit
        thisVisit.worker = background("SkysMapExposer discover BlueMap") {
            val found = BlueMapDiscovery.find(address)
            client.execute {
                if (visit !== thisVisit || !canOffer(address)) return@execute
                thisVisit.worker = null
                thisVisit.found = found
                if (found != null) offer(thisVisit, found) else offerManualSetup(thisVisit)
            }
        }
    }

    fun left() {
        visit?.worker?.interrupt()
        visit = null
    }

    private fun canOffer(address: String): Boolean {
        val current = MapExposerClient.addressOf(Minecraft.getInstance()) ?: return false
        val key = Config.normalise(address)
        return Config.normalise(current) == key && key !in Config.setupDeclined && Config.serverFor(current) == null
    }

    private fun offer(visit: Visit, found: BlueMapDiscovery.Found) {
        Minecraft.getInstance().player?.sendSystemMessage(
            Component.translatable("skysmapexposer.chat.bluemap_found", found.url.rawAuthority)
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.link_bluemap"), "/mapexposer setup link ${visit.token}", Ui.text("skysmapexposer.chat.link_bluemap_tip")))
                .append(Component.literal(" "))
                .append(declineButton(visit))
        )
    }

    private fun declineButton(visit: Visit): Component =
        ChatButton.of(Ui.text("skysmapexposer.chat.not_this_server"), "/mapexposer setup off ${visit.token}", Ui.text("skysmapexposer.chat.stops_this_line_for", visit.address))

    private fun offerManualSetup(visit: Visit) {
        val address = visit.address
        if (!told.add(Config.normalise(address))) return
        Minecraft.getInstance().player?.sendSystemMessage(
            Component.translatable("skysmapexposer.chat.setup_prompt", address)
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.set_up"), "/mapexposer setup", Ui.text("skysmapexposer.chat.opens_settings_on_new", address)))
                .append(Component.literal(" "))
                .append(declineButton(visit))
        )
    }

    fun link(token: String): String {
        val offer = visit?.takeIf { it.token == token && canOffer(it.address) }
        val found = offer?.found ?: return Ui.text("skysmapexposer.chat.setup_expired")
        val previous = Config.servers
        Config.servers = previous + Config.Server(listOf(offer.address), found.url.toString(), found.maps)
        if (!Config.trySave()) {
            Config.servers = previous
            return Ui.text("skysmapexposer.chat.setup_save_failed")
        }
        left()
        Session.start(offer.address)
        return Ui.text("skysmapexposer.chat.bluemap_linked", found.url.rawAuthority, found.maps.size)
    }

    /** `/mapexposer setup`: the settings, which open on a new entry for a server not yet in them. */
    fun openSettings() {
        val minecraft = Minecraft.getInstance()
        // Queue the opening even on the client thread so chat can finish closing first.
        minecraft.schedule { Ui.open(SettingsScreen.create(PauseScreen(true))) }
    }

    /** `/mapexposer setup off`: no more "isn't set up" line for the server you are on. */
    fun decline(token: String? = null): String {
        if (token != null && visit?.let { it.token == token && canOffer(it.address) } != true) {
            return Ui.text("skysmapexposer.chat.setup_expired")
        }
        if (Minecraft.getInstance().hasSingleplayerServer()) return Ui.text("skysmapexposer.chat.there_no_set_up")
        val address = MapExposerClient.addressOf(Minecraft.getInstance()) ?: return Ui.text("skysmapexposer.chat.not_on_a_server")
        Config.setupDeclined.add(Config.normalise(address))
        left()
        if (!Config.trySave()) return Ui.text("skysmapexposer.chat.setup_save_failed")
        return Ui.text("skysmapexposer.chat.no_more_set_up", address)
    }
}
