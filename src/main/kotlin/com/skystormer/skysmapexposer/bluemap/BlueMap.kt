package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.AskAgain
import com.skystormer.skysmapexposer.SettingsCheck
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.Ui
import net.minecraft.world.level.ChunkPos
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.nio.ByteBuffer
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Talking to a BlueMap web server.
 *
 * The flat overlays use BlueMap's "lowres" tiles, plain PNGs with 1 pixel per block at the finest
 * level. The "hires" tiles are 3D models used for detailed downloads, terrain fill and the sea
 * floor. A lowres tile image is `(tileSize + 1)` pixels wide and twice as tall:
 * the top half is the colour of each column seen from above, the bottom half its terrain height
 * (low 16 bits of the RGB value, signed) and block light (the next 8). The extra row and column
 * overlap the neighbouring tile.
 *
 * These are facts about the files a BlueMap server publishes, checked against a live server; no
 * BlueMap code is used.
 *
 * Everything a server sends is treated as untrusted: replies are capped in size, map ids are
 * checked before they go into a path, and layouts and images are checked before they are used.
 */
class BlueMap(
    baseUrl: String,
    /** How long one whole reply may take, headers and body, before it is given up on. */
    private val replyDeadlineMs: Long = REPLY_DEADLINE_MS,
    /** At most this many bytes in any one reply, on top of each kind of request's own limit: for a quick look ([BlueMapDiscovery]). */
    private val bodyLimit: Int = Int.MAX_VALUE,
    private val followRedirects: Boolean = true,
    /** If not null, the [System.nanoTime] every reply must have come by, however long [replyDeadlineMs] would allow. */
    private val doneByNanos: Long? = null,
) : AutoCloseable {

    /** The web address cleaned as the settings screen cleans it ([SettingsCheck.blueMapAddress]), with exactly one trailing slash. */
    val base: String = SettingsCheck.blueMapAddress(baseUrl).takeIf { it.problem == null }?.url ?: (baseUrl.trimEnd('/') + "/")

    /** Requests of this one still waiting for their reply, so [close] can stop them. */
    private val inFlight: MutableSet<CompletableFuture<*>> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var closed = false

    /**
     * How one BlueMap map lays out its lowres tiles.
     *
     * @property tileSize blocks along one side of a tile at the finest level.
     * @property lodFactor how many times more blocks each pixel covers at each coarser level.
     * @property lodCount how many levels there are; level 1 is the finest.
     */
    class MapLayout(val tileSize: Int, val lodFactor: Int, val lodCount: Int) {

        /** Blocks per pixel at [lod]. */
        fun blocksPerPixel(lod: Int): Int {
            var blocks = 1
            repeat(lod - 1) { blocks *= lodFactor }
            return blocks
        }

        /** Blocks along one side of a tile at [lod]. */
        fun tileBlocks(lod: Int): Int = tileSize * blocksPerPixel(lod)

        /** Finest tiles along one side of a coarsest one. */
        val coarsestRatio: Int get() = blocksPerPixel(lodCount)

        /** The finest tiles a stretch of blocks from [min] to [max] lies over. */
        fun tilesUnder(min: Double, max: Double): IntRange = Squares.along(min, max, tileSize)

        /** Along one side, the coarsest tile finest tile [tile] lies in. */
        fun coarsest(tile: Int): Int = coarser(tile, coarsestRatio)

        companion object {
            /** Along one side, the tile [ratio] finest tiles across that finest tile [tile] lies in. */
            fun coarser(tile: Int, ratio: Int): Int = Math.floorDiv(tile, ratio)
        }
    }

    /** A settings file as last read, and when ([System.nanoTime]). */
    private class SettingsRead(val json: JsonObject, val at: Long)

    private val settingsRead = ConcurrentHashMap<String, SettingsRead>()

    /**
     * [path], one of BlueMap's settings files, read and parsed at most once every
     * [SETTINGS_KEEP_NS] however often it is asked about (layouts, start position, map names, data
     * roots, whether a 404 is believed), from any thread; two asking at the same moment may both
     * read it. Null where the server says there is none (204 or 404), which is not kept, nor is a
     * failure. Blocking.
     */
    @Throws(IOException::class)
    private fun settingsFile(path: String): JsonObject? {
        settingsRead[path]?.takeIf { System.nanoTime() - it.at < SETTINGS_KEEP_NS }?.let { return it.json }
        val reply = getBytes(path, JSON_LIMIT)
        when (reply.statusCode()) {
            200 -> {}
            204, 404 -> return null
            else -> throw IOException(Ui.text("skysmapexposer.bluemap.http_settings", reply.statusCode(), path))
        }
        val json = json(reply.body(), path)
        settingsRead[path] = SettingsRead(json, System.nanoTime())
        return json
    }

    /** `maps/<map>/settings.json`, which holds its layouts and where its viewer opens ([settingsFile]). Blocking. */
    @Throws(IOException::class)
    private fun settings(map: String): JsonObject = settingsNeeded(settingsPath(map))

    /** [settingsFile], which is an error where the server says there is none. Blocking. */
    @Throws(IOException::class)
    private fun settingsNeeded(path: String): JsonObject =
        settingsFile(path) ?: throw IOException(Ui.text("skysmapexposer.bluemap.no_settings", path))

    private fun settingsPath(map: String) = "maps/${checkMapId(map)}/settings.json"

    /** Reads the lowres part of `maps/<map>/settings.json`. Blocking; call it off the client thread. */
    @Throws(IOException::class)
    fun layout(map: String): MapLayout = layout(map, settings(map))

    private fun layout(map: String, settings: JsonObject): MapLayout {
        val layout = parsed(settingsPath(map)) {
            val lowres = settings.getAsJsonObject("lowres")
                ?: throw IOException(Ui.text("skysmapexposer.bluemap.no_lowres_tiles", map))
            MapLayout(
                tileSize = lowres.getAsJsonArray("tileSize")[0].asInt,
                lodFactor = lowres.get("lodFactor").asInt,
                lodCount = lowres.get("lodCount").asInt,
            )
        }
        if (!usable(layout)) {
            throw IOException(Ui.text("skysmapexposer.bluemap.unusable_layout", map, layout.tileSize, layout.lodFactor, layout.lodCount))
        }
        return layout
    }

    /**
     * Whether [layout] is safe to use: within [MAX_TILE_SIZE], [MAX_LOD_FACTOR], [MAX_LOD_COUNT]
     * and [MAX_COARSEST_RATIO], worked out in Long and stopped once past, so a hostile layout can
     * neither overflow the sums further on nor cost hundreds of MB.
     */
    private fun usable(layout: MapLayout): Boolean {
        if (layout.tileSize !in 1..MAX_TILE_SIZE || layout.lodFactor !in 1..MAX_LOD_FACTOR || layout.lodCount !in 1..MAX_LOD_COUNT) return false
        var ratio = 1L
        repeat(layout.lodCount - 1) { ratio = minOf(ratio * layout.lodFactor, MAX_COARSEST_RATIO + 1L) }
        return ratio <= MAX_COARSEST_RATIO
    }

    /** Where BlueMap's web viewer opens [map] (`startPos`, in blocks), or null if it does not say. Blocking. */
    @Throws(IOException::class)
    fun startPosition(map: String): Pair<Int, Int>? {
        val settings = settings(map)
        val (x, z) = parsed(settingsPath(map)) {
            val start = settings.getAsJsonArray("startPos") ?: return null
            if (start.size() < 2) return null
            start[0].asDouble to start[1].asDouble
        }
        if (!x.isFinite() || !z.isFinite() || Math.abs(x) > 30_000_000 || Math.abs(z) > 30_000_000) return null
        return x.toInt() to z.toInt()
    }

    /**
     * The maps this BlueMap has, as id to display name, from `settings.json` and each map's own
     * settings. Blocking; call it off the client thread.
     */
    @Throws(IOException::class)
    fun maps(): List<Pair<String, String>> {
        return mapIds().map { id ->
            val name = try {
                settings(id).get("name")?.asString ?: id
            } catch (e: Exception) {
                id
            }
            id to name
        }
    }

    @Throws(IOException::class)
    private fun mapIds(): List<String> {
        val settings = settingsNeeded(ROOT_SETTINGS)
        return parsed(ROOT_SETTINGS) {
            settings.getAsJsonArray("maps").asSequence()
                .filter { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                .map { it.asString }.filter(::isMapId).distinct().take(MAX_MAPS).toList()
        }
    }

    /**
     * Null if this BlueMap has [map]; if it answers as a BlueMap and says it has none (no settings and
     * no players for it, while its own list of maps, asked for afresh, still loads), the others it
     * lists, as id to display name. A wrong address, a proxy's error page or a restarting BlueMap fails
     * for both, which is an error, not a map missing; so is one that keeps its maps elsewhere, where
     * they were not looked for. Blocking.
     */
    @Throws(IOException::class)
    fun othersIfLacking(map: String): List<Pair<String, String>>? {
        if (settingsFile(settingsPath(map)) != null || players(map) != null) return null
        settingsRead.remove(ROOT_SETTINGS)
        // Unlike in [maps], a name that cannot be read fails: it may be what tells of a renamed map.
        val others = mapIds().filter { it != map }.map { id ->
            val name = settingsFile(settingsPath(id))?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
            id to (name ?: id)
        }
        val settings = settingsNeeded(ROOT_SETTINGS)
        val usual = parsed(ROOT_SETTINGS) { URI.create(base).resolve("maps/") }
        for (field in listOf("mapDataRoot", "liveDataRoot")) {
            val set = settings.get(field)?.takeIf { !it.isJsonNull } ?: continue
            val root = parsed(ROOT_SETTINGS) { URI.create(base).resolve(set.asString.trimEnd('/') + "/").normalize() }
            if (root != usual) throw IOException("BlueMap keeps its maps elsewhere ($field)")
        }
        return others
    }

    /** Confirms a discovery candidate by requiring at least one usable BlueMap tile layout. */
    internal fun discoverMaps(): List<Pair<String, String>> {
        val ids = mapIds()
        val started = System.nanoTime()
        return ids.asSequence().takeWhile { System.nanoTime() - started < DISCOVERY_METADATA_NS }.mapNotNull { id ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            runCatching {
                val metadata = settings(id)
                layout(id, metadata)
                val name = metadata.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                id to (name ?: id)
            }.getOrNull()
        }.toList()
    }

    /**
     * Fetches one lowres tile image. Blocking; call it off the client thread.
     *
     * @return the PNG, or null if BlueMap has never rendered anything there: a 204, or a 404 while
     *   the map's settings still load ([notFound]).
     */
    @Throws(IOException::class)
    fun tile(map: String, lod: Int, tileX: Int, tileZ: Int): ByteArray? =
        (fetchTile(map, lod, tileX, tileZ) as? TileReply.Image)?.bytes

    /** What BlueMap said about one tile. */
    sealed interface TileReply {
        /** The picture, with what the server said to ask about it next time by, if anything. */
        class Image(
            val bytes: ByteArray,
            val etag: String? = null,
            val lastModified: String? = null,
            val modifiedAtMs: Long = 0L,
        ) : TileReply
        /** 304: unchanged since the [Image] whose `etag` or `lastModified` was sent. */
        object NotModified : TileReply
        /** BlueMap has rendered nothing there: a 204, or a 404 while the map's settings still load ([notFound]). */
        object Empty : TileReply
    }

    /** Server-minus-local clock offset (ms) learned from HTTP `Date` headers, or null if unknown. */
    @Volatile
    var serverClockOffsetMs: Long? = null
        private set

    private fun updateClockOffset(response: Reply<*>) {
        val dateMs = parseHttpDate(response.header("Date")) ?: return
        serverClockOffsetMs = dateMs - System.currentTimeMillis()
    }

    private fun imageReply(response: Reply<ByteArray>): TileReply.Image {
        updateClockOffset(response)
        val lastModified = response.header("Last-Modified")
        val modifiedAtMs = parseModifiedAtMs(lastModified, response.header("Date"))
        return TileReply.Image(response.body(), response.header("ETag"), lastModified, modifiedAtMs)
    }

    /**
     * Fetches one lowres tile, telling BlueMap's "nothing here" apart from "not found". Given the
     * [etag] or [lastModified] of the copy already held, only asks whether it changed. Blocking.
     */
    @Throws(IOException::class)
    fun fetchTile(
        map: String,
        lod: Int,
        tileX: Int,
        tileZ: Int,
        etag: String? = null,
        lastModified: String? = null,
        revalidate: Boolean = false,
    ): TileReply {
        return ask(map, tilePath(map, lod, tileX, tileZ), TILE_LIMIT, emptyList(), etag, lastModified, revalidate) { status ->
            if (status == 304) Ui.text("skysmapexposer.bluemap.unasked_304_tile", map, lod, tileX, tileZ)
            else Ui.text("skysmapexposer.bluemap.http_tile", status, map, lod, tileX, tileZ)
        }
    }

    /**
     * Asks for the tile at [path], at most [limit] bytes, sending [headers] too; given the [etag] or [lastModified] of the copy
     * already held, only whether it changed; with [revalidate], of BlueMap itself rather than of a cache on the way.
     * [failure] says what is wrong with a status that is no answer to that: a 304 though no copy is held, or one that is an error.
     */
    @Throws(IOException::class)
    private fun ask(
        map: String, path: String, limit: Int, headers: List<Pair<String, String>>,
        etag: String?, lastModified: String?, revalidate: Boolean, failure: (status: Int) -> String,
    ): TileReply {
        val validators = ifChanged(etag, lastModified)
        val response = getBytes(path, limit, headers + validators + if (revalidate) listOf(NO_CACHE) else emptyList())
        return when (val status = response.statusCode()) {
            200 -> imageReply(response)
            304 -> {
                updateClockOffset(response)
                if (validators.isEmpty()) throw IOException(failure(status)) else TileReply.NotModified
            }
            204 -> TileReply.Empty
            404 -> notFound(map)
            else -> throw HttpStatus(status, failure(status))
        }
    }

    /**
     * A 404 for one of [map]'s tiles, lowres or hires. BlueMap's own server says it for a tile it has
     * nothing in, but a wrong address, a proxy's error page or a restarting BlueMap say it for every
     * tile: so it is [TileReply.Empty] only while the map's settings still load ([settingsFile]
     * reads them at most once a minute), and an error otherwise.
     */
    @Throws(IOException::class)
    private fun notFound(map: String): TileReply {
        try {
            settings(map)
        } catch (e: IOException) {
            throw IOException(Ui.text("skysmapexposer.core.bluemap_answers_404_its", map, e.message), e)
        }
        return TileReply.Empty
    }

    /** The headers that only ask whether the copy held, by its [etag] or [lastModified], has changed. */
    private fun ifChanged(etag: String?, lastModified: String?): List<Pair<String, String>> = buildList {
        if (etag != null) add("If-None-Match" to etag)
        if (lastModified != null) add("If-Modified-Since" to lastModified)
    }

    /**
     * Asks for the file as BlueMap keeps it, gzipped: without it a server (or a proxy before it)
     * unpacks 3D tiles and textures.json to send them, about ten times the bytes. Java's HTTP
     * client never unpacks a reply itself, so the bytes arrive gzipped and [gunzipIfNeeded] opens them.
     */
    private val askGzip = "Accept-Encoding" to "gzip"

    /**
     * How one map lays out its hires tiles: [tileSize] blocks a side, with tile (0, 0) starting at
     * block ([offsetX], [offsetZ]).
     */
    class HiresLayout(val tileSize: Int, val offsetX: Int, val offsetZ: Int) {
        /** The tile holding block [block] along one axis. */
        fun tileOf(block: Int, offset: Int): Int = Math.floorDiv(block - offset, tileSize)

        /** The tile holding block x [block]. */
        fun tileX(block: Int): Int = tileOf(block, offsetX)

        /** The tile holding block z [block]. */
        fun tileZ(block: Int): Int = tileOf(block, offsetZ)

        /** Tile x [tile]'s first (west) block. */
        fun blockX(tile: Int): Int = tile * tileSize + offsetX

        /** Tile z [tile]'s first (north) block. */
        fun blockZ(tile: Int): Int = tile * tileSize + offsetZ

        /** The tiles a block rectangle overlaps. */
        fun tilesOver(minX: Int, minZ: Int, maxX: Int, maxZ: Int): List<Pair<Int, Int>> = buildList {
            for (tx in tileX(minX)..tileX(maxX)) for (tz in tileZ(minZ)..tileZ(maxZ)) add(tx to tz)
        }

        /** Those over a chunk. */
        fun tilesOver(pos: ChunkPos): List<Pair<Int, Int>> = tilesOver(pos.minBlockX, pos.minBlockZ, pos.maxBlockX, pos.maxBlockZ)
    }

    /**
     * Reads the hires part of `maps/<map>/settings.json`. Blocking. Throws [NoHires] when BlueMap
     * answered that the map has no settings, no hires part or an unusable one; anything else
     * (out of reach, a bad reply) is a plain [IOException].
     */
    @Throws(IOException::class)
    fun hiresLayout(map: String): HiresLayout {
        val settings = settingsFile(settingsPath(map)) ?: throw NoHires(Ui.text("skysmapexposer.bluemap.no_settings", settingsPath(map)))
        val layout = parsed(settingsPath(map)) {
            val hires = settings.getAsJsonObject("hires")
                ?: throw NoHires(Ui.text("skysmapexposer.bluemap.no_hires_tiles", map))
            val translate = hires.getAsJsonArray("translate")
            HiresLayout(hires.getAsJsonArray("tileSize")[0].asInt, translate?.get(0)?.asInt ?: 0, translate?.get(1)?.asInt ?: 0)
        }
        val size = layout.tileSize
        if (size !in MIN_HIRES_TILE..MAX_HIRES_TILE || layout.offsetX !in 0 until size || layout.offsetZ !in 0 until size) {
            throw NoHires(Ui.text("skysmapexposer.bluemap.unusable_hires_layout", map))
        }
        return layout
    }

    /**
     * Fetches one hires tile, BlueMap's 3D model of [HiresLayout.tileSize] blocks a side, as it is
     * sent (usually gzip-compressed). Blocking.
     *
     * @return the file, or null if BlueMap has never rendered anything there (as [fetchHires]).
     */
    @Throws(IOException::class)
    fun hiresTile(map: String, tileX: Int, tileZ: Int): ByteArray? =
        (fetchHires(map, tileX, tileZ) as? TileReply.Image)?.bytes

    /**
     * [hiresTile], telling "nothing there" ([TileReply.Empty]: a 204, or a 404 while the map's
     * settings still load, [notFound]) from a picture; given
     * the [etag] or [lastModified] of the copy already held, only asks whether it changed. Blocking.
     */
    @Throws(IOException::class)
    fun fetchHires(
        map: String,
        tileX: Int,
        tileZ: Int,
        etag: String? = null,
        lastModified: String? = null,
        revalidate: Boolean = false,
    ): TileReply {
        return ask(map, tileFile(map, 0, tileX, tileZ, "prbm"), HIRES_LIMIT, listOf(askGzip), etag, lastModified, revalidate) { status ->
            if (status == 304) Ui.text("skysmapexposer.bluemap.unasked_304_hires_tile", map, tileX, tileZ)
            else Ui.text("skysmapexposer.bluemap.http_hires_tile", status, map, tileX, tileZ)
        }
    }

    /**
     * The textures a map's hires tiles refer to by number, as resource paths such as
     * `minecraft:block/stone`, from `maps/<map>/textures.json`. Blocking.
     */
    @Throws(IOException::class)
    fun textures(map: String): List<String> = textureColours(map).map { it.first }

    /**
     * [textures] with each one's average colour as BlueMap gives it, 0xAARRGGBB (the alpha is how
     * see-through the texture is on average). Blocking.
     */
    @Throws(IOException::class)
    fun textureColours(map: String): List<Pair<String, Int>> {
        val path = "maps/${checkMapId(map)}/textures.json"
        val response = getBytes(path, TEXTURES_LIMIT, listOf(askGzip))
        if (response.statusCode() != 200) throw IOException(Ui.text("skysmapexposer.bluemap.http_textures", response.statusCode(), map))
        val text = String(gunzipIfNeeded(response.body(), TEXTURES_LIMIT), Charsets.UTF_8)
        return parsed(path) {
            JsonParser.parseString(text).asJsonArray.map { entry ->
                val texture = entry.asJsonObject
                val colour = texture.getAsJsonArray("color")
                fun channel(i: Int): Int = ((colour?.get(i)?.asFloat ?: 0f) * 255f).roundToInt().coerceIn(0, 255)
                (texture.get("resourcePath")?.asString ?: "") to
                    (if (colour == null || colour.size() < 4) 0 else (channel(3) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2))
            }
        }
    }

    /** A map's live markers, `maps/<map>/live/markers.json`, or null if BlueMap does not share them. Blocking. */
    @Throws(IOException::class)
    fun markers(map: String): JsonObject? {
        return live(map, "markers")
    }

    /** Who is where, `maps/<map>/live/players.json`, or null if BlueMap does not share it. Blocking. */
    @Throws(IOException::class)
    fun players(map: String): JsonObject? {
        return live(map, "players", NO_CACHE)
    }

    /** A map's live [file], from wherever BlueMap's settings say it keeps those. */
    private fun live(map: String, file: String, vararg headers: Pair<String, String>): JsonObject? {
        val path = "${checkMapId(map)}/live/$file.json"
        val root = cachedDataRoot("liveDataRoot")
        val response = getBytes(root.resolve(path), JSON_LIMIT, headers.toList())
        return when (response.statusCode()) {
            200 -> json(response.body(), path)
            204, 404, 410 -> null
            else -> throw IOException("HTTP ${response.statusCode()} for $path")
        }
    }

    /** The root for live data, as published in the viewer's settings, or null if offline. Blocking. */
    internal fun liveDataRoot(): URI? = dataRoot("liveDataRoot")

    private val dataRoots = ConcurrentHashMap<String, URI>()

    /** When working out each data root last failed, so polling players does not ask every time. */
    private val dataRootFailed = AskAgain<String>(System::nanoTime) { DATA_ROOT_RETRY_NS }

    /** [dataRoot], kept once known, or else the usual place; after a failure, not asked again for [DATA_ROOT_RETRY_NS]. */
    private fun cachedDataRoot(field: String): URI {
        dataRoots[field]?.let { return it }
        if (dataRootFailed.due(field)) {
            dataRoot(field)?.let { root ->
                dataRoots[field] = root
                return root
            }
            dataRootFailed.note(field)
        }
        return URI.create(base).resolve("maps/")
    }

    private fun dataRoot(field: String): URI? {
        val viewer = runCatching { URI.create(base) }.getOrNull()
            ?.takeIf { it.host != null && (it.scheme == "http" || it.scheme == "https") } ?: return null
        val settings = try {
            settingsFile(ROOT_SETTINGS) ?: return viewer.resolve("maps/")
        } catch (_: IOException) {
            return null
        }
        val configured = settings.get(field)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        val root = configured?.takeIf { it.length <= 2048 }
            ?.let { runCatching { viewer.resolve(it.trimEnd('/') + "/").normalize() }.getOrNull() }
            ?.takeIf { sameLiveServer(viewer, it) && it.query == null }
        return root ?: viewer.resolve("maps/")
    }

    /** A stream is separate from the limit for short requests, so it leaves every download place free. */
    internal fun openTileEvents(uri: URI, lodCount: Int, onTile: (TileEvent) -> Unit): TileEventStream {
        val stream = TileEventStream(uri, lodCount, onTile)
        if (closed) return stream.also { it.close() }
        val reply = try {
            val request = request(uri)
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache")
                .build()
            CLIENT.sendAsync(request, stream::subscriber)
        } catch (_: IllegalArgumentException) {
            return stream.also { it.close() }
        }
        stream.attach(reply)
        inFlight.add(reply)
        reply.whenComplete { _, _ -> inFlight.remove(reply) }
        if (closed) stream.close()
        return stream
    }

    internal fun liveTileRedirect(uri: URI, reply: HttpResponse.ResponseInfo): URI? =
        if (reply.statusCode() in REDIRECTS) {
            val viewer = URI.create(base)
            redirect(viewer, uri, reply.headers())?.takeIf { sameLiveServer(viewer, it) }
        } else null

    private fun sameLiveServer(from: URI, to: URI) = sameServer(from, to) && to.port in -1..65535 &&
        to.port != 0 && to.userInfo == null && to.fragment == null

    /** Any other file the web app serves, such as a marker icon; null if missing. Blocking. */
    @Throws(IOException::class)
    fun file(path: String): ByteArray? {
        return getBytes(path.trimStart('/'), ICON_LIMIT).bodyIfFound()
    }

    /** A rendered player face from the same asset directory as the BlueMap viewer. */
    internal fun playerHead(map: String, uuid: UUID): ByteArray? {
        val root = cachedDataRoot("mapDataRoot")
        return getBytes(root.resolve("${checkMapId(map)}/assets/playerheads/$uuid.png"), ICON_LIMIT).bodyIfFound()
    }

    /**
     * Stops this one's requests now, rather than letting a cancelled job wait out their replies.
     * Nothing can be fetched with it afterwards. The web client itself is shared ([CLIENT]).
     */
    override fun close() {
        closed = true
        inFlight.forEach { it.cancel(true) }
    }

    /** Not asked, or not waited for: closed on purpose, as on leaving or `reload`. Not a failure to tell of. */
    class Closed(cause: Throwable? = null) : IOException("closed", cause)

    /** A reply given up on for passing its size limit: the same reply every time it is asked for, so not worth asking again soon. */
    class ReplyTooBig : IOException(Ui.text("skysmapexposer.bluemap.reply_too_big"))

    /** A reply with a status that is neither a tile nor "none here", with that [status]: see [fetchTile] and [fetchHires]. */
    class HttpStatus(val status: Int, message: String) : IOException(message)

    /** BlueMap's answer that a map has no hires (3D) layout it can be read by: see [hiresLayout]. */
    class NoHires(message: String) : IOException(message)

    /**
     * A reply's body gathered as it arrives, given up once it passes [limit] bytes, so a reply is
     * read whole inside the one wait [send] puts a deadline on.
     */
    private class CappedBody(private val limit: Int) : HttpResponse.BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val out = ByteArrayOutputStream()
        private var subscription: Flow.Subscription? = null

        override fun getBody(): CompletionStage<ByteArray> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(item: List<ByteBuffer>) {
            if (result.isDone) return
            for (buffer in item) {
                if (out.size() + buffer.remaining() > limit) {
                    subscription?.cancel()
                    result.completeExceptionally(ReplyTooBig())
                    return
                }
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                out.write(bytes)
            }
        }

        override fun onError(throwable: Throwable) {
            result.completeExceptionally(throwable)
        }

        override fun onComplete() {
            result.complete(out.toByteArray())
        }
    }

    /** A reply, read whole, but never more than the limit it was asked for with ([getBytes]). */
    private class Reply<T>(private val status: Int, private val content: T, private val headers: HttpHeaders? = null) {
        fun statusCode() = status
        fun body() = content
        fun bodyIfFound(): T? = if (status == 200) content else null

        /** A header the server sent, if it is short enough to be one worth keeping. */
        fun header(name: String): String? = headers?.firstValue(name)?.orElse(null)?.takeIf { it.isNotBlank() && it.length <= 200 }
    }

    /**
     * One request, holding one of the [REQUESTS] permits until its reply is read, which may be at most
     * [limit] bytes (and [bodyLimit]): each kind of request has its own, so a reply never takes more
     * memory than that kind needs.
     */
    private fun getBytes(path: String, limit: Int, headers: List<Pair<String, String>> = emptyList()): Reply<ByteArray> {
        val uri = try {
            URI.create(base + path)
        } catch (e: IllegalArgumentException) {
            throw IOException(Ui.text("skysmapexposer.bluemap.not_usable_address", path), e)
        }
        return getBytes(uri, limit, headers)
    }

    private fun getBytes(uri: URI, limit: Int, headers: List<Pair<String, String>> = emptyList()): Reply<ByteArray> {
        try {
            REQUESTS.acquire()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        }
        try {
            val response = get(uri, headers, minOf(limit, bodyLimit))
            return Reply(response.statusCode(), response.body(), response.headers())
        } finally {
            REQUESTS.release()
        }
    }

    /** [bytes], JSON that [what] sent, as an object; anything else fails as an [IOException]. */
    @Throws(IOException::class)
    private fun json(bytes: ByteArray, what: String): JsonObject =
        parsed(what) { JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject }

    /**
     * [read] of what [what] sent. JSON that is not what BlueMap sends (a field missing or of another
     * kind, a list too short) fails as an [IOException], as every caller expects, rather than as
     * whichever runtime exception Gson throws.
     */
    @Throws(IOException::class)
    private inline fun <T> parsed(what: String, read: () -> T): T = try {
        read()
    } catch (e: RuntimeException) {
        throw IOException(Ui.text("skysmapexposer.bluemap.unreadable", what), e)
    }

    /**
     * Asks for [path] on this server. A redirect is followed only to the same server (or from http
     * to https on it), at most [MAX_REDIRECTS] times; one to anywhere else comes back as its own
     * reply, which every caller treats as nothing there. So a server cannot send the game to other
     * addresses, such as ones on the player's home network. Each reply at most [limit] bytes.
     */
    private fun get(start: URI, headers: List<Pair<String, String>>, limit: Int): HttpResponse<ByteArray> {
        var uri = start
        // The request itself, then one for each redirect followed.
        repeat(MAX_REDIRECTS + 1) {
            val response = send(uri, headers, limit)
            if (!followRedirects || response.statusCode() !in REDIRECTS) return response
            uri = redirect(start, uri, response.headers()) ?: return response
        }
        throw IOException(Ui.text("skysmapexposer.bluemap.too_many_redirects", start.rawPath))
    }

    private fun redirect(start: URI, from: URI, headers: HttpHeaders): URI? = headers.firstValue("Location").orElse(null)
        ?.let { runCatching { from.resolve(it) }.getOrNull() }
        ?.takeIf { sameServer(start, it) }

    private fun sameServer(from: URI, to: URI): Boolean {
        if (!from.host.equals(to.host, ignoreCase = true)) return false
        return (from.scheme == to.scheme && from.port == to.port) || (from.scheme == "http" && to.scheme == "https")
    }

    /**
     * One request and its whole reply, which must arrive within [replyDeadlineMs]: a server that
     * stalls part way through a reply would otherwise hold one of the [REQUESTS] permits for good.
     * More than [limit] bytes of it fails.
     */
    private fun send(uri: URI, headers: List<Pair<String, String>>, limit: Int): HttpResponse<ByteArray> {
        val request = request(uri)
            .timeout(Duration.ofSeconds(20))
            .apply { for ((name, value) in headers) header(name, value) }
            .build()
        if (closed) throw Closed()
        // Out of time already ([doneByNanos]): not sent at all.
        if (doneByNanos != null && System.nanoTime() - doneByNanos >= 0) throw IOException(Ui.text("skysmapexposer.bluemap.stopped_answering"))
        val reply = CLIENT.sendAsync(request) { CappedBody(limit) }
        inFlight.add(reply)
        try {
            if (closed) reply.cancel(true)
            val left = doneByNanos?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()).coerceAtLeast(0L) }
            return reply.get(if (left == null) replyDeadlineMs else minOf(replyDeadlineMs, left), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            reply.cancel(true)
            throw IOException(Ui.text("skysmapexposer.bluemap.stopped_answering"), e)
        } catch (e: InterruptedException) {
            reply.cancel(true)
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        } catch (e: CancellationException) {
            throw Closed(e)
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: IOException(e.cause)
        } finally {
            inFlight.remove(reply)
        }
    }

    private fun request(uri: URI) = HttpRequest.newBuilder(uri).header("User-Agent", "SkysMapExposer (Minecraft mod)").GET()

    companion object {
        /**
         * One web client for every BlueMap job (map tiles, downloads, preparing, terrain fill, sea
         * floor), so they share its connections and its one background thread.
         */
        private val CLIENT: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER) // followed by hand, same server only ([get])
            .build()

        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /**
         * At most this many requests to BlueMap at once, across every job: the map on screen,
         * preparing, downloads and terrain fill would otherwise each bring their own threads' worth
         * and could hit the server with a dozen at a time. Fair, so no job waits forever.
         */
        private const val MAX_REQUESTS = 6
        private val REQUESTS = Semaphore(MAX_REQUESTS, true)

        /**
         * BlueMap splits each coordinate's digits into folders, so tile (-12, 3) at level 1 is
         * `tiles/1/x-1/2/z3.png`. This keeps any one folder on the server small.
         */
        fun tilePath(map: String, lod: Int, tileX: Int, tileZ: Int): String =
            tileFile(map, lod, tileX, tileZ, "png")

        private fun tileFile(map: String, lod: Int, tileX: Int, tileZ: Int, kind: String): String =
            "maps/${checkMapId(map)}/tiles/$lod/x${splitDigits(tileX)}/z${splitDigits(tileZ)}.$kind"

        /*
         * The most bytes a reply may have, by kind of request. Each is read whole into memory, so
         * these are kept near what BlueMap really sends, with room to spare: a lowres tile of
         * BlueMap's usual 500 blocks is well under 1 MB, its settings and live JSON a few KB to a
         * few hundred, a hires tile up to a few MB. textures.json holds every texture of the map as
         * a picture, several MB already for the game's own and far more with a resource pack.
         */
        private const val TILE_LIMIT = 4 * 1024 * 1024
        private const val HIRES_LIMIT = 16 * 1024 * 1024
        private const val JSON_LIMIT = 2 * 1024 * 1024
        /** Player heads and marker icons. */
        private const val ICON_LIMIT = 1024 * 1024
        private const val TEXTURES_LIMIT = 32 * 1024 * 1024

        private const val REPLY_DEADLINE_MS = 60_000L

        /** How long a settings file read is used for ([settingsFile]): as long as TileStore trusted one for. */
        private val SETTINGS_KEEP_NS = TimeUnit.SECONDS.toNanos(60)

        /** How long after failing to work out a data root it is asked about again ([cachedDataRoot]). */
        private val DATA_ROOT_RETRY_NS = TimeUnit.SECONDS.toNanos(10)

        private const val ROOT_SETTINGS = "settings.json"

        /** Asks BlueMap itself, not a cache on the way. */
        private val NO_CACHE = "Cache-Control" to "no-cache"

        /*
         * The lowres layouts used ([usable]). BlueMap's own is tiles of 500 blocks, each level 5
         * times coarser, 3 levels: 25 finest tiles along a coarsest one. These leave room for maps
         * set up finer, coarser or with a level more, but no further.
         */

        /**
         * Blocks along a lowres tile. Each is decoded whole, (size + 1) by 2 (size + 1) pixels: 8 MB
         * at this size, but over 130 MB at 4096.
         */
        private const val MAX_TILE_SIZE = 1024

        /**
         * Finest tiles along a coarsest one, lodFactor to the power of (lodCount - 1). The tile index
         * keeps a byte for each finest tile under a coarsest one (TileIndex), ratio squared, so at
         * most 1 MB an index tile; and with [MAX_TILE_SIZE] it keeps a coarsest tile within 1,048,576
         * blocks, so no sum over tiles or blocks overflows an Int. BlueMap's own default is 25
         * (lodFactor 5, lodCount 3); 1024 still takes lodFactor 5 with lodCount 5, or 4 with 6.
         */
        private const val MAX_COARSEST_RATIO = 1024
        private const val MAX_LOD_FACTOR = 64
        private const val MAX_LOD_COUNT = 16

        /** The biggest marker icon worth drawing. */
        const val MAX_ICON = 1024
        private const val MAX_MAPS = 64
        private const val DISCOVERY_METADATA_NS = 6_000_000_000L
        private val MAP_ID = Regex("[A-Za-z0-9_.-]{1,64}")

        /** Whether [id] is safe to use as a BlueMap map id, in a web address and as a folder name. */
        fun isMapId(id: String): Boolean = MAP_ID.matches(id) && id.any { it != '.' }

        /** [map] as a folder name: the id, or `_` for one not safe as a folder name (it came from the server). */
        fun folderName(map: String): String = if (isMapId(map)) map else "_"

        @Throws(IOException::class)
        fun checkMapId(id: String): String = if (isMapId(id)) id else throw IOException(Ui.text("skysmapexposer.bluemap.not_map_id", id))

        /** All of [input], failing with [tooBig] once it is more than [limit] bytes. */
        private fun readAll(input: InputStream, limit: Int, tooBig: String): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > limit) throw IOException(tooBig)
            }
            return out.toByteArray()
        }

        /**
         * A lowres tile of a map whose tiles are [tileSize] blocks: exactly `(tileSize + 1)` wide and
         * twice as tall, as BlueMap writes them. Any other shape is refused from the image's header,
         * before a single pixel is decoded, so a broken or hostile server can't make the game decode
         * a picture far bigger than a tile.
         */
        @Throws(IOException::class)
        fun readTile(bytes: ByteArray, tileSize: Int): BufferedImage {
            val side = tileSize + 1
            return readImage(bytes, side, side * 2, exact = true)
        }

        /**
         * Decodes a PNG (or any image ImageIO reads), refusing one wider or taller than
         * [maxSide] before decoding it, so a small file claiming a huge picture cannot use up memory.
         */
        @Throws(IOException::class)
        fun readImage(bytes: ByteArray, maxSide: Int): BufferedImage = readImage(bytes, maxSide, maxSide, exact = false)

        private fun readImage(bytes: ByteArray, maxWidth: Int, maxHeight: Int, exact: Boolean): BufferedImage {
            val input = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: throw IOException(Ui.text("skysmapexposer.bluemap.not_image"))
            input.use {
                val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: throw IOException(Ui.text("skysmapexposer.bluemap.not_image"))
                try {
                    reader.input = input
                    val width = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    val fits = if (exact) width == maxWidth && height == maxHeight else width in 1..maxWidth && height in 1..maxHeight
                    if (!fits) throw IOException(Ui.text("skysmapexposer.bluemap.unexpected_image_size", width, height))
                    return reader.read(0)
                } finally {
                    reader.dispose()
                }
            }
        }

        private const val MAX_HIRES_TILE = 1024

        /** Smaller would mean thousands of downloads for a few chunks. */
        private const val MIN_HIRES_TILE = 16

        /** [bytes], unpacked if they are gzip, never to more than [limit] bytes. */
        @Throws(IOException::class)
        fun gunzipIfNeeded(bytes: ByteArray, limit: Int): ByteArray {
            if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
            return GZIPInputStream(ByteArrayInputStream(bytes)).use { readAll(it, limit, Ui.text("skysmapexposer.bluemap.unpacks_too_big")) }
        }

        /** Parses an HTTP-date header into epoch milliseconds, or null if absent/invalid. */
        fun parseHttpDate(value: String?): Long? {
            if (value.isNullOrBlank()) return null
            return runCatching { java.time.ZonedDateTime.parse(value.trim(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        }

        /** Formats epoch milliseconds as an RFC-1123 HTTP-date header value (GMT). */
        fun formatHttpDate(epochMs: Long): String =
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneOffset.UTC))

        /**
         * Normalizes a response's `Last-Modified` timestamp into the local clock using the server's
         * `Date` header when available. Returns `0L` if `Last-Modified` is missing or invalid.
         */
        fun parseModifiedAtMs(lastModifiedHeader: String?, dateHeader: String?, localNowMs: Long = System.currentTimeMillis()): Long {
            val modifiedMs = parseHttpDate(lastModifiedHeader) ?: return 0L
            val serverNowMs = parseHttpDate(dateHeader)
            return if (serverNowMs != null) modifiedMs + (localNowMs - serverNowMs) else modifiedMs
        }

        private fun splitDigits(value: Int): String {
            val text = value.toString()
            val path = StringBuilder()
            for ((index, character) in text.withIndex()) {
                path.append(character)
                if (character.isDigit() && index < text.length - 1) path.append('/')
            }
            return path.toString()
        }
    }
}
