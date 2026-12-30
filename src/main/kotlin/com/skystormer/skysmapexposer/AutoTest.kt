package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.FillEstimate
import com.skystormer.skysmapexposer.download.xaero.XaeroDownload
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.biomes.BiomeZoom
import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.download.BlockArea
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.tiles.MapRefresh
import com.skystormer.skysmapexposer.tiles.TileStore
import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.client.Screenshot
import net.minecraft.client.gui.components.ChatComponent
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.multiplayer.chat.GuiMessage
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Style
import net.minecraft.world.Difficulty
import net.minecraft.world.level.GameType
import net.minecraft.world.level.LevelSettings
import net.minecraft.world.level.WorldDataConfiguration
import net.minecraft.world.level.levelgen.WorldOptions
import net.minecraft.world.level.levelgen.presets.WorldPresets
import java.nio.file.Files
import java.nio.file.Path

/**
 * For testing in a development client only: from the title screen or a world, runs the steps in the file named by
 * the `skysmapexposer.autotest` system property, one a tick, and logs each ("AutoTest: …"), so a
 * test run can be driven and looked at without anyone at the keyboard. Without the property, which
 * only a development launch sets, it does nothing.
 *
 * One step a line; `#` starts a comment:
 * - `wait <seconds>`
 * - `waitplayer <name>` waits until that player is on the server, to keep two test clients in step
 * - `waitchat <text>` waits until a chat line containing that text has arrived
 * - `cmd <command>` runs a command as if typed in chat, this mod's client commands included
 * - `chat <text>` says something
 * - `look <yaw> <pitch>` turns you to look that way
 * - `key <key>` presses a key once, by the game's name for it, e.g. `key.keyboard.m`
 * - `screenshot` takes a screenshot (F2's), into `screenshots/`
 * - `waypoint <x> <y> <z> <name>` adds a waypoint there, in the dimension you are in, as an added shared one is
 * - `waypointin <dimension> <x> <y> <z> <name>` adds one to that dimension's waypoints
 * - `mywaypoints` logs the waypoints the installed map would offer to share
 * - `shareeveryone [dimension]` shares two of your waypoints of a dimension with everyone, in chat
 * - `jmtype <Day|Night|Topo|Biome>` switches JourneyMap's full-screen map to that type
 * - `biomecheck` logs how often [BiomeZoom] picks the biome the game shows, around you
 * - `click <text>` runs the newest chat button reading that, e.g. `click [Add waypoints]`
 * - `fill <blocks>` starts a terrain fill that far around you, as the settings button does
 * - `fillwait` waits for a terrain fill to finish, then logs how it went; `fillstop` stops it, as the settings button does
 * - `fillsource <HYBRID|SURFACE|DETAILED_3D>` selects the source for terrain fill and live sync
 * - `synclog [chunkX chunkZ]` logs live-sync status, and optionally the stored hashes for a chunk
 * - `voxyblock <x> <y> <z>` logs the block Voxy has there
 * - `mapzoom <scale>` zooms the open world map to that many pixels a block (Xaero eases to it)
 * - `refresh` presses the map bar's Refresh button
 * - `goto <x> <z> [dimension]` sends the installed map's full-screen map there, as the player list's Go to does
 * - `mouse <x> <y>` puts the mouse there, in window pixels, so maps see it move
 * - `close` closes whatever screen is open
 * - `menurows` / `menupick <text>` logs the rows of Xaero's open right-click menu, or picks the first with that text
 * - `editmenu` opens the right-click menu editor
 * - `clipboard` logs what is on the clipboard; `filehash <path>` the first bytes of a file's MD5, under the game folder
 * - `xaerolayer` logs the dimension and cave layer Xaero's world map is on, as the writers see it
 * - `sharescreen` opens the share screen for your first waypoint here, as a waypoint's Share… does
 * - `settings` opens the settings screen; `settingslog` logs the settings as they would be saved (servers left out)
 * - `widgets` logs what every widget on the open screen says; `bounds` where each is; `press <text>` clicks the first one starting with that
 * - `pingkey` logs what the ping key would do; `litematica <file> <x> <y> <z>` places a schematic (Litematica installed)
 * - `boxset <start>|<text>` puts <text> in the open screen's first text box whose text starts with <start>, nested ones too;
 *   `boxes` logs every text box's text, `errors` what each settings row says is wrong; `pressall <text>|<text>…` presses
 *   every button, nested ones too, reading one of those (the settings' Yes and No, say)
 * - `zoom in|out` zooms the open screen, as JourneyMap's full-screen map does
 * - `gotoplayer` centres the map on the first player BlueMap lists in your dimension
 * - `openmap <file>` opens a file from the shared maps folder; `download minX minZ maxX maxZ` and `downloadwait`
 *   download from BlueMap into Xaero's map; `mapdownload minX minZ maxX maxZ` into whichever map is installed, and
 *   `mapwait` waits for it or an added map file
 * - `addshared blank|all` adds the map file opened last, as its chat button would
 * - `pretendfree <MB>|off` tells every check of room on the drive it has that much free, to test running short; `off` goes back to the drive's own
 * - `pickbiome <biome>` picks that biome for the highlight, as the map bar would
 * - `guessat <x> <z>` logs the overlay's guess at the biome of that block, as the line under the mouse names it
 * - `overlaycounts <map> <tileX> <tileZ>` logs the Xaero overlay's kept and blank tile frames since last asked, and that finest tile's state
 * - `button left|right down|up` and `moveto <x> <y>`: real mouse input through Minecraft's own handler; `wheel <clicks>` the wheel (negative: down)
 * - `hover <across> <down> <text>` puts the mouse that share (0 to 1) across and down the widget reading <text>, or the panel of that id (`skysmapexposer:find`), and says if it leaves the screen
 * - `type <text>` types into the text box that has the focus
 * - `rightdown|rightdrag|rightup [<x> <y>]` the right mouse button on the open screen
 * - `join <world>` opens that singleplayer world, first making it (creative, peaceful) if needed
 * - `server <address>` joins that server
 * - `guiscale <n>` sets the GUI scale (0 auto); `window <width> <height>` sizes the window
 * - `waitworld` waits until you are in a world with no screen open
 * - `leave` saves and quits to the title screen, as the pause menu does
 * - `waittitle` waits until you are back on the title screen
 * - `headlog on|off` logs, every frame, where each player head is drawn and where BlueMap last put them
 * - `heap` collects garbage and logs the memory in use, for checking that leaving frees it; `fps` logs the frame rate, `fpslog on|off` logs it every second
 * - `quit` closes the game
 *
 * Saving the file again once it has finished runs it again.
 */
object AutoTest {

    private val file: Path? = System.getProperty("skysmapexposer.autotest")?.let { Path.of(it) }
    private var steps: ArrayDeque<String>? = null
    private var started = false
    private var waitUntil = 0L
    private var loadedFrom = 0L

    // Loaded by name from MapExposerClient, only in jars built with the test driver.
    init {
        ClientTickEvents.END_CLIENT_TICK.register(::tick)
        MapExposerClient.tickTimer = ::tookTick
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
            net.minecraft.resources.Identifier.fromNamespaceAndPath("skysmapexposer", "autotest_heads"),
            object : net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement {
                //? if >=26.4 {
                /*override fun extractRenderState(graphics: net.minecraft.client.gui.GuiGraphicsExtractor) {
                *///?} else {
                override fun extractRenderState(graphics: net.minecraft.client.gui.GuiGraphicsExtractor, delta: net.minecraft.client.DeltaTracker) {
                //?}
                    if (headLogging) logHeads()
                }
            },
        )
    }

    // `headlog on|off`: every frame, each player head answered since the last frame: where it is drawn
    // and where BlueMap last put them, by [PlayerMotion]'s own record of its answers.
    private var headLogging = false
    private val headsLogged = HashMap<Any, Long>()

    private fun logHeads() {
        val motion = com.skystormer.skysmapexposer.pins.PlayerMotion
        val entries = motion.javaClass.getDeclaredField("entries").apply { isAccessible = true }.get(motion) as Map<*, *>
        for ((key, entry) in entries) {
            entry ?: continue
            fun field(name: String) = entry.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(entry)
            val at = field("askedAt") as Long
            if (headsLogged.put(key!!, at) == at) continue
            val reported = field("askedWith") as? com.skystormer.skysmapexposer.pins.Markers.Player ?: continue
            val answer = field("answer") as DoubleArray
            val dimension = key.javaClass.getDeclaredField("dimension").apply { isAccessible = true }.get(key)
            Log.info("AutoTest: head {} {} {} {} {} rep {} {}", reported.label, dimension, System.currentTimeMillis(),
                "%.3f".format(answer[0]), "%.3f".format(answer[2]), "%.3f".format(reported.x), "%.3f".format(reported.z))
        }
    }

    /** Everything on [screen], and inside whatever holds more (a list's rows, a row's boxes), depth first. */
    private fun nested(screen: net.minecraft.client.gui.components.events.ContainerEventHandler): List<net.minecraft.client.gui.components.events.GuiEventListener> =
        screen.children().flatMap { child -> listOf(child) + ((child as? net.minecraft.client.gui.components.events.ContainerEventHandler)?.let(::nested) ?: emptyList()) }

    fun tick(client: Minecraft) {
        val file = file ?: return
        if (client.gui.overlay() != null) return // still loading the game or its resources
        val now = System.currentTimeMillis()
        fpsSample(client, now)
        // Saving the file again runs it again, so steps can be changed without restarting the game.
        val changed = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0L)
        if (!started || (steps == null && changed != loadedFrom)) {
            started = true
            loadedFrom = changed
            steps = ArrayDeque(Files.readAllLines(file).map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() })
            waitUntil = now + START_DELAY
            Log.info("AutoTest: {} steps from {}", steps!!.size, file)
        }
        val queue = steps ?: return
        if (now < waitUntil) return
        val step = queue.removeFirstOrNull() ?: run {
            Log.info("AutoTest: done")
            steps = null
            return
        }
        Log.info("AutoTest: {}", step)
        val verb = step.substringBefore(' ')
        val rest = step.substringAfter(' ', "")
        try {
            val player by lazy { client.player ?: error("not in a world") }
            when (verb) {
                "wait" -> waitUntil = now + (rest.toDouble() * 1000).toLong()
                "waitplayer" -> {
                    if (ChatShare.others().none { it == rest }) {
                        queue.addFirst(step)
                        waitUntil = now + 1_000L
                    }
                }
                "waitchat" -> {
                    if (!chatHas(client, rest)) {
                        queue.addFirst(step)
                        waitUntil = now + 500L
                    }
                }
                "cmd" -> player.connection.sendCommand(rest.removePrefix("/"))
                "chat" -> player.connection.sendChat(rest)
                "look" -> {
                    val (yaw, pitch) = rest.split(' ').map { it.toFloat() }
                    player.setYRot(yaw)
                    player.setXRot(pitch)
                    player.yRotO = yaw
                    player.xRotO = pitch
                }
                "key" -> KeyMapping.click(InputConstants.getKey(rest))
                "screenshot" -> Screenshot.grab(client, false)
                "waypoint" -> {
                    val parts = rest.split(' ', limit = 4)
                    val (x, y, z) = parts.take(3).map { it.toInt() }
                    val name = parts.getOrElse(3) { "Test" }
                    val dimension = client.level?.let(MapExposerClient::dimensionOf) ?: return
                    Log.info("AutoTest: {}", MapMods.adapter?.addWaypoints(dimension, "AutoTest", listOf(ShareFormat.SharedWaypoint(name, name.take(1), x, y, z, true, 0)))?.said)
                }
                "waypointin" -> {
                    val parts = rest.split(' ', limit = 5)
                    val (x, y, z) = parts.subList(1, 4).map { it.toInt() }
                    val name = parts.getOrElse(4) { "Test" }
                    Log.info("AutoTest: {}", MapMods.adapter?.addWaypoints(parts[0], "AutoTest", listOf(ShareFormat.SharedWaypoint(name, name.take(1), x, y, z, true, 0)))?.said)
                }
                "jmtype" -> {
                    // JourneyMap's full-screen map to Day, Night, Topo or Biome, through its API (found by name, so no JourneyMap is needed to build this).
                    val screen = client.gui.screen() ?: return
                    val types = Class.forName("journeymap.api.v2.common.Context\$MapType")
                    val type = types.enumConstants.first { (it as Enum<*>).name.equals(rest, ignoreCase = true) }
                    // In the dimension the map shows, which the dimension toggle may have changed from yours.
                    val shown = screen.javaClass.getMethod("getUiState").invoke(screen)?.let { it.javaClass.getField("dimension").get(it) } ?: client.level?.dimension()
                    screen.javaClass.getMethod("updateMapType", types, Int::class.javaObjectType, net.minecraft.resources.ResourceKey::class.java)
                        .invoke(screen, type, null, shown)
                }
                "biomecheck" -> {
                    // Our copy of the game's per-block biome rule against the game's own, at the surface around you.
                    val level = client.level ?: return
                    val seed = BiomeZoom.seed()
                    var same = 0
                    var total = 0
                    val random = java.util.Random(1)
                    repeat(2000) {
                        val x = player.blockX + random.nextInt(256) - 128
                        val z = player.blockZ + random.nextInt(256) - 128
                        val y = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) - 1
                        if (!level.hasChunk(x shr 4, z shr 4)) return@repeat
                        //? if >=26.4 {
                        /*val ours = level.getUncachedBiome(x shr 2, y shr 2, z shr 2)
                        *///?} else {
                        if (seed == null) return@repeat
                        val cell = BiomeZoom.cellOf(seed, x, y, z)
                        val ours = level.getNoiseBiome((cell shr 32).toInt(), y shr 2, cell.toInt())
                        //?}
                        total++
                        if (ours.unwrapKey() == level.getBiome(net.minecraft.core.BlockPos(x, y, z)).unwrapKey()) same++
                    }
                    Log.info("AutoTest: biome rule matches the game at {} of {} blocks (seed {})", same, total, if (seed == null) "unknown" else "known")
                }
                "shareeveryone" -> {
                    val mine = MapMods.adapter?.myWaypoints(rest.ifBlank { null })
                    Log.info("AutoTest: {}", mine?.let { ChatShare.shareWaypointsWithEveryone(it.first, it.second.take(2).map { w -> w.waypoint }) } ?: "no waypoints")
                }
                // Xaero's open right-click menu: `menurows` logs its rows, `menupick <text>` picks the first row with that text.
                "menurows", "menupick" -> {
                    val screen = client.gui.screen() ?: return
                    val menu = screen.javaClass.getDeclaredField("rightClickMenu").apply { isAccessible = true }.get(screen)
                    if (menu == null) {
                        Log.info("AutoTest: no right-click menu open")
                        return
                    }
                    val options = menu.javaClass.getDeclaredField("actionOptions").apply { isAccessible = true }.get(menu) as List<*>
                    val texts = options.map { (it!!.javaClass.getMethod("getDisplayName").invoke(it) as Component).string }
                    Log.info("AutoTest: menu rows: {}", texts.joinToString(" | "))
                    if (verb == "menupick") {
                        val i = texts.indexOfFirst { rest in it }
                        Log.info("AutoTest: picking row {}", i)
                        if (i >= 0) menu.javaClass.getMethod("selectId", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(menu, i, false)
                    }
                }
                "settings" -> Ui.open(com.skystormer.skysmapexposer.gui.SettingsScreen.create(
                    client.gui.screen() ?: if (client.level != null) net.minecraft.client.gui.screens.PauseScreen(true) else TitleScreen()))
                "settingslog" -> Log.info("AutoTest: settings: {}", Config.toJson().apply { remove("servers") })
                // `widgets`: every widget on the screen open, by what it says; `press <text>`: a left click in the
                // middle of the first one whose text starts so, through the screen as a real click goes.
                "widgets" -> Log.info("AutoTest: widgets: {}", client.gui.screen()?.children()?.filterIsInstance<net.minecraft.client.gui.components.AbstractWidget>()
                    ?.joinToString(" | ") { it.message.string + if (it.active) "" else " (off)" })
                // `bounds`: where every widget on the screen open is, one line each, to compare layouts.
                "bounds" -> client.gui.screen()?.children()?.filterIsInstance<net.minecraft.client.gui.components.AbstractWidget>()?.forEach {
                    Log.info("AutoTest: bounds {} {} {} {} {}", it.x, it.y, it.width, it.height, it.message.string)
                }
                "press" -> {
                    val screen = client.gui.screen() ?: return Log.warn("AutoTest: no screen to press on")
                    val widget = screen.children().filterIsInstance<net.minecraft.client.gui.components.AbstractWidget>()
                        .firstOrNull { it.widgetVisible && it.active && it.message.string.startsWith(rest) } ?: return Log.warn("AutoTest: nothing reads '{}'", rest)
                    val event = net.minecraft.client.input.MouseButtonEvent(widget.x + widget.width / 2.0, widget.y + widget.height / 2.0,
                        net.minecraft.client.input.MouseButtonInfo(com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT, 0))
                    screen.mouseClicked(event, false)
                    screen.mouseReleased(event)
                    Log.info("AutoTest: pressed '{}', now on {}", widget.message.string, client.gui.screen()?.javaClass?.simpleName)
                }
                "editmenu" -> Ui.open(com.skystormer.skysmapexposer.gui.MenuEditScreen(client.gui.screen(), if (MapMods.xaeroWorldMap) MenuLayout.XAERO else MenuLayout.JOURNEYMAP))
                "mywaypoints" -> Log.info("AutoTest: my waypoints: {}", MapMods.adapter?.myWaypoints()?.let { (d, w) -> "$d: " + w.joinToString { it.label + " [" + it.set + "]" } })
                "clipboard" -> Log.info("AutoTest: clipboard: {}", client.keyboardHandler.clipboard)
                // `xaerolayer`: the dimension and cave layer Xaero's world map is on, as the writers see it.
                "xaerolayer" -> Log.info("AutoTest: xaero layer: {}", com.skystormer.skysmapexposer.download.xaero.XaeroWriter.shown().let { (s, why) -> s?.let { "${it.dimensionId} layer ${it.layer}" } ?: why })
                // `filehash <path under the game folder>`: a file's first bytes of MD5, to see it change and go back.
                "filehash" -> {
                    val file = client.gameDirectory.toPath().resolve(rest)
                    val hash = if (java.nio.file.Files.exists(file)) java.security.MessageDigest.getInstance("MD5").digest(java.nio.file.Files.readAllBytes(file)).take(4).joinToString("") { "%02x".format(it) } else "none"
                    Log.info("AutoTest: filehash {} {}", file.fileName, hash)
                }
                // `sharescreen`: the share screen for your first waypoint here, as the waypoint's Share… opens it.
                "sharescreen" -> {
                    val (dimension, mine) = MapMods.adapter?.myWaypoints() ?: return Log.warn("AutoTest: no waypoints")
                    val first = mine.firstOrNull() ?: return Log.warn("AutoTest: no waypoints")
                    Ui.open(com.skystormer.skysmapexposer.gui.ShareScreen.forWaypoint(client.gui.screen(), dimension, first.waypoint))
                }
                "click" -> {
                    val command = buttonCommand(client, rest)
                    if (command == null) Log.warn("AutoTest: no chat button '{}'", rest)
                    else player.connection.sendCommand(command.removePrefix("/"))
                }
                "fill" -> {
                    com.skystormer.skysmapexposer.terrain.TerrainFill.radius = rest.toInt()
                    Log.info("AutoTest: {}", com.skystormer.skysmapexposer.terrain.TerrainFill.start())
                }
                "fillcheck" -> {
                    com.skystormer.skysmapexposer.terrain.TerrainFill.radius = rest.toInt()
                    com.skystormer.skysmapexposer.terrain.FillEstimate.check { problem, estimate -> Log.info("AutoTest: fill check: {}", problem ?: estimate?.text) }
                }
                "fillstop" -> {
                    com.skystormer.skysmapexposer.terrain.TerrainFill.cancel()
                    Log.info("AutoTest: fill stop pressed")
                }
                "fillsource" -> {
                    Config.terrainFillSource = Config.TerrainFillSource.valueOf(rest)
                    Log.info("AutoTest: fill source {}", Config.terrainFillSource)
                }
                "synclog" -> {
                    val session = Session.current ?: return Log.warn("AutoTest: sync has no session")
                    val dimension = client.level?.dimension()?.identifier()?.toString() ?: return
                    val sync = com.skystormer.skysmapexposer.terrain.LiveSync
                    Log.info("AutoTest: sync Voxy {} ({} 3D), worldmap {}: {} / {}", session.voxySyncIndex.count(dimension),
                        session.voxySyncIndex.countHires3d(dimension), session.worldMapSyncIndex.count(dimension), sync.status(), sync.worldMapStatus())
                    if (rest.isNotBlank()) {
                        val (cx, cz) = rest.split(' ').map(String::toInt)
                        Log.info("AutoTest: sync chunk {} {} Voxy {} worldmap {}", cx, cz, session.voxySyncIndex.get(dimension, cx, cz),
                            session.worldMapSyncIndex.get(dimension, cx, cz))
                    }
                }
                "voxyblock" -> {
                    val (x, y, z) = rest.split(' ').map(String::toInt)
                    val level = client.level ?: return
                    val engine = me.cortex.voxy.commonImpl.WorldIdentifier.of(level)?.getOrCreateEngine() ?: return Log.warn("AutoTest: no Voxy here")
                    val ground = com.skystormer.skysmapexposer.terrain.readGround(engine, net.minecraft.world.level.ChunkPos(x shr 4, z shr 4), level.minY, level.height)
                    val id = ground[com.skystormer.skysmapexposer.terrain.DrawnGround.cell(x and 15, y - level.minY, z and 15)]
                    Log.info("AutoTest: Voxy at {}: {}", rest, engine.mapper.getBlockStateFromBlockId(me.cortex.voxy.common.world.other.Mapper.getBlockId(id)).block.descriptionId)
                }
                "bobbyblock" -> {
                    val pos = rest.split(' ').map(String::toInt).let { (x, y, z) -> net.minecraft.core.BlockPos(x, y, z) }
                    val chunk = net.minecraft.world.level.ChunkPos(pos.x shr 4, pos.z shr 4)
                    val manager = (client.level?.chunkSource as? de.johni0702.minecraft.bobby.ext.ClientChunkCacheExt)?.bobby_getFakeChunkManager() ?: return Log.warn("AutoTest: no Bobby here")
                    val saved = manager.storage.loadTag(chunk).get().map(com.skystormer.skysmapexposer.terrain.BobbyTarget::isOurs)
                    Log.info("AutoTest: Bobby at {}: shows {}, saved chunk is ours: {}", rest, manager.getChunk(chunk.x(), chunk.z())?.getBlockState(pos)?.block?.descriptionId, saved)
                }
                "dhblock" -> {
                    val (x, y, z) = rest.split(' ').map(String::toInt)
                    val level = client.level ?: return
                    val api = com.seibel.distanthorizons.api.DhApi.Delayed.terrainRepo
                    val wrapper = com.seibel.distanthorizons.api.DhApi.Delayed.worldProxy.allLoadedLevelWrappers.firstOrNull { it.wrappedMcObject === level } ?: return Log.warn("AutoTest: no DH here")
                    // Not on the game's thread: DH may need that to answer.
                    background("AutoTest DH") {
                        val ours = com.skystormer.skysmapexposer.terrain.SyncTargets.open("Distant Horizons", Session.current!!, level).getOrThrow().let { dh ->
                            (dh.has(listOf(net.minecraft.world.level.ChunkPos(x shr 4, z shr 4))).single() == com.skystormer.skysmapexposer.terrain.Has.BLUEMAPS).also { dh.close() }
                        }
                        api.createSoftCache().use { cache ->
                            val point = api.getSingleDataPointAtBlockPos(wrapper, x, y, z, cache)
                            Log.info("AutoTest: DH at {}: {}, chunk is ours: {}", rest, point.payload?.blockStateWrapper?.serialString ?: point.message, ours)
                        }
                    }
                }
                "copylog" -> Log.info("AutoTest: {}", com.skystormer.skysmapexposer.terrain.LiveSync.status())
                "fillwait" -> {
                    if (com.skystormer.skysmapexposer.terrain.TerrainFill.running) {
                        queue.addFirst(step)
                        waitUntil = now + 2_000L
                    } else {
                        Log.info("AutoTest: fill: {}", com.skystormer.skysmapexposer.terrain.TerrainFill.status())
                    }
                }
                "mapzoom" -> (client.gui.screen() as? XaeroCamera)?.skysmapexposerSetZoom(rest.toDouble())
                "refresh" -> Log.info("AutoTest: refresh pressed: {}", MapRefresh.press())
                // `zoom out` / `zoom in`: the screen open's own zoomOut() / zoomIn(), as JourneyMap's full-screen map has.
                "zoom" -> client.gui.screen()?.let { it.javaClass.getMethod(if (rest == "in") "zoomIn" else "zoomOut").invoke(it) }
                // `gotoplayer`: the map centred on the first player BlueMap lists in your dimension.
                "gotoplayer" -> {
                    val dimension = client.level?.let(MapExposerClient::dimensionOf) ?: return
                    val session = Session.current ?: return
                    val player = session.server.mapFor(dimension)?.let(session.markers::players)?.firstOrNull() ?: return Log.info("AutoTest: no players listed")
                    Log.info("AutoTest: go to {}: {}", player.label, MapPins.goTo(dimension, player.x.toInt(), player.z.toInt(), client.gui.screen(), player.uuid))
                }
                // `addshared blank|all`: the map file opened last, added to the map in use, as its chat button would.
                // `openmap <file>`: a file in the shared maps folder opened, as `/mapexposer terrain open` does.
                "openmap" -> SharedTerrain.open(SharedTerrain.folder.resolve(rest.trim()))
                // `pretendfree <MB>|off`: every check of room on the drive is told it has that much free, so running short
                // is tested without filling a drive; `off` goes back to the drive's own.
                "pretendfree" -> {
                    com.skystormer.skysmapexposer.download.DownloadCheck.pretendFree = rest.trim().takeIf { it != "off" }?.toLong()?.shl(20)
                    Log.info("AutoTest: pretend free: {}", rest.trim())
                }
                // `download <minX> <minZ> <maxX> <maxZ>`: a download from BlueMap into Xaero's map; `downloadwait` waits for it.
                "download" -> rest.trim().split(' ').map(String::toInt).let { (a, b, c, d) ->
                    Log.info("AutoTest: download: {}", com.skystormer.skysmapexposer.download.xaero.XaeroDownload.start(BlockArea(a, b, c, d), false, null))
                }
                // `mapdownload <minX> <minZ> <maxX> <maxZ>`: a download from BlueMap into whichever map is installed, by its own
                // menu's path; `mapwait` waits for it, or for an added map file, to finish.
                "mapdownload" -> rest.trim().split(' ').map(String::toInt).let { (a, b, c, d) ->
                    Log.info("AutoTest: map download: {}", MapMods.adapter?.download(false, ShareFormat.Area(a shr 4, b shr 4, c shr 4, d shr 4)))
                }
                // `mapwait`, or `mapwait now` to go on the moment it is over.
                "mapwait" -> RegionJob.busyStatus()?.let {
                    queue.addFirst(step)
                    waitUntil = now + if (rest == "now") 20L else 1_000L
                } ?: Log.info("AutoTest: map job done")
                "downloadwait" -> if (RegionJob.running != null) {
                    queue.addFirst(step)
                    waitUntil = now + 1_000L
                } else {
                    Log.info("AutoTest: download: {}", RegionJob.status())
                }
                "addshared" -> {
                    val id = SharedTerrain.lastOpened() ?: return Log.info("AutoTest: no map file open")
                    val file = SharedTerrain.opened(id) ?: return
                    Log.info("AutoTest: add shared: {}", MapMods.adapter?.addSharedTerrain(file, id, rest != "all", true))
                }
                // `pickbiome minecraft:plains`: the biome picked for the highlight, as the map bar would.
                "pickbiome" -> BiomeGrids.keyOf(rest)?.let { if (!BiomePicks.isPicked(it)) BiomePicks.toggle(it) }
                // `jmcache <name> x1 z1 x2 z2`: JourneyMap's chunk cache over those regions, as counts of each kind of chunk
                // and a number for what is in this mod's (blocks, heights, biomes), and what is drawn of its topo and biome maps.
                "jmcache" -> {
                    val (name, x1, z1, x2, z2) = rest.split(' ')
                    val level = client.level ?: return
                    val dimension = MapExposerClient.dimensionOf(level)
                    val folder = com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.dimensionFolder(dimension) ?: return
                    val kinds = java.util.TreeMap<String, Int>()
                    var hash = 0L
                    val pixels = java.util.TreeMap<String, Int>()
                    // Explored chunks: with no picture on a map, or still down as drawn by this mod.
                    val real = java.util.TreeMap<String, Int>()
                    val blank = ArrayList<String>()
                    val server = Session.folderHere() ?: return
                    for (rz in z1.toInt()..z2.toInt()) for (rx in x1.toInt()..x2.toInt()) {
                        val file = com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache.file(folder.resolve("chunk_cache"), rx, rz)
                        val maps = com.skystormer.skysmapexposer.download.journeymap.JourneyMapOtherMaps
                        val record = maps.drawnFile(maps.drawnFolder(server, dimension, folder.resolve("day")), rx, rz)
                        val drawn = if (java.nio.file.Files.exists(record)) java.nio.file.Files.readAllBytes(record) else null
                        val pictures = listOf("topo", "biome").associateWith { map ->
                            com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.regionFile(folder.resolve(map), rx, rz)
                                .takeIf(java.nio.file.Files::exists)?.let(com.skystormer.skysmapexposer.journeymap.JourneyMapFiles::read)
                        }
                        com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache.readRegion(file, level.registryAccess(), withBlocks = true).forEachIndexed { i, chunk ->
                            val kind = com.skystormer.skysmapexposer.download.journeymap.JourneyMapCacheWrites.kindOf(chunk)
                            kinds.merge(kind.name, 1, Int::plus)
                            if (kind.name == "REAL") {
                                if (drawn != null && drawn[i].toInt() != 0) real.merge("noted", 1, Int::plus)
                                for ((map, picture) in pictures) {
                                    val at = (i shr 5) * 16 * 512 + (i and 31) * 16
                                    if (picture == null || (0 until 256).all { picture[at + (it shr 4) * 512 + (it and 15)] ushr 24 == 0 }) {
                                        real.merge("no " + map, 1, Int::plus)
                                        if (map == "topo") blank += "${rx * 32 + (i and 31)},${rz * 32 + (i shr 5)}"
                                    }
                                }
                            }
                            if (chunk == null || kind.name != "ADDED") return@forEachIndexed
                            for (c in 0 until 256) {
                                val top = chunk.surface!![c]
                                hash = hash * 31 + top
                                for (y in maxOf(chunk.minBuild, top - 12) until top) hash = hash * 31 + net.minecraft.world.level.block.Block.getId(chunk.blockAt(c and 15, y, c shr 4))
                                hash = hash * 31 + (chunk.biomeAt(c and 15, c shr 4, null)?.identifier()?.hashCode() ?: 0)
                            }
                            hash = hash * 31 + i
                        }
                        for (map in listOf("day", "topo", "biome")) {
                            val picture = com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.regionFile(folder.resolve(map), rx, rz)
                            if (java.nio.file.Files.exists(picture)) com.skystormer.skysmapexposer.journeymap.JourneyMapFiles.read(picture)?.let { read -> pixels.merge(map, read.count { it ushr 24 != 0 }, Int::plus) }
                        }
                    }
                    Log.info("AutoTest: cache {}: {} explored {} added {}; drawn {}; job running: {}", name, kinds, real, java.lang.Long.toHexString(hash), pixels, com.skystormer.skysmapexposer.download.RegionJob.running != null)
                    Log.info("AutoTest: explored without topo: {}", blank)
                }
                // `restorecopy n`: the nth oldest copy of the map put back by its name, as `/mapexposer restore` does.
                "restorecopy" -> com.skystormer.skysmapexposer.backups.Backups.names().reversed().getOrNull(rest.trim().toInt())?.let {
                    Log.info("AutoTest: restore {}", it)
                    player.connection.sendCommand("mapexposer restore \"$it\" confirm")
                }
                // `guessat x z`: the overlay's guess at a block, as the line under the mouse names it, and whether the biome your map has there is one.
                "guessat" -> {
                    val (x, z) = rest.split(' ').map { it.toInt() }
                    val dimension = client.level?.let(MapExposerClient::dimensionOf) ?: return
                    val session = Session.current ?: return
                    val guess = session.server.mapFor(dimension)?.let { OverlayBiomes.biomeAt(OverlayBiomes.folder(session, it), x, z) }
                    Log.info("AutoTest: guess at {} {}: {}; the map's own a guess: {}", x, z, guess?.identifier(), com.skystormer.skysmapexposer.biomes.DownloadedGuesses.isGuess(dimension, x, z))
                }
                "goto" -> {
                    val parts = rest.split(' ')
                    val (x, z) = parts.take(2).map { it.toInt() }
                    val dimension = parts.getOrNull(2) ?: client.level?.let(MapExposerClient::dimensionOf) ?: return
                    Log.info("AutoTest: go to: {}", MapPins.goTo(dimension, x, z, client.gui.screen(), null))
                }
                "mouse" -> {
                    val (x, y) = rest.split(' ').map { it.toDouble() }
                    //? if >=26.3 {
                    org.lwjgl.sdl.SDLMouse.SDL_WarpMouseInWindow(client.window.handle(), x.toFloat(), y.toFloat())
                    //?} else {
                    /*org.lwjgl.glfw.GLFW.glfwSetCursorPos(client.window.handle(), x, y)
                    *///?}
                }
                // Real mouse input, through Minecraft's own handler as a mouse would send it:
                // `button left|right down|up`, `moveto x y` (window pixels).
                "button", "moveto" -> {
                    val handler = client.mouseHandler
                    val window = client.window.handle()
                    if (verb == "moveto") {
                        val (x, y) = rest.split(' ').map { it.toDouble() }
                        // 26.3 with SDL and later also want how far it moved.
                        val move = handler.javaClass.declaredMethods.first { it.name == "onMove" && it.parameterCount in setOf(3, 5) }.apply { isAccessible = true }
                        if (move.parameterCount == 5) move.invoke(handler, window, x, y, 0.0, 0.0) else move.invoke(handler, window, x, y)
                    } else {
                        val (which, how) = rest.split(' ')
                        val press = handler.javaClass.declaredMethods.first { it.name == "onButton" && it.parameterCount == 3 }.apply { isAccessible = true }
                        press.invoke(handler, window, net.minecraft.client.input.MouseButtonInfo(if (which == "right") com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_RIGHT else com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT, 0), if (how == "down") 1 else 0)
                    }
                    Log.info("AutoTest: {} {}", verb, rest)
                }
                // `hover <across> <down> <text>`: the mouse put that share (0 to 1) across and down the
                // widget reading <text>, wherever the GUI scale puts it; says if the widget leaves the screen.
                "hover" -> {
                    val (across, down, text) = rest.split(' ', limit = 3)
                    val screen = client.gui.screen() ?: return
                    val widget = screen.children().filterIsInstance<net.minecraft.client.gui.components.AbstractWidget>()
                        .firstOrNull { it.widgetVisible && it.message.string.startsWith(text) }
                    // On JourneyMap the panels are not the screen's own widgets: their shared records say where they are.
                    val panel = (net.fabricmc.loader.api.FabricLoader.getInstance().objectShare.get("skysmaps:panels") as? Map<*, *>)?.values
                        ?.firstOrNull { (it as? Map<*, *>)?.get("id") == text } as? Map<*, *>
                    val (x, y, w, h) = when {
                        widget != null -> listOf(widget.x, widget.y, widget.width, widget.height)
                        panel != null -> listOf("x", "y", "w", "h").map { (panel[it] as Number).toInt() }
                        else -> return Log.warn("AutoTest: nothing reads '{}'", text)
                    }
                    val inside = x >= 0 && y >= 0 && x + w <= screen.width && y + h <= screen.height
                    Log.info("AutoTest: {} at {} {} {}x{} on {}x{}: {}", text, x, y, w, h, screen.width, screen.height, if (inside) "inside" else "OUTSIDE")
                    val scale = client.window.guiScale.toDouble()
                    queue.addFirst("moveto ${(x + w * across.toDouble()) * scale} ${(y + h * down.toDouble()) * scale}")
                }
                // `type <text>`: through Minecraft's own handler as a keyboard would send it, so
                // the hooks on the screen hear it too.
                "type" -> {
                    val handler = client.keyboardHandler
                    val typed = handler.javaClass.declaredMethods.first { m -> m.parameterTypes.any { it == net.minecraft.client.input.CharacterEvent::class.java } }.apply { isAccessible = true }
                    for (letter in rest) {
                        val event = net.minecraft.client.input.CharacterEvent(letter.code)
                        if (typed.parameterCount == 1) typed.invoke(handler, event) else typed.invoke(handler, client.window.handle(), event)
                    }
                }
                // `wheel <clicks>`: the mouse wheel where the mouse is, through Minecraft's own handler; negative scrolls down.
                "wheel" -> {
                    val handler = client.mouseHandler
                    val scroll = handler.javaClass.declaredMethods.first { it.name == "onScroll" && it.parameterCount == 3 }.apply { isAccessible = true }
                    scroll.invoke(handler, client.window.handle(), 0.0, rest.toDouble())
                }
                // The right mouse button on the screen open, where the mouse is: down, dragged to where
                // the mouse is now, up; through the same hooks as a real one.
                "rightdown", "rightdrag", "rightup" -> {
                    val screen = client.gui.screen() ?: return
                    // `rightdown 300 200`: the mouse put there first (window pixels), as the script's
                    // own mouse moves do not reach Minecraft's idea of where the mouse is.
                    rest.split(' ').filter { it.isNotBlank() }.map { it.toDouble() }.takeIf { it.size == 2 }?.let { (x, y) ->
                        for ((name, value) in listOf("xpos" to x, "ypos" to y)) {
                            client.mouseHandler.javaClass.getDeclaredField(name).apply { isAccessible = true }.setDouble(client.mouseHandler, value)
                        }
                    }
                    val scale = client.window.guiScale.toDouble()
                    val event = net.minecraft.client.input.MouseButtonEvent(
                        VersionCompat.mouseX() / scale, VersionCompat.mouseY() / scale, net.minecraft.client.input.MouseButtonInfo(com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_RIGHT, 0),
                    )
                    screen.mouseMoved(event.x(), event.y())
                    when (verb) {
                        "rightdown" -> screen.mouseClicked(event, false)
                        "rightdrag" -> if (net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents.allowMouseDrag(screen).invoker().allowMouseDrag(screen, event, 1.0, 1.0)) {
                            screen.mouseDragged(event, 1.0, 1.0)
                        }
                        else -> if (net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents.allowMouseRelease(screen).invoker().allowMouseRelease(screen, event)) {
                            screen.mouseReleased(event)
                        }
                    }
                    Log.info("AutoTest: {} at {}, {}", verb, event.x(), event.y())
                }
                "close" -> {
                    Log.info("AutoTest: closing {}", client.gui.screen()?.javaClass?.simpleName)
                    client.gui.setScreen(null)
                }
                "join" -> {
                    if (client.levelSource.levelExists(rest)) client.createWorldOpenFlows().openWorld(rest) {}
                    else client.createWorldOpenFlows().createFreshLevel(
                        rest,
                        LevelSettings(rest, GameType.CREATIVE, LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true, WorldDataConfiguration.DEFAULT),
                        WorldOptions.defaultWithRandomSeed(), WorldPresets::createNormalWorldDimensions, TitleScreen(),
                    )
                }
                // `guiscale <n>`: the GUI scale setting (0 auto), as the video settings set it.
                "guiscale" -> {
                    client.options.guiScale().set(rest.toInt())
                    client.options.save()
                    client.resizeGui()
                }
                "window" -> {
                    val (w, h) = rest.split(' ').map { it.toInt() }
                    //? if >=26.3 {
                    org.lwjgl.sdl.SDLVideo.SDL_SetWindowSize(client.window.handle(), w, h)
                    //?} else {
                    /*org.lwjgl.glfw.GLFW.glfwSetWindowSize(client.window.handle(), w, h)
                    *///?}
                }
                // `server <address>`: joins that server, with its saved entry's settings where it has one.
                "server" -> {
                    val list = net.minecraft.client.multiplayer.ServerList(client).apply { load() }
                    val data = (0 until list.size()).map(list::get).firstOrNull { it.ip.equals(rest, ignoreCase = true) }
                        ?: net.minecraft.client.multiplayer.ServerData(rest, rest, net.minecraft.client.multiplayer.ServerData.Type.OTHER)
                    net.minecraft.client.gui.screens.ConnectScreen.startConnecting(
                        TitleScreen(), client, net.minecraft.client.multiplayer.resolver.ServerAddress.parseString(data.ip), data, false, null,
                    )
                }
                "waitworld" -> if (client.player == null || client.gui.screen() != null) {
                    queue.addFirst(step)
                    waitUntil = now + 500L
                }
                "leave" -> client.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE)
                "waittitle" -> if (client.level != null || client.gui.screen() !is TitleScreen) {
                    queue.addFirst(step)
                    waitUntil = now + 500L
                }
                "heap" -> {
                    repeat(2) { System.gc() }
                    val runtime = Runtime.getRuntime()
                    Log.info("AutoTest: heap {} MB used of {} MB", (runtime.totalMemory() - runtime.freeMemory()) shr 20, runtime.maxMemory() shr 20)
                }
                // `boxset <start>|<text>`: the open screen's first text box whose text starts with <start> gets <text>.
                "boxset" -> {
                    val (start, text) = rest.split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                    // `#<n>` for the start: the n-th box (from 1), for one that is empty.
                    val boxes = client.gui.screen()?.let(::nested)?.filterIsInstance<net.minecraft.client.gui.components.EditBox>().orEmpty()
                    val box = start.removePrefix("#").toIntOrNull()?.takeIf { start.startsWith("#") }?.let { boxes.getOrNull(it - 1) }
                        ?: boxes.firstOrNull { it.value.startsWith(start) }
                    if (box == null) Log.warn("AutoTest: no text box starting '{}'", start) else box.value = text
                }
                // `pressall <text>|<text>…`: presses every button on the open screen, nested ones too, that reads one of those, each once.
                "pressall" -> {
                    val texts = rest.split('|').map(String::trim).toSet()
                    val buttons = client.gui.screen()?.let(::nested)?.filterIsInstance<net.minecraft.client.gui.components.AbstractButton>()
                        ?.filter { it.active && it.message.string.trim() in texts }.orEmpty()
                    //? if >=26.4 {
                    /*val enter = net.minecraft.client.input.KeyEvent(com.mojang.blaze3d.platform.InputConstants.KEY_RETURN, 0, 0, false)
                    *///?} else {
                    val enter = net.minecraft.client.input.KeyEvent(com.mojang.blaze3d.platform.InputConstants.KEY_RETURN, 0, 0)
                    //?}
                    buttons.forEach { it.onPress(enter) }
                    Log.info("AutoTest: pressed {} buttons reading {}", buttons.size, texts)
                }
                // `boxes`: every text box on the open screen, nested ones (the settings' rows) too, and what it holds.
                "boxes" -> Log.info("AutoTest: boxes: {}", client.gui.screen()?.let(::nested)
                    ?.filterIsInstance<net.minecraft.client.gui.components.EditBox>()?.joinToString(" | ") { it.value })
                // `errors`: what each settings row says is wrong with it, as the settings screen shows in red.
                "errors" -> Log.info("AutoTest: errors: {}", client.gui.screen()?.let(::nested)
                    ?.filterIsInstance<me.shedaniel.clothconfig2.api.AbstractConfigEntry<*>>()
                    ?.mapNotNull { entry -> entry.configError.orElse(null)?.let { "${entry.fieldName.string}: ${it.string}" } }
                    ?.joinToString(" | ")?.ifEmpty { "none" })
                // `pingkey`: what the ping key would do now, without needing a key bound: ping, or leave it to pick block.
                "pingkey" -> Log.info("AutoTest: ping key: {}", PlayerPings.sendLookedAt()?.text ?: "left to pick block")
                // `litematica <file> <x> <y> <z>`: places schematics/<file> with its corner there, as Litematica's own menu would.
                "litematica" -> {
                    val parts = rest.split(' ')
                    val (x, y, z) = parts.takeLast(3).map { it.toInt() }
                    val name = parts.dropLast(3).joinToString(" ")
                    val schematic = Class.forName("fi.dy.masa.litematica.schematic.LitematicaSchematic")
                        .getMethod("createFromFile", Path::class.java, String::class.java)
                        .invoke(null, client.gameDirectory.toPath().resolve("schematics"), name) ?: error("Litematica could not read $name")
                    val placementClass = Class.forName("fi.dy.masa.litematica.schematic.placement.SchematicPlacement")
                    val placement = placementClass.getMethod(
                        "createFor", schematic.javaClass, net.minecraft.core.BlockPos::class.java, String::class.java,
                        Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                    ).invoke(null, schematic, net.minecraft.core.BlockPos(x, y, z), name, true, true)
                    val manager = Class.forName("fi.dy.masa.litematica.data.DataManager").getMethod("getSchematicPlacementManager").invoke(null)
                    manager.javaClass.getMethod("addSchematicPlacement", placementClass, Boolean::class.javaPrimitiveType).invoke(manager, placement, true)
                    Log.info("AutoTest: placed {} at {}, {}, {}", name, x, y, z)
                }
                "fps" -> Log.info("AutoTest: fps {}", client.fps)
                // overlaycounts <map> <tileX> <tileZ>: the Xaero overlay's kept and blank tile frames since last asked, and that finest tile.
                "overlaycounts" -> {
                    val (map, x, z) = rest.trim().split(' ').let { Triple(it[0], it[1].toInt(), it[2].toInt()) }
                    val tile = Session.current?.let { session -> session.layout(map)?.let { session.tiles.get(TileStore.Key(map, 1, x, z), 1, it.tileSize) } }
                    Log.info("AutoTest: overlay counts: kept {} blank {}; tile {} state {} contentVersion {} liveAt {} revalidatedAt {}",
                        com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan.keptFrames, com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan.blankFrames,
                        "$x,$z", tile?.state, tile?.contentVersion, tile?.liveAt, tile?.revalidatedAt)
                    com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan.keptFrames = 0
                    com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan.blankFrames = 0
                }
                "headlog" -> {
                    headLogging = rest != "off"
                    headsLogged.clear()
                    Log.info("AutoTest: headlog {}", if (headLogging) "on" else "off")
                }
                "fpslog" -> {
                    fpsLogging = rest != "off"
                    fpsSecondStart = now
                    fpsWorstNs = 0L
                    fpsDips = 0
                    if (!fpsLogging) Log.info("AutoTest: fpslog off")
                }
                "quit" -> client.stop()
                else -> Log.warn("AutoTest: no such step '{}'", verb)
            }
        } catch (e: Exception) {
            Log.warn("AutoTest: step '{}' failed: {}", step, e.toString())
        }
    }

    // `fpslog on`: once a second, the frame rate, the longest frame seen (the last frame's time is
    // read every tick, so a single long frame between ticks can be missed), whether the window has
    // focus and the game's own frame limit and why (an unfocused game may be slowed on purpose, by the game or another mod), the screen open
    // and any download, import or fill running, so a dip can be put next to what was happening.
    private var fpsLogging = false
    private var fpsSecondStart = 0L
    private var fpsWorstNs = 0L
    private var fpsDips = 0
    private var tickWorstNs = 0L
    private var tickTotalNs = 0L

    /** How long this mod's work took in one client tick, for `fpslog`. */
    fun tookTick(ns: Long) {
        if (!fpsLogging) return
        tickWorstNs = maxOf(tickWorstNs, ns)
        tickTotalNs += ns
    }

    private fun fpsSample(client: Minecraft, now: Long) {
        if (!fpsLogging) return
        // Counts as input, as a player at the keyboard gives: with none for a minute the game caps
        // itself at 30 fps, after ten minutes at 10, which would read as lag.
        client.framerateLimitTracker.onInputReceived()
        fpsWorstNs = maxOf(fpsWorstNs, client.frameTimeNs)
        if (now - fpsSecondStart < 1_000L) return
        val fps = client.fps
        val worstMs = fpsWorstNs / 1_000_000.0
        val dip = fps < 60 || worstMs > 50.0
        if (dip) fpsDips++
        val jobs = listOfNotNull(
            RegionJob.busyStatus()?.let { "map: $it" },
            com.skystormer.skysmapexposer.terrain.TerrainFill.status().takeIf { com.skystormer.skysmapexposer.terrain.TerrainFill.running }?.let { "fill: $it" },
        ).joinToString("; ").ifEmpty { "-" }
        Log.info(
            "AutoTest: fpslog {} fps, worst frame {} ms, mod tick worst {} ms, {} ms in all, {} (limit {}, {}), screen {}, jobs {}{}",
            fps, "%.1f".format(worstMs), "%.2f".format(tickWorstNs / 1_000_000.0), "%.1f".format(tickTotalNs / 1_000_000.0), if (client.isWindowActive) "focused" else "NOT focused",
            client.framerateLimitTracker.framerateLimit, client.framerateLimitTracker.throttleReason,
            client.gui.screen()?.javaClass?.simpleName ?: "none", jobs, if (dip) "  << DIP ($fpsDips so far)" else "",
        )
        fpsSecondStart = now
        fpsWorstNs = 0L
        tickWorstNs = 0L
        tickTotalNs = 0L
    }

    /** Whether any chat line on record contains [text]. */
    private fun chatHas(client: Minecraft, text: String): Boolean {
        val field = ChatComponent::class.java.getDeclaredField("allMessages").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (field.get(client.gui.hud.chat) as List<GuiMessage>).any { text in it.content().string }
    }

    /** The command behind the newest chat button reading [text], as clicking it would run it. */
    private fun buttonCommand(client: Minecraft, text: String): String? {
        val field = ChatComponent::class.java.getDeclaredField("allMessages").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val messages = field.get(client.gui.hud.chat) as List<GuiMessage>
        for (message in messages) {
            var found: String? = null
            //? if >=26.4 {
            /*message.content().visitUnbounded({ style, part ->
            *///?} else {
            message.content().visit({ style, part ->
            //?}
                val click = style.clickEvent
                if (part.trim() == text.trim() && click is ClickEvent.RunCommand) found = click.command()
                java.util.Optional.empty<Unit>()
            }, Style.EMPTY)
            if (found != null) return found
        }
        return null
    }

    private const val START_DELAY = 8_000L
}
