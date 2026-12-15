package com.skystormer.skysmapexposer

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
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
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
    private val bodyLimit: Int = MAX_BODY,
    private val followRedirects: Boolean = true,
) : AutoCloseable {

    /** The web address cleaned as the settings screen cleans it ([SettingsCheck.blueMapAddress]), with exactly one trailing slash. */
    val base: String = SettingsCheck.blueMapAddress(baseUrl).takeIf { it.problem == null }?.url ?: (baseUrl.trimEnd('/') + "/")

    /** Requests of this one still waiting for their reply, so [close] can stop them. */
    private val inFlight: MutableSet<CompletableFuture<*>> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var closed = false

    /** Estimated `serverEpochMs - clientEpochMs` from HTTP `Date` headers, or null if not observed yet. */
    @Volatile
    var serverClockOffsetMs: Long? = null
        private set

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
    }

    /** `maps/<map>/settings.json`, which holds its layouts and where its viewer opens. Blocking. */
    @Throws(IOException::class)
    private fun settings(map: String): JsonObject {
        val response = getText("maps/${checkMapId(map)}/settings.json")
        if (response.statusCode() != 200) throw IOException(Ui.text("skysmapexposer.bluemap.http_settings", response.statusCode(), map))
        return JsonParser.parseString(response.body()).asJsonObject
    }

    /** Reads the lowres part of `maps/<map>/settings.json`. Blocking; call it off the client thread. */
    @Throws(IOException::class)
    fun layout(map: String): MapLayout = layout(map, settings(map))

    private fun layout(map: String, settings: JsonObject): MapLayout {
        val lowres = settings.getAsJsonObject("lowres")
            ?: throw IOException(Ui.text("skysmapexposer.bluemap.no_lowres_tiles", map))
        val layout = MapLayout(
            tileSize = lowres.getAsJsonArray("tileSize")[0].asInt,
            lodFactor = lowres.get("lodFactor").asInt,
            lodCount = lowres.get("lodCount").asInt,
        )
        // Sizes no BlueMap uses would overflow or loop for ever further on.
        if (layout.tileSize !in 1..MAX_TILE_SIZE || layout.lodFactor !in 1..MAX_LOD_FACTOR || layout.lodCount !in 1..MAX_LOD_COUNT) {
            throw IOException(Ui.text("skysmapexposer.bluemap.unusable_layout", map, layout.tileSize, layout.lodFactor, layout.lodCount))
        }
        return layout
    }

    /** Where BlueMap's web viewer opens [map] (`startPos`, in blocks), or null if it does not say. Blocking. */
    @Throws(IOException::class)
    fun startPosition(map: String): Pair<Int, Int>? {
        val start = settings(map).getAsJsonArray("startPos") ?: return null
        if (start.size() < 2) return null
        val x = start[0].asDouble
        val z = start[1].asDouble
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

    private fun mapIds(): List<String> {
        val response = getText("settings.json")
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for settings.json")
        return JsonParser.parseString(response.body()).asJsonObject.getAsJsonArray("maps").asSequence()
            .filter { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            .map { it.asString }.filter(::isMapId).distinct().take(MAX_MAPS).toList()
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
     * @return the PNG, or null if BlueMap has never rendered anything there (it answers 204).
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
        /** 204: BlueMap has rendered nothing there. */
        object Empty : TileReply
        /**
         * 404: nothing there too, as BlueMap's own server says it, but also what a wrong address,
         * a proxy's error page or a restarting BlueMap answers for every tile. Only believed while
         * the map's settings still load.
         */
        object NotFound : TileReply
    }

    /**
     * Fetches one lowres tile, telling BlueMap's "nothing here" apart from "not found". Given the
     * [etag] or [lastModified] of the copy already held, only asks whether it changed. Blocking.
     */
    @Throws(IOException::class)
    fun fetchTile(map: String, lod: Int, tileX: Int, tileZ: Int, etag: String? = null, lastModified: String? = null, revalidate: Boolean = false): TileReply {
        val validators = ifChanged(etag, lastModified)
        val headers = if (revalidate) validators + ("Cache-Control" to "no-cache") else validators
        val response = getBytes(tilePath(map, lod, tileX, tileZ), headers)
        return when (response.statusCode()) {
            200 -> {
                val lastMod = response.header("Last-Modified")
                val serverDate = response.header("Date")
                TileReply.Image(response.body(), response.header("ETag"), lastMod, parseModifiedAtMs(lastMod, serverDate))
            }
            304 -> if (validators.isEmpty()) throw IOException(Ui.text("skysmapexposer.bluemap.unasked_304_tile", map, lod, tileX, tileZ)) else TileReply.NotModified
            204 -> TileReply.Empty
            404 -> TileReply.NotFound
            else -> throw IOException(Ui.text("skysmapexposer.bluemap.http_tile", response.statusCode(), map, lod, tileX, tileZ))
        }
    }

    /** The headers that only ask whether the copy held, by its [etag] or [lastModified], has changed. */
    private fun ifChanged(etag: String?, lastModified: String?): List<Pair<String, String>> = buildList {
        if (etag != null) add("If-None-Match" to etag)
        if (lastModified != null) add("If-Modified-Since" to lastModified)
    }

    /**
     * How one map lays out its hires tiles: [tileSize] blocks a side, with tile (0, 0) starting at
     * block ([offsetX], [offsetZ]).
     */
    class HiresLayout(val tileSize: Int, val offsetX: Int, val offsetZ: Int) {
        /** The tile holding block [block] along one axis. */
        fun tileOf(block: Int, offset: Int): Int = Math.floorDiv(block - offset, tileSize)
    }

    /** Reads the hires part of `maps/<map>/settings.json`. Blocking. */
    @Throws(IOException::class)
    fun hiresLayout(map: String): HiresLayout {
        val hires = settings(map).getAsJsonObject("hires")
            ?: throw IOException(Ui.text("skysmapexposer.bluemap.no_hires_tiles", map))
        val size = hires.getAsJsonArray("tileSize")[0].asInt
        val translate = hires.getAsJsonArray("translate")
        val layout = HiresLayout(size, translate?.get(0)?.asInt ?: 0, translate?.get(1)?.asInt ?: 0)
        if (layout.tileSize !in MIN_HIRES_TILE..MAX_HIRES_TILE || layout.offsetX !in 0 until size || layout.offsetZ !in 0 until size) {
            throw IOException(Ui.text("skysmapexposer.bluemap.unusable_hires_layout", map))
        }
        return layout
    }

    /**
     * Fetches one hires tile, BlueMap's 3D model of [HiresLayout.tileSize] blocks a side, as it is
     * sent (usually gzip-compressed). Blocking.
     *
     * @return the file, or null if BlueMap has never rendered anything there.
     */
    @Throws(IOException::class)
    fun hiresTile(map: String, tileX: Int, tileZ: Int): ByteArray? =
        (fetchHires(map, tileX, tileZ) as? TileReply.Image)?.bytes

    /**
     * [hiresTile], telling "nothing there" (204 or 404, as [TileReply.Empty]) from a picture; given
     * the [etag] or [lastModified] of the copy already held, only asks whether it changed. Blocking.
     */
    @Throws(IOException::class)
    fun fetchHires(map: String, tileX: Int, tileZ: Int, etag: String? = null, lastModified: String? = null): TileReply {
        val validators = ifChanged(etag, lastModified)
        val headers = validators + ("Accept-Encoding" to "gzip")
        val response = getBytes("maps/${checkMapId(map)}/tiles/0/x${splitDigits(tileX)}/z${splitDigits(tileZ)}.prbm", headers)
        return when (response.statusCode()) {
            200 -> {
                val lastMod = response.header("Last-Modified")
                val serverDate = response.header("Date")
                TileReply.Image(response.body(), response.header("ETag"), lastMod, parseModifiedAtMs(lastMod, serverDate))
            }
            304 -> if (validators.isEmpty()) throw IOException(Ui.text("skysmapexposer.bluemap.unasked_304_hires_tile", map, tileX, tileZ)) else TileReply.NotModified
            204, 404 -> TileReply.Empty
            else -> throw IOException(Ui.text("skysmapexposer.bluemap.http_hires_tile", response.statusCode(), map, tileX, tileZ))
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
        val response = getBytes("maps/${checkMapId(map)}/textures.json", listOf("Accept-Encoding" to "gzip"))
        if (response.statusCode() != 200) throw IOException(Ui.text("skysmapexposer.bluemap.http_textures", response.statusCode(), map))
        val text = String(gunzipIfNeeded(response.body(), MAX_BODY), Charsets.UTF_8)
        return JsonParser.parseString(text).asJsonArray.map { entry ->
            val texture = entry.asJsonObject
            val colour = texture.getAsJsonArray("color")
            fun channel(i: Int): Int = ((colour?.get(i)?.asFloat ?: 0f) * 255f).roundToInt().coerceIn(0, 255)
            (texture.get("resourcePath")?.asString ?: "") to
                (if (colour == null || colour.size() < 4) 0 else (channel(3) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2))
        }
    }

    /** A map's live markers, `maps/<map>/live/markers.json`, or null if it has none. Blocking. */
    @Throws(IOException::class)
    fun markers(map: String): JsonObject? {
        val response = getText("maps/${checkMapId(map)}/live/markers.json")
        if (response.statusCode() != 200) return null
        return JsonParser.parseString(response.body()).asJsonObject
    }

    /** Who is where, `maps/<map>/live/players.json`, or null if BlueMap does not share it. Blocking. */
    @Throws(IOException::class)
    fun players(map: String): JsonObject? {
        val path = "${checkMapId(map)}/live/players.json"
        val root = cachedDataRoot("liveDataRoot") ?: URI.create(base).resolve("maps/")
        val response = getBytes(root.resolve(path), listOf("Cache-Control" to "no-cache"))
        return when (response.statusCode()) {
            200 -> JsonParser.parseString(String(response.body(), Charsets.UTF_8)).asJsonObject
            204, 404, 410 -> null
            else -> throw IOException("HTTP ${response.statusCode()} for $path")
        }
    }

    /** The root for live data, as published in the viewer's settings, or null if offline. Blocking. */
    internal fun liveDataRoot(): URI? = dataRoot("liveDataRoot")

    private val dataRoots = ConcurrentHashMap<String, URI>()

    private fun cachedDataRoot(field: String): URI? =
        dataRoots[field] ?: dataRoot(field)?.also { dataRoots[field] = it }

    private fun dataRoot(field: String): URI? {
        val viewer = runCatching { URI.create(base) }.getOrNull()
            ?.takeIf { it.host != null && (it.scheme == "http" || it.scheme == "https") } ?: return null
        val reply = try {
            getText("settings.json")
        } catch (_: Exception) {
            return null
        }
        val status = reply.statusCode()
        if (status == 404 || status == 204) return viewer.resolve("maps/")
        if (status != 200) return null
        val configured = runCatching {
            JsonParser.parseString(reply.body()).asJsonObject.get(field)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        }.getOrNull()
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
        val response = getBytes(path.trimStart('/'))
        return if (response.statusCode() == 200) response.body() else null
    }

    /** A rendered player face from the same asset directory as the BlueMap viewer. */
    internal fun playerHead(map: String, uuid: UUID): ByteArray? {
        val root = cachedDataRoot("mapDataRoot") ?: URI.create(base).resolve("maps/")
        val response = getBytes(root.resolve("${checkMapId(map)}/assets/playerheads/$uuid.png"))
        return if (response.statusCode() == 200) response.body() else null
    }

    /**
     * Stops this one's requests now, rather than letting a cancelled job wait out their replies.
     * Nothing can be fetched with it afterwards. The web client itself is shared ([CLIENT]).
     */
    override fun close() {
        closed = true
        inFlight.forEach { it.cancel(true) }
    }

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
                    result.completeExceptionally(IOException(Ui.text("skysmapexposer.bluemap.reply_too_big")))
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

    /** A reply, read whole, but never more than [MAX_BODY] bytes of it. */
    private class Reply<T>(private val status: Int, private val content: T, private val headers: HttpHeaders? = null) {
        fun statusCode() = status
        fun body() = content

        /** A header the server sent, if it is short enough to be one worth keeping. */
        fun header(name: String): String? = headers?.firstValue(name)?.orElse(null)?.takeIf { it.isNotBlank() && it.length <= 200 }
    }

    /** One request, holding one of the [REQUESTS] permits until its reply is read. */
    private fun getBytes(path: String, headers: List<Pair<String, String>> = emptyList()): Reply<ByteArray> {
        val uri = try {
            URI.create(base + path)
        } catch (e: IllegalArgumentException) {
            throw IOException(Ui.text("skysmapexposer.bluemap.not_usable_address", path), e)
        }
        return getBytes(uri, headers)
    }

    private fun getBytes(uri: URI, headers: List<Pair<String, String>> = emptyList()): Reply<ByteArray> {
        try {
            REQUESTS.acquire()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        }
        try {
            val response = get(uri, headers)
            val reply = Reply(response.statusCode(), response.body(), response.headers())
            val serverDateMs = parseHttpDateMillis(reply.header("Date"))
            if (serverDateMs > 0L) serverClockOffsetMs = serverDateMs - System.currentTimeMillis()
            return reply
        } finally {
            REQUESTS.release()
        }
    }

    private fun getText(path: String): Reply<String> {
        val reply = getBytes(path)
        return Reply(reply.statusCode(), String(reply.body(), Charsets.UTF_8))
    }

    /**
     * Asks for [path] on this server. A redirect is followed only to the same server (or from http
     * to https on it), at most [MAX_REDIRECTS] times; one to anywhere else comes back as its own
     * reply, which every caller treats as nothing there. So a server cannot send the game to other
     * addresses, such as ones on the player's home network.
     */
    private fun get(start: URI, headers: List<Pair<String, String>>): HttpResponse<ByteArray> {
        var uri = start
        repeat(MAX_REDIRECTS) {
            val response = send(uri, headers)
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
     */
    private fun send(uri: URI, headers: List<Pair<String, String>>): HttpResponse<ByteArray> {
        val request = request(uri)
            .timeout(Duration.ofSeconds(20))
            .apply { for ((name, value) in headers) header(name, value) }
            .build()
        if (closed) throw IOException("closed")
        val reply = CLIENT.sendAsync(request) { CappedBody(bodyLimit) }
        inFlight.add(reply)
        try {
            if (closed) reply.cancel(true)
            return reply.get(replyDeadlineMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            reply.cancel(true)
            throw IOException(Ui.text("skysmapexposer.bluemap.stopped_answering"), e)
        } catch (e: InterruptedException) {
            reply.cancel(true)
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        } catch (e: CancellationException) {
            throw IOException("closed", e)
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
            "maps/${checkMapId(map)}/tiles/$lod/x${splitDigits(tileX)}/z${splitDigits(tileZ)}.png"

        private const val MAX_BODY = 32 * 1024 * 1024
        private const val REPLY_DEADLINE_MS = 60_000L
        private const val MAX_TILE_SIZE = 4096

        /** The biggest marker icon worth drawing. */
        const val MAX_ICON = 1024
        private const val MAX_LOD_FACTOR = 64
        private const val MAX_LOD_COUNT = 16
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

        fun parseHttpDateMillis(header: String?): Long {
            if (header.isNullOrBlank()) return 0L
            return runCatching {
                ZonedDateTime.parse(header.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            }.getOrDefault(0L)
        }

        /**
         * Normalizes an HTTP `Last-Modified` header onto the client's epoch clock using the server's
         * `Date` header when available, avoiding client/server clock skew.
         */
        fun parseModifiedAtMs(lastModified: String?, serverDate: String?, nowMs: Long = System.currentTimeMillis()): Long {
            val modMs = parseHttpDateMillis(lastModified)
            if (modMs <= 0L) return 0L
            val dateMs = parseHttpDateMillis(serverDate)
            if (dateMs > 0L) {
                val ageMs = (dateMs - modMs).coerceAtLeast(0L)
                return (nowMs - ageMs).coerceAtLeast(1L)
            }
            return modMs
        }

        fun formatHttpDate(epochMs: Long): String =
            DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC))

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
