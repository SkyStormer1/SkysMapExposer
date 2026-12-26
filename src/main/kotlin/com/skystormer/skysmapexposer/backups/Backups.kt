package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.sizeOrZero
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.client.Minecraft
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Copies of your map, kept before anything of this mod's writes over it, the same on both maps.
 *
 * A download, clear or shared map writes into the map's own files, which has no undo of its own:
 * get the colours wrong, or write over somewhere you had really explored, and the only way back is
 * a copy made beforehand. So one is made beforehand, region by region, each file copied just before
 * it is first written, and the copy checked. One job's copies sit together in one folder, a batch
 * ([batchFolder]), to put back at once; `/mapexposer backup` takes the whole map on screen. Copies
 * keep their file dates, which the mod dates your map by.
 *
 * Only a region with land you were in is copied ([VisitedLand]). One without is noted ([NotCopied]), and undoing clears
 * what was written there, to be downloaded again. An undo itself copies all it changes, so a redo brings all of it back. The oldest batches go once the folder is over its limit ([BackupLimit]).
 *
 * Each batch has an [INFO] saying exactly where its copies came from ([Origin]), so they go back
 * there whatever the map shows. Restoring is asked for in two steps ([BackupCommands]: a preview, then
 * `confirm`), and first copies aside what it is about to change, so a restore can be undone like
 * anything else.
 *
 * What differs between the maps — Xaero's `x_z.zip` and JourneyMap's `x,z.png` files, saving what
 * the map holds in memory before copying it, and having the map read a region again after it is
 * put back — is each map's own ([MapAdapter.restore], [MapAdapter.backUpWholeMap]).
 */
object Backups {

    val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
    private val SHOWN: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** In each folder of copies: where they came from. */
    const val INFO = "backup.json"
    const val BEFORE_RESTORE = "before-restore-"
    /** Beside a region's name in a batch: it had no file, so putting it back removes what was written. */
    const val ABSENT = ".absent"

    /**
     * Where a folder of copies came from, and so where it goes back to: the dimension, Xaero's cave
     * layer (the surface for JourneyMap), the exact folder of that layer's regions, and the server.
     */
    class Origin(
        val dimensionId: String,
        val layer: Int,
        val folder: Path,
        /** The server's address, as [Config.normalise] writes it. */
        val server: String,
        val created: Long = System.currentTimeMillis(),
        /** Regions copied while the map still had newer exploring of them that it did not save in time. */
        val unsaved: Set<String> = emptySet(),
        /** The folder's full path as the note has it, which may lead to another game folder ([MapHome]). */
        internal val written: String = folder.toString(),
    ) {
        fun withUnsaved(region: String) = Origin(dimensionId, layer, folder, server, created, unsaved + region)

        fun write(batch: Path) = write(batch, NotedFolder.game())

        /** With [game], the game folder you are playing in. */
        internal fun write(batch: Path, game: Path?) {
            val json = JsonObject()
            json.addProperty("dimension", dimensionId)
            json.addProperty("layer", layer)
            NotedFolder.write(json, folder, game)
            json.addProperty("server", server)
            json.addProperty("created", created)
            json.addProperty(LIMITED, true)
            json.add("unsaved", com.google.gson.JsonArray().also { array -> unsaved.sorted().forEach(array::add) })
            SafeFiles.writeString(batch.resolve(INFO), json.toString())
        }

        companion object {
            /** In a batch made since there is a limit on their size. */
            private const val LIMITED = "limited"

            /** Whether [batch] is from a version with a limit on the copies ([BackupLimit]). Not if it can't be told: then you are asked first. */
            fun knowsLimit(batch: Path): Boolean = try {
                JsonParser.parseString(Files.readString(batch.resolve(INFO))).asJsonObject.has(LIMITED)
            } catch (e: Exception) {
                false
            }

            /** [batch]'s origin; null for a folder from before 1.9.2, or one whose [INFO] is damaged. */
            fun read(batch: Path): Origin? = read(batch, NotedFolder.game())

            /** With [game], the game folder you are playing in. */
            internal fun read(batch: Path, game: Path?): Origin? = try {
                val file = batch.resolve(INFO)
                if (Files.notExists(file)) null
                else {
                    val json = JsonParser.parseString(Files.readString(file)).asJsonObject
                    Origin(
                        json.get("dimension").asString, json.get("layer").asInt, NotedFolder.read(json, game),
                        json.get("server").asString, json.get("created").asLong,
                        json.getAsJsonArray("unsaved")?.map { it.asString }?.toSet().orEmpty(),
                        NotedFolder.written(json),
                    )
                }
            } catch (e: Exception) {
                Log.error("Could not read $INFO of $batch", e)
                null
            }
        }
    }

    /**
     * Whether this mod's records can be trusted to be about the map of [dimension] at cave [layer]. They don't say which
     * layer a chunk was written into, so only for the surface where there is no other to mix it up with. Client thread.
     */
    fun isSure(dimension: String, layer: Int): Boolean = layer == MapLayers.SURFACE && !SeaFloor.hasCeiling(dimension)

    /** Where to restore a copy that does not say where it came from: the map on screen. */
    class Target(val dimensionId: String, val layer: Int, val folder: Path)

    /** The name a batch's folder carries for [dimension]'s cave [layer]: just the dimension for the surface. */
    fun label(dimension: String, layer: Int): String = if (layer == MapLayers.SURFACE) dimension else "$dimension$LAYER$layer"

    private const val LAYER = "_cave_layer_"

    /** This server's address as [Origin.server] keeps it; empty when not on one. */
    fun server(): String = MapExposerClient.addressOf(Minecraft.getInstance())?.let(Config::normalise).orEmpty()

    /**
     * Where this mod keeps its copies for the server you are on — also on one with no BlueMap,
     * where a map shared in chat can still be added.
     */
    fun backupRoot(): Path? = Session.folderHere()?.resolve("backups")

    /** The region a map's file name is for — Xaero's `0_-2.zip` or JourneyMap's `0,-2.png` — or null if it is not one. */
    fun regionOf(fileName: String, pattern: Regex = REGION): Pair<Int, Int>? {
        val match = pattern.matchEntire(fileName) ?: return null
        val x = match.groupValues[1].toIntOrNull() ?: return null
        val z = match.groupValues[2].toIntOrNull() ?: return null
        return x to z
    }

    private val REGION = Regex("""(-?\d{1,8})[_,](-?\d{1,8})\.(?:zip|png)""")

    /**
     * The files in [folder] whose names [pattern] reads as a region (x and z its first two groups),
     * each with its region: for both maps' regions, shared map files and JourneyMap's chunk cache.
     * A name with a number too long to be one is skipped, never the whole folder. Throws if the
     * folder cannot be listed.
     */
    fun regionFilesIn(folder: Path, pattern: Regex = REGION): List<Pair<Pair<Int, Int>, Path>> =
        if (Files.notExists(folder)) emptyList()
        else Files.list(folder).use { files -> files.toList().mapNotNull { f -> regionOf(f.fileName.toString(), pattern)?.let { it to f } } }

    /** The map's regions with a file in [folder]. */
    fun regionsIn(folder: Path): List<Pair<Int, Int>> = try {
        regionFilesIn(folder).filter { Files.isRegularFile(it.second) }.map { it.first }
    } catch (e: Exception) {
        Log.error("Could not list the map's regions in $folder", e)
        emptyList()
    }

    /** [regionsIn] and, of those the map holds in memory ([held]), the ones with no file yet that have anything ([hasAny]). */
    fun regionsAnd(folder: Path, held: Collection<Pair<Int, Int>>, hasAny: (Pair<Int, Int>) -> Boolean): List<Pair<Int, Int>> {
        val saved = regionsIn(folder)
        val known = saved.toHashSet()
        return saved + held.filter { it !in known && hasAny(it) }
    }

    /**
     * Whether batch folder [batch] has anything to put back: a region's copy, the note that it was not
     * copied ([NotCopied]), or that it had no file ([ABSENT]), which putting back removes. A download into new ground copies
     * only such notes.
     */
    fun hasCopies(batch: Path): Boolean = try {
        Files.isDirectory(batch) && Files.list(batch).use { files -> files.anyMatch { regionOf(regionName(it.fileName.toString())) != null } }
    } catch (e: Exception) {
        true
    }

    /** The region file [entry] of a batch is about, whether it is its copy or a note. */
    fun regionName(entry: String): String = entry.removeSuffix(ABSENT).removeSuffix(NotCopied.SUFFIX)

    // ---- this job's batch ----

    /** This batch's time stamp, taken once its first copy is needed. */
    private var launch: String? = null

    /** Where each label's folder of this batch came from, once it has been written. */
    private val origins = HashMap<String, Origin>()

    /** Starts a new batch: the next write to any region copies it again, into a new folder. */
    fun forget() {
        finished()
        launch = null
        origins.clear()
        partOnly = false
        copied.set(0)
        heldAt = 0L
    }

    /** The folders of this batch, kept from the limit until the job is over ([finished]). */
    private val inUse = java.util.Collections.synchronizedList(ArrayList<Path>())

    /** The job is over: its copies are like any others now. Any thread. */
    fun finished() {
        val folders = synchronized(inUse) { ArrayList(inUse).also { inUse.clear() } }
        folders.forEach(BackupLimit::letGo)
        if (folders.isNotEmpty()) BackupLimit.look()
    }

    /** You said to go on though this job's copies are more than the limit: once they reach it, no more are made. */
    @Volatile var partOnly = false

    /** The bytes of this job's copies so far. */
    private val copied = java.util.concurrent.atomic.AtomicLong()

    /** Whether there is no room for a copy of [size] bytes, and you said to go on without. If there is, it is counted. */
    fun withoutRoom(size: Long): Boolean {
        if (partOnly && BackupLimit.isOver(copied.get() + size, BackupLimit.bytes?.let { it - heldByOthers() })) return true
        copied.addAndGet(size)
        return false
    }

    /** Releases a reservation made by [withoutRoom] when copying fails. */
    fun releaseRoom(size: Long) {
        copied.updateAndGet { current -> maxOf(0L, current - size) }
    }

    /** What other copies in use take. Looked at now and then, as live sync may go on copying. */
    private fun heldByOthers(): Long {
        val now = System.currentTimeMillis()
        if (now - heldAt >= HELD_EVERY_MS) {
            held = inUseRoot?.let { root -> BackupLimit.heldBytes(root, synchronized(inUse) { ArrayList(inUse) }) } ?: 0L
            heldAt = now
        }
        return held
    }

    /** The folder this job's batches are in, once there is one. */
    private val inUseRoot: Path? get() = synchronized(inUse) { inUse.firstOrNull()?.parent }
    @Volatile private var held = 0L
    @Volatile private var heldAt = 0L
    private const val HELD_EVERY_MS = 5_000L

    /** The name of this batch's copies for [label], to put them back with; null if none were made. */
    fun batchName(label: String): String? = launch?.let { "$it-${SafeFiles.name(label)}" }

    /**
     * How the name of a new batch in [root] begins: the time, but always later than the newest one there. The oldest batch
     * is told by its name, and the time goes back an hour every autumn, or when you set your clock.
     */
    fun stamp(root: Path, now: LocalDateTime = LocalDateTime.now()): String {
        val newest = names(root).firstNotNullOfOrNull { name -> runCatching { LocalDateTime.parse(name.take(STAMP_LENGTH), STAMP) }.getOrNull() }
        return (if (newest != null && !newest.isBefore(now.withNano(0))) newest.plusSeconds(1) else now).format(STAMP)
    }

    private const val STAMP_LENGTH = 19

    /** This batch's folder for [label] of [origin], made with its [INFO] the first time; null with no server folder. */
    fun batchFolder(label: String, origin: Origin): Path? {
        val root = backupRoot() ?: return null
        if (launch == null) launch = stamp(root)
        val folder = root.resolve(batchName(label)!!)
        if (label !in origins) {
            BackupLimit.hold(folder)
            inUse.add(folder)
            Files.createDirectories(folder)
            origin.write(folder)
            origins[label] = origin
        }
        return folder
    }

    /**
     * Whether a whole map is being copied: waiting for the map to save what it holds (Xaero's), or
     * written ([copyWholeMap]). Nothing writes into a map meanwhile, so the copy is of one moment.
     */
    @Volatile
    var copying = false
        internal set

    /**
     * A whole map's copy (`/mapexposer backup`), the same for both maps, into a folder named by the
     * time and [origin]'s map, made off the game thread so a big map never freezes it: [regions]
     * (file names) copied from [origin]'s folder, except those in [pictures], which are written from
     * the pixels a map holds in memory with [writePicture]. Not when the drive has too little room
     * for it ([roomFor]). [origin]'s note is written first, so a copy cut short by a crash still says
     * which map it is of; one that fails is deleted, never left looking like a copy. How it went is
     * told in chat; returns what to say now.
     */
    fun copyWholeMap(origin: Origin, regions: List<String>, pictures: Map<String, IntArray> = emptyMap(), writePicture: (Path, IntArray) -> Unit = { _, _ -> }): String {
        val shown = Ui.nameOf(origin.dimensionId)
        val root = backupRoot() ?: return Ui.text("skysmapexposer.common.no_copies_folder")
        val name = stamp(root) + "-full-" + SafeFiles.name(label(shown, origin.layer))
        val into = root.resolve(name)
        copying = true
        BackupLimit.hold(into)
        val records = ServerRecords.current?.takeIf { isSure(origin.dimensionId, origin.layer) }
        background("SkysMapExposer map copy") {
            val said = try {
                val noRoom = roomFor(into, origin.folder, regions) ?: overLimit(sizeOf(origin.folder, regions), into.parent)
                if (noRoom != null) {
                    noRoom
                } else {
                    Files.createDirectories(into)
                    origin.write(into)
                    for (region in regions) {
                        val held = pictures[region]
                        val then = recordsOf(records, origin.dimensionId, origin.folder, region)
                        if (held != null) writePicture(into.resolve(region), held) else copyAside(origin.folder, into, region)
                        then?.write(into, region)
                    }
                    Ui.plural("skysmapexposer.edit.copied_regions_as", regions.size, shown, name) +
                        if (origin.unsaved.isEmpty()) "" else Ui.text("skysmapexposer.edit.without_xaeros_newest_exploring", origin.unsaved.size)
                }
            } catch (e: Exception) {
                Log.error("Could not copy the map", e)
                runCatching { SafeFiles.deleteTree(into) }.onFailure { Log.error("Could not take away the unfinished copy $into", it) }
                Ui.text("skysmapexposer.backup.could_not_copy_map")
            }
            BackupLimit.letGo(into)
            BackupLimit.look()
            Minecraft.getInstance().execute { copying = false; Ui.tell(said) }
        }
        return Ui.plural("skysmapexposer.edit.copying_regions", regions.size, shown)
    }

    /** [roomFor]'s answer, thrown by [putBack]: a refusal said to you as it is, not a failure. */
    class NoRoom(why: String) : IOException(why)

    /**
     * Why [regions] of folder [from] cannot be copied into [into] — too little room on that drive,
     * by the rule every write of this mod's keeps ([DownloadCheck.noRoom]) — or null if they can.
     * Their files' sizes are what the copy takes; a region with no file takes nothing.
     */
    internal fun roomFor(into: Path, from: Path, regions: List<String>): String? {
        val needed = sizeOf(from, regions)
        val free = DownloadCheck.room(into).first
        if (!DownloadCheck.noRoom(needed, free)) return null
        return Ui.text("skysmapexposer.backup.no_room", SharedTerrain.size(needed), SharedTerrain.size(free!!))
    }

    /** The bytes of the files of [regions] in [folder]. */
    internal fun sizeOf(folder: Path, regions: Collection<String>): Long =
        regions.sumOf { region -> folder.resolve(region).sizeOrZero() }

    /** Why a copy of [size] bytes is not worth making: it is more than the limit, and would be deleted at once. Null if it is. */
    internal fun overLimit(size: Long, root: Path, limit: Long? = BackupLimit.bytes): String? {
        val room = BackupLimit.room(root, limit) ?: return null
        if (size <= room) return null
        return if (size <= checkNotNull(limit)) Ui.text("skysmapexposer.backup.over_limit_held", SharedTerrain.size(size), SharedTerrain.size(limit), SharedTerrain.size(room))
        else Ui.text("skysmapexposer.backup.over_limit", SharedTerrain.size(size), SharedTerrain.size(limit))
    }

    /**
     * How many bytes the copies of [regions] (file names) of the map in [origin]'s folder may take: the files of those that
     * may have land you were in, by [records]. More than it comes to where only opening the map can tell. Not on the client thread.
     */
    fun estimate(folder: Path, regions: Collection<String>, records: ServerRecords?, dimension: String, sure: Boolean): Long = regions.sumOf { region ->
        val file = folder.resolve(region)
        val (x, z) = regionOf(region) ?: return@sumOf 0L
        if (!Files.isRegularFile(file) || !VisitedLand.of(records, dimension, x, z, folder, sure).worthCopying(null)) 0L else Files.size(file)
    }

    /**
     * Copies region file [region] from [from] into [into], keeping its date, and checks the copy;
     * a region with no file yet is noted as absent, so restoring removes whatever is added.
     */
    fun copyAside(from: Path, into: Path, region: String) {
        Files.createDirectories(into)
        val source = from.resolve(region)
        if (Files.exists(source)) {
            // Written beside it and moved in whole: a copy cut short is no backup, and would
            // otherwise be kept as the first copy for good ([hasFirstCopy]).
            SafeFiles.copyWhole(source, into.resolve(region)) { IOException(Ui.text("skysmapexposer.backup.copy_came_out_different", region)) }
        } else {
            Files.writeString(into.resolve("$region$ABSENT"), "")
        }
    }

    /** What [records] say now of [region] (a file name) of the map in [folder]; null without them. */
    private fun recordsOf(records: ServerRecords?, dimension: String, folder: Path, region: String): RecordsThen? {
        val (x, z) = regionOf(region) ?: return null
        return RecordsThen.of(records ?: return null, dimension, x, z, folder)
    }

    /** Whether [region] is seen to in [into]: copied, or noted as not copied ([NotCopied]). */
    fun isSeenTo(into: Path, region: String): Boolean = hasFirstCopy(into, region) || Files.exists(into.resolve(region + NotCopied.SUFFIX))

    /** The name of region ([x], [z])'s file, as the map whose files end in [extension] has it ([MapAdapter.regionExtension]). */
    fun regionFile(x: Int, z: Int, extension: String): String = if (extension == ".zip") "${x}_$z$extension" else "$x,$z$extension"

    /** Whether [into] already holds the first copy of [region], or its note that there was no file: never made again. */
    fun hasFirstCopy(into: Path, region: String): Boolean =
        Files.exists(into.resolve(region)) || Files.exists(into.resolve("$region$ABSENT"))

    /** Whether a restore or a whole-map copy is at its files, and reads or notes whose land is whose. */
    val usesNotes: Boolean get() = restoring || copying

    /** Why nothing may be written into a map while a restore or a whole-map copy holds it; null if neither does. */
    fun busyReason(): String? = when {
        restoring || withdrawing -> Ui.text("skysmapexposer.edit.restore_still_putting_regions")
        copying -> Ui.text("skysmapexposer.edit.copy_map_being_made")
        else -> null
    }

    // ---- restoring ----

    /** The copies there are, newest first. */
    fun names(): List<String> = backupRoot()?.let(::names).orEmpty()

    /**
     * Which map copy [name] is of, by its region files: `.zip` for Xaero's, `.png` for JourneyMap's;
     * null for one with no regions in it.
     */
    fun extensionOf(root: Path, name: String): String? = try {
        Files.list(root.resolve(name)).use { files ->
            files.map { regionName(it.fileName.toString()) }.filter { regionOf(it) != null }.findFirst().orElse(null)
        }?.substringAfterLast('.')?.let { ".$it" }
    } catch (e: Exception) {
        null
    }

    /** The newest copy of the map with region files ending [extension] (this map's), for `undo` and a plain `restore`. */
    fun newestOf(extension: String): String? {
        val root = backupRoot() ?: return null
        return names(root).firstOrNull { extensionOf(root, it) == extension }
    }

    internal fun mapName(extension: String?): String = when (extension) {
        ".zip" -> Ui.text("skysmapexposer.screen.xaeros_world_map")
        ".png" -> Ui.text("skysmapexposer.screen.journeymap")
        else -> "?"
    }

    fun names(root: Path): List<String> = try {
        if (Files.notExists(root)) emptyList()
        else Files.list(root).use { entries -> entries.toList().filter { Files.isDirectory(it) }.map { it.fileName.toString() }.sortedDescending() }
    } catch (e: Exception) {
        emptyList()
    }

    /** What restoring copy [name] would do: which regions go back, where to. */
    class Preview(
        val name: String,
        val batch: Path,
        /** Null for a copy from before 1.9.2, which goes into the map on screen. */
        val origin: Origin?,
        val target: Target,
        /** Region files, and [ABSENT] notes of regions that had no file. */
        val regions: List<String>,
        /** The regions that were changed without a copy. */
        val notCopied: List<NotCopied> = emptyList(),
    ) {
        /** The same with only [some] of its copies to put back, and none to clear. */
        fun only(some: List<String>) = Preview(name, batch, origin, target, some).also { it.started = started }

        /** Told the name of the copy of before once the first region is back, so a crash after it finds this change to undo. Any thread. */
        @Volatile var started: ((String) -> Unit)? = null

        val created: String get() = origin?.created?.let { SHOWN.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(it), ZoneId.systemDefault())) }
            ?: name.take(16).replace('_', ' ').let { if (it.length == 16) it.substring(0, 13) + ":" + it.substring(14) else name }
    }

    /**
     * What restoring copy [name] out of [root] would do, or why it cannot be done. [plain] is a
     * `/mapexposer restore` with no name, which never takes a copy that does not say where it came
     * from; [server] is the server you are on, and [shown] the map on screen. [home] is where the map mod keeps the
     * map you are playing with: nothing goes back anywhere else.
     */
    fun preview(root: Path, name: String, plain: Boolean, server: String, shown: Target?, home: MapHome?, nameOf: (String) -> String = { it }): Pair<Preview?, String?> {
        val batch = root.resolve(name)
        // A name is one of ours or it is nothing: no walking out of the folder with it.
        if (batch.normalize().parent != root.normalize() || !Files.isDirectory(batch)) return null to Ui.text("skysmapexposer.backup.no_copy_called_mapexposer", name)
        val origin = Origin.read(batch)
        val target = if (origin == null) {
            if (plain) {
                return null to Ui.text("skysmapexposer.backup.newest_copy_from_before", name, name)
            }
            Target(shown?.dimensionId ?: return null to Ui.text("skysmapexposer.backup.open_world_map_on"), shown.layer, shown.folder)
        } else {
            if (origin.server != server) return null to Ui.text("skysmapexposer.backup.that_copy_another_server", origin.server)
            home ?: return null to Ui.text("skysmapexposer.backup.open_world_map_on")
            val found = home.find(origin.dimensionId, origin.folder, origin.written)
            val folder = found.folder
                ?: return null to Ui.text(if (found.gone) "skysmapexposer.backup.map_folder_that_copy" else "skysmapexposer.backup.another_game_folder", origin.written)
            Target(origin.dimensionId, origin.layer, folder)
        }
        val (regions, notCopied) = try {
            val names = Files.list(batch).use { entries -> entries.toList().map { it.fileName.toString() } }.sorted()
            val kept = names.filter { regionOf(it.removeSuffix(ABSENT)) != null }
            // The game closed between the two ([slim]): there is still a copy.
            val copied = kept.mapTo(HashSet()) { it.removeSuffix(ABSENT) }
            kept to NotCopied.readAll(batch, names).filter { it.region !in copied }
        } catch (e: Exception) {
            Log.error("Could not read the copy '$name'", e)
            return null to Ui.text("skysmapexposer.backup.could_not_read_copy", name)
        }
        if (regions.isEmpty() && notCopied.isEmpty()) return null to Ui.text("skysmapexposer.backup.copy_has_no_regions", name)
        if (origin == null) Log.warn("Restoring '{}', which does not say where it came from, into the {}", name, nameOf(target.dimensionId))
        return Preview(name, batch, origin, target, regions, notCopied) to null
    }

    /**
     * What [putBack] did: the regions put back, and the copy of what they were before. [failed]:
     * why it stopped part way, after those and before the rest of the [of] it had; null when it
     * put them all back.
     */
    class Restored(val regions: List<Pair<Int, Int>>, val before: String, val failed: String? = null, val of: Int = regions.size) {
        /** The chunks (x, z) whose guessed biomes are off the map again. */
        internal var guessesGone: List<Pair<Int, Int>> = emptyList()

        /** Those whose guessed biomes are on it again. */
        internal var guessesBack: List<Pair<Int, Int>> = emptyList()
    }

    /**
     * Moves the copies an undo made of the regions it cleared chunks in ([from]) in with those of the regions it put back
     * ([into]), so one redo puts all of it back. Of [regions] (file names), those with no copy are noted ([NotCopied]). Not
     * on the client thread.
     */
    fun takeIn(from: Path?, into: Path, regions: Collection<String>) {
        if (from != null && Files.isDirectory(from)) {
            for (file in Files.walk(from).use { files -> files.toList().filter { Files.isRegularFile(it) } }) {
                val name = from.relativize(file).toString()
                val to = into.resolve(name)
                if (name == INFO) continue
                if (Files.notExists(to)) {
                    Files.createDirectories(to.parent)
                    Files.move(file, to)
                } else if (name.endsWith(".txt")) {
                    // A list both have, with other regions in each.
                    Files.write(to, Files.readAllBytes(file), java.nio.file.StandardOpenOption.APPEND)
                }
            }
            SafeFiles.deleteTree(from, skipFailures = true)
        }
        for (region in regions) if (!isSeenTo(into, region)) NotCopied.write(into, region, NotCopied.Why.NOT_VISITED)
    }

    /** Whether a restore, undo or redo is putting files back off the game thread; nothing else writes into a map meanwhile. */
    @Volatile
    var restoring = false
        private set

    /** While a restore still takes its chunks back out of a map's own cache (JourneyMap's chunk cache) off the game thread, or Xaero is still to let go of what it holds of them: as [restoring]. */
    @Volatile
    var withdrawing = false

    /**
     * [putBack] off the game thread, so a big copy never freezes the game, the same for every map:
     * not while anything is being written into the map ([RegionJob.busy]), only one at a time
     * ([restoring]). Then, on the game thread, the map's [after] (it has the map read the regions
     * again; the note for you, if any), and [done] is told what was put back and that note, or
     * nothing and why it failed. [unsaved] are regions the map had newer exploring of that it did not
     * save in time, noted in the copy of before. Returns why it cannot start, or null once it has.
     */
    fun putBackInBackground(
        preview: Preview,
        unsaved: Set<String> = emptySet(),
        current: (from: Path, into: Path, region: String) -> Unit = ::copyAside,
        putBackOne: (batch: Path, target: Path, entry: String) -> Unit = ::putBackFile,
        after: (Restored) -> String?,
        done: (Restored?, String?) -> Unit,
    ): String? {
        RegionJob.busy()?.let { return it }
        val root = backupRoot() ?: return Ui.text("skysmapexposer.common.no_copies_folder")
        val server = server()
        BackupLimit.hold(preview.batch)
        val here = ServerRecords.current
        val records = here?.takeIf { isSure(preview.target.dimensionId, preview.target.layer) }
        restoring = true
        background("SkysMapExposer map restore") {
            val result = runCatching { putBack(root, preview, server, unsaved = unsaved, current = current, putBackOne = putBackOne, records = records) }
            val then = if (records == null) emptyMap() else result.getOrNull()?.let { recordsIn(preview, it.regions) }.orEmpty()
            BackupLimit.letGo(preview.batch)
            BackupLimit.look()
            // Off the game thread: a big undo goes through millions of notes. Not if you moved on to another server
            // meanwhile, whose records these are not.
            result.onSuccess { restored ->
                Log.guarded("Could not note whose land was put back") {
                    here?.takeIf { it === ServerRecords.current }?.let {
                        val guesses = DownloadedGround.restored(it, preview.target.dimensionId, restored.regions, preview.origin?.created, preview.target.folder, then)
                        restored.guessesGone = guesses.gone
                        restored.guessesBack = guesses.back
                    }
                }
            }
            Minecraft.getInstance().execute {
                restoring = false
                result.onSuccess { restored ->
                    Log.info("Put back {} regions of {} into {}; what was there is in {}", restored.regions.size, preview.name, preview.target.folder, restored.before)
                    done(restored, after(restored))
                }.onFailure { e ->
                    if (e is NoRoom) {
                        // A refusal, not a failure: said as it is, with nothing more for the log.
                        Log.warn("Did not put the copy '{}' back: {}", preview.name, e.message)
                        done(null, e.message)
                    } else {
                        Log.error("Could not put the copy '${preview.name}' back", e)
                        done(null, Ui.text("skysmapexposer.edit.could_not_put_back", e.said))
                    }
                }
            }
        }
        return null
    }

    /**
     * Puts [preview]'s regions back, keeping their file dates, after copying what is there now into
     * a new folder of [root] (with its own [INFO], noting [unsaved]) to undo it with; nothing is
     * changed if that copy cannot be made, or the drive has no room for it. [current] copies one
     * region as it is now (by default its file; a map holding newer of it in memory copies that);
     * [putBackOne] puts one back (by default the file, or no file for an [ABSENT] one).
     *
     * What [records] say of the regions is kept beside those copies ([RecordsThen]); null where they are not about this map.
     *
     * If putting one back fails, it stops there: what it put back is told ([Restored.failed]), so
     * the map reads those again and the copy of before can undo them. If it failed on the first,
     * nothing changed, and it throws.
     */
    fun putBack(
        root: Path, preview: Preview, server: String, now: LocalDateTime = LocalDateTime.now(),
        unsaved: Set<String> = emptySet(), records: ServerRecords? = null,
        current: (from: Path, into: Path, region: String) -> Unit = ::copyAside,
        putBackOne: (batch: Path, target: Path, entry: String) -> Unit = ::putBackFile,
    ): Restored {
        val label = preview.name.removeRange(0, minOf(preview.name.length, 20)).removePrefix("full-").let {
            var rest = it
            while (rest.startsWith(BEFORE_RESTORE)) rest = rest.removePrefix(BEFORE_RESTORE)
            rest.ifEmpty { "map" }
        }
        val stamp = stamp(root, now)
        var before = "$stamp-$BEFORE_RESTORE$label"
        var n = 2
        while (Files.exists(root.resolve(before))) before = "$stamp-$BEFORE_RESTORE$label-${n++}"
        val aside = root.resolve(before)
        BackupLimit.hold(aside)
        try {
            return putBack(preview, aside, server, now, unsaved, current, putBackOne, records)
        } finally {
            BackupLimit.letGo(aside)
        }
    }

    private fun putBack(
        preview: Preview, aside: Path, server: String, now: LocalDateTime, unsaved: Set<String>,
        current: (Path, Path, String) -> Unit, putBackOne: (Path, Path, String) -> Unit, records: ServerRecords?,
    ): Restored {
        val target = preview.target
        val before = aside.fileName.toString()
        val files = preview.regions.map { it.removeSuffix(ABSENT) }
        roomFor(aside, target.folder, files)?.let { throw NoRoom(it) }
        try {
            // Its note first, as a whole-map copy's: a copy cut short still says where it goes.
            Files.createDirectories(aside)
            Origin(target.dimensionId, target.layer, target.folder, preview.origin?.server ?: server, now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), unsaved)
                .write(aside)
            // All of them, land nobody was in too: the undo itself may be what you want to take back.
            for (region in files) {
                val then = recordsOf(records, target.dimensionId, target.folder, region)
                current(target.folder, aside, region)
                then?.write(aside, region)
            }
        } catch (e: Throwable) {
            runCatching { SafeFiles.deleteTree(aside) }.onFailure { Log.error("Could not take away the unfinished copy $aside", it) }
            throw IOException(Ui.text("skysmapexposer.backup.could_not_copy_your", e.message), e)
        }
        try {
            LiveCopies.putBack(aside.parent, target.folder, files)
        } catch (e: IOException) {
            runCatching { SafeFiles.deleteTree(aside) }
            throw e
        }
        val restored = ArrayList<Pair<Int, Int>>()
        for (entry in preview.regions) {
            try {
                putBackOne(preview.batch, target.folder, entry)
            } catch (e: Exception) {
                Log.error("Could not put back $entry of '${preview.name}'; stopped after ${restored.size} of ${preview.regions.size}", e)
                // Nothing changed yet: the copy of before is not needed.
                if (restored.isEmpty()) {
                    runCatching { SafeFiles.deleteTree(aside) }
                    throw e
                }
                return Restored(restored, before, e.said, preview.regions.size)
            }
            regionOf(entry.removeSuffix(ABSENT))?.let(restored::add)
            if (restored.size == 1) preview.started?.invoke(before)
        }
        return Restored(restored, before)
    }

    /** What the records said of [regions] when the copies in [preview]'s batch were made, by region. Without those from before that was kept. */
    internal fun recordsIn(preview: Preview, regions: Collection<Pair<Int, Int>>): Map<Pair<Int, Int>, RecordsThen> {
        val wanted = regions.toSet()
        val found = HashMap<Pair<Int, Int>, RecordsThen>()
        for (entry in preview.regions) {
            val name = entry.removeSuffix(ABSENT)
            val region = regionOf(name)?.takeIf { it in wanted } ?: continue
            found[region] = RecordsThen.read(preview.batch, name) ?: continue
        }
        return found
    }

    /** When [file] was last written, or null if there is none. */
    fun dateOf(file: Path): Long? = try {
        Files.getLastModifiedTime(file).toMillis()
    } catch (e: IOException) {
        null
    }

    /**
     * Whether a map that says it is done saving [file], asked to at [asked], really wrote it: it is newer than that, or
     * dated otherwise than [before], for a drive with a clock of its own. With no file, only if there was no land to
     * save ([hadLand]): a map takes an empty region's file away.
     */
    fun wasSaved(file: Path, asked: Long, before: Long?, hadLand: Boolean): Boolean {
        val now = dateOf(file) ?: return !hadLand
        return now >= asked - DATES_APART_MS || now != before
    }

    /**
     * Whether [entry] of [batch] is in [target] as [putBackFile] put it there: the same file, by its size and date, or none
     * for an [ABSENT] one. Two drives may keep a date to the second or two only ([DATES_APART_MS]).
     */
    fun isPutBack(batch: Path, target: Path, entry: String): Boolean {
        val file = target.resolve(entry.removeSuffix(ABSENT))
        if (entry.endsWith(ABSENT)) return Files.notExists(file)
        val copy = batch.resolve(entry)
        return Files.exists(file) && Files.size(file) == Files.size(copy) &&
            kotlin.math.abs(Files.getLastModifiedTime(file).toMillis() - Files.getLastModifiedTime(copy).toMillis()) <= DATES_APART_MS
    }

    private const val DATES_APART_MS = 2_000L

    /**
     * Puts one region back into [target] from [batch]: its copy, or no file for an [ABSENT] one. The
     * copy goes in whole, as every file of this mod's does ([SafeFiles.copyWhole]): never a region
     * file cut short, and tried again while the map is just then reading the file.
     */
    fun putBackFile(batch: Path, target: Path, entry: String) {
        val region = entry.removeSuffix(ABSENT)
        if (entry.endsWith(ABSENT)) Files.deleteIfExists(target.resolve(region))
        else SafeFiles.copyWhole(batch.resolve(entry), target.resolve(region)) { IOException(Ui.text("skysmapexposer.backup.copy_came_out_different", region)) }
    }

    // ---- the commands, for both maps ----
}
