package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.AskAgain
import com.skystormer.skysmapexposer.FailurePause
import com.skystormer.skysmapexposer.tiles.MapRefresh
import com.skystormer.skysmapexposer.tiles.TileStore
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.net.URI
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executor
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit

/** One connection for the BlueMap being shown. The ordinary tile checks keep running throughout. */
internal class BlueMapLiveTiles(
    private val blueMap: BlueMap,
    private val workers: Executor,
    private val invalidate: (TileStore.Key) -> Unit,
    private val invalidateHires: (String, Int, Int) -> Unit,
) : AutoCloseable {

    constructor(
        blueMap: BlueMap,
        workers: Executor,
        invalidate: (TileStore.Key) -> Unit,
    ) : this(blueMap, workers, invalidate, { _, _, _ -> })

    @Volatile private var map: String? = null
    private var root: CompletableFuture<URI?>? = null
    private var rootFailed = false
    @Volatile private var stream: TileEventStream? = null
    private var nextAddress: URI? = null
    private var redirects = 0

    /** Nothing is asked before this, a moment after the map shown changed. */
    private var startAt = 0L

    /** Waits longer after each time in a row that BlueMap could not be reached, or cut the connection soon. */
    private val failures = FailurePause(1, FIRST_RETRY_NANOS, LONGEST_RETRY_NANOS, System::nanoTime)

    /** Maps whose BlueMap answered that it has no live updates. */
    private val unsupported = AskAgain<String>(System::nanoTime) { UNSUPPORTED_NANOS }

    /**
     * Called (client thread) when events may have been missed: the connection dropped and is made
     * again, or BlueMap sent more at once than are taken. What is on screen is then checked again
     * ([TileStore.refreshVisible]); the rest waits for its routine check, as before live updates.
     * At most once per [MapRefresh.COOLDOWN_MS], as a Refresh click: BlueMap re-rendering fast, or a
     * proxy cutting the connection often, must not have the screen downloaded again and again.
     */
    var missed: () -> Unit = {}
    private var missedAt = 0L

    /** Whether a connection to this map was really open (BlueMap answered with its event stream), so a new one follows a gap. */
    private var wasConnected = false

    /** A catch-up asked for within [MapRefresh.COOLDOWN_MS] of the last: made once that has passed, not dropped. */
    private var catchUpDue = false

    private fun catchUp(now: Long) {
        if (missedAt != 0L && now - missedAt < TimeUnit.MILLISECONDS.toNanos(MapRefresh.COOLDOWN_MS)) {
            catchUpDue = true
            return
        }
        catchUpDue = false
        missedAt = now
        missed()
    }

    /** Client thread. Waiting here never holds a fetch thread or the game's thread. */
    fun tick(map: String?, lodCount: Int?) {
        val now = System.nanoTime()
        if (map != this.map) {
            this.map = map
            stream?.close()
            stream = null
            nextAddress = null
            redirects = 0
            failures.succeeded()
            startAt = now + TimeUnit.MILLISECONDS.toNanos(500)
            wasConnected = false
            // Another map's catch-up says nothing about this one's.
            missedAt = 0L
            catchUpDue = false
        }
        if (catchUpDue) catchUp(now)
        if (map == null || lodCount == null || !BlueMap.isMapId(map)) return
        if (now - startAt < 0 || !failures.mayTry() || !unsupported.due(map, now)) return

        val lookup = root ?: CompletableFuture.supplyAsync(blueMap::liveDataRoot, workers)
            .exceptionally { null }.also { root = it }
        if (!lookup.isDone) return
        val base = lookup.getNow(null)
        if (base == null) {
            root = null
            rootFailed = true
            failures.failed()
            return
        }
        if (rootFailed) {
            rootFailed = false
            failures.succeeded()
        }

        val active = stream
        if (active != null) {
            if (active.overflowed) {
                active.overflowed = false
                catchUp(now)
            }
            val response = active.rejected
            if (response == null && !active.finished && now - active.lastActivity < IDLE_NANOS) return
            active.close()
            stream = null
            // Only a connection BlueMap answered: a retry against a server that is down missed nothing new.
            if (active.opened) wasConnected = true
            val redirect = response?.let { blueMap.liveTileRedirect(active.uri, it) }
            if (redirect != null && redirects < MAX_REDIRECTS) {
                redirects++
                nextAddress = redirect
            } else {
                redirects = 0
                nextAddress = null
                if (response != null && unavailable(response.statusCode())) {
                    unsupported.note(map, now)
                } else {
                    // A connection that lasted a while is worth retrying sooner than repeated failures.
                    if (now - active.startedAt >= IDLE_NANOS) failures.succeeded()
                    failures.failed()
                }
                return
            }
        }

        val address = nextAddress ?: base.resolve("$map/live/sse")
        // Whatever changed while there was no connection was never heard of.
        if (wasConnected) {
            wasConnected = false
            catchUp(now)
        }
        stream = blueMap.openTileEvents(address, lodCount) { event ->
            if (event.lod == 0) {
                invalidateHires(map, event.x, event.z)
            } else {
                // BlueMap reports the tile coordinates of every level after saving it, including indexes.
                invalidate(TileStore.Key(map, event.lod, event.x, event.z))
            }
        }
    }

    /** Whether BlueMap is telling us about [map]'s changes right now. Any thread. */
    fun listeningTo(map: String): Boolean = map == this.map && stream?.let { it.opened && !it.finished } == true

    /**
     * From when until when BlueMap was listened to about [map] without missing anything, in clock time; null when it is
     * not. Until its last sign of life, as a dead connection is noticed late. Any thread.
     */
    fun heardOf(map: String): Pair<Long, Long>? {
        val current = stream ?: return null
        if (!listeningTo(map)) return null
        val until = System.currentTimeMillis() - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - current.lastActivity)
        return (current.wholeSince to until).takeIf { current.wholeSince in 1L until until }
    }

    override fun close() {
        stream?.close()
        stream = null
    }

    private fun unavailable(status: Int): Boolean = (status < 500 && status != 408 && status != 429) || status == 501

    companion object {
        private val FIRST_RETRY_NANOS = TimeUnit.SECONDS.toNanos(2)
        private val LONGEST_RETRY_NANOS = TimeUnit.SECONDS.toNanos(60)
        private const val MAX_REDIRECTS = 5
        // BlueMap sends a keepalive every 30 seconds, including when nobody is changing the world.
        private val IDLE_NANOS = TimeUnit.SECONDS.toNanos(75)
        private val UNSUPPORTED_NANOS = TimeUnit.MINUTES.toNanos(5)
    }
}

/** The lowres scale and tile coordinates sent by BlueMap (`y` in the event is Minecraft's Z). */
internal data class TileEvent(val lod: Int, val x: Int, val z: Int)

/** An HTTP body that parses each batch before asking the client for the next one. */
internal class TileEventStream(val uri: URI, lodCount: Int, onTile: (TileEvent) -> Unit) : HttpResponse.BodySubscriber<Unit>, AutoCloseable {

    private val body = CompletableFuture<Unit>()
    private var request: CompletableFuture<*>? = null
    @Volatile private var subscription: Flow.Subscription? = null
    @Volatile private var closed = false
    @Volatile var rejected: HttpResponse.ResponseInfo? = null
        private set

    val startedAt: Long = System.nanoTime()
    @Volatile var lastActivity: Long = startedAt
        private set
    val finished: Boolean get() = body.isDone || request?.isDone == true

    private var rateFrom = startedAt
    private var rateBytes = 0L
    private var rateEvents = 0

    /** More events came in a second than are taken ([MAX_EVENTS_PER_SECOND]): some were left out. */
    @Volatile var overflowed = false

    /** Since when (clock time) every event was taken; 0 before it opened. */
    @Volatile var wholeSince = 0L
        private set

    /** BlueMap answered with its event stream: events may have flowed, so a drop afterwards is a gap. */
    @Volatile var opened = false
        private set

    private val parser = TileEventParser {
        if (closed || it.lod !in 0..lodCount) return@TileEventParser
        if (++rateEvents <= MAX_EVENTS_PER_SECOND) onTile(it) else {
            wholeSince = System.currentTimeMillis()
            overflowed = true
        }
    }

    fun attach(request: CompletableFuture<*>) {
        this.request = request
    }

    fun subscriber(response: HttpResponse.ResponseInfo): HttpResponse.BodySubscriber<Unit> {
        val type = response.headers().firstValue("Content-Type").orElse("").substringBefore(';').trim()
        if (response.statusCode() != 200 || !type.equals("text/event-stream", ignoreCase = true)) rejected = response
        else {
            wholeSince = System.currentTimeMillis()
            opened = true
        }
        lastActivity = System.nanoTime()
        return this
    }

    override fun getBody(): CompletionStage<Unit> = body

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        if (closed || rejected != null) {
            body.complete(Unit)
            subscription.cancel()
        } else {
            subscription.request(1)
        }
    }

    override fun onNext(item: List<ByteBuffer>) {
        if (closed || body.isDone) return
        val now = System.nanoTime()
        lastActivity = now
        if (now - rateFrom >= TimeUnit.SECONDS.toNanos(1)) {
            rateFrom = now
            rateBytes = 0
            rateEvents = 0
        }
        rateBytes += item.sumOf { it.remaining().toLong() }
        if (rateBytes > MAX_BYTES_PER_SECOND) {
            body.complete(Unit)
            subscription?.cancel()
            return
        }
        item.forEach(parser::read)
        if (!closed) subscription?.request(1)
    }

    override fun onError(throwable: Throwable) {
        body.completeExceptionally(throwable)
    }

    override fun onComplete() {
        body.complete(Unit)
    }

    override fun close() {
        closed = true
        request?.cancel(true)
        subscription?.cancel()
        body.cancel(false)
    }

    companion object {
        private const val MAX_BYTES_PER_SECOND = 4L * 1024 * 1024
        private const val MAX_EVENTS_PER_SECOND = 1024
    }
}

/** SSE lines can span several HTTP batches. Oversized marker/player events are skipped in place. */
internal class TileEventParser(private val onTile: (TileEvent) -> Unit) {

    private val line = ByteArray(MAX_LINE)
    private val data = StringBuilder()
    private var length = 0
    private var afterCR = false
    private var firstLine = true
    private var lineTooLong = false
    private var discard = false
    private var event = ""

    fun read(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            val byte = buffer.get()
            if (byte == '\r'.code.toByte() || byte == '\n'.code.toByte()) {
                if (!afterCR || byte != '\n'.code.toByte()) endLine()
                afterCR = byte == '\r'.code.toByte()
            } else {
                afterCR = false
                if (length < line.size) line[length++] = byte else lineTooLong = true
            }
        }
    }

    private fun endLine() {
        val size = length
        val overflow = lineTooLong
        length = 0
        lineTooLong = false
        val stripBom = firstLine
        firstLine = false
        if (size == 0) {
            if (!discard && event == "tile" && data.isNotEmpty()) tileEvent(data.toString())?.let(onTile)
            event = ""
            data.setLength(0)
            discard = false
            return
        }
        if (line[0] == ':'.code.toByte()) return
        if (overflow) {
            discard = true
            return
        }
        if (discard) return
        var text = String(line, 0, size, Charsets.UTF_8)
        if (stripBom) text = text.removePrefix("\uFEFF")
        val field = text.substringBefore(':')
        val value = text.substringAfter(':', "").removePrefix(" ")
        when (field) {
            "event" -> event = value
            "data" -> {
                if (data.length + value.length >= MAX_DATA) discard = true
                else data.append(value).append('\n')
            }
        }
    }

    private fun tileEvent(text: String): TileEvent? {
        val objectData = try {
            JsonParser.parseString(text) as? JsonObject ?: return null
        } catch (_: JsonParseException) {
            return null
        }
        fun int(name: String): Int? = (objectData[name] as? JsonPrimitive)?.takeIf { it.isNumber }?.asString?.toIntOrNull()
        return TileEvent(int("lod") ?: return null, int("x") ?: return null, int("y") ?: return null)
    }

    companion object {
        private const val MAX_LINE = 1024
        private const val MAX_DATA = 1024
    }
}
