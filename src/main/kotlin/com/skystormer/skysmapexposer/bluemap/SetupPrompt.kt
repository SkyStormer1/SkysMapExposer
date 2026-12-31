package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.OnlinePlayers
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.gui.SettingsScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.network.chat.Component
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.util.UUID

/**
 * On joining a server that is not set up, one line in chat, once a game for each server: Map
 * Exposer has nothing to show there until its BlueMap is added, with three buttons.
 *
 * - **[Find it]** looks for the server's BlueMap ([BlueMapDiscovery]); nothing is asked of any
 *   address before it is pressed. If one is found, **[Connect]** saves it, maps and all.
 * - **[Set up]** opens the settings on a new entry for the server.
 * - **[Not this server]** stops the line for that server for good ([Config.setupDeclined]).
 *
 * Not in single player, which rarely has a BlueMap, nor once the server is linked or declined, nor
 * with the setting off ([Config.setupPrompt]). The buttons belong to this visit, so an old chat
 * line cannot change another server's settings.
 */
object SetupPrompt {

    private val told = HashSet<String>()

    private class Visit(val address: String) {
        val token: String = UUID.randomUUID().toString()
        var worker: Thread? = null
        var found: BlueMapDiscovery.Found? = null

        /** The world you were in when [found] was offered, by its name in the settings: it is not another's to link. */
        var offeredIn: String? = null

        /** Where you were then, if it was not known yet which world that is. */
        var offeredAt: WeakReference<ClientLevel>? = null
    }

    private var visit: Visit? = null

    fun joined(address: String?) {
        left()
        if (!Config.setupPrompt || address == null || address == MapExposerClient.SINGLE_PLAYER || Config.serverFor(address) != null) return
        val key = Config.normalise(address)
        if (key in Config.setupDeclined || !told.add(key)) return
        val thisVisit = Visit(address)
        visit = thisVisit
        Ui.notice(
            Component.translatable("skysmapexposer.chat.setup_prompt", address)
                .append(ChatButton.row(
                    ChatButton.of(Ui.text("skysmapexposer.chat.find_bluemap"), "/mapexposer setup find ${thisVisit.token}", Ui.text("skysmapexposer.chat.find_bluemap_tip", address)),
                    setUpButton(address), declineButton(thisVisit),
                )),
        )
    }

    /** Servers turned down are asked about again: on the next join, this game too, not only after a restart. */
    fun askAgain() {
        told.clear()
        WorldPrompt.askAgain()
    }

    fun left() {
        visit?.worker?.interrupt()
        visit = null
    }

    /** `/mapexposer setup find`: looks for this server's BlueMap off the client thread, then says what it found. */
    fun find(token: String): String {
        val thisVisit = visitFor(token) ?: return Ui.text("skysmapexposer.chat.setup_expired")
        if (thisVisit.worker != null) return Ui.text("skysmapexposer.chat.already_looking")
        val client = Minecraft.getInstance()
        val address = thisVisit.address
        val host = BlueMapDiscovery.hostOf(address) ?: return Ui.text("skysmapexposer.chat.no_bluemap_found", address)
        // Where the game is really connected: an SRV record can point somewhere other than the address typed.
        val remote = client.connection?.connection?.remoteAddress as? InetSocketAddress
        val port = remote?.port ?: BlueMapDiscovery.portOf(address)
        // Only a server on this computer or a home network may have its BlueMap there too, judged by
        // the address the game is on: a name that cannot be looked up (SRV only) is not let through.
        val serverIsPrivate = remote?.address?.let(BlueMapDiscovery::isPrivate) == true
        val links = runCatching { client.connection?.serverLinks()?.entries()?.map { it.link() } }.getOrNull().orEmpty()
        val where = BlueMapDiscovery.Where(host, port, links)
        val connected = remote?.address
        val hereBefore = playersHere()
        thisVisit.worker = background("SkysMapExposer find BlueMap", Thread.NORM_PRIORITY) {
            // Name lookups, so off the client thread: the address the game is on, where the typed
            // name does not lead there (SRV), and for an IP address its owner's name, if it has one.
            val full = if (connected == null) where else where.copy(
                connectedTo = BlueMapDiscovery.connectedTo(host, connected),
                ownName = if (BlueMapDiscovery.isIpLiteral(host) && !BlueMapDiscovery.isPrivate(connected)) BlueMapDiscovery.ownName(connected) else null,
            )
            val found = BlueMapDiscovery.find(BlueMapDiscovery.candidates(full), allowPrivate = serverIsPrivate)
            val listed = found?.let { BlueMapDiscovery.listed(it) }.orEmpty()
            client.execute {
                if (visit !== thisVisit || !canOffer(address)) return@execute
                thisVisit.worker = null
                // The first BlueMap to answer may be a neighbour's on shared hosting. One that lists only
                // strangers counts as none found: neither its address nor a button to link it is shown.
                // Who came or left while it was looked for is no stranger.
                val confirmed = BlueMapDiscovery.isThisServers(listed, hereBefore + playersHere())
                val yours = found?.takeUnless { confirmed == false }
                thisVisit.found = yours
                if (yours != null) offer(thisVisit, yours, confirmed == true) else notFound(thisVisit)
            }
        }
        return Ui.text("skysmapexposer.chat.looking_for_bluemap", address)
    }

    /** Everyone the game shows on the server, you too. */
    private fun playersHere(): Set<UUID> = OnlinePlayers.others().map { it.id() }.toSet() + setOfNotNull(Minecraft.getInstance().player?.uuid)

    /** This visit, if [token] is its chat buttons' and it may still be offered; null for an old button. */
    private fun visitFor(token: String): Visit? = visit?.takeIf { it.token == token && canOffer(it.address) }

    private fun canOffer(address: String): Boolean {
        val current = MapExposerClient.addressOf(Minecraft.getInstance()) ?: return false
        val key = Config.normalise(address)
        return Config.normalise(current) == key && key !in Config.setupDeclined && Config.serverFor(current) == null
    }

    /** Offers [found] to link; not [confirmed] as this server's, only as something to link if you trust its address. */
    private fun offer(visit: Visit, found: BlueMapDiscovery.Found, confirmed: Boolean) {
        visit.offeredIn = Worlds.here()
        visit.offeredAt = if (Worlds.waiting) WeakReference(Minecraft.getInstance().level) else null
        Ui.notice(
            Component.translatable(if (confirmed) "skysmapexposer.chat.bluemap_found" else "skysmapexposer.chat.bluemap_found_unconfirmed", found.url.toString())
                .append(ChatButton.row(
                    ChatButton.of(Ui.text(if (confirmed) "skysmapexposer.chat.link_bluemap" else "skysmapexposer.chat.trust_bluemap"), "/mapexposer setup link ${visit.token}", Ui.text("skysmapexposer.chat.link_bluemap_tip")),
                    declineButton(visit),
                )),
        )
    }

    private fun notFound(visit: Visit) {
        Ui.notice(
            Component.translatable("skysmapexposer.chat.no_bluemap_found", visit.address)
                .append(ChatButton.row(setUpButton(visit.address), declineButton(visit))),
        )
    }

    private fun setUpButton(address: String): Component =
        ChatButton.of(Ui.text("skysmapexposer.chat.set_up"), "/mapexposer setup", Ui.text("skysmapexposer.chat.opens_settings_on_new", address))

    private fun declineButton(visit: Visit): Component =
        ChatButton.of(Ui.text("skysmapexposer.chat.not_this_server"), "/mapexposer setup off ${visit.token}", Ui.text("skysmapexposer.chat.stops_this_line_for", visit.address))

    fun link(token: String): String {
        val offer = visitFor(token)
        val found = offer?.found ?: return Ui.text("skysmapexposer.chat.setup_expired")
        if (Worlds.waiting) return Ui.text("skysmapexposer.common.which_world")
        val server = Config.Server(listOf(offer.address), found.url.toString(), found.maps, Config.Server.OFF_AT_FIRST)
        // Found from another world than the main one, it is that one's.
        val world = Worlds.here()
        // Offered before it was known which world this is: good for whichever it turned out to be, if you have not left it since.
        val sameWorld = offer.offeredAt?.let { it.get() === Minecraft.getInstance().level } ?: (world == offer.offeredIn)
        if (!sameWorld) return Ui.text("skysmapexposer.chat.found_in_other_world")
        val linked = if (world == null) server else server.onlyFor(world)
        if (!Config.saveServers(Config.servers + linked)) return Ui.text("skysmapexposer.chat.setup_save_failed")
        left()
        Session.start(offer.address)
        return Ui.text("skysmapexposer.chat.bluemap_linked", found.url.toString(), found.maps.size)
    }

    /** `/mapexposer setup`: the settings, which open on a new entry for a server not yet in them. */
    fun openSettings() {
        val minecraft = Minecraft.getInstance()
        // Queue the opening even on the client thread so chat can finish closing first.
        minecraft.schedule { Ui.open(SettingsScreen.create(PauseScreen(true))) }
    }

    /** `/mapexposer setup off`: no more "isn't set up" line for the server you are on. */
    fun decline(token: String? = null): String {
        if (token != null && visitFor(token) == null) {
            return Ui.text("skysmapexposer.chat.setup_expired")
        }
        if (Minecraft.getInstance().hasSingleplayerServer()) return Ui.text("skysmapexposer.chat.there_no_set_up")
        val address = MapExposerClient.addressOf(Minecraft.getInstance()) ?: return Ui.text("skysmapexposer.chat.not_on_a_server")
        if (!Config.saveDeclined(Config.normalise(address))) return Ui.text("skysmapexposer.chat.setup_save_failed")
        left()
        return Ui.text("skysmapexposer.chat.no_more_set_up", address)
    }
}
