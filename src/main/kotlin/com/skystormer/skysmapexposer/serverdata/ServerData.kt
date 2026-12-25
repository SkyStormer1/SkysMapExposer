package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.terrain.FillTarget
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.LiveSync
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import java.nio.file.Files
import java.nio.file.Path

/**
 * The connection to a server that runs Voxy Server Side (LOD Server Support). Your own client does not need that mod: this
 * one speaks its messages ([Protocol]), and saves the land it gets into Bobby, Voxy and Distant Horizons, whichever are
 * ticked, and onto your map ([Land]).
 *
 * If that mod is on your client after all, it has to do the talking, and hands its chunks on ([OtherMod]).
 */
object ServerData {

    private enum class Way { OWN, OTHER_MOD, NONE }

    private var way = Way.NONE

    /** Why this mod can't use the server's messages at all, as a text key. */
    private var blockedBy: String? = null
    private var saidBlocked = false

    // Client thread, except where a field is volatile.
    private var welcome: Protocol.Welcome? = null
    private var flags = 0
    @Volatile private var address: String? = null
    private var greetedAt = 0L
    private var greeted = false
    private var greetAgain = false
    private var ticks = 0
    private val told = HashSet<String>()

    @Volatile
    internal var land: Land? = null
        private set

    /** The server asked that its land stays off map mods. That always counts, whatever your own setting says. */
    @Volatile
    var noMaps = false
        private set

    /**
     * Whether it is known by now what the server wants. Bobby shows land from last time as soon as you join, before the
     * server has said anything, and a map would draw it at once.
     */
    @Volatile private var heardServer = false

    /** Whether the server's land may go on your maps: neither the server nor your own setting for this server says no. */
    val onMaps: Boolean get() = heardServer && !noMaps && Config.serverDataOnMaps(address)

    /**
     * Whether chunks the game has may be filled in on your maps ([com.skystormer.skysmapexposer.download.EdgeFill]), also where
     * no land is taken from the server. Not before the server had its chance to say no, where it can be heard at all.
     */
    val mayFillMaps: Boolean get() =
        (heardServer || way == Way.NONE || Minecraft.getInstance().hasSingleplayerServer()) && !noMaps && !disk.full && Config.serverDataOnMaps(address)

    /**
     * Whether your map mods can skip the server's land that Bobby shows. As long as they can't, Bobby gets no land from a
     * server that said no, because it would end up on your map.
     */
    @Volatile
    var mapsCanSkip = false
    private var saidCannotSkip = false

    private val disk = DiskSpace()
    private var diskAskedAt = 0L

    /** Whether nothing is to be saved now, although it is switched on. */
    internal val paused: Boolean get() = !Config.serverData || disk.full

    /** Whether chunks from the other mod are wanted. */
    internal val takesFromOther: Boolean get() = Config.serverData && mods().isNotEmpty()

    private val quiet = Quiet()

    /** Where the server's land goes into your mods now, so BlueMap leaves that out. Null if it sends none here. */
    @Volatile
    var range: ServerRange? = null
        private set

    /** How many chunks around you the server sends, or 0 if it sends none or that is not known. Looked up each tick, for the settings. */
    @Volatile
    private var serverLimit = 0

    /** One line for the settings about how far the server sends, or nothing. */
    fun limitStatus(): String = serverLimit.takeIf { it > 0 }?.let { Ui.plural("skysmapexposer.settings.server_data_limit", it) }.orEmpty()

    /** Whether [mod] gets this chunk from the server, and not from BlueMap. Any thread, and quick. */
    fun covers(mod: String, dimension: String, chunkX: Int, chunkZ: Int): Boolean = range?.covers(mod, dimension, chunkX, chunkZ) == true

    /** Whether the drive is so full that no more land is to be saved: the server's, or what live sync keeps up to date. Any thread. */
    val diskFull: Boolean get() = disk.full

    /** Whether land is being saved right now. */
    val working: Boolean get() = (land?.inWork ?: 0) > 0

    /** In [Minecraft]'s start-up, once the settings are read. */
    fun register() {
        when {
            MapMods.bobbyServerSide -> blockedBy = "skysmapexposer.serverdata.bobby_server_side"
            MapMods.landMod -> try {
                OtherMod.listen()
                way = Way.OTHER_MOD
            } catch (e: LinkageError) {
                blockedBy = "skysmapexposer.serverdata.other_mod_cannot"
                Log.warn("Voxy Server Side can't hand its chunks on: {}", e.toString())
            }
            else -> try {
                listen()
                way = Way.OWN
            } catch (e: RuntimeException) {
                // Some other mod already uses these messages, and the game allows that only once.
                blockedBy = "skysmapexposer.serverdata.messages_taken"
                Log.warn("Can't take land from servers: {}", e.toString())
            }
        }
        if (MapMods.bobbyServerSide) Log.warn("Bobby Server Side is installed, so land from servers is left to it")
    }

    private fun listen() {
        PayloadTypeRegistry.serverboundPlay().run {
            register(Protocol.GameVersion.TYPE, Protocol.GameVersion.CODEC)
            register(Protocol.Hello.TYPE, Protocol.Hello.CODEC)
            register(Protocol.Ask.TYPE, Protocol.Ask.CODEC)
            register(Protocol.FarPrefs.TYPE, Protocol.FarPrefs.CODEC)
        }
        PayloadTypeRegistry.clientboundPlay().run {
            register(Protocol.Welcome.TYPE, Protocol.Welcome.CODEC)
            register(Protocol.Chunk.TYPE, Protocol.Chunk.CODEC)
            register(Protocol.Answers.TYPE, Protocol.Answers.CODEC)
            register(Protocol.Changed.TYPE, Protocol.Changed.CODEC)
            register(Protocol.FarRoster.TYPE, Protocol.FarRoster.CODEC)
            register(Protocol.FarUpdates.TYPE, Protocol.FarUpdates.CODEC)
        }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Welcome.TYPE) { it, _ -> welcomed(it) }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Chunk.TYPE) { it, _ ->
            quiet.heard()
            land?.receive(it)
        }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Answers.TYPE) { it, _ ->
            quiet.heard()
            land?.answered(it.chunks)
        }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Changed.TYPE) { it, _ -> land?.changed(it.chunks) }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.FarRoster.TYPE) { it, _ -> FarPlayers.roster(it.body) }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.FarUpdates.TYPE) { it, _ -> FarPlayers.updates(it.body) }
    }

    private fun welcomed(answer: Protocol.Welcome) {
        // A server whose plugin was reloaded asks to be greeted again this way. We do that at most once a minute.
        greetAgain = answer.version != Protocol.VERSION && (greetAgain || welcome?.version == Protocol.VERSION)
        if (answer.flags >= 0) {
            flags = answer.flags
            serverSays(noMaps = flags and Protocol.FLAG_NO_MAPS != 0)
        }
        heardServer = true
        welcome = answer
        Log.info("The server answered: version {}, {}, {} chunks, flags {}", answer.version, if (answer.enabled) "on" else "off", answer.distance, flags)
    }

    /** What each server's [NO_MAPS_FILE] should say: written one at a time, so the last word counts, also of a server you have left. */
    private val noMapsSaid = java.util.concurrent.ConcurrentHashMap<java.nio.file.Path, Boolean>()

    /** Takes in whether the server wants its land kept off maps, and writes it down for next time. Client thread. */
    private fun serverSays(noMaps: Boolean) {
        if (this.noMaps == noMaps) return
        this.noMaps = noMaps
        val note = ServerRecords.current?.folder?.resolve(NO_MAPS_FILE) ?: return
        noMapsSaid[note] = noMaps
        Land.WORKERS.execute {
            synchronized(noMapsSaid) {
                try {
                    if (noMapsSaid[note] == false) Files.deleteIfExists(note)
                    else if (!Files.exists(note)) {
                        Files.createDirectories(note.parent)
                        Files.writeString(note, "This server asked that the land it sends stays off maps.")
                    }
                } catch (e: Exception) {
                    Log.warn("Could not write down whether this server allows its land on maps: {}", e.toString())
                }
            }
        }
    }

    fun joined() {
        left()
        address = MapExposerClient.addressOf(Minecraft.getInstance())
        // What it said last time counts until it says something else, also if it no longer runs that mod.
        noMaps = ServerRecords.current?.folder?.resolve(NO_MAPS_FILE)?.let(Files::exists) == true
        greetedAt = System.currentTimeMillis()
        blockedBy?.takeIf { !saidBlocked && FillTarget.installed().isNotEmpty() }?.let {
            saidBlocked = true
            Ui.notice(Ui.text(it))
        }
        greet()
    }

    /** False if the server does not know these messages, or not yet. */
    private fun greet(): Boolean {
        if (way != Way.OWN || !ClientPlayNetworking.canSend(Protocol.Hello.TYPE)) return false
        greetAgain = false
        greetedAt = System.currentTimeMillis()
        if (ClientPlayNetworking.canSend(Protocol.GameVersion.TYPE)) {
            ClientPlayNetworking.send(Protocol.GameVersion(SharedConstants.getCurrentVersion().dataVersion().version()))
        }
        FarPlayers.greeted()
        ClientPlayNetworking.send(Protocol.Hello(Protocol.VERSION, Protocol.CAPABILITIES))
        greeted = true
        return true
    }

    fun left() {
        welcome = null
        flags = 0
        noMaps = false
        heardServer = false
        forMap = false
        MapSkip.left()
        FarPlayers.left()
        Sources.forget()
        address = null
        greeted = false
        greetAgain = false
        closeLand()
    }

    /** The server sent land here and then stopped. BlueMap may have been over it when it starts again. */
    private var wasStopped = false

    private fun closeLand() {
        wasStopped = false
        serverLimit = 0
        range = null
        quiet.heard()
        land?.close()
        land = null
    }

    /** The land of [level], made on the first call. Null where nothing is saved. Client thread. */
    private fun landOf(level: ClientLevel): Land? {
        // Not for the world before, as you come into another.
        val records = ServerRecords.current?.takeUnless { Worlds.waiting }
        land?.let { if (it.level === level && it.records === records) return it }
        closeLand()
        if (records == null || way == Way.NONE || Minecraft.getInstance().hasSingleplayerServer() || (FillTarget.installed().isEmpty() && !MapMods.any)) return null
        return Land(level, records).also { land = it }
    }

    fun loadedReal(level: ClientLevel, x: Int, z: Int) {
        landOf(level)?.loadedReal(x, z)
    }

    fun unloadedReal(level: ClientLevel, x: Int, z: Int) {
        // Not [landOf]: a level you just left still unloads its chunks.
        land?.takeIf { it.level === level }?.unloadedReal(x, z)
    }

    /** The mods that get the server's land now, your map among them. */
    private fun mods(): List<String> = FillTarget.chosen().filterNot {
        // The other mod gives Voxy its land itself.
        (it == "Voxy" && way == Way.OTHER_MOD) || (it == "Bobby" && bobbyWaits)
    } + if (forMap) listOf(MapLand.NAME) else emptyList()

    /** Whether your map gets the server's land where you are. Worked out once a tick. */
    @Volatile private var forMap = false

    private val bobbyWaits: Boolean get() = noMaps && MapMods.any && !mapsCanSkip

    fun tick(client: Minecraft) {
        tickLand(client)
        if (++sinceLooked >= SECOND) {
            sinceLooked = 0
            // Not only where the server sends land: live sync asks as well ([diskFull]).
            if (client.level != null) lookAtDisk(client)
            Sources.look(client.level?.let(MapExposerClient::dimensionOf))
        }
    }

    private var sinceLooked = 0

    private fun tickLand(client: Minecraft) {
        // Also if nobody said that you left. The level would stay in memory otherwise.
        val level = client.level?.takeUnless { Worlds.waiting } ?: return closeLand()
        val land = landOf(level) ?: return
        ticks++
        listenForMaps()
        FarPlayers.tick(
            level,
            // Not [onMaps]: that is about land. The server chose to send its players.
            wanted = Config.serverData && Config.showPlayers,
            canTell = way == Way.OWN && welcome?.version == Protocol.VERSION,
            other = way == Way.OTHER_MOD,
        )
        if (ticks % SECOND == 0) {
            // Some servers only say after you joined which messages they know.
            val now = System.currentTimeMillis()
            if ((!greeted && now - greetedAt < GREET_FOR_MS) || (greetAgain && now - greetedAt > GREET_EVERY_MS)) greet()
        }
        forMap = onMaps && MapMods.adapter?.takesServerLand(level) == true
        land.tick(if (Config.serverData) mods() else emptyList())
        val sends = if (way == Way.OTHER_MOD) otherDistance() else welcome?.distance ?: 0
        serverLimit = sends
        land.forgetFar(distance(sends), sends.takeIf { it > 0 } ?: Int.MAX_VALUE)
        val before = range
        range = rangeNow(client, land, sends)
        if (before != null && range == null) wasStopped = true
        if (range != null && wasStopped) {
            wasStopped = false
            land.lookAgain()
        }
        if (!TerrainFill.running) forgetSent()
        if (way != Way.OWN) return
        val stopped = problem(land) != null || MemoryGuard.game.low
        if (stopped || client.player?.isDeadOrDying != false) {
            if (stopped && welcome?.enabled == true) land.withdraw()?.let(ClientPlayNetworking::send)
            quiet.heard()
            return
        }
        tellOnce(land)
        land.ask(distance(sends)) {
            quiet.asked(System.currentTimeMillis())
            ClientPlayNetworking.send(it)
        }
    }

    private fun rangeNow(client: Minecraft, land: Land, sends: Int): ServerRange? {
        val at = client.player?.chunkPosition() ?: return null
        val comes = Config.serverData && when (way) {
            Way.OWN -> welcome?.enabled == true && !quiet.isQuiet(System.currentTimeMillis())
            Way.OTHER_MOD -> OtherMod.hasLand()
            Way.NONE -> false
        }
        if (!comes) return null
        // The other mod gives Voxy its land itself, and asks as far as it is set to.
        val other = way == Way.OTHER_MOD
        val mods = if (other && FillTarget.isInstalled("voxy")) land.into + "Voxy" else land.into
        return ServerRange.of(range, MapExposerClient.dimensionOf(land.level), at.x(), at.z(), if (other) sends else distance(sends), mods)
    }

    /** Finds out whether the server's land may go on maps, and says so once if a map can't be kept from drawing it. */
    private fun listenForMaps() {
        if (way == Way.OTHER_MOD && OtherMod.hasAnswer()) {
            serverSays(OtherMod.noMaps())
            heardServer = true
        }
        // A server without the mod never answers.
        if (!heardServer) heardServer = System.currentTimeMillis() - greetedAt > if (greeted) ANSWERS_WITHIN_MS else GREET_FOR_MS
        val landComes = way == Way.OTHER_MOD || welcome?.enabled == true
        if (mapsCanSkip || saidCannotSkip || onMaps || !heardServer || !landComes || !MapMods.any || "Bobby" !in FillTarget.chosen()) return
        saidCannotSkip = true
        Ui.notice(Ui.text(if (noMaps) "skysmapexposer.serverdata.cannot_skip_bobby_waits" else "skysmapexposer.serverdata.cannot_skip_yours"))
    }

    private fun otherDistance(): Int = try {
        OtherMod.serverDistance()
    } catch (_: LinkageError) {
        0
    }

    private fun tellOnce(land: Land) {
        val here = address ?: return
        if (!land.ready || !told.add(here)) return
        Ui.notice(Ui.text("skysmapexposer.serverdata.found", mods().joinToString { if (it == MapLand.NAME) Ui.text("skysmapexposer.serverdata.your_map") else it }))
    }

    /** How many chunks around you to ask for, from a server that sends [sends]. */
    private fun distance(sends: Int): Int = askedDistance(Config.serverDataDistance, sends)

    internal fun askedDistance(mine: Int, sends: Int): Int {
        val most = minOf(sends, Config.MAX_SERVER_DISTANCE).coerceAtLeast(0)
        return if (mine <= 0) most else minOf(mine, most)
    }

    /** Asking how much room is left can take a while on a slow disk, so another thread does it. */
    private fun lookAtDisk(client: Minecraft) {
        val now = System.currentTimeMillis()
        if (now - diskAskedAt < DISK_EVERY_MS || !(land?.ready == true || TerrainFill.running || LiveSync.running)) return
        diskAskedAt = now
        val folder = client.gameDirectory.toPath()
        val into = savedTo()
        Land.WORKERS.execute {
            val free = DownloadCheck.room(folder).first
            val wasFull = disk.full
            if (disk.check(free)) Ui.notice(diskWarning(SharedTerrain.size(free ?: 0L), into))
            if (disk.full != wasFull) Log.info(if (disk.full) "Too little disk space: no more land is asked for, and live sync waits" else "There is disk space again: land is asked for again, and live sync goes on")
        }
    }

    /** The mods land is saved to now, with your map by its own name. */
    private fun savedTo(): List<String> = FillTarget.chosen() + listOfNotNull(MapMods.mapName.takeIf { forMap })

    /** That only [size] is left, and what takes up more, if anything does. */
    internal fun diskWarning(size: String, into: List<String>): String =
        if (into.isEmpty()) Ui.text("skysmapexposer.settings.disk_getting_full", size) else Ui.text("skysmapexposer.serverdata.disk_low", size, into.joinToString())

    /** Asks once how much room is left, for [diskStatus]. Another thread does it. */
    fun askDisk() {
        val folder = Minecraft.getInstance().gameDirectory.toPath()
        Land.WORKERS.execute { disk.note(DownloadCheck.room(folder).first) }
    }

    /** One line for the settings about the room on the disk, from what was found when it was last asked. */
    fun diskStatus(): String {
        val free = disk.free ?: return Ui.text("skysmapexposer.settings.disk_not_known")
        val size = SharedTerrain.size(free)
        return when {
            disk.full -> Ui.text("skysmapexposer.settings.disk_free", size) + "\n" + Ui.text("skysmapexposer.serverdata.disk_full")
            disk.low -> diskWarning(size, savedTo())
            else -> Ui.text("skysmapexposer.settings.disk_free", size)
        }
    }

    // ---- what a BlueMap fill must not write over ----

    private val sent = LongOpenHashSet()
    private var sentIn: String? = null

    /** Notes a chunk of the server's while a fill runs: the fill may have planned to write there while it was still empty. Any thread. */
    internal fun noteSent(dimension: String, at: Long) {
        if (!TerrainFill.running) return
        synchronized(sent) {
            if (sentIn != dimension) sent.clear()
            sentIn = dimension
            sent.add(at)
        }
    }

    fun sentDuringFill(dimension: String, x: Int, z: Int): Boolean = synchronized(sent) { sentIn == dimension && sent.contains(Protocol.pack(x, z)) }

    private fun forgetSent() {
        if (sentIn == null) return
        synchronized(sent) {
            sentIn = null
            sent.clear()
            sent.trim()
        }
    }

    // ---- how it is going ----

    /** Why the server is not asked for land, as a text key, or null if it is. */
    private fun problem(land: Land?): String? {
        val welcome = welcome
        return when {
            blockedBy != null -> blockedBy
            !Config.serverData -> "skysmapexposer.serverdata.off"
            land == null -> "skysmapexposer.serverdata.no_server"
            FillTarget.chosen().isEmpty() && !forMap -> "skysmapexposer.serverdata.nothing_ticked"
            way == Way.OTHER_MOD -> if (disk.full) "skysmapexposer.serverdata.disk_full" else null
            !greeted -> "skysmapexposer.serverdata.not_there"
            welcome == null -> if (System.currentTimeMillis() - greetedAt < ANSWERS_WITHIN_MS) "skysmapexposer.serverdata.waiting" else "skysmapexposer.serverdata.no_answer"
            welcome.version != Protocol.VERSION -> "skysmapexposer.serverdata.other_version"
            !welcome.enabled -> when {
                flags and Protocol.FLAG_OFF_PERMISSION != 0 -> "skysmapexposer.serverdata.no_permission"
                flags and Protocol.FLAG_OFF_WORLD != 0 -> "skysmapexposer.serverdata.not_this_world"
                flags and Protocol.FLAG_OFF_SERVER != 0 -> "skysmapexposer.serverdata.server_off"
                else -> "skysmapexposer.serverdata.server_no"
            }
            welcome.distance <= 0 -> "skysmapexposer.serverdata.not_this_world"
            disk.full -> "skysmapexposer.serverdata.disk_full"
            !land.ready -> if (mods().isEmpty()) "skysmapexposer.serverdata.bobby_waits" else "skysmapexposer.serverdata.mods_not_ready"
            else -> null
        }
    }

    /** Why the server's land is not in use, as a text key, or null if it is. */
    internal fun whyNot(): String? = problem(land) ?: if (quiet.isQuiet(System.currentTimeMillis())) "skysmapexposer.serverdata.quiet" else null

    /** Why the server's land is not on your map while it is in use otherwise, as a text key, or null if it is, or it is not known yet. */
    internal fun whyNotOnMap(): String? = when {
        !MapMods.any || !heardServer || whyNot() != null -> null
        noMaps -> "skysmapexposer.source.server_says_no"
        !Config.serverDataOnMaps(address) -> "skysmapexposer.source.you_said_no"
        !forMap -> "skysmapexposer.source.map_cannot"
        else -> null
    }

    /** Whether the server whose records are in [folder] said last time that its land stays off maps. Reads the disk. */
    internal fun saidNoMaps(folder: Path): Boolean = Files.exists(folder.resolve(NO_MAPS_FILE))

    /** One line for the settings. Everything in it is counted as it happens, so this only reads a few numbers. */
    fun status(): String {
        val land = land
        val problem = whyNot()
        val line = when {
            problem != null -> Ui.text(problem)
            MemoryGuard.game.low -> Ui.text("skysmapexposer.serverdata.memory_low")
            else -> Ui.text("skysmapexposer.serverdata.saving", land?.saved?.get() ?: 0, land?.inWork ?: 0)
        }
        if (land == null || !Config.serverData) return line
        val notes = land.problems.map { (mod, why) -> Ui.text("skysmapexposer.serverdata.mod_problem", mod, why) }
        val waits = if (bobbyWaits && problem != "skysmapexposer.serverdata.bobby_waits" && "Bobby" in Config.farTerrain) listOf(Ui.text("skysmapexposer.serverdata.bobby_waits")) else emptyList()
        return (listOf(line) + notes + waits).joinToString("\n")
    }

    private const val SECOND = 20

    /** In the server's folder while it does not want its land on maps. */
    private const val NO_MAPS_FILE = "server-land-not-on-maps.txt"
    private const val ANSWERS_WITHIN_MS = 10_000L
    private const val GREET_FOR_MS = 30_000L
    private const val GREET_EVERY_MS = 60_000L
    private const val DISK_EVERY_MS = 60_000L
}
