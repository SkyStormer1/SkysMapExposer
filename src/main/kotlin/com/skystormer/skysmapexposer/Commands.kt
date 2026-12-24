package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.BackupCommands
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.bluemap.SetupPrompt
import com.skystormer.skysmapexposer.download.DownloadOffer
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.SkippedRegions
import com.skystormer.skysmapexposer.overlay.CaveNotice
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.pins.LockedPlayers
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.sharing.ChatCoords
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.MapRefresh
import com.skystormer.skysmapexposer.tiles.TileStore
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import com.skystormer.skysmapexposer.gui.PlayerListScreen
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.VoxyLiveSync
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import java.nio.file.Files

/** The `/mapexposer` command and what each part of it does; the installed map adds its own ([MapAdapter.commands]). */
object Commands {

    fun register() = ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
        val root = ClientCommands.literal("mapexposer")
                .executes(::status)
                .then(ClientCommands.literal("on").executes { setEnabled(it, true) })
                .then(ClientCommands.literal("off").executes { setEnabled(it, false) })
                .then(ClientCommands.literal("reload").executes(::reload))
                .then(ClientCommands.literal("players").executes(::players))
                .then(
                    ClientCommands.literal("ping")
                        .executes { Ui.reply(it, PlayerPings.sendLookedAt(byKey = false)?.text ?: "") }
                        .then(ClientCommands.argument("x", IntegerArgumentType.integer())
                            .then(ClientCommands.argument("z", IntegerArgumentType.integer()).executes(::ping)))
                )
                .then(
                    ClientCommands.literal("trust")
                        .executes(::trusted)
                        .then(ClientCommands.argument("player", StringArgumentType.word())
                            .suggests(suggesting(ChatShare::others))
                            .executes { setTrusted(it, true) })
                )
                .then(
                    ClientCommands.literal("untrust").then(
                        ClientCommands.argument("player", StringArgumentType.word())
                            .suggests(suggesting(PlayerPings::trustedOnline))
                            .executes { setTrusted(it, false) }
                    )
                )
                .then(
                    ClientCommands.literal("pingto")
                        .executes(::pingTo)
                        .then(ClientCommands.literal("add").then(
                            ClientCommands.argument("player", StringArgumentType.word())
                                .suggests(suggesting(PlayerPings::trustedOnline))
                                .executes { setPingedTo(it, true) }
                        ))
                        .then(ClientCommands.literal("remove").then(
                            ClientCommands.argument("player", StringArgumentType.word())
                                .suggests(suggesting(PlayerPings::recipients))
                                .executes { setPingedTo(it, false) }
                        ))
                )
                .then(
                    ClientCommands.literal("share")
                        .then(ClientCommands.literal("cancel").executes(::cancelShare))
                        .then(
                            ClientCommands.argument("player", StringArgumentType.word())
                                .suggests(suggesting(ChatShare::others))
                                .then(ClientCommands.literal("waypoints").executes(::shareWaypoints))
                        )
                )
                // What was shared with you, by the id its chat message gives: waypoints, or a terrain file.
                .then(
                    ClientCommands.literal("shared").then(
                        ClientCommands.argument("id", IntegerArgumentType.integer(0))
                            .then(ClientCommands.literal("waypoints").executes {
                                Ui.reply(it, ChatShare.addWaypoints(IntegerArgumentType.getInteger(it, "id")))
                            })
                            .then(ClientCommands.literal("with").also { node ->
                                for (what in Config.BackUp.entries) node.then(ClientCommands.literal(what.word).executes {
                                    if (SharedTerrain.backUp(IntegerArgumentType.getInteger(it, "id"), what)) 1 else Ui.reply(it, Ui.text("skysmapexposer.cmd.that_map_file_no"))
                                })
                            })
                            .then(ClientCommands.literal("blank").executes { addShared(it, unexploredOnly = true) }
                                .then(ClientCommands.literal("confirm").executes { addShared(it, unexploredOnly = true, confirmed = true) }))
                            .then(ClientCommands.literal("all").executes { addShared(it, unexploredOnly = false) }
                                .then(ClientCommands.literal("confirm").executes { addShared(it, unexploredOnly = false, confirmed = true) }))
                    )
                )
                .then(biomeCommand())
                .then(
                    ClientCommands.literal("season")
                        .executes { Ui.reply(it, Seasons.list()) }
                        .then(ClientCommands.literal("set").then(
                            ClientCommands.argument("time", StringArgumentType.greedyString()).executes { Ui.reply(it, setSeason(StringArgumentType.getString(it, "time"))) }
                        ))
                        .then(ClientCommands.literal("remove").executes { Ui.reply(it, setSeason(null)) })
                )
                .then(
                    ClientCommands.literal("terrain").then(ClientCommands.literal("open")
                        .then(ClientCommands.argument("file", StringArgumentType.greedyString())
                            .suggests(suggesting(SharedTerrain::list))
                            .executes(::openTerrain)))
                )
                .then(ClientCommands.literal("refresh").executes(::refresh)
                    .then(ClientCommands.literal("all").executes(::refreshAll))
                    .then(ClientCommands.literal("cancel").executes {
                        Ui.reply(it, Ui.text(if (MapPrep.cancelRefresh()) "skysmapexposer.prep.refresh_stopped" else "skysmapexposer.prep.refresh_not_running"))
                    }))
                .then(
                    // What a clickable position in chat runs ([ChatCoords]).
                    ClientCommands.literal("chatpos").then(ClientCommands.argument("id", IntegerArgumentType.integer(0))
                        .executes { ChatCoords.clicked(IntegerArgumentType.getInteger(it, "id"), save = false)?.let { text -> Ui.reply(it, text) } ?: 1 }
                        .then(ClientCommands.literal("save")
                            .executes { ChatCoords.clicked(IntegerArgumentType.getInteger(it, "id"), save = true)?.let { text -> Ui.reply(it, text) } ?: 1 })
                        .then(ClientCommands.literal("temp").executes { Ui.reply(it, ChatCoords.temporary(IntegerArgumentType.getInteger(it, "id"))) }))
                )
                .then(
                    ClientCommands.literal("surface").then(
                        ClientCommands.argument("dimension", StringArgumentType.greedyString()).executes {
                            val dimension = StringArgumentType.getString(it, "dimension")
                            Ui.reply(it, MapMods.adapter?.showSurface(dimension) ?: Ui.text("skysmapexposer.cmd.neither_xaeros_world_map"))
                        }
                    )
                )
                .then(
                    ClientCommands.literal("setup")
                        .executes { SetupPrompt.openSettings(); 1 }
                        .then(ClientCommands.literal("find").then(ClientCommands.argument("offer", StringArgumentType.word())
                            .executes { Ui.reply(it, SetupPrompt.find(StringArgumentType.getString(it, "offer"))) }))
                        .then(ClientCommands.literal("link").then(ClientCommands.argument("offer", StringArgumentType.word())
                            .executes { Ui.reply(it, SetupPrompt.link(StringArgumentType.getString(it, "offer"))) }))
                        .then(ClientCommands.literal("off").executes { Ui.reply(it, SetupPrompt.decline()) }
                            .then(ClientCommands.argument("offer", StringArgumentType.word())
                                .executes { Ui.reply(it, SetupPrompt.decline(StringArgumentType.getString(it, "offer"))) }))
                )
                .then(
                    ClientCommands.literal("cavenotice")
                        .then(ClientCommands.literal("on").executes { setCaveNotice(it, true) })
                        .then(ClientCommands.literal("off").executes { setCaveNotice(it, false) })
                )
                .then(
                    ClientCommands.literal("prepare")
                        .executes(::prepare)
                        .then(ClientCommands.literal("cancel").executes {
                            Ui.reply(it, if (MapPrep.cancel()) Ui.text("skysmapexposer.cmd.stopped_preparing_map_what") else Ui.text("skysmapexposer.cmd.map_not_being_prepared"))
                        })
                )
                .then(ClientCommands.literal("skipped").executes(::skipped))
                .then(
                    ClientCommands.literal("stale").then(
                        ClientCommands.argument("days", DoubleArgumentType.doubleArg(0.0, 3650.0)).executes(::setStale)
                    )
                )
                .then(
                    ClientCommands.literal("voxy")
                        .executes(::voxyStatus)
                        .then(ClientCommands.literal("on").executes { setVoxySync(it, true) })
                        .then(ClientCommands.literal("off").executes { setVoxySync(it, false) })
                        .then(
                            ClientCommands.literal("radius")
                                .then(ClientCommands.literal("full").executes { setVoxyRadius(it, 0) })
                                .then(
                                    ClientCommands.argument("blocks", IntegerArgumentType.integer(Config.MIN_VOXY_SYNC_RADIUS, Config.MAX_VOXY_SYNC_RADIUS))
                                        .executes { setVoxyRadius(it, IntegerArgumentType.getInteger(it, "blocks")) },
                                ),
                        )
                )
                .then(
                    ClientCommands.literal("worldmap")
                        .executes(::worldMapStatus)
                        .then(ClientCommands.literal("on").executes { setWorldMapSync(it, true) })
                        .then(ClientCommands.literal("off").executes { setWorldMapSync(it, false) })
                )
        // Also without a map mod: Bobby's chunks are copied too.
        BackupCommands.commands(root)
        val adapter = MapMods.adapter
        if (adapter?.canDownload == true) root.then(DownloadOffer.command())
        if (adapter != null) {
            root.then(ClearRules.command())
            // The terrain of the chunks picked, or of the whole map shown, to a file in the shared maps folder.
            root.then(SharedTerrain.command { area, confirmed -> adapter.saveTerrain(area, confirmed) })
        }
        adapter?.commands(root)
        dispatcher.register(root)
    }

    /** Suggests, for an argument being typed, what [names] gives at the time. */
    private fun suggesting(names: () -> List<String>) = SuggestionProvider<FabricClientCommandSource> { _, builder ->
        names().forEach(builder::suggest)
        builder.buildFuture()
    }

    /** Every region the last download, clear or import into either map skipped, and why. */
    private fun skipped(context: CommandContext<FabricClientCommandSource>): Int {
        val all = RegionJob.last?.skipped?.all().orEmpty()
        if (all.isEmpty()) context.source.sendFeedback(Component.translatable("skysmapexposer.cmd.nothing_was_skipped"))
        else {
            context.source.sendFeedback(Component.literal(Ui.plural("skysmapexposer.cmd.regions_skipped", all.size)))
            all.forEach { context.source.sendFeedback(Component.literal("  $it")) }
            context.source.sendFeedback(Component.literal("§7${SkippedRegions.ADVICE}"))
        }
        return 1
    }

    private fun status(context: CommandContext<FabricClientCommandSource>): Int {
        val source = context.source
        val session = Session.current
        source.sendFeedback(Component.literal(Ui.plural("skysmapexposer.cmd.status_header", Config.staleDays, if (Config.enabled) Ui.text("skysmapexposer.cmd.on") else Ui.text("skysmapexposer.cmd.off"))))
        val say = { line: String -> source.sendFeedback(Component.literal(line)) }
        MapMods.adapter?.status(say) ?: say("§e" + Ui.text("skysmapexposer.common.no_map_to_show"))
        if (MapMods.adapter != null) say(OptionalHooks.line())
        val off = HookErrors.switchedOff()
        if (off.isNotEmpty()) source.sendFeedback(Component.translatable("skysmapexposer.cmd.off_after_error", off.joinToString()))
        if (!MapExposerClient.dropHookInstalled()) source.sendFeedback(Component.translatable("skysmapexposer.cmd.drop_files_missing"))
        if (session == null) {
            say("§e" + Ui.text("skysmapexposer.common.no_bluemap"))
        } else {
            val level = Minecraft.getInstance().level
            val visited = level?.let { session.visits.count(MapExposerClient.dimensionOf(it)) } ?: 0
            val maps = session.server.maps.entries.joinToString { (dimension, map) -> "${Ui.dimensionName(dimension) ?: dimension}: $map" }
            source.sendFeedback(Component.translatable("skysmapexposer.cmd.bluemap_maps", session.server.url, maps))
            source.sendFeedback(
                Component.translatable("skysmapexposer.cmd.chunks_recorded_here_tiles", visited, session.tiles.size, session.tiles.countIn(TileStore.State.FAILED))
            )
            source.sendFeedback(Component.literal(MapExposerClient.textureMemory(session)))
            MapPrep.status()?.let { source.sendFeedback(Component.literal(it)) }
            VoxyLiveSync.status()?.let { source.sendFeedback(Component.literal(it)) }
            VoxyLiveSync.worldMapStatus()?.let { source.sendFeedback(Component.literal(it)) }
            VoxyLiveSync.copiesStatus()?.let { source.sendFeedback(Component.literal(it)) }
        }
        val locked = LockedPlayers.count()
        if (locked > 0) say(Ui.plural("skysmapexposer.cmd.locked_on_players", locked))
        MapMods.adapter?.summary()?.takeIf { it.isNotEmpty() }?.let { say("§7$it") }
        return 1
    }

    /**
     * Opens the player list. The chat screen is still up while a command runs, so this waits for
     * the next tick, by which time it has closed and there is a screen to replace.
     */
    private fun players(context: CommandContext<FabricClientCommandSource>): Int {
        val minecraft = Minecraft.getInstance()
        minecraft.execute { minecraft.gui.setScreen(PlayerListScreen(null)) }
        return 1
    }

    /** The season start of the dimension the map shows, or else the one you are in; not while the map is being written. */
    private fun setSeason(text: String?): String = Seasons.set(
        text,
        MapMods.adapter?.shownDimension() ?: Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf),
        busy = RegionJob.busy() != null,
    )

    /** Whether chat says why BlueMap's terrain is missing in cave mode ([CaveNotice]). */
    private fun setCaveNotice(context: CommandContext<FabricClientCommandSource>, on: Boolean): Int {
        Config.caveNotice = on
        Config.save()
        return Ui.reply(context, if (on) Ui.text("skysmapexposer.cmd.chat_will_say_again") else
            Ui.text("skysmapexposer.cmd.chat_wont_say_again"))
    }

    /** A map file from the shared maps folder, as if dropped onto the game. */
    private fun openTerrain(context: CommandContext<FabricClientCommandSource>): Int {
        val name = StringArgumentType.getString(context, "file")
        val path = SharedTerrain.folder.resolve(name).normalize()
        if (!path.startsWith(SharedTerrain.folder) || !Files.isRegularFile(path)) {
            context.source.sendError(Component.translatable("skysmapexposer.cmd.no_map_file_called", name))
            return 0
        }
        SharedTerrain.open(path)
        return 1
    }

    /** The buttons under a map file opened: adds it to the map in use. */
    private fun addShared(context: CommandContext<FabricClientCommandSource>, unexploredOnly: Boolean, confirmed: Boolean = false): Int {
        val id = IntegerArgumentType.getInteger(context, "id")
        val file = SharedTerrain.opened(id)
        val adapter = MapMods.adapter
        val text = when {
            file == null -> Ui.text("skysmapexposer.cmd.that_map_file_no")
            adapter == null -> Ui.text("skysmapexposer.cmd.shared_terrain_goes_into")
            else -> RegionJob.with(file.backUp) { adapter.addSharedTerrain(file, id, unexploredOnly, confirmed) } ?: return 1
        }
        return Ui.reply(context, text)
    }

    /** Pings a block of the dimension you are in. */
    private fun ping(context: CommandContext<FabricClientCommandSource>): Int {
        val dimension = MapExposerClient.dimensionOf(context.source.level)
        return Ui.reply(context, PlayerPings.sendFromMap(dimension, IntegerArgumentType.getInteger(context, "x"), IntegerArgumentType.getInteger(context, "z"), null).text)
    }

    /** Who you trust among those online. Anyone else stays trusted, but only shows here once they are on. */
    private fun trusted(context: CommandContext<FabricClientCommandSource>): Int {
        val online = PlayerPings.trustedOnline()
        return Ui.reply(context, if (online.isEmpty()) Ui.text("skysmapexposer.cmd.nobody_you_trust_online") else Ui.text("skysmapexposer.cmd.trusted_online", online.joinToString()))
    }

    private fun setTrusted(context: CommandContext<FabricClientCommandSource>, trusted: Boolean): Int {
        val wanted = StringArgumentType.getString(context, "player")
        val (uuid, name) = PlayerPings.online(wanted) ?: return Ui.reply(context, Ui.text("skysmapexposer.common.not_on_server", wanted))
        PlayerPings.setTrusted(uuid, trusted)
        return Ui.reply(context, if (trusted) Ui.text("skysmapexposer.cmd.taking_pings_from_mapexposer", name, name) else Ui.text("skysmapexposer.cmd.no_longer_trusting", name))
    }

    /** Who online gets your pings. */
    private fun pingTo(context: CommandContext<FabricClientCommandSource>): Int {
        val online = PlayerPings.recipients()
        return Ui.reply(context, if (online.isEmpty()) Ui.text("skysmapexposer.cmd.nobody_you_ping_online") else Ui.text("skysmapexposer.cmd.your_pings_go", online.joinToString()))
    }

    private fun setPingedTo(context: CommandContext<FabricClientCommandSource>, on: Boolean): Int {
        val wanted = StringArgumentType.getString(context, "player")
        val (uuid, name) = PlayerPings.online(wanted) ?: return Ui.reply(context, Ui.text("skysmapexposer.common.not_on_server", wanted))
        if (on && !PlayerPings.isTrusted(uuid)) return Ui.reply(context, Ui.text("skysmapexposer.cmd.trust_first_mapexposer_trust", name, name))
        PlayerPings.setPingedTo(uuid, on)
        return Ui.reply(context, if (on) Ui.text("skysmapexposer.cmd.your_pings_go_once", name) else Ui.text("skysmapexposer.cmd.no_longer_pinging", name))
    }

    /**
     * `biome` lists the biomes highlighted, `biome <name or id>` highlights one or stops, `biome clear`
     * stops them all, as the map bar and the map's right-click menu do.
     */
    private fun biomeCommand(): LiteralArgumentBuilder<FabricClientCommandSource> {
        fun biomes() = Minecraft.getInstance().level?.registryAccess()?.lookupOrThrow(Registries.BIOME)?.listElementIds()?.toList().orEmpty()
        return ClientCommands.literal("biome")
            .executes {
                Ui.reply(it, BiomePicks.highlightedLine() ?: Ui.text("skysmapexposer.map.no_biomes_are_highlighted"))
            }
            .then(ClientCommands.literal("clear").executes { BiomePicks.clear(); Ui.reply(it, Ui.text("skysmapexposer.map.biome_highlights_cleared")) })
            .then(ClientCommands.argument("biome", StringArgumentType.greedyString())
                .suggests { _, builder ->
                    val typed = builder.remaining.lowercase()
                    biomes().map { it.identifier().toString() }.filter { it.contains(typed) }.sorted().forEach(builder::suggest)
                    builder.buildFuture()
                }
                .executes {
                    val typed = StringArgumentType.getString(it, "biome").trim()
                    val biome = biomes().firstOrNull { key -> key.identifier().toString() == typed || key.identifier().path == typed }
                        ?: biomes().firstOrNull { key -> BiomePicks.nameOf(key).equals(typed, ignoreCase = true) }
                        ?: return@executes Ui.reply(it, Ui.text("skysmapexposer.map.no_biome_called_here", typed))
                    BiomePicks.toggle(biome)
                    Ui.reply(it, Ui.text(if (BiomePicks.isPicked(biome)) "skysmapexposer.map.highlighting" else "skysmapexposer.map.no_longer_highlighting", BiomePicks.nameOf(biome)))
                })
    }

    /** Every waypoint of the dimension you are in, to one player; the map's menu picks some. */
    private fun shareWaypoints(context: CommandContext<FabricClientCommandSource>): Int {
        val to = StringArgumentType.getString(context, "player")
        val mine = MapMods.adapter?.myWaypoints()
        val said = if (mine == null) Ui.text("skysmapexposer.cmd.no_waypoints_share_your")
        else ChatShare.shareWaypoints(to, mine.first, mine.second.map { it.waypoint })
        return Ui.reply(context, said)
    }

    private fun cancelShare(context: CommandContext<FabricClientCommandSource>): Int {
        return Ui.reply(context, if (ChatShare.cancel()) Ui.text("skysmapexposer.cmd.stopped_sharing_your_map") else Ui.text("skysmapexposer.cmd.no_map_being_shared"))
    }

    private fun setEnabled(context: CommandContext<FabricClientCommandSource>, enabled: Boolean): Int {
        Config.enabled = enabled
        Config.save()
        return Ui.reply(context, Ui.text("skysmapexposer.cmd.skys_map_exposer", if (enabled) Ui.text("skysmapexposer.cmd.on") else Ui.text("skysmapexposer.cmd.off")))
    }

    private fun setStale(context: CommandContext<FabricClientCommandSource>): Int {
        Config.staleDays = DoubleArgumentType.getDouble(context, "days")
        Config.save()
        return Ui.reply(context, Ui.plural("skysmapexposer.cmd.your_map_now_counts", Config.staleDays))
    }

    private fun reload(context: CommandContext<FabricClientCommandSource>): Int {
        Config.load()
        Session.start(MapExposerClient.addressOf(Minecraft.getInstance()))
        return Ui.reply(context, Ui.text("skysmapexposer.cmd.reloaded_config_skysmapexposer_json"))
    }

    /** The BlueMap session, or null after saying in chat that this server has none. */
    private fun sessionOrSay(context: CommandContext<FabricClientCommandSource>): Session? =
        Session.current ?: null.also { context.source.sendError(Component.translatable("skysmapexposer.common.no_bluemap")) }

    /** The map bar's Refresh, cooldown and all, so typing it again and again cannot flood the server either. */
    private fun refresh(context: CommandContext<FabricClientCommandSource>): Int {
        sessionOrSay(context) ?: return 0
        return Ui.reply(context, if (MapRefresh.press()) Ui.text("skysmapexposer.cmd.downloading_bluemaps_tiles_again") else MapRefresh.tip())
    }

    private fun refreshAll(context: CommandContext<FabricClientCommandSource>): Int {
        val session = sessionOrSay(context) ?: return 0
        return Ui.reply(context, MapPrep.start(session, MapMods.adapter?.shownDimension(), refresh = true, manual = true))
    }

    private fun prepare(context: CommandContext<FabricClientCommandSource>): Int {
        val session = sessionOrSay(context) ?: return 0
        return Ui.reply(context, MapPrep.status()?.takeIf { MapPrep.preparing } ?: MapPrep.start(session, MapMods.adapter?.shownDimension(), manual = true))
    }

    private fun voxyStatus(context: CommandContext<FabricClientCommandSource>): Int {
        val r = Config.voxySyncRadius
        val text = when {
            !FillTarget.isInstalled("voxy") -> Ui.text("skysmapexposer.voxy.not_installed")
            !Config.farLiveSync || "Voxy" !in Config.farTerrain -> if (r == 0) Ui.text("skysmapexposer.voxy.sync_disabled_full") else Ui.text("skysmapexposer.voxy.sync_disabled", r)
            else -> VoxyLiveSync.status() ?: if (r == 0) Ui.text("skysmapexposer.voxy.sync_idle_full") else Ui.text("skysmapexposer.voxy.sync_idle", r)
        }
        return Ui.reply(context, text)
    }

    private fun setVoxySync(context: CommandContext<FabricClientCommandSource>, on: Boolean): Int {
        // One switch for every ticked mod, so switching it on for Voxy ticks Voxy too.
        Config.farLiveSync = on
        if (on) Config.farTerrain += "Voxy"
        Config.save()
        if (!Config.anyLiveSync) VoxyLiveSync.forget()
        return Ui.reply(context, if (on) farSyncOn(FillTarget.chosen(), Config.voxySyncRadius) else Ui.text("skysmapexposer.voxy.sync_turned_off"))
    }

    /** What `/mapexposer voxy on` answers: the mods that are kept up to date now, and that Voxy is not there if it isn't. */
    internal fun farSyncOn(mods: List<String>, radius: Int): String {
        val names = mods.joinToString(Ui.text("skysmapexposer.common.and"))
        val on = if (radius == 0) Ui.text("skysmapexposer.voxy.sync_enabled_full", names) else Ui.text("skysmapexposer.voxy.sync_enabled", names, radius)
        return listOfNotNull(Ui.text("skysmapexposer.voxy.not_installed").takeIf { "Voxy" !in mods }, on.takeIf { mods.isNotEmpty() }).joinToString(" ")
    }

    private fun setVoxyRadius(context: CommandContext<FabricClientCommandSource>, blocks: Int): Int {
        Config.voxySyncRadius = blocks
        Config.save()
        val text = if (blocks == 0) Ui.text("skysmapexposer.voxy.radius_set_full") else Ui.text("skysmapexposer.voxy.radius_set", blocks)
        return Ui.reply(context, text)
    }

    private fun worldMapStatus(context: CommandContext<FabricClientCommandSource>): Int {
        val r = Config.voxySyncRadius
        val text = when {
            MapMods.adapter?.canLiveSync != true -> Ui.text("skysmapexposer.worldmap.unavailable")
            !Config.worldMapLiveSync -> if (r == 0) Ui.text("skysmapexposer.worldmap.sync_disabled_full") else Ui.text("skysmapexposer.worldmap.sync_disabled", r)
            else -> VoxyLiveSync.worldMapStatus() ?: if (r == 0) Ui.text("skysmapexposer.worldmap.sync_idle_full") else Ui.text("skysmapexposer.worldmap.sync_idle", r)
        }
        return Ui.reply(context, text)
    }

    private fun setWorldMapSync(context: CommandContext<FabricClientCommandSource>, on: Boolean): Int {
        Config.worldMapLiveSync = on
        Config.save()
        if (!Config.anyLiveSync) VoxyLiveSync.forget()
        val r = Config.voxySyncRadius
        return Ui.reply(
            context,
            when {
                on && MapMods.adapter?.canLiveSync != true -> Ui.text("skysmapexposer.worldmap.enabled_unavailable")
                on -> if (r == 0) Ui.text("skysmapexposer.worldmap.sync_enabled_full") else Ui.text("skysmapexposer.worldmap.sync_enabled", r)
                else -> Ui.text("skysmapexposer.worldmap.sync_turned_off")
            },
        )
    }
}
