package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.backups.BackUpChoice
import com.skystormer.skysmapexposer.backups.BackupCommands
import com.skystormer.skysmapexposer.backups.BackupLimit
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.ProgressBossBar
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.BiomeGrids
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.bluemap.CoarseScan
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.terrain.BiomePicker
import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import com.skystormer.skysmapexposer.terrain.JourneyMapNaturalLook
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What every job that changes a map region by region has in common, a download, clear or shared
 * terrain file into Xaero's map (`xaero.XaeroRegionJob`) or JourneyMap's (`journeymap.JourneyMapRegionJob`):
 *  - regions are found on a thread of their own ([findOff]), from BlueMap ([findOnBlueMap]) or a
 *    file, and put in order nearest to you first ([nearestFirst]);
 *  - they are handed over a few at a time ([hand]) to be written on the client thread, in whatever
 *    way that map writes ([T] is one region's work, as that map needs it);
 *  - it can be cancelled ([cancel]), counts the regions done and what it changed ([counted]), keeps
 *    those it had to leave out ([skipped]), and ends the same way on every map ([refuse], [end]):
 *    one line in chat, also kept on the map's status line ([status]);
 *  - how it is going is said above the hotbar ([tick]), and only one job writes at a time ([busy]).
 */
open class RegionJob<T>(
    private val kind: Kind,
    val dimensionId: String,
    /** How many regions may wait for the client thread at once: a region's pixels take memory. */
    capacity: Int,
    /** The cave layer written into, which names its copies ([label]). */
    val layer: Int,
    /** The map's region files' extension, `.zip` or `.png`, for the undo history. */
    private val extension: String,
    /** The server's BlueMap, for a download; null for a terrain file or a clear. */
    val session: Session? = null,
) {
    /**
     * What kind of job it is, the same on every map: its [title], for the messages and the log; what
     * it says at the end when it changed [nothing]; whether it [clears] chunks rather than writes them.
     */
    class Kind private constructor(
        val title: String, val nothing: String, val clears: Boolean = false,
        /** For the part of an undo that takes land off: it is no change of its own, and says nothing itself. */
        val undo: ClearRules.Undo? = null,
        /** What it says when it asks something first ([ask]). */
        val words: Words = Words.CLEAR,
        /** For a clear you asked for: whether chunk (x, z) goes. */
        val cleared: ((Int, Int) -> Boolean)? = null,
    ) {
        companion object {
            fun download() = writing(Ui.text("skysmapexposer.download.download_from_bluemap"), Ui.text("skysmapexposer.download.bluemap"), Words.DOWNLOAD)
            /** A terrain file [from] shared. */
            fun adding(from: String) = writing(Ui.text("skysmapexposer.download.adding_map", from), Ui.text("skysmapexposer.download.map", from), Words.ADD)
            fun clearing(rule: ClearRules.Rule) = Kind(Ui.text("skysmapexposer.edit.clearing", rule.what), rule.nothing, clears = true, undo = rule.undo, words = if (rule.undo == null) Words.CLEAR else Words.PUT_BACK, cleared = if (rule.undo == null) rule.clears else null)
            private fun writing(title: String, source: String, words: Words) = Kind(title, Ui.text("skysmapexposer.download.had_nothing_new_there", source), words = words)
        }
    }

    /** A job's question in chat: the button to go on and its tip, what is said then, the tip of the one to stop, and what is said then. */
    enum class Words(private val goKey: String, private val goTipKey: String, private val goingKey: String, private val stopTipKey: String, private val stoppedKey: String) {
        DOWNLOAD(
            "skysmapexposer.download.go_button", "skysmapexposer.download.go_tip", "skysmapexposer.download.going_ahead",
            "skysmapexposer.download.cancel_tip", "skysmapexposer.download.not_downloading",
        ),
        ADD(
            "skysmapexposer.download.add_button", "skysmapexposer.download.add_tip", "skysmapexposer.download.adding_now",
            "skysmapexposer.download.cancel_tip", "skysmapexposer.download.not_adding",
        ),
        CLEAR(
            "skysmapexposer.edit.clear", "skysmapexposer.edit.takes_off_your_map", "skysmapexposer.download.clearing_now",
            "skysmapexposer.download.nothing_cleared_tip", "skysmapexposer.download.not_clearing",
        ),
        PUT_BACK(
            "skysmapexposer.backup.restore_button", "skysmapexposer.download.put_back_tip", "skysmapexposer.download.putting_back_now",
            "skysmapexposer.download.nothing_put_back_tip", "skysmapexposer.download.not_putting_back",
        );

        val go: String get() = Ui.text(goKey)
        val goTip: String get() = Ui.text(goTipKey)
        val going: String get() = Ui.text(goingKey)
        val stopTip: String get() = Ui.text(stopTipKey)
        val stopped: String get() = Ui.text(stoppedKey)
    }

    /** What it says around its question. */
    val words: Words get() = kind.words

    /** "Download from BlueMap", "Adding X's map", "Clearing …". */
    val title: String get() = kind.title

    /** Whether it takes another job back, which says itself how that ended. */
    val undoes: Boolean get() = kind.undo != null

    /** Where you were when it started, which the regions are ordered around. */
    val centreX: Int
    val centreZ: Int
    /** The registry of the world the download started in, captured on the client thread. */
    private val registries = session?.let { Minecraft.getInstance().level?.registryAccess() }

    init {
        val player = Minecraft.getInstance().player
        centreX = player?.blockX ?: 0
        centreZ = player?.blockZ ?: 0
    }

    /** The records of the server it began on. */
    val records: ServerRecords? = ServerRecords.current

    /** Whether [records] can be trusted to be about the map written into ([Backups.isSure]). */
    val sure: Boolean = Backups.isSure(dimensionId, layer)

    /** Whether it takes land off the map rather than writes it. */
    val clears: Boolean get() = kind.clears

    /** Whether it is part of an undo, which copies whatever it takes off, for a redo. */
    val isUndo: Boolean get() = kind.undo != null

    /** What you want backed up before it changes anything: as in the settings, or by a button for this one ([with]). */
    @Volatile var backUp: Config.BackUp = chosen ?: Config.backUpBefore

    /** What is copied: an undo always copies all it changes, for a redo. */
    val copies: Config.BackUp get() = if (isUndo) Config.BackUp.ALL else backUp

    /** Region ([x], [z]) is as the job makes it, or only its chunks (x, z) that it [reached] if you left meanwhile. Client thread. */
    fun regionDone(x: Int, z: Int, reached: (Int, Int) -> Boolean = { _, _ -> true }) {
        kind.undo?.done?.invoke(x, z, reached)
        val goes = kind.cleared ?: return
        if (sure) records?.let { DownloadedGround.friendsCleared(it, dimensionId, x, z) { cx, cz -> reached(cx, cz) && goes(cx, cz) } }
    }

    val name: String = Ui.nameOf(dimensionId)
    /** Names its batch of copies. */
    val label = Backups.label(name, layer)
    val startedAt = System.currentTimeMillis()
    @Volatile var cancelled = false
    @Volatile var total = 0
    /** True until the regions to look at have been found and counted. */
    @Volatile var finding = true
    /** Set once the finding thread has handed over every region it will, or stopped. */
    @Volatile var found = false
    /** Set once it has ended ([refuse], [end]), by the finding thread or the client thread. */
    @Volatile var endedAt = 0L
        private set
    /** Why it stopped part way, said in its end line. */
    @Volatile var error: String? = null
    /** Its end line, kept on the map's status line for a while ([status]). */
    @Volatile private var endLine: String? = null
    @Volatile private var failed = false
    /** What the map's own way of writing waits for (the map showing it again, a region saved): said instead of how far it has got. */
    @Volatile var waitingFor: String? = null
    val done = AtomicInteger()
    /** What it changed, counted the same on every map ([counted]). Client thread. */
    var changed = ChunkCount()
        private set
    var regionsChanged = 0
        private set

    /** Its own connection to BlueMap: the session's is closed and replaced whenever the settings are saved. */
    private val openedBlueMap = lazy { session?.let { BlueMap(it.server.url) } }
    val blueMap: BlueMap? by openedBlueMap
    val ready = LinkedBlockingQueue<T>(capacity)
    val skipped = SkippedRegions()
    /** What BlueMap was asked ([findOnBlueMap]), and regions your map already had everywhere, for the log. */
    @Volatile var onBlueMap: Found? = null
    @Volatile var alreadyMapped = 0
    @Volatile var downloadQualityNote = ""
        private set
    /** What it is waiting for you to answer in chat ([checkBeforeWriting]), for its progress line; null when it is not. */
    @Volatile var question: String? = null
    /** Set by `/mapexposer download go`: you said to go ahead. */
    @Volatile var goAhead = false

    /** Set by a button under its question: [backUp] is another now, so it is asked again with that. */
    @Volatile var changedChoice = false
    /** Names this job's question in its chat buttons, so an old button answers nothing but the question it came with. */
    @Volatile var questionId = 0
        private set
    /** The folder written into, whose drive is watched as it writes ([forEachBlueMapRegion]); set by [checkBeforeWriting]. */
    @Volatile private var writesTo: Path? = null
    /** What [checkBeforeWriting] saw, for measuring what was written at the end ([measureWrites]). */
    @Volatile private var measuring: Measuring? = null

    private class Measuring(val kind: String, val folders: List<Path>, val regions: List<Pair<Int, Int>>, val before: Map<Long, Long>)

    /** For the end of a download's log line: regions skipped before fetching, tiles fetched. */
    fun fetchNote(): String = onBlueMap?.let { Ui.text("skysmapexposer.download.already_mapped_fetched", Ui.plural("skysmapexposer.download.regions", alreadyMapped), Ui.plural("skysmapexposer.download.bluemap_tiles", it.fetched.get())) } ?: ""

    /** [regions] in order of distance from where you were when it started, nearest first. */
    fun nearestFirst(regions: Collection<Pair<Int, Int>>): List<Pair<Int, Int>> =
        Squares.nearestFirst(regions, BlueMapPicture.REGION, centreX.toDouble(), centreZ.toDouble())

    /** What [future] answers; null once the job is cancelled first. Finding thread. */
    fun <V> await(future: java.util.concurrent.Future<V>): V? {
        while (!cancelled) {
            try {
                return future.get(200, TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                // still waiting
            }
        }
        return null
    }

    /** Hands one region's work to the client thread, waiting while it is behind; false once cancelled. Finding thread. */
    fun hand(work: T): Boolean {
        while (!ready.offer(work, 200, TimeUnit.MILLISECONDS)) if (cancelled) return false
        return true
    }

    /**
     * Runs [find] on a thread of its own. If it throws before writing, or is cancelled then, the job
     * ends there ([refuse]); once writing, what is already handed over is finished, and the error
     * said at the end. Either way [found] is set, and its connection to BlueMap closed.
     */
    fun findOff(thread: String, find: () -> Unit) = background(thread) {
        try {
            find()
        } catch (e: Throwable) {
            // Cancelled, or left the server, part way through a fetch: stopped as asked, not failed.
            if (cancelled) Log.info("{} stopped part way: {}", title, e.toString())
            else {
                Log.error("$title failed", e)
                val why = Ui.text("skysmapexposer.chat.stopped_log_says_more", title, e.said)
                if (finding) refuse(why) else error = why
            }
        } finally {
            if (cancelled && finding) refuse(Ui.text("skysmapexposer.download.cancelled_before_writing", title))
            finding = false
            found = true
            closeBlueMap()
        }
    }

    /** Stops it after the region being written. */
    fun cancel() {
        cancelled = true
        closeBlueMap()
    }

    /**
     * Stopped by an error while writing ([TickGuard]), [why] said in its end line: cancelled, its
     * connection to BlueMap closed so the finding thread is not left waiting on a tile. The same on
     * every map; each then lets go of what it holds in its own way.
     */
    fun stopOnError(why: String) {
        error = why
        cancel()
    }

    private fun closeBlueMap() {
        if (openedBlueMap.isInitialized()) runCatching { blueMap?.close() }
    }

    /** What [findOnBlueMap] found: BlueMap's finest tiles worth reading, and the regions over them, nearest first. */
    class Found(
        private val blueMap: BlueMap, private val mapId: String, val tileSize: Int, val finest: Set<Pair<Int, Int>>, val regions: List<Pair<Int, Int>>,
        /** Whether BlueMap's map went on past what was looked at ([CoarseScan]): there is more than [regions]. */
        val limited: Boolean = false,
    ) {
        /** How many tiles [tile] has fetched from BlueMap, for the log. */
        val fetched = AtomicInteger()
        val fetchedBytes = java.util.concurrent.atomic.AtomicLong()

        /**
         * Tiles as BlueMap sent them, compressed, a few hundred KB each: a tile neighbouring regions
         * need again is decoded again from here rather than fetched again. Decoded tiles are several
         * MB each, so only a handful of those are kept, by whoever decodes them.
         */
        private val sent = lruMap<Pair<Int, Int>, ByteArray>(KEEP_SENT)

        /** Finest tile ([tx], [tz]) fetched (once) and decoded, or null where BlueMap has nothing worth reading. */
        fun tile(tx: Int, tz: Int): BlueMapPicture.Tile? {
            if (tx to tz !in finest) return null
            val key = tx to tz
            val bytes = synchronized(sent) { sent[key] } ?: run {
                // An empty one stands for a tile BlueMap had nothing in, so that is not asked again either.
                val fetchedNow = blueMap.tile(mapId, 1, tx, tz) ?: NOTHING
                fetched.incrementAndGet()
                if (fetchedNow.isNotEmpty()) fetchedBytes.addAndGet(fetchedNow.size.toLong())
                synchronized(sent) { sent[key] = fetchedNow }
                fetchedNow
            }
            return if (bytes.isEmpty()) null else BlueMapPicture.decode(tx, tz, tileSize, bytes)
        }
    }

    /**
     * BlueMap's 3D tiles for [mapId], read alongside its pictures for a [Config.DownloadQuality.DETAILED]
     * download; null otherwise. Set up the same way on every map; stops with the job. Finding thread.
     */
    internal fun detailed(blueMap: BlueMap, mapId: String, quality: Config.DownloadQuality): DetailedBlueMap? {
        if (quality == Config.DownloadQuality.STANDARD) return null
        val picker = registries?.let { BiomePicker.build(it, dimensionId) }
        return DetailedBlueMap(blueMap, mapId, { cancelled }, picker).also {
            if (quality == Config.DownloadQuality.WATER) it.onlyWater = { colour, height ->
                val lab = BlockPalette.toLab(colour and 0xFFFFFF)
                BlockPalette.isWater(lab.l, lab.a, lab.b, height, hasSea = dimensionId == Config.OVERWORLD)
            }
        }
    }

    /**
     * Asks BlueMap what it has of map [mapId]: every finest tile under [area], or, with no area, the
     * tiles its coarsest level shows anything in. Null if cancelled part way. Finding thread.
     */
    fun findOnBlueMap(blueMap: BlueMap, mapId: String, area: BlockArea?): Found? {
        val layout = blueMap.layout(mapId)
        val size = layout.tileSize
        val finest: Set<Pair<Int, Int>>
        val regions: Collection<Pair<Int, Int>>
        var limited = false
        val areaRegions = area?.let { Squares(it.minX, it.minZ, it.maxX, it.maxZ, BlueMapPicture.REGION).count }
        val coarsest = CoarseScan.fromBlueMap(blueMap, mapId, layout)
        // A big area: only where BlueMap's coarsest level shows anything, so what is counted, sized
        // and walked is BlueMap's map, not the whole box (a box typed in can be the whole world).
        val scan = if (area != null && areaRegions!! > SMALL_AREA) {
            CoarseScan.over(layout, area.minX, area.minZ, area.maxX, area.maxZ, { cancelled }, coarsest) ?: return null
        } else null
        if (area != null && scan != null) {
            // Wider than it reads (a box near the whole world): what it read, said to be more.
            limited = scan.limited
            finest = scan.finest
            val found = HashSet<Pair<Int, Int>>()
            for ((tx, tz) in finest) {
                found.addAll(BlueMapPicture.regionsOver(maxOf(tx * size, area.minX), maxOf(tz * size, area.minZ), minOf(tx * size + size - 1, area.maxX), minOf(tz * size + size - 1, area.maxZ)))
            }
            regions = found
            Log.info("{}: BlueMap map '{}' has {} of the area's {} regions", title, mapId, found.size, areaRegions)
        } else if (area != null) {
            finest = BlueMapPicture.tilesOver(area.minX, area.minZ, area.maxX, area.maxZ, size).toSet()
            regions = BlueMapPicture.regionsOver(area.minX, area.minZ, area.maxX, area.maxZ)
        } else {
            // The coarsest level is a few tiles for a whole world, and says where the finest ones
            // have anything, out to wherever the world ends.
            val scan = CoarseScan.scan(layout, centreX, centreZ, { cancelled }, coarsest) ?: return null
            Log.info("{}: BlueMap map '{}': {}", title, mapId, scan)
            finest = scan.finest
            limited = scan.limited
            val found = HashSet<Pair<Int, Int>>()
            for ((tx, tz) in finest) found.addAll(BlueMapPicture.regionsInTile(tx, tz, size))
            regions = found
        }
        return Found(blueMap, mapId, size, finest, nearestFirst(regions), limited)
    }

    /**
     * Before anything of [found] is written into [folders] (your map's region files; the first is
     * where they go): how much it may take ([DownloadCheck]), each region reckoned at least
     * [perRegion] bytes. Goes on without asking when that is little, the map's size is bounded and
     * the drive has room; stops when the drive has too little; otherwise asks in chat, with the
     * size, the room left and why it asks — no world border for a whole map ([area] null), or more
     * map than was looked at — and waits for `/mapexposer download go` or `cancel`. Null to go on,
     * else why it stops ([cancelled] when you said no), for [refuse]. Finding thread.
     */
    fun checkBeforeWriting(found: Found, area: BlockArea?, folders: List<Path>, mapKind: String, perRegion: Long, quality: Config.DownloadQuality, unexploredOnly: Boolean): String? {
        // Detailed quality writes more a region than standard: measured apart.
        val kind = when (quality) {
            Config.DownloadQuality.STANDARD -> mapKind
            Config.DownloadQuality.WATER -> "$mapKind-water"
            Config.DownloadQuality.DETAILED -> "$mapKind-detailed"
        }
        writesTo = folders.firstOrNull()
        if (found.regions.isEmpty()) return Ui.text("skysmapexposer.download.bluemap_has_nothing_there")
        val (free, total) = DownloadCheck.room(writesTo)
        val copied = HashMap<Long, Long>()
        val typical = DownloadCheck.typical(kind, perRegion)
        val sizes = DownloadCheck.sizesIn(folders, copied, ofCache = typical)
        measuring = Measuring(kind, folders, found.regions, sizes)
        // Only what will be copied: a download that backs nothing up was refused for want of room for its copies.
        val copies = copySizes(found.regions, folders.first())
        fun reckon() = DownloadCheck.estimate(
            found.regions, sizes, typical, free, total, if (backUp == Config.BackUp.NONE) emptyMap() else copied, notCopied = copies.all - copies.of(backUp),
        )
        val estimate = reckon()
        // A whole map: bounded by a world border, BlueMap's drawn one or the game's (if not the vanilla 30 million).
        val border = if (area != null) null else onClient { MapBorder.border(null, dimensionId, name).first }
        val noBorder = area == null && border?.bounded != true
        val verdict = DownloadCheck.verdict(estimate, noBorder, found.limited)
        val sizeText = sizeOf(estimate, free)
        Log.info(
            "{}: {} regions ({} new), up to {} at {} a region; {} free; border: {}; more than looked at: {}; {}",
            title, estimate.regions, estimate.newRegions, SharedTerrain.size(estimate.bytes), SharedTerrain.size(estimate.perRegion),
            free?.let(SharedTerrain::size) ?: "unknown", if (area != null) "an area" else border?.from ?: "none", found.limited, verdict,
        )
        val friends = friendsLine(found.regions, folders.first(), unexploredOnly, area)
        when (verdict) {
            DownloadCheck.Verdict.GO -> return checkCopies(found.regions, folders.first(), friends)
            DownloadCheck.Verdict.NO_ROOM -> return Ui.text("skysmapexposer.download.no_room", sizeText)
            DownloadCheck.Verdict.ASK -> {}
        }
        // With what is backed up chosen anew, how much it takes is another.
        fun question(): Component {
            val now = reckon()
            val message = Component.literal(Ui.text("skysmapexposer.download.ask_head", title, sizeOf(now, free)))
            if (noBorder) message.append("\n" + Ui.text("skysmapexposer.download.no_border", name))
            if (found.limited) message.append("\n" + Ui.text("skysmapexposer.download.more_than_looked_at", Ui.number(now.regions)))
            if (now.bytes >= DownloadCheck.ASK_BYTES) message.append("\n" + Ui.text("skysmapexposer.download.big", SharedTerrain.size(DownloadCheck.ASK_BYTES)))
            if (free != null && DownloadCheck.leavesLittle(now.bytes, free)) message.append("\n" + Ui.text("skysmapexposer.download.leaves_little", SharedTerrain.size(free - now.bytes)))
            return message
        }
        val stopped = askWithCopies(::question, copies, friends)
        // More may be backed up now than was reckoned with.
        val chosen = reckon()
        if (stopped != null || !DownloadCheck.noRoom(chosen.bytes, free)) return stopped
        return Ui.text("skysmapexposer.download.no_room", sizeOf(chosen, free))
    }

    /** How many regions, how much they may take, and what is free. */
    private fun sizeOf(estimate: DownloadCheck.Estimate, free: Long?): String = Ui.text(
        "skysmapexposer.download.size_estimate", Ui.plural("skysmapexposer.download.regions", estimate.regions), Ui.number(estimate.newRegions), SharedTerrain.size(estimate.bytes),
        free?.let { Ui.text("skysmapexposer.download.free_on_drive", SharedTerrain.size(it)) } ?: "",
    )

    private fun copySizes(regions: Collection<Pair<Int, Int>>, folder: Path) = BackUpChoice.sizes(folder, regions, extension, records, dimensionId, sure)

    /**
     * That undo can't bring back land from a friend's map in [regions] that this may go over ([VisitedLand.friendsNotCopied]),
     * for its question or a line in chat; null if there is none. A clear says so before its button. Finding thread.
     */
    fun friendsLine(regions: Collection<Pair<Int, Int>>, folder: Path, unexploredOnly: Boolean, area: BlockArea? = null): String? {
        if (unexploredOnly || clears) return null
        val n = VisitedLand.friendsNotCopied(records, dimensionId, regions, folder, sure) { x, z ->
            area == null || (x * 16 <= area.maxX && x * 16 + 15 >= area.minX && z * 16 <= area.maxZ && z * 16 + 15 >= area.minZ)
        }
        return if (n == 0) null else Ui.plural("skysmapexposer.backup.friends_ask", n)
    }

    /**
     * Before anything of [regions] is changed: whether the copies of land you or a friend explored there may be more than the limit on
     * their size, so that the job can't be fully undone. Then it asks in chat, as [checkBeforeWriting] does. [folder] has
     * your map's region files. [friends] ([friendsLine]) is said too, and in plain words if nothing is backed up. Null to
     * go on, else why it stops. Finding thread.
     */
    fun checkCopies(regions: Collection<Pair<Int, Int>>, folder: Path, friends: String? = null): String? {
        if (isUndo) {
            // What it said before you confirmed it: past the limit it goes on without copies.
            Backups.partOnly = true
            return null
        }
        if (backUp == Config.BackUp.NONE) {
            // What a clear says before its button.
            if (!clears) Ui.tell(BackUpChoice.says(backUp, null))
            return null
        }
        if (BackupLimit.bytes != null) {
            val sizes = copySizes(regions, folder)
            if (overLimit(sizes) != null) return askWithCopies(null, sizes, friends)
        }
        if (backUp == Config.BackUp.EXPLORED) friends?.let(Ui::tell)
        return null
    }

    /** That the copies may be more than there is room for under the limit, so this can't be fully undone; null if they fit. */
    private fun overLimit(sizes: BackUpChoice.Sizes): String? {
        val limit = BackupLimit.bytes ?: return null
        val room = (Backups.backupRoot() ?: return null).let { BackupLimit.room(it, limit) } ?: return null
        val size = sizes.of(backUp)
        return when {
            size <= room -> null
            size > limit -> Ui.text("skysmapexposer.backup.copies_ask", title, SharedTerrain.size(size), SharedTerrain.size(limit))
            else -> Ui.text("skysmapexposer.backup.copies_ask_held", title, SharedTerrain.size(size), SharedTerrain.size(limit), SharedTerrain.size(room))
        }
    }

    /**
     * Asks [head], or whether to go on, with what is backed up first and the buttons to choose otherwise, and asks again
     * with each choice. Null to go on, else why it stops. Finding thread.
     */
    private fun askWithCopies(head: (() -> Component)?, sizes: BackUpChoice.Sizes, friends: String?): String? {
        while (true) {
            val over = overLimit(sizes)
            val message = Component.empty().append(head?.invoke() ?: Component.literal(over ?: Ui.text("skysmapexposer.backup.go_on_ask", title)))
            if (head != null && over != null) message.append("\n" + over)
            if (backUp == Config.BackUp.EXPLORED) friends?.let { message.append("\n" + it) }
            changedChoice = false
            val stopped = ask(message) { id -> BackUpChoice.line(backUp, sizes) { "/mapexposer download with ${it.word} question $id" } }
            if (stopped == null && changedChoice) continue
            if (stopped == null && over != null) Backups.partOnly = true
            return stopped
        }
    }

    /** Asks [message] in chat, with [choices] given the question's number, a button to go on and one to stop. Null to go on or to ask again ([changedChoice]), else why it stops. Finding thread. */
    private fun ask(message: net.minecraft.network.chat.MutableComponent, choices: (Int) -> Component): String? {
        goAhead = false
        questionId = java.util.concurrent.ThreadLocalRandom.current().nextInt(1, Int.MAX_VALUE)
        message.append("\n").append(choices(questionId)).append("\n")
            .append(ChatButton.of(words.go, "/mapexposer download go $questionId", words.goTip))
            .append("  ")
            .append(ChatButton.of(Ui.text("skysmapexposer.download.cancel_button"), "/mapexposer download no $questionId", words.stopTip))
        Ui.tell(message)
        question = Ui.text("skysmapexposer.download.waiting_for_answer", title)
        asking = this
        try {
            val until = System.currentTimeMillis() + ANSWER_MS
            while (!goAhead && !changedChoice && !cancelled) {
                if (System.currentTimeMillis() > until) return Ui.text("skysmapexposer.download.no_answer", title)
                Thread.sleep(200)
            }
        } finally {
            question = null
            if (asking === this) asking = null
        }
        if (!cancelled) return null
        return Ui.text("skysmapexposer.download.cancelled_before_writing", title)
    }

    /**
     * Turned down by its question's own Cancel button ([decline]), before anything was written: the
     * answer to it has said so already. Cancelled any other way while it asks (`download cancel`, the
     * settings' Stop download), its end line still says nothing was written.
     */
    @Volatile
    private var declined = false

    /** Its question answered no: stopped, with no end line after the answer's own. */
    fun decline() {
        declined = true
        cancel()
    }

    /** Each region written: what it changed ([ChunkCount]), the same on every map. Client thread. */
    fun counted(region: ChunkCount) {
        if (!region.any) return
        changed += region
        regionsChanged++
    }

    /**
     * Stopped before anything was written: not enough room, no answer, nothing there, cancelled, or
     * a failure while finding. Said as its end ([announce]). Any thread.
     */
    fun refuse(why: String) {
        if (endedAt != 0L) return
        failed = !cancelled
        endLine = why
        endedAt = System.currentTimeMillis()
        Log.warn("{}: {}", title, why)
        announce(why)
    }

    /**
     * The end of a job that got to writing, the same on every map: what it changed, counted
     * ([endLine]); measured for the next estimate ([measureWrites]); said once ([announce]). [details]
     * is for the log: what this map counted besides. Client thread.
     */
    fun end(details: String = "") {
        if (endedAt != 0L) return
        endedAt = System.currentTimeMillis()
        measureWrites()
        failed = error != null
        val line = endLine(title, took(), changed, regionsChanged, kind.clears, cancelled, error, kind.nothing, skipped.size) + downloadQualityNote
        endLine = line
        Log.info(
            "{} {} in {}: {} chunks new, {} updated, {} cleared, in {} regions; {} regions skipped{}{}{}",
            title, if (cancelled || error != null) "stopped" else "finished", took(), changed.new, changed.updated, changed.cleared, regionsChanged,
            skipped.size, if (skipped.size > 0) ": " + skipped.all().joinToString("; ") else "", details, fetchNote(),
        )
        announce(line)
    }

    /**
     * One line in chat, where it stays to be read after a map screen closes, with what was skipped
     * and, when anything was copied aside before being changed ([undoable]) and can be put back, [Undo]. Nothing more
     * for a job turned down at its question.
     */
    private fun announce(line: String) {
        Backups.finished()
        kind.undo?.let { undo ->
            val why = if (cancelled || failed) line else if (skipped.size > 0) skipped.summary() else null
            return Minecraft.getInstance().execute { undo.ended(why) }
        }
        if (declined) return
        val batch = undoable(Backups.backupRoot(), Backups.batchName(label))
        if (batch == null) return Ui.tell(chatLine(line, null))
        copied(batch)
        if (backUp == Config.BackUp.NONE) return Ui.tell(chatLine(line + Ui.text("skysmapexposer.backup.nothing_backed_up"), null))
        BackupCommands.withButton(redo = false, Ui.text("skysmapexposer.backup.takes_this_back_mapexposer")) { Ui.tell(chatLine(line, it)) }
    }

    /** Where its copies go: asked for now, as the server is gone once you leave it. */
    private val backupRoot = Backups.backupRoot()

    /** Whether it is in the undo history already ([copied]). */
    private val noted = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * A copy went into its batch [batch], so its region is about to be changed: from the first one on it is the newest
     * change to undo. Not only once it has ended, or after a crash `undo` would take back the change before it. Any thread.
     */
    fun copied(batch: String) {
        if (kind.undo == null && noted.compareAndSet(false, true)) BackupCommands.changed(extension, title.replaceFirstChar(Char::lowercase), batch, root = backupRoot)
    }

    /**
     * You left with it under way: what to do once nothing more is written of it, so `undo` finds what
     * it had changed when you come back, though there is no chat to say so in. Nothing for one that had ended:
     * it was noted then ([announce]), and may be undone since.
     */
    fun whenLeft(): () -> Unit {
        if (endedAt != 0L) return {}
        val name = Backups.batchName(label)
        return {
            undoable(backupRoot, name)?.let(::copied)
            Backups.finished()
        }
    }

    /** What the map's status line says of it: its question, what it waits for, how far it has got; its end line for a while after. */
    fun status(): String? {
        endLine?.let { line -> return line.takeIf { System.currentTimeMillis() - endedAt <= if (failed) FAILED_SHOWN else ENDED_SHOWN } }
        return question ?: waitingFor ?: progressLine(title, finding, minOf(done.get() + 1, total), total, changed)
    }

    /**
     * At the end: what the regions written take now, measured off the client thread a little later
     * (Xaero saves its regions on its own time) and kept for the next estimate ([DownloadCheck.learn]).
     * Only regions your map had nothing of: one it had keeps what you explored besides (JourneyMap's
     * cache holds whole chunks of it), which says nothing about what a download writes.
     */
    fun measureWrites() {
        val seen = measuring ?: return
        measuring = null
        if (done.get() == 0) return
        background("SkysMapExposer download sizes") {
            Thread.sleep(MEASURE_AFTER_MS)
            val after = DownloadCheck.sizesIn(seen.folders)
            var count = 0
            var bytes = 0L
            for ((x, z) in seen.regions) {
                val key = packXZ(x, z)
                if (key in seen.before) continue
                val now = after[key] ?: continue
                count++
                bytes += now
            }
            DownloadCheck.learn(seen.kind, count, bytes)
        }
    }

    /** What [get] gives on the client thread; null if that cannot be had in time. */
    private fun <V : Any> onClient(get: () -> V?): V? = try {
        // Wrapped: the game's submit takes no null.
        Minecraft.getInstance().submit(java.util.function.Supplier { listOf(get()) }).get(10, TimeUnit.SECONDS).first()
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (e: Exception) {
        null
    }

    /**
     * Each region BlueMap has of [found], nearest first, as a picture ([BlueMapPicture.region]) of the
     * blocks inside [area] (all of it when null), with its biomes guessed by [guide] when given, handed
     * to [each] until it returns false or the job is cancelled. With only unexplored chunks to fill,
     * [gapsOf] tells a region's gaps ([BlueMapPicture.anyGapUnder]): one with none is skipped before
     * anything is fetched, and only BlueMap's tiles over the rest's are. The same for both maps. Finding thread.
     */
    internal fun forEachBlueMapRegion(
        found: Found, area: BlockArea?, guide: BiomeGuide?, gapsOf: ((Int, Int) -> java.util.BitSet?)?,
        detailed: DetailedBlueMap?, keepAround: Boolean = false, each: (BlueMapPicture.RegionPicture, DetailedBlueMap.Region?) -> Boolean,
    ) {
        onBlueMap = found
        total = found.regions.size
        finding = false
        val size = found.tileSize
        // Decoded tiles, kept while neighbouring regions still need them; and their colours for the biomes.
        val source = LowresSource(size, hasSea = dimensionId == Config.OVERWORLD, found::tile)
        var sinceRoomChecked = 0
        val left = RegionsLeft(found.regions)
        while (!cancelled) {
            val (rx, rz) = left.next() ?: break
            // The drive filling up as it writes (with something else writing too): stopped before it is
            // full. Said plainly at the end, as a reason rather than a failure: there is nothing more to log.
            if (++sinceRoomChecked >= ROOM_EVERY) {
                sinceRoomChecked = 0
                val free = DownloadCheck.room(writesTo).first
                if (free != null && free < DownloadCheck.ROOM_SPARE) {
                    error = Ui.text("skysmapexposer.download.stopped_because", title, Ui.text("skysmapexposer.download.drive_nearly_full", SharedTerrain.size(free)))
                    Log.warn("{}: stopped, {} free on the drive", title, SharedTerrain.size(free))
                    break
                }
            }
            val gaps = gapsOf?.invoke(rx, rz)
            if (cancelled) break
            if (gaps != null && gaps.isEmpty) {
                alreadyMapped++
                done.incrementAndGet()
                continue
            }
            var asked: Pair<Int, Int>? = null
            fun tile(tx: Int, tz: Int) = source.also { asked = tx to tz }.tile(tx, tz)?.tile
            // Tiles that fail cost their region, not the download: tried again after the others, then named at the end.
            val picture = try {
                if (keepAround || detailed?.natural == true) JourneyMapNaturalLook.Around(rx, rz).let { around ->
                    // Kept by [source], for the shading at the region's edge further on.
                    for ((tx, tz) in BlueMapPicture.tilesOver(around.minX, around.minZ, around.maxX, around.maxZ, size)) if (!cancelled) tile(tx, tz)
                }
                BlueMapPicture.region(rx, rz, size, area?.minX, area?.minZ, area?.maxX, area?.maxZ) { tx, tz ->
                    if (gaps != null && !BlueMapPicture.anyGapUnder(gaps, rx, rz, tx, tz, size)) null else tile(tx, tz)
                }
            } catch (e: IOException) {
                if (cancelled) break
                Log.warn("{}: region {}, {} could not be fetched: {}", title, rx, rz, e.toString())
                if (left.failed(rx to rz, asked, e)) {
                    skipped.add(rx, rz, SkippedRegions.NOT_FETCHED)
                    done.incrementAndGet()
                } else pause(left.waitMs)
                continue
            }
            left.worked()
            if (picture.count == 0) {
                done.incrementAndGet()
                continue
            }
            if (guide != null) {
                // Outside a world (between servers on a network) no biome can be told: the region is
                // skipped and named at the end, not written for good without its guessed biomes.
                val inThisGame = BiomeGrids.inThisGame()
                if (inThisGame == null) {
                    skipped.add(rx, rz, SkippedRegions.NO_WORLD)
                    done.incrementAndGet()
                    continue
                }
                picture.guess = runCatching { guide.guess(source, rx, rz, inThisGame) }
                    .onFailure { e -> Log.warn("Could not guess the biomes of region {}, {}: {}", rx, rz, e.toString()) }.getOrNull()
            }
            val detail = detailed?.region(picture, gaps)
            val natural = detail != null && detailed.natural
            if (natural || keepAround) {
                val around = JourneyMapNaturalLook.Around(rx, rz)
                for ((tx, tz) in BlueMapPicture.tilesOver(around.minX, around.minZ, around.maxX, around.maxZ, size)) {
                    if (cancelled) break
                    source.tile(tx, tz)?.tile?.let(around::fill)
                }
                if (keepAround) picture.around = around
                if (!cancelled && natural) detail.natural = JourneyMapNaturalLook.day(picture, detail.columns, around).also { day ->
                    if (detail.onlyWater) for (i in day.indices) if (!detail.hasColumn(i)) day[i] = picture.shaded(i % BlueMapPicture.REGION, i / BlueMapPicture.REGION)
                }
            }
            if (cancelled || !each(picture, detail)) break
        }
        if (!cancelled) downloadQualityNote = detailed?.note().orEmpty()
    }

    /** Waits [ms], but no longer than the job goes on. */
    private fun pause(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (!cancelled && System.currentTimeMillis() < until) Thread.sleep(100)
    }

    private var progressTicks = 0
    /** What [tick] last said above the hotbar. */
    private var saidAbove: String? = null

    /** [endedAt] less [startedAt], as "4.2s", "3m 10s" or "1h 5m". */
    fun took(): String {
        val millis = endedAt - startedAt
        val seconds = millis / 1000
        return when {
            seconds >= 3600 -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
            seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
            else -> "${"%.1f".format(millis / 1000.0)}s"
        }
    }

    /** The end message for chat: [head], the regions skipped and a button to list them all, then [button]. */
    private fun chatLine(head: String, button: Component?): Component {
        val line = Component.literal(head).append("  ")
        val count = skipped.size
        if (count > 0) {
            line.append("\n" + skipped.summary() + "  ")
            if (count > SkippedRegions.SHOWN) {
                line.append(ChatButton.of(Ui.text("skysmapexposer.chat.list_all", count), "/mapexposer skipped", skipped.all().take(40).joinToString("\n")))
                line.append("  ")
            }
        }
        button?.let(line::append)
        return line
    }

    companion object {
        /** BlueMap tiles kept as sent, per job: some tens of MB at most. */
        private const val KEEP_SENT = 96
        private val NOTHING = ByteArray(0)

        /** Areas of more regions than this are trimmed to where BlueMap has anything ([findOnBlueMap]). */
        private const val SMALL_AREA = 64L
        /** How long after a download ends what it wrote is measured: Xaero saves its regions a little later. */
        private const val MEASURE_AFTER_MS = 30_000L

        /** How long a question in chat waits for an answer before the download is let go. */
        private const val ANSWER_MS = 5 * 60_000L
        /** Every so many regions, the drive's free room is looked at again. */
        private const val ROOM_EVERY = 16

        /** The last job started in either map (set by the map once it has made it), for `/mapexposer skipped` and [status]; null after leaving a server. */
        @Volatile
        var last: RegionJob<*>? = null

        /** The job waiting for your answer in chat ([checkBeforeWriting]), if any. */
        @Volatile
        var asking: RegionJob<*>? = null

        /** What a job started now backs up, when a button said so ([with]). Client thread. */
        private var chosen: Config.BackUp? = null

        /** Runs [start], which starts a job that backs up [what]; null for what the settings say. Client thread. */
        fun <T> with(what: Config.BackUp?, start: () -> T): T {
            chosen = what
            try {
                return start()
            } finally {
                chosen = null
            }
        }

        /** How long a job's end line stays on the map's status line; one that failed, longer. */
        private const val ENDED_SHOWN = 20_000L
        private const val FAILED_SHOWN = 60_000L

        /** The job under way in either map, if any: one that has not ended. */
        val running: RegionJob<*>? get() = last?.takeIf { it.endedAt == 0L }

        /** Whether the job under way is a download from BlueMap, which the settings' Stop download stops. */
        val downloading: Boolean get() = running?.session != null

        /**
         * Why nothing more may be written into the map now: a job under way, a restore or a
         * whole-map copy; null when nothing holds it. The same check on every map.
         */
        fun busy(): String? = Backups.busyReason() ?: (if (Worlds.waiting) Ui.text("skysmapexposer.common.which_world") else null) ?: running?.let { Ui.text("skysmapexposer.download.something_already_being_written") }

        /** What holds the map and how it goes, for the settings' Download button; null when nothing does. */
        fun busyStatus(): String? = Backups.busyReason() ?: running?.status()

        /** What the map's status line says of the last job: how it goes, or how it ended, for a while. */
        fun status(): String? = last?.status()

        /** Snapshot for [ProgressBossBar]; only shown for downloads from BlueMap (not clears or local file imports). */
        fun bossBarSnapshot(): ProgressBossBar.Snapshot? {
            val job = last?.takeIf { it.session != null } ?: return null
            val active = job.endedAt == 0L
            val found = job.onBlueMap
            val doneTiles = found?.fetched?.get() ?: 0
            val totalTiles = found?.finest?.size ?: 0
            val bytes = found?.fetchedBytes?.get() ?: 0L
            val fraction = when {
                job.total > 0 -> (job.done.get().toFloat() / job.total).coerceIn(0f, 1f)
                totalTiles > 0 -> (doneTiles.toFloat() / totalTiles).coerceIn(0f, 1f)
                else -> 0f
            }
            val title = when {
                !active -> job.endLine ?: job.title
                job.finding -> Ui.text("skysmapexposer.download.finding_regions", job.title)
                totalTiles > 0 -> {
                    val estTotal = ProgressBossBar.estimateTotalBytes(
                        doneTiles = doneTiles,
                        totalTiles = totalTiles,
                        fetchedTiles = doneTiles,
                        downloadedBytes = bytes,
                        seedAvgBytes = SEED_TILE_BYTES,
                    )
                    val transfer = ProgressBossBar.formatTransfer(bytes, estTotal)
                    val pct = (fraction * 100f).toInt().coerceIn(0, 100)
                    Ui.text("skysmapexposer.bossbar.tiles_transfer", job.title, minOf(doneTiles, totalTiles), totalTiles, transfer, pct)
                }
                else -> job.status() ?: job.title
            }
            return ProgressBossBar.Snapshot(
                title = title,
                fraction = fraction,
                active = active,
                done = !active && !job.failed && !job.cancelled,
                failed = !active && job.failed,
                endedAt = job.endedAt,
            )
        }

        private const val SEED_TILE_BYTES = 180L * 1024L

        /** Stops the job under way after its region; false if there is none. */
        fun cancelRunning(): Boolean = running?.cancel() != null

        /**
         * Each client tick: away from the map, the job under way says how it goes above the hotbar
         * every 2 s; what it waits for (a download paused while Xaero's map shows another dimension)
         * only once, not again and again for as long as it waits. The map's status line has it all along.
         */
        fun tick() {
            val job = running ?: return
            if (++job.progressTicks % 40 != 0 || !Config.progressLines) return
            val line = job.status() ?: return
            if (line == job.waitingFor && line == job.saidAbove) return
            job.saidAbove = line
            Ui.progress(line)
        }

        /**
         * Batch [name] of [root], to undo a job with, if anything was copied into it: a region is only
         * ever changed once its copy is made, so a batch with none ([Backups.hasCopies]) means nothing
         * was changed, and is no undo (on JourneyMap it is deleted at the end). The same on every map.
         */
        internal fun undoable(root: Path?, name: String?): String? =
            name?.takeIf { root != null && Backups.hasCopies(root.resolve(it)) }

        /** "Download from BlueMap: region 3 of 10 (512 chunks so far)", or that it is still finding its regions. */
        internal fun progressLine(title: String, finding: Boolean, at: Int, total: Int, changed: ChunkCount): String =
            if (finding) Ui.text("skysmapexposer.download.finding_regions", title)
            else Ui.text("skysmapexposer.download.region_chunks_so_far", title, at, total, Ui.plural("skysmapexposer.download.chunks", changed.new + changed.updated + changed.cleared))

        /**
         * A job's end line, the same on every map: done or stopped, how long it took and what it
         * changed in chunks and regions; or [nothing] when it changed nothing and [skipped] no region
         * (one skipped is not one that already matched); or [error] and what was written before it.
         */
        internal fun endLine(
            title: String, took: String, changed: ChunkCount, regions: Int, clears: Boolean, cancelled: Boolean, error: String?, nothing: String, skipped: Int = 0,
        ): String {
            val counted = if (clears || changed.cleared > 0) {
                Ui.text("skysmapexposer.download.chunks_cleared", Ui.plural("skysmapexposer.download.chunks", changed.cleared), Ui.plural("skysmapexposer.download.regions", regions))
            } else {
                Ui.text("skysmapexposer.download.chunks_new_updated", Ui.plural("skysmapexposer.download.chunks", changed.new + changed.updated), Ui.plural("skysmapexposer.download.regions", regions), changed.new, changed.updated)
            }
            return when {
                error != null -> Ui.text("skysmapexposer.download.written_before_stopped", error, counted)
                cancelled -> Ui.text("skysmapexposer.download.stopped_after", title, took, counted)
                !changed.any && skipped == 0 -> nothing
                else -> Ui.text("skysmapexposer.download.done_in", title, took, counted)
            }
        }
    }
}

/** Chunks a job changed: new (your map had nothing there), updated, and taken off; counted the same on every map. */
data class ChunkCount(val new: Int = 0, val updated: Int = 0, val cleared: Int = 0) {
    val any: Boolean get() = new + updated + cleared > 0

    operator fun plus(other: ChunkCount) = ChunkCount(new + other.new, updated + other.updated, cleared + other.cleared)
}

/** A block rectangle, inclusive at both ends. */
class BlockArea(val minX: Int, val minZ: Int, val maxX: Int, val maxZ: Int) {
    fun contains(x: Int, z: Int) = x in minX..maxX && z in minZ..maxZ

    companion object {
        /** The blocks of chunks [area]. */
        fun ofChunks(area: ShareFormat.Area) = BlockArea(area.left * 16, area.top * 16, area.right * 16 + 15, area.bottom * 16 + 15)
    }
}
