package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.gui.SettingsScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.network.chat.Component

/**
 * On joining a server that is not in the settings, one line in chat, once a game for each, saying
 * Map Exposer has nothing to show there until its BlueMap is added: [Set up] opens the settings on
 * a new entry for it, [Not this server] stops the line for that server for good
 * ([Config.setupDeclined]). Not in single player, which rarely has a BlueMap.
 */
object SetupPrompt {

    private val told = HashSet<String>()

    fun joined(address: String?) {
        if (!Config.setupPrompt || address == null || address == "singleplayer" || Config.serverFor(address) != null) return
        val key = Config.normalise(address)
        if (key in Config.setupDeclined || !told.add(key)) return
        Minecraft.getInstance().player?.sendSystemMessage(
            Component.translatable("skysmapexposer.chat.setup_prompt", address)
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.set_up"), "/mapexposer setup", Ui.text("skysmapexposer.chat.opens_settings_on_new", address)))
                .append(Component.literal(" "))
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.not_this_server"), "/mapexposer setup off", Ui.text("skysmapexposer.chat.stops_this_line_for", address)))
        )
    }

    /** `/mapexposer setup`: the settings, which open on a new entry for a server not yet in them. */
    fun openSettings() {
        val minecraft = Minecraft.getInstance()
        // After the chat screen the command came from has closed, or it would close this too.
        minecraft.execute { Ui.open(SettingsScreen.create(PauseScreen(true))) }
    }

    /** `/mapexposer setup off`: no more "isn't set up" line for the server you are on. */
    fun decline(): String {
        if (Minecraft.getInstance().hasSingleplayerServer()) return Ui.text("skysmapexposer.chat.there_no_set_up")
        val address = MapExposerClient.addressOf(Minecraft.getInstance()) ?: return Ui.text("skysmapexposer.chat.not_on_a_server")
        Config.setupDeclined.add(Config.normalise(address))
        Config.save()
        return Ui.text("skysmapexposer.chat.no_more_set_up", address)
    }
}
