package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.bluemap.WorldPrompt
import com.skystormer.skysmapexposer.backups.Backups
import net.minecraft.world.level.chunk.LevelChunk
import com.skystormer.skysmapexposer.backups.BackupCommands
import com.skystormer.skysmapexposer.backups.BackupLimit
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.bluemap.SetupPrompt
import com.skystormer.skysmapexposer.download.EdgeFill
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.overlay.CaveNotice
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.MapSyncPlayers
import com.skystormer.skysmapexposer.pins.PlayerBeacon
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.pins.SharedPlayers
import com.skystormer.skysmapexposer.serverdata.ShownLayer
import com.skystormer.skysmapexposer.serverdata.MapSkip
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.sharing.ChatCoords
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.sharing.SyncedLand
import com.skystormer.skysmapexposer.sharing.TerrainSave
import com.skystormer.skysmapexposer.terrain.FarStores
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.VoxyInLine
import com.skystormer.skysmapexposer.terrain.LiveSync
import com.skystormer.skysmapexposer.terrain.VoxyTarget
import com.skystormer.skysmapexposer.tiles.FramePacer
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.Level
import net.minecraft.resources.Identifier

object MapExposerClient : ClientModInitializer {

    private var ticks = 0L

    private var hookChecked = false
    /** The one line saying there is no map mod: once a game, not every world. */
    private var noMapSaid = false
    /** The heads of locked players, as a HUD element of this mod's own. */
    private val BEACON: Identifier = Identifier.fromNamespaceAndPath("skysmapexposer", "locked_players")

    /** Pings the block you are looking at. Unbound until you pick a key in Controls. */
    private val pingKey = KeyMapping(
        "key.skysmapexposer.ping",
        //? if >=26.3 {
        InputConstants.Type.KEYBOARD,
        //?} else {
        /*InputConstants.Type.KEYSYM,
        *///?}
        InputConstants.UNKNOWN.value,
        KeyMapping.Category.register(Identifier.fromNamespaceAndPath("skysmapexposer", "map_exposer")),
    )

    /**
     * Whether one of this mod's optional injections reached [className]. Every injection here is
     * `require = 0`, so a Xaero that has moved the code costs the feature and not the game — but
     * that also means a failed injection is silent. Loading the class and looking for the method
     * mixin would have added is the only way to tell, and it beats wondering why nothing happened.
     */
    fun injected(className: String, method: String): Boolean = try {
        Class.forName(className).declaredMethods.any { it.name.contains(method) }
    } catch (e: Throwable) {
        false
    }

    /** One step of leaving a world; if it fails, the rest still run and the error is logged. */
    private inline fun leaving(what: String, step: () -> Unit) = Log.guarded("Could not let go of $what on leaving the world", step)

    /** "Texture memory 180 / 256 MB", and why it is held back, if it is. */
    fun textureMemory(session: Session): String {
        val pacer = FramePacer.game
        val mb = 1024 * 1024
        val notes = listOfNotNull(
            Ui.plural("skysmapexposer.chat.drawn_steps_coarser", session.tiles.coarser).takeIf { session.tiles.coarser > 0 },
            Ui.text("skysmapexposer.chat.budget_halved_java_memory").takeIf { pacer.heapLow },
            Ui.text("skysmapexposer.chat.map_preparing_waits_game").takeIf { pacer.slow },
        )
        return Ui.text("skysmapexposer.chat.texture_memory_mb", session.tiles.heldBytes / mb, pacer.budgetBytes() / mb) + if (notes.isEmpty()) "" else " (${notes.joinToString("; ")})"
    }

    /** Whether dropping map files onto the game window reaches [SharedTerrain] (`MouseHandlerMixin`). */
    fun dropHookInstalled() = injected("net.minecraft.client.MouseHandler", "skysmapexposer\$onDrop")

    /**
     * The test driver (`AutoTest`), when a test launch names a steps file. It is only in jars built
     * for testing (`-Pautotest`, or a dev client run with `SME_AUTOTEST`), never in a release, so
     * it is found by name: loading it registers its own tick.
     */
    private fun startAutoTest() {
        if (System.getProperty("skysmapexposer.autotest") == null) return
        try {
            Class.forName("com.skystormer.skysmapexposer.AutoTest")
        } catch (e: ClassNotFoundException) {
            Log.warn("A test steps file was given, but this jar was built without the test driver (-Pautotest)")
        }
    }

    override fun onInitializeClient() {
        SharedPlayers.register()
        MapSyncPlayers.register()
        SyncedLand.register()
        Config.load()
        ServerData.register()
        KeyMappingHelper.registerKeyMapping(pingKey)

        // Under the whole HUD, like anything else out in the world: the minimap (Xaero's draws
        // just after this point), crosshair, hotbar, health and XP bars and chat all go over it.
        HudElementRegistry.attachElementBefore(PlayerBeacon.DRAWN_BEFORE, BEACON, PlayerBeacon)

        MapMods.adapter?.init()
        ChatShare.register()
        startAutoTest()

        ClientLifecycleEvents.CLIENT_STARTED.register { UpdateChecker.start() }

        // On the client thread, like leaving, so a quick rejoin never starts before the last leave ends.
        ClientPlayConnectionEvents.JOIN.register { _, _, client ->
            client.execute {
                // Left the last one, but the game dropped what was to let go of it.
                if (left) leaveWorld()
                // Sent on to another world of a network: Voxy may have let go of what it still had in line.
                else if (inWorld) Log.guarded("Could not note what Voxy had not taken in yet") { ServerRecords.current?.doubtInLine() }
                // Sent on without leaving: what is in no notes yet is of the world before.
                noteLast()
                Worlds.joined(Session.recordsFolder(addressOf(client)), MapMods.mapWord)
                enterWorld(client)
                SetupPrompt.joined(addressOf(client))
                askUndo = true
                CaveNotice.forget()
                // A proxy can send you on to another server without a leave. A change of dimension never comes here.
                MarkerFilter.forget()
                ChatShare.forget()
                PlayerPings.forget()
                PlayerBeacon.reset()
            }
        }
        // In single player Fabric calls this on the network thread, where textures can't be freed,
        // so leaving is done on the client thread. And each step on its own, nothing thrown out of
        // here: Fabric only lets go of the connection once every leave handler has returned, so
        // one that throws keeps the whole world you left in memory (the game swallows the error).
        ClientPlayConnectionEvents.DISCONNECT.register { _, client ->
            left = true
            client.execute { if (left) leaveWorld() }
        }
        // The game drops what is still waiting for the client thread as it leaves a world or closes, and that step with
        // it: closing, all is saved here, and else the next tick or join sees to it ([left], [noticeLeft]).
        ClientLifecycleEvents.CLIENT_STOPPING.register { if (inWorld) leaveWorld() }

        // A chunk arriving from the server is what makes Xaero redraw it, so this is the moment
        // your map of it becomes current.
        ClientChunkEvents.CHUNK_LOAD.register { level, chunk ->
            val records = ServerRecords.current ?: return@register
            // Only the server's chunks come here (Bobby's never do, as of Bobby 5.2); kept in case a
            // later Bobby sends its own: one put back from its store is not you being there.
            if (isBobbyChunk(chunk)) return@register
            if (Worlds.current?.saw(dimensionOf(level), chunk.pos.x(), chunk.pos.z(), Clock.nowMinutes()) != false) arrived(chunk, records)
            ServerData.loadedReal(level, chunk.pos.x(), chunk.pos.z())
        }
        ClientChunkEvents.CHUNK_UNLOAD.register { level, chunk ->
            val records = ServerRecords.current ?: return@register
            if (isBobbyChunk(chunk)) return@register
            if (Worlds.current?.saw(dimensionOf(level), chunk.pos.x(), chunk.pos.z(), Clock.nowMinutes()) != false) MapSkip.gone(chunk, records) { records.sawReal(dimensionOf(level), chunk.pos.x(), chunk.pos.z(), Clock.nowMinutes(), arrived = false) }
            ServerData.unloadedReal(level, chunk.pos.x(), chunk.pos.z())
        }

        ClientTickEvents.END_CLIENT_TICK.register { client ->
            val timer = tickTimer ?: return@register tick(client)
            val started = System.nanoTime()
            try {
                tick(client)
            } finally {
                timer(System.nanoTime() - started)
            }
        }

        Commands.register()
    }

    /** Told how long each tick's work took, in nanoseconds: set by the test driver while it runs, null otherwise. */
    @Volatile var tickTimer: ((Long) -> Unit)? = null

    /** From joining a world until everything of it was let go of ([leaveWorld]). Client thread. */
    private var inWorld = false

    /** You left, and it is still to be let go of. Said on the network thread. */
    @Volatile private var left = false
    private var ticksGone = 0

    /** The server's [chunk] is there: you are, too. */
    private fun arrived(chunk: LevelChunk, records: ServerRecords) {
        MapSkip.arrived(chunk, records)
        records.sawReal(dimensionOf(chunk.level), chunk.pos.x(), chunk.pos.z(), Clock.nowMinutes(), arrived = true)
    }

    /** Whether an undo you left before it was done is still to be told of: only once it is known which world you are in. */
    private var askUndo = false

    /** The address of the server you are on, or were last. */
    private var address: String? = null

    /** The job that stopped as you left the world at [address], to be told of once you are in one there again. */
    private var cutOff: String? = null

    /** Starts all that is made for the world you are in now, on the server [Worlds] knows of. Client thread. */
    private fun enterWorld(client: Minecraft) {
        inWorld = true
        val here = addressOf(client)
        cutOff?.takeIf { here == address }?.let { Ui.notice(Ui.text("skysmapexposer.download.stopped_world_left", it)) }
        cutOff = null
        address = here
        Session.start(addressOf(client))
        ServerData.joined()
        MapMods.adapter?.join()
        BackupLimit.look()
    }

    /**
     * You are in another of the server's worlds than the notes in use are for. As leaving it and joining again: all is saved, what is
     * under way stops, and starts anew with the other world's. What the game has of it is noted there, also what came before it
     * was known which world it is ([Worlds.saw]). Client thread.
     */
    private fun changeWorld(client: Minecraft) {
        val worlds = Worlds.current ?: return
        val started = System.currentTimeMillis()
        val chunks = ArrayList<LevelChunk>()
        client.level?.let { level -> forEachServersChunk(client, level) { chunks += it } }
        FarStores.changing()
        leaveWorld(forGood = false)
        Worlds.goOn(worlds, client.level)
        enterWorld(client)
        val records = ServerRecords.current ?: return
        // Before anything is noted of them, as what was known of each until now is asked when it goes.
        chunks.forEach { MapSkip.arrived(it, records) }
        // Those that are gone again first, so what is there now counts as seen last.
        worlds.takeUnsure { dimension, x, z, minute -> records.sawReal(dimension, x, z, minute, arrived = true) }
        chunks.forEach { arrived(it, records) }
        records.saveNew()
        Log.info("Changed to the notes of the world you are in, in {} ms", System.currentTimeMillis() - started)
    }

    /** You leave: chunks that are in no notes yet go to the last world known, so none of them is forgotten. */
    private fun noteLast() {
        val records = ServerRecords.current ?: return
        Worlds.current?.takeUnnoted { dimension, x, z, minute -> records.sawReal(dimension, x, z, minute, arrived = true) }
    }

    /** It is known now that you are in the world the notes in use are for: chunks that waited for that are noted. */
    private fun noteWaiting(client: Minecraft, worlds: Worlds) {
        val records = ServerRecords.current ?: return
        if (!worlds.rightNotes()) return
        worlds.takeUnnoted { dimension, x, z, minute ->
            val chunk = client.level?.takeIf { dimensionOf(it) == dimension }?.chunkSource?.getChunk(x, z, false)
            if (chunk != null && isServersChunk(chunk)) arrived(chunk, records) else records.sawReal(dimension, x, z, minute, arrived = true)
        }
    }

    /** The worlds and dimension the BlueMap in use was last looked at for. */
    private var blueMapFor: Pair<Map<String, String>, String>? = null

    /** Another of the server's worlds can have another BlueMap set, or none ([Config.Server.worlds]): it is changed as you or your map come to one. */
    private fun rightBlueMap(client: Minecraft) {
        val worlds = Worlds.current?.takeIf { it.several && it.settled } ?: return
        val now = worlds.forBlueMap to dimensionOf(client.level ?: return)
        if (now == blueMapFor) return
        val address = addressOf(client)
        if (Config.serverFor(address) == null) return
        blueMapFor = now
        Session.settingsChanged(address)
        WorldPrompt.look(address)
    }

    /** Lets go of the world you left, each step on its own. Again does nothing more. Client thread. */
    private fun leaveWorld(forGood: Boolean = true) {
        left = false
        inWorld = false
        lastLevel = null
        blueMapFor = null
        RegionJob.running?.takeUnless { it.undoes }?.let { cutOff = it.title }
        WorldPrompt.left()
        if (forGood) {
            leaving("the land last seen") { noteLast() }
            SetupPrompt.left()
        }
        leaving("the server's land") { ServerData.left() }
        leaving("the edge of the map") { EdgeFill.forget() }
        leaving("the layer shown") { ShownLayer.forget() }
        leaving("the BlueMap session") { Session.end() }
        leaving("the marker filter") { MarkerFilter.forget() }
        leaving("live sync") { LiveSync.forget() }
        leaving("terrain fill") { TerrainFill.forget() }
        leaving("progress bossbar") { ProgressBossBar.forget() }
        leaving("chat sharing") { ChatShare.forget() }
        leaving("shared map files") { SharedTerrain.forget() }
        leaving("the terrain file being saved") { TerrainSave.forget() }
        leaving("pings") { PlayerPings.forget() }
        leaving("the cave mode note") { CaveNotice.forget() }
        leaving("the map") { MapMods.adapter?.leave() }
        leaving("live sync's copies") { LiveCopies.forget() }
        leaving("unknown biomes") { BiomePicks.forgetUnknown() }
        leaving("hook errors") { HookErrors.forget() }
        leaving("the server's worlds") { Worlds.left() }
    }

    /** Leaves the world ([leaveWorld]) if there has been none for a while and nobody said so. A server moving you on takes a moment too. */
    private fun noticeLeft(client: Minecraft) {
        if (left && client.level == null) return leaveWorld()
        if (!inWorld || client.level != null) {
            ticksGone = 0
        } else if (++ticksGone >= GONE_TICKS) {
            Log.info("The world is gone without a word: letting go of it")
            leaveWorld()
        }
    }

    private const val GONE_TICKS = 200

    /** The world of the last tick, to see when it changes. */
    private var lastLevel: ClientLevel? = null

    /** One [name]d part of a tick. An error in it reaches neither the game, which would close, nor the other parts; it is in the log once. */
    private inline fun part(name: String, work: () -> Unit) {
        try {
            work()
        } catch (e: Throwable) {
            HookErrors.skipped("tick of $name", e)
        }
    }

    /** This mod's work each client tick. */
    private fun tick(client: Minecraft) {
        noticeLeft(client)
        if (!hookChecked) {
            hookChecked = true
            MapMods.adapter?.let { OptionalHooks.check(it.optionalHooks); it.checkHooks() }
            ServerData.mapsCanSkip = MapSkip.check()
            if (!dropHookInstalled()) Log.warn("Could not hook dropping files onto the game; open map files with /mapexposer terrain open")
        }
        client.player?.let { player ->
            Config.takeLoadProblem()?.let { Ui.notice("§e$it") }
            UpdateChecker.notifyPlayer(player)
            if (!noMapSaid && !MapMods.any) {
                noMapSaid = true
                Ui.notice("§e" + Ui.text("skysmapexposer.common.no_map_to_show"))
            }
        }
        part("which world you are in") {
            val changed = Worlds.tick(client.level, MapMods.adapter, ServerRecords.current?.worlds)
            // A restore needs these notes until its files are back. What comes after is seen to as when you leave the server.
            if (changed && inWorld && !left && !Backups.usesNotes) changeWorld(client)
            else if (!changed) Worlds.current?.let { if (!it.isWaiting && it.settled) noteWaiting(client, it) }
            if (inWorld && !left && !Worlds.waiting && !Backups.usesNotes) rightBlueMap(client)
            FarStores.tick(client.level)
            if (askUndo && inWorld && !Worlds.waiting) {
                askUndo = false
                BackupCommands.joined()
            }
        }
        part("the map") { MapMods.adapter?.tick(client, Session.current) }
        part("biome highlights") { BiomePicks.tick() }
        part("pins") { MapPins.tick(client.gui.screen()) }
        part("a job's progress") { RegionJob.tick() }
        part("backups") { BackupLimit.tick() }
        part("saving a terrain file") { TerrainSave.tick() }
        part("chat sharing") { ChatShare.tick() }
        part("positions in chat") { ChatCoords.tick() }
        part("pings") { PlayerPings.tick() }
        part("the ping key") { while (pingKey.consumeClick()) PlayerPings.sendLookedAt()?.show() }
        part("frame pacing") { FramePacer.game.tick() }
        part("picture uploads") { PictureUploads.tick() }
        part("preparing the map") { MapPrep.tick(Session.current) }
        part("the memory guard") { MemoryGuard.tickGame() }
        part("terrain fill") { TerrainFill.tick(client) }
        part("live sync") { LiveSync.tick(Session.current) }
        part("the server's land") { ServerData.tick(client) }
        part("the edge of the map") { EdgeFill.tick(client) }
        part("land kept off the map") { MapSkip.tick(client.level) }
        // Not once the world is gone: Voxy's queue is then empty because it was thrown away.
        if (client.level != null) VoxyInLine.game.look(VoxyTarget::queued)
        part("progress bossbar") { ProgressBossBar.tick(client) }
        part("the cave mode note") { CaveNotice.tick(client) }
        val session = Session.current
        session?.tickLiveTiles(MapMods.adapter?.shownDimension(), client.level?.let(::dimensionOf))
        val records = ServerRecords.current ?: return
        ticks++
        // Chunks you stay near are kept up to date by Xaero, so they stay current here too.
        if (ticks % 400 == 0L && !Worlds.waiting) recordLoadedChunks(client, records)
        // Every 20 seconds, and as you go to another dimension.
        if (ticks % 400 == 0L || client.level !== lastLevel) records.saveNew()
        lastLevel = client.level
        if (ticks % 6000 == 0L) if (session != null) session.saveRecords() else records.save()
    }

    /**
     * The server's address, or `singleplayer` for a world on this computer: BlueMap also runs in
     * single player, on its own local web server, and can be listed in the config under that name.
     */
    fun addressOf(client: Minecraft): String? =
        client.currentServer?.ip ?: if (client.hasSingleplayerServer()) SINGLE_PLAYER else null

    /** What every world on this computer is called, to the config and [addressOf]. */
    const val SINGLE_PLAYER = "singleplayer"

    fun dimensionOf(level: Level): String = level.dimension().identifier().toString()

    /** The dimension you are in; null outside a world. */
    fun here(): String? = Minecraft.getInstance().level?.let(::dimensionOf)

    /** Whether [chunk] is one Bobby put back from its store rather than one the server sent. Bobby is optional, so by name. */
    fun isBobbyChunk(chunk: Any): Boolean = chunk.javaClass.name.startsWith("de.johni0702.minecraft.bobby.")

    /** Whether [chunk], what the game has at some place, is there and the server's own, not one Bobby shows. */
    fun isServersChunk(chunk: Any?): Boolean = chunk != null && !isBobbyChunk(chunk)

    /**
     * Whether the server has sent you chunk ([chunkX], [chunkZ]) and you still have it. Not told by the
     * render distance: with Bobby that is your own setting, however little of it the server sends.
     */
    fun hasServersChunk(level: ClientLevel, chunkX: Int, chunkZ: Int): Boolean =
        isServersChunk(level.chunkSource.getChunk(chunkX, chunkZ, false))

    private fun recordLoadedChunks(client: Minecraft, records: ServerRecords) {
        val level = client.level ?: return
        val dimension = dimensionOf(level)
        val now = Clock.nowMinutes()
        forEachServersChunk(client, level) { records.visits.record(dimension, it.pos.x(), it.pos.z(), now) }
    }

    private inline fun forEachServersChunk(client: Minecraft, level: ClientLevel, what: (LevelChunk) -> Unit) {
        val player = client.player ?: return
        val radius = client.options.effectiveRenderDistance
        val centreX = player.chunkPosition().x()
        val centreZ = player.chunkPosition().z()
        for (chunkX in centreX - radius..centreX + radius) {
            for (chunkZ in centreZ - radius..centreZ + radius) {
                // Bobby answers for the chunks it shows past the server's view, and makes the render
                // distance yours rather than the server's: those are not you being there.
                level.chunkSource.getChunk(chunkX, chunkZ, false)?.let { if (isServersChunk(it)) what(it) }
            }
        }
    }
}
