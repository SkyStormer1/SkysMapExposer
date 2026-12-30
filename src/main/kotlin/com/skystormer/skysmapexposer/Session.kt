package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.biomes.OverlayBiomes
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapLiveTiles
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import com.skystormer.skysmapexposer.bluemap.MissingMaps
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.overlay.XaeroGapChecks
import com.skystormer.skysmapexposer.overlay.XaeroGapStore
import com.skystormer.skysmapexposer.overlay.RegionAges
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.overlay.XaeroUnshowableRegions
import com.skystormer.skysmapexposer.pins.Locks
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.terrain.LiveSync
import com.skystormer.skysmapexposer.terrain.SyncPolicy
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.TileCache
import com.skystormer.skysmapexposer.tiles.TilePixels
import com.skystormer.skysmapexposer.tiles.TileStore
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.world.level.storage.LevelResource
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException

/**
 * Everything that belongs to being connected to one server with a BlueMap: its tiles, and the
 * threads that fetch and save them. Your visits are kept on every server ([ServerRecords.current]),
 * and this one is given them.
 *
 * Exists only while connected to a server listed in the config; everywhere else [current] is null.
 * Only what comes from BlueMap needs one: its tiles, the overlays, markers, the sea floor and map
 * prep. Pings, chat positions, terrain files, the map menu, backups and clears work without.
 */
class Session private constructor(server: Config.Server, val records: ServerRecords) {

    val folder: Path = records.folder

    /** Where what comes from its BlueMap is kept: in [folder], or in a folder there where another world of the server has a BlueMap of its own. */
    val blueMapFolder: Path = blueMapFolder(folder, server.url, Config.serverFor(server.addresses.firstOrNull())?.url)

    /** This server's settings; replaced as they are when only its season dates change ([settingsChanged]). */
    @Volatile var server: Config.Server = server
        private set

    /** Saves only, so leaving waits for nothing else ([close]). */
    private val io: ExecutorService = records.io

    /**
     * Tidying and clearing the tile cache and listing map folders: slow, so leaving does not wait for
     * it. Only the tidy is dropped on leaving ([close]); a clear already asked for still empties the disk.
     */
    private val cacheWork: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer cache"))
    private val workers: ExecutorService = Executors.newFixedThreadPool(6, daemonThreads("SkysMapExposer fetch"))

    val blueMap = BlueMap(server.url)
    val visits get() = records.visits
    val guessedBiomes get() = records.guessedBiomes
    val downloadedGround get() = records.downloadedGround
    val voxySyncIndex get() = records.voxySyncIndex
    val keptGround get() = records.keptGround
    val servedGround get() = records.servedGround
    val worldMapSyncIndex get() = records.worldMapSyncIndex
    val flatRecord get() = records.flatRecord
    val dhGround get() = records.dhGround

    /** How new Voxy's own ground is at the chunk: when you had it loaded or the server sent it, or 0. */
    fun seenInVoxyMillis(dimension: String, chunkX: Int, chunkZ: Int): Long {
        val sent = servedGround.lastSeenMillis(dimension, chunkX, chunkZ)
        // BlueMap can be that far behind, so only what it draws later is surely newer than the server's copy.
        return maxOf(visits.lastSeenMillis(dimension, chunkX, chunkZ), if (sent == 0L) 0L else sent + SyncPolicy.UNDATED_GRACE_MS)
    }

    /** Whether Voxy may hold ground you saw yourself at the chunk, given its sync record [synced] ([seenByYou]). */
    fun mayHoldSeen(dimension: String, chunkX: Int, chunkZ: Int, synced: Int): Boolean = records.mayHoldSeen(dimension, chunkX, chunkZ, synced)

    /** See [ServerRecords.saveVoxySync]. */
    fun saveVoxySync() = records.saveVoxySync()

    /** See [ServerRecords.saveOthers]. */
    fun saveOthers() = records.saveOthers()

    val regionAges = RegionAges(cacheWork)
    val tiles = TileStore(blueMap, blueMapFolder.resolve("tiles"), workers)

    /** Apart from the tiles' [workers]: with all of those waiting for a slow BlueMap, the players went from the map. */
    private val markerWorkers: ExecutorService = Executors.newFixedThreadPool(2, daemonThreads("SkysMapExposer markers"))
    val markers = Markers(blueMap, markerWorkers)

    /** Maps set for this server that its BlueMap does not have. */
    val missingMaps = MissingMaps(blueMap::othersIfLacking, { map, others -> insteadOf(this.server, map, others) }, ::work, { map, now ->
        val dimension = this.server.maps.entries.firstOrNull { it.value == map }?.key
        Ui.notice(Ui.text("skysmapexposer.chat.bluemap_map_renamed", map, Ui.dimensionName(dimension) ?: "?", now))
    })
    val seaFloor = SeaFloor(blueMap, blueMapFolder.resolve("seafloor"), tiles)

    init {
        tiles.lowresChanged = { key -> OverlayBiomes.tileChanged(this, key) }
        tiles.pictureArrived = { key, source -> OverlayBiomes.pictureArrived(this, key, source) }
        tiles.lowresArrived = { key, size, source, modified -> LiveSync.onDecodedLowresTile(this, key, size, source, modified) }
    }
    private val liveTiles = BlueMapLiveTiles(blueMap, workers, { key ->
        tiles.invalidate(key)
        LiveSync.onLiveTile(key.map, key.lod, key.x, key.z)
        // A finest tile BlueMap rendered, anywhere: regions it had nothing in there are guessed now, not on the next join.
        if (key.lod == 1) OverlayBiomes.rendered(this, key)
    }, { map, x, z ->
        seaFloor.invalidateHires(map, x, z)
        LiveSync.onLiveHiresTile(map, x, z)
    }).apply {
        missed = {
            tiles.refreshVisible(System.currentTimeMillis())
            lastShownLiveMap?.let(LiveSync::onLiveEventsMissed)
        }
    }
    // Second SSE subscription for the player's own dimension when no worldmap is installed or the
    // worldmap is displaying a different BlueMap map: else nothing would tell of changes around you.
    private val playerLiveTiles = BlueMapLiveTiles(blueMap, workers, { key ->
        LiveSync.onLiveTile(key.map, key.lod, key.x, key.z)
    }, { map, x, z ->
        LiveSync.onLiveHiresTile(map, x, z)
    }).apply {
        missed = { lastPlayerLiveMap?.let(LiveSync::onLiveEventsMissed) }
    }
    @Volatile private var lastShownLiveMap: String? = null
    @Volatile private var lastPlayerLiveMap: String? = null
    val locks = Locks(folder.resolve("locks.json"), io)

    val gaps = XaeroGapStore(folder, io)

    /** Which of your map's regions have been looked at for [gaps]. */
    val gapChecks = XaeroGapChecks(folder.resolve("gap-checks.json"), io)

    /** Runs [task] on this session's workers; dropped once the session has ended. */
    fun work(task: () -> Unit) {
        try {
            workers.execute(task)
        } catch (e: RejectedExecutionException) {
            // The session ended while this was being asked for: nothing left to do it for.
        }
    }

    /** What the tile cache took when it was looked over on joining. */
    @Volatile private var cacheBytes = 0L

    /**
     * Whether the tile cache has as many tiles as preparing the map may put there, once it was looked over on joining
     * (null before): what goes over the limit is let go of on the next join ([TileCache.cap]), and was then prepared all over again.
     */
    fun cacheIsFull(): Boolean? {
        val cap = Config.tileCacheMb * 1024L * 1024L
        return if (cap <= 0) false else if (!tidy.isDone) null else TileCache.isFull(cacheBytes + tiles.added.get(), cap)
    }

    // Alongside the tiles loading: neither touches what was written in the last minute ([TileCache]).
    // Not on [io]: walking a big cache takes seconds, and the saves made on leaving must not wait behind it.
    private val tidy: Future<*> = cacheWork.submit(Runnable {
        com.skystormer.skysmapexposer.terrain.TerrainFill.clearOldCache(this)
        try {
            // The limit is for the server, whichever of its worlds you are in.
            val folders = TileCache.foldersOf(folder)
            val size = folders.map(TileCache::tidy).reduce { a, b -> TileCache.Size(a.bytes + b.bytes, a.tiles + b.tiles) }
            Log.info("Tile cache for {}: {}", server.addresses.first(), size)
            cacheBytes = size.bytes
            val capBytes = Config.tileCacheMb * 1024L * 1024L
            if (capBytes > 0 && size.bytes > capBytes) {
                val dropped = TileCache.cap(folders, capBytes)
                cacheBytes = capBytes / 10 * 9
                Log.info("Tile cache for {} was over its {} MB: the {} tiles asked about longest ago let go", server.addresses.first(), Config.tileCacheMb, dropped)
            }
        } catch (e: Exception) {
            Log.warn("Could not look over the tile cache for {}: {}", server.addresses.first(), e.toString())
        }
    })

    /**
     * Empties this server's tile cache, in memory and on disk, and runs [done] on the client thread
     * when it has, with what to tell the player and whether all of it went. Background preparation is stopped first and starts over afterwards.
     */
    fun clearTiles(done: (said: String, cleared: Boolean) -> Unit) {
        MapPrep.cancelAll()
        tiles.clear()
        seaFloor.clear()
        cacheWork.execute {
            val (said, cleared) = try {
                TileCache.clear(blueMapFolder.resolve("tiles"))
                // What is left is of the server's other worlds.
                cacheBytes = TileCache.foldersOf(folder).sumOf { TileCache.measure(it).bytes }
                tiles.added.set(0L)
                seaFloor.clearDisk()
                Ui.text("skysmapexposer.cache.cleared") to true
            } catch (e: Exception) {
                Log.warn("Could not clear the tile cache: {}", e.toString())
                Ui.text("skysmapexposer.cache.could_not_clear", e.said) to false
            }
            Minecraft.getInstance().execute {
                // This session, or the one that took its place on a restart (same server, same folder):
                // that one may have read old tiles from disk into memory before they were deleted, and
                // started preparing over them, so it lets them go and starts preparing over too, also
                // when preparing had been started by hand. A refresh it started carries on: it fetches
                // every tile again anyway.
                val now = current
                if (now != null && (now === this || now.blueMapFolder == blueMapFolder)) {
                    val wasPreparing = now !== this && MapPrep.preparing
                    if (now !== this) MapPrep.cancel()
                    now.tiles.clear()
                    now.seaFloor.clear()
                    if (Config.prepareMap || wasPreparing) MapPrep.start(now, MapMods.adapter?.shownDimension())
                }
                done(said, cleared)
            }
        }
    }

    /** Regions Xaero has a file for but cannot show, which BlueMap covers. */
    val unshowable = XaeroUnshowableRegions(folder.resolve("unshowable-regions.json"), io)

    /**
     * Chunks Xaero was last seen to have nothing for, per dimension and layer (the surface, or a
     * cave layer the overlay draws over). Remembered, on disk too, because Xaero only answers while
     * it has the region open, which it does not when zoomed out. Each cave layer apart: one layer's
     * gaps are not another's.
     */
    fun xaeroGapsIn(dimension: String, layer: Int): LongOpenHashSet =
        gaps.gapsIn(gapRecord(dimension, layer))

    /** The name a layer's gaps are kept under in [gaps]. */
    fun gapRecord(dimension: String, layer: Int): String = records.key(dimension).let { if (layer == MapLayers.SURFACE) it else "$it cave $layer" }

    private val layouts = ConcurrentHashMap<String, BlueMap.MapLayout>()
    private val layoutAsked = AskAgain<String> { ASK_AGAIN_MS }

    /**
     * Follows the BlueMap map shown on the worldmap and, if live sync needs a different map (or no
     * worldmap mod is installed), opens a second subscription for the player's current dimension,
     * so changes around you are heard of whatever the map shows. Client thread.
     */
    fun tickLiveTiles(shownDimension: String?, playerDimension: String? = null) {
        val wantSync = Config.anyLiveSync
        val shownMap = if (Config.enabled || wantSync) shownDimension?.let(server::mapFor)?.takeIf(BlueMap::isMapId) else null
        lastShownLiveMap = shownMap
        liveTiles.tick(shownMap, shownMap?.let(::layout)?.lodCount)

        val playerMap = if (wantSync) playerDimension?.let(server::mapFor)?.takeIf(BlueMap::isMapId) else null
        val separatePlayerMap = playerMap?.takeIf { it != shownMap }
        lastPlayerLiveMap = separatePlayerMap
        playerLiveTiles.tick(separatePlayerMap, separatePlayerMap?.let(::layout)?.lodCount)
    }

    /** How [map] lays out its tiles, or null while that is still being asked (retried each minute). */
    fun layout(map: String): BlueMap.MapLayout? {
        layouts[map]?.let { return it }
        if (layoutAsked.claim(map)) {
            work {
                try {
                    layouts[map] = blueMap.layout(map)
                } catch (e: Exception) {
                    Log.warn("Could not read BlueMap's settings for map '{}' at {}: {}", map, blueMap.base, e.toString())
                }
            }
        }
        return null
    }

    /** What maps of a dimension with a ceiling show ([MapLayers.View]), remembered from last time until BlueMap is asked again. */
    private val views = ConcurrentHashMap<String, MapLayers.View>()
    private val viewsFile = blueMapFolder.resolve("map-views.properties")
    private val viewAsked = AskAgain<String> { ASK_AGAIN_MS }

    init {
        try {
            val saved = SafeFiles.readProperties(viewsFile)
            for (map in saved.stringPropertyNames()) runCatching { MapLayers.View.valueOf(saved.getProperty(map)) }.getOrNull()?.let { views[map] = it }
        } catch (e: Exception) {
            Log.warn("Could not read {}: {}", viewsFile, e.toString())
        }
    }

    /**
     * Whether [map] shows the roof or the inside of a dimension with a ceiling, or null while that
     * is still unknown. Asked of BlueMap once a session (the server may have changed it), from the
     * heights in the lowres tiles around where its web viewer opens; retried each minute until it
     * answers.
     */
    fun view(map: String): MapLayers.View? {
        val known = views[map]
        if (viewAsked.claim(map, retry = known == null)) {
            work { askView(map, known) }
        }
        return known
    }

    private fun askView(map: String, known: MapLayers.View?) {
        try {
            val layout = blueMap.layout(map)
            val tileBlocks = layout.tileBlocks(1)
            val (x, z) = blueMap.startPosition(map) ?: (0 to 0)
            val centreX = Math.floorDiv(x, tileBlocks)
            val centreZ = Math.floorDiv(z, tileBlocks)
            for (ring in 0..VIEW_RINGS) {
                for ((dx, dz) in CoarseScan.ring(ring)) {
                    val bytes = blueMap.tile(map, 1, centreX + dx, centreZ + dz) ?: continue
                    val view = MapLayers.viewOf(TilePixels.heights(bytes, layout.tileSize)) ?: continue
                    views[map] = view
                    if (view != known) {
                        Log.info("BlueMap map '{}' shows the {}", map, if (view == MapLayers.View.ROOF) "roof" else "inside")
                        io.execute { saveViews() }
                    }
                    return
                }
            }
            Log.info("BlueMap map '{}' has nothing near where it opens to tell whether it shows the roof or the inside", map)
        } catch (e: Exception) {
            Log.warn("Could not ask BlueMap what map '{}' shows: {}", map, e.toString())
        }
    }

    private fun saveViews() {
        try {
            val saved = Properties().apply { views.forEach { (map, view) -> setProperty(map, view.name) } }
            SafeFiles.writeProperties(viewsFile, saved, "What each BlueMap map of the Nether shows: ROOF or INSIDE")
        } catch (e: Exception) {
            Log.warn("Could not save {}: {}", viewsFile, e.toString())
        }
    }

    /** Whether BlueMap is telling us about [map]'s changes right now. Any thread. */
    fun hearsChangesOf(map: String): Boolean = liveTiles.listeningTo(map) || playerLiveTiles.listeningTo(map)

    /** From when until when BlueMap was listened to about [map] without a gap, or null ([BlueMapLiveTiles.heardOf]). */
    fun heardOf(map: String): Pair<Long, Long>? = listOfNotNull(liveTiles.heardOf(map), playerLiveTiles.heardOf(map)).minByOrNull { it.first }

    /** Saves your visits, Xaero's remembered gaps and the regions it cannot show, off the client thread. */
    fun saveRecords() {
        records.save()
        gaps.save()
        gapChecks.save()
        unshowable.save()
    }

    /**
     * Each step on its own, so one that fails never leaves the rest undone; the threads and the
     * connection always shut last. The start-up tidy is dropped if it has not started; other cache work
     * still queued (a tile cache clear above all) is let finish, unwaited for. The last saves are waited
     * for a moment. Only saves run on [io], so the wait is as long as they take. With [handOver] the
     * records go on being used, and with [fillGoesOn] so does a fill under way, in the session that takes this one's place.
     */
    private fun close(restarting: Boolean, handOver: Boolean, fillGoesOn: Boolean) {
        try {
            // First, so that what they were still writing is on the records before they are saved.
            if (!fillGoesOn) Log.guarded("Could not stop the terrain fill") { TerrainFill.forget() }
            Log.guarded("Could not stop live sync") { LiveSync.forget(this) }
            if (!restarting) Log.guarded("Could not note what Voxy had not taken in yet") { records.doubtInLine() }
            if (!handOver) Log.guarded("Could not note what Distant Horizons had not taken in yet") { records.doubtDhInLine() }
            Log.guarded("Could not stop following BlueMap's live tiles") { liveTiles.close() }
            Log.guarded("Could not stop following player live tiles") { playerLiveTiles.close() }
            Log.guarded("Could not stop preparing the map") { MapPrep.forget(resume = restarting) }
            Log.guarded("Could not save this server's records") { saveRecords() }
            Log.guarded("Could not let go of BlueMap's tiles") { tiles.clear() }
            Log.guarded("Could not stop the sea floor") { seaFloor.close() }
            Log.guarded("Could not stop BlueMap's markers") { markers.close() }
        } finally {
            workers.shutdownNow()
            markerWorkers.shutdownNow()
            tidy.cancel(false)
            cacheWork.shutdown() // not Now: a clear still queued must empty the disk
            Log.guarded("Could not close the connection to BlueMap") { blueMap.close() }
            if (handOver) records.handOver() else records.close()
        }
    }

    companion object {
        /** Of a BlueMap's [others], set for no dimension of [server], the one that looks like the dimension's that [map] is set for. */
        internal fun insteadOf(server: Config.Server, map: String, others: List<Pair<String, String>>): String? {
            val free = others.filter { it.first !in server.maps.values }
            return server.maps.filterValues { it == map }.keys.firstNotNullOfOrNull { com.skystormer.skysmapexposer.gui.ServerFields.guessMap(it, free) }
        }

        /** How long after asking BlueMap about a map's layout or view, unanswered, it is asked again. */
        private const val ASK_AGAIN_MS = 60_000L

        /** How long the notes closed just before are waited for. */
        private const val FALLBACK_WAIT_S = 10L

        /** Rings of lowres tiles around where a map opens looked at for [view]. */
        private const val VIEW_RINGS = 2

        @Volatile
        var current: Session? = null
            private set

        /**
         * After the settings of the server at [address] changed: a season date alone is taken on by
         * the session as it is, read as the map is drawn; anything a session is built on
         * ([SettingsCheck.sessionKey]) starts it again, dropping its tiles and pictures.
         */
        fun settingsChanged(address: String?) {
            val session = current
            val server = serverHere(address)
            if (session != null && server != null && SettingsCheck.sessionKey(session.server) == SettingsCheck.sessionKey(server)) {
                session.server = server
                return
            }
            start(address)
        }

        /** The settings of the server at [address], as they are for the worlds of it you are in ([Config.Server.inWorlds]). Client thread. */
        fun serverHere(address: String?): Config.Server? {
            val server = Config.serverFor(address) ?: return null
            val others = Worlds.current?.forBlueMap?.takeIf { it.isNotEmpty() } ?: return server
            return server.inWorlds(others, Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf))
        }

        /** What the BlueMap at [url] is known by in [folder] of a server whose own is at [own]: two BlueMaps can have maps of one name. */
        internal fun blueMapFolder(folder: Path, url: String, own: String?): Path =
            if (own == null || url == own) folder else folder.resolve(TileCache.BLUEMAPS).resolve(ServerRecords.shortName(url))

        fun start(address: String?) {
            val server = serverHere(address)
            val folder = recordsFolder(address, server, ::folderFor)
            Worlds.moveTo(folder, MapMods.mapWord)
            val worlds = Worlds.current?.forRecords.orEmpty()
            val kept = ServerRecords.current?.takeIf { it.folder == folder && it.worlds == worlds }
            end(restarting = true, handOver = kept != null, fillGoesOn = kept != null && server != null)
            if (folder == null) return
            val records = kept ?: recordsOf(folder, worlds)
            ServerRecords.current = records
            if (server != null && Config.normalise(server.addresses.first()) == MapExposerClient.SINGLE_PLAYER) tellOfOldSinglePlayerFolder(folder)
            // What a write killed with the game last time left behind ([SafeFiles]), off the client thread.
            background("SkysMapExposer leftovers") { SafeFiles.clearLeftovers(folder) }
            if (server != null) current = Session(server, records)
        }

        /** The notes in [folder] for [worlds], begun where this is the first time in one. */
        private fun recordsOf(folder: Path, worlds: Map<String, String>): ServerRecords {
            // Those closed a moment ago may be the same ones, back from another world: read before they are saved, they
            // would be written over with what they were.
            if (!ServerRecords.allSaved(folder, FALLBACK_WAIT_S)) Log.warn("The notes of {} are still being saved after {} s; going on", folder.fileName, FALLBACK_WAIT_S)
            val records = ServerRecords(folder, worlds)
            val begun = Worlds.current?.begin(records) { dimension -> Worlds.isNew(MapMods.adapter?.mappedFolder(dimension)) } ?: true
            if (begun) return records
            // Another try would only fail again: that dimension goes on with the main world's.
            records.close()
            return ServerRecords(folder, Worlds.current?.forRecords.orEmpty())
        }

        /** Where the notes of the server at [address] are, or null for nowhere. Client thread. */
        fun recordsFolder(address: String?): Path? = recordsFolder(address, Config.serverFor(address), ::folderFor)

        /** This mod's folder of [server], which has at least one address. Client thread. */
        fun folderOf(server: Config.Server): Path = checkNotNull(recordsFolder(null, server, ::folderFor))

        /**
         * Where what is known of the chunks at [address] is kept, or null for nowhere: in the folder of [server], its
         * settings, once it has a BlueMap set up, and before that in the one those settings would give it. A world on
         * this computer has none without a BlueMap: nothing is sent or filled there that could need it.
         */
        internal fun recordsFolder(address: String?, server: Config.Server?, folderFor: (String) -> Path): Path? = when {
            // The first that is there: with a new address put before it, a server is still the one it was.
            server != null -> server.addresses.map(folderFor).let { all -> all.firstOrNull(Files::isDirectory) ?: all.first() }
            address == null || Config.normalise(address) == MapExposerClient.SINGLE_PLAYER -> null
            else -> folderFor(address)
        }

        private val UNSAFE = Regex("[^a-z0-9._-]")

        /** What single player kept in `singleplayer` itself, for all worlds, before each had its own folder. */
        private val OLD_SINGLE_PLAYER = listOf("tiles", "backups", "seafloor", "locks.json")

        @Volatile
        private var toldOfOldSinglePlayer = false

        /**
         * This mod's folder for the server at [address], whether or not it has a BlueMap. In single
         * player, one for each world, `singleplayer/worlds/<the world's folder name>`: every world is
         * `singleplayer` to the config, but one world's tiles, visits and copies are not another's.
         * The world's own folder name is kept as it is (any script; only what no system allows in a
         * name is changed), so two worlds never share one; `worlds` keeps them apart from what
         * single player saved in `singleplayer` before ([tellOfOldSinglePlayerFolder]).
         */
        fun folderFor(address: String): Path {
            val normalised = Config.normalise(address)
            val folder = Minecraft.getInstance().gameDirectory.toPath().resolve("skysmapexposer").resolve(safe(normalised))
            if (normalised != MapExposerClient.SINGLE_PLAYER) return folder
            val world = Minecraft.getInstance().singleplayerServer?.getWorldPath(LevelResource.ROOT)?.toAbsolutePath()?.normalize()?.fileName ?: return folder
            val name = SafeFiles.readableName(world.toString()).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "_"
            return folder.resolve("worlds").resolve(name)
        }

        /**
         * Says in the log, once a game, where what single player saved before each world had its own
         * folder still is: those tiles, visits and copies are left where they were, not moved into
         * one world's folder (which world they came from is not known), so `/mapexposer backups`
         * no longer lists those copies; they can still be put back by hand from that folder.
         */
        private fun tellOfOldSinglePlayerFolder(worldFolder: Path) {
            if (toldOfOldSinglePlayer) return
            val old = worldFolder.parent?.parent ?: return
            if (OLD_SINGLE_PLAYER.none { Files.exists(old.resolve(it)) }) return
            toldOfOldSinglePlayer = true
            Log.info("Single player worlds now each have their own folder under {}. What was saved for single player before (tiles, visits and copies of Xaero's or JourneyMap's files) stays in {} and is no longer used or listed", old.resolve("worlds"), old)
        }

        /** This mod's folder for where you are, with or without a session ([current]); null outside a world. */
        fun folderHere(): Path? = current?.folder ?: MapExposerClient.addressOf(Minecraft.getInstance())?.let(::folderFor)

        /** What [dimension] is called in the names of files for the world you are in ([ServerRecords.key]). */
        fun keyHere(dimension: String): String = ServerRecords.current?.key(dimension) ?: dimension

        private fun safe(name: String): String = name.replace(UNSAFE, "_").takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "_"

        /**
         * Ends the session, and the records where there is none: on leaving the server, or with [restarting] when [start]
         * replaces it, on the same server with [handOver]. [fillGoesOn] as in [close].
         */
        fun end(restarting: Boolean = false, handOver: Boolean = false, fillGoesOn: Boolean = false) {
            val previous = current
            val records = ServerRecords.current
            current = null
            if (!handOver) ServerRecords.current = null
            MapPins.forget()
            if (previous != null) previous.close(restarting, handOver, fillGoesOn) else records?.end(restarting, handOver)
        }
    }
}
