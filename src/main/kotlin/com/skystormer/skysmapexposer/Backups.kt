package com.skystormer.skysmapexposer

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
 * Each batch has an [INFO] saying exactly where its copies came from ([Origin]), so they go back
 * there whatever the map shows. Restoring is asked for in two steps ([command]: a preview, then
 * `confirm`), and first copies aside what it is about to change, so a restore can be undone like
 * anything else.
 *
 * What differs between the maps — Xaero's `x_z.zip` and JourneyMap's `x,z.png` files, saving what
 * the map holds in memory before copying it, and having the map read a region again after it is
 * put back — is each map's own ([MapAdapter.restore], [MapAdapter.backUpWholeMap]).
 */
object Backups {

    val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
    private val SHOWN: DateTimeFormatter = DateTimeFormatter.ofPattern(Ui.text("skysmapexposer.backup.yyyy_mm_dd_hh_2"))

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
    ) {
        fun withUnsaved(region: String) = Origin(dimensionId, layer, folder, server, created, unsaved + region)

        fun write(batch: Path) {
            val json = JsonObject()
            json.addProperty("dimension", dimensionId)
            json.addProperty("layer", layer)
            json.addProperty("folder", folder.toAbsolutePath().toString())
            json.addProperty("server", server)
            json.addProperty("created", created)
            json.add("unsaved", com.google.gson.JsonArray().also { array -> unsaved.sorted().forEach(array::add) })
            SafeFiles.writeString(batch.resolve(INFO), json.toString())
        }

        companion object {
            /** [batch]'s origin; null for a folder from before 1.9.2, or one whose [INFO] is damaged. */
            fun read(batch: Path): Origin? = try {
                val file = batch.resolve(INFO)
                if (Files.notExists(file)) null
                else {
                    val json = JsonParser.parseString(Files.readString(file)).asJsonObject
                    Origin(
                        json.get("dimension").asString, json.get("layer").asInt, Path.of(json.get("folder").asString),
                        json.get("server").asString, json.get("created").asLong,
                        json.getAsJsonArray("unsaved")?.map { it.asString }?.toSet().orEmpty(),
                    )
                }
            } catch (e: Exception) {
                Log.error("Could not read $INFO of $batch", e)
                null
            }
        }
    }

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
    fun backupRoot(): Path? = (Session.current?.folder
        ?: MapExposerClient.addressOf(Minecraft.getInstance())?.let(Session::folderFor))?.resolve("backups")

    /** The region a map's file name is for — Xaero's `0_-2.zip` or JourneyMap's `0,-2.png` — or null if it is not one. */
    fun regionOf(fileName: String): Pair<Int, Int>? {
        val match = REGION.matchEntire(fileName) ?: return null
        val x = match.groupValues[1].toIntOrNull() ?: return null
        val z = match.groupValues[2].toIntOrNull() ?: return null
        return x to z
    }

    private val REGION = Regex("""(-?\d{1,8})[_,](-?\d{1,8})\.(?:zip|png)""")

    /** The map's regions with a file in [folder]. */
    fun regionsIn(folder: Path): List<Pair<Int, Int>> = try {
        if (Files.notExists(folder)) emptyList()
        else Files.list(folder).use { files -> files.toList().filter(Files::isRegularFile).mapNotNull { regionOf(it.fileName.toString()) } }
    } catch (e: Exception) {
        Log.error("Could not list the map's regions in $folder", e)
        emptyList()
    }

    /**
     * Whether batch folder [batch] has anything to put back: a region's copy, or the note that a
     * region had no file ([ABSENT]), which putting back removes. A download into new ground copies
     * only such notes.
     */
    fun hasCopies(batch: Path): Boolean = try {
        Files.isDirectory(batch) && Files.list(batch).use { files -> files.anyMatch { regionOf(it.fileName.toString().removeSuffix(ABSENT)) != null } }
    } catch (e: Exception) {
        true
    }

    // ---- this job's batch ----

    /** This batch's time stamp, taken once its first copy is needed. */
    private var launch: String? = null

    /** Where each label's folder of this batch came from, once it has been written. */
    private val origins = HashMap<String, Origin>()

    /** Starts a new batch: the next write to any region copies it again, into a new folder. */
    fun forget() {
        launch = null
        origins.clear()
    }

    /** The name of this batch's copies for [label], to put them back with; null if none were made. */
    fun batchName(label: String): String? = launch?.let { "$it-${SafeFiles.name(label)}" }

    /** This batch's folder for [label] of [origin], made with its [INFO] the first time; null with no server folder. */
    fun batchFolder(label: String, origin: Origin): Path? {
        val root = backupRoot() ?: return null
        if (launch == null) launch = LocalDateTime.now().format(STAMP)
        val folder = root.resolve(batchName(label)!!)
        if (label !in origins) {
            Files.createDirectories(folder)
            origin.write(folder)
            origins[label] = origin
        }
        return folder
    }

    /** Notes in [label]'s [INFO] that [region] was copied without the map's newest exploring. */
    fun noteUnsaved(origin: Origin, label: String, region: String) {
        val into = batchFolder(label, origin) ?: return
        val noted = (origins[label] ?: origin).withUnsaved(region)
        origins[label] = noted
        runCatching { noted.write(into) }.onFailure { Log.error("Could not note an unsaved region in $INFO", it) }
    }

    /** Whether a whole map is being copied ([copyInBackground]): nothing writes into a map meanwhile, so the copy is of one moment. */
    @Volatile
    var copying = false
        private set

    /**
     * A whole map's copy, made off the game thread so a big map never freezes it, for both maps:
     * [regions] (file names) copied from [from], except those in [pictures], which are written from
     * the pixels a map holds in memory with [writePicture]; then [origin]'s note. [done] is told on
     * the game thread how many regions went in, or why it failed.
     */
    fun copyInBackground(
        from: Path, into: Path, regions: List<String>, origin: Origin,
        pictures: Map<String, IntArray> = emptyMap(), writePicture: (Path, IntArray) -> Unit = { _, _ -> },
        done: (copied: Int?, error: String?) -> Unit,
    ) {
        copying = true
        background("SkysMapExposer map copy") {
            val outcome: Pair<Int?, String?> = try {
                Files.createDirectories(into)
                for (region in regions) {
                    val held = pictures[region]
                    if (held != null) writePicture(into.resolve(region), held) else copyAside(from, into, region)
                }
                origin.write(into)
                regions.size to null
            } catch (e: Exception) {
                Log.error("Could not copy the map", e)
                null to Ui.text("skysmapexposer.backup.could_not_copy_map_2")
            }
            Minecraft.getInstance().execute { copying = false; done(outcome.first, outcome.second) }
        }
    }

    /**
     * Copies region file [region] from [from] into [into], keeping its date, and checks the copy;
     * a region with no file yet is noted as absent, so restoring removes whatever is added.
     */
    fun copyAside(from: Path, into: Path, region: String) {
        Files.createDirectories(into)
        val source = from.resolve(region)
        if (Files.exists(source)) {
            val copy = into.resolve(region)
            Files.copy(source, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            // A copy that is not the whole file is no backup.
            if (Files.size(copy) != Files.size(source)) throw IOException(Ui.text("skysmapexposer.backup.copy_came_out_different", region))
        } else {
            Files.writeString(into.resolve("$region$ABSENT"), "")
        }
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
            files.map { it.fileName.toString().removeSuffix(ABSENT) }.filter { regionOf(it) != null }.findFirst().orElse(null)
        }?.substringAfterLast('.')?.let { ".$it" }
    } catch (e: Exception) {
        null
    }

    /** The newest copy of the map with region files ending [extension] (this map's), for `undo` and a plain `restore`. */
    fun newestOf(extension: String): String? {
        val root = backupRoot() ?: return null
        return names(root).firstOrNull { extensionOf(root, it) == extension }
    }

    private fun mapName(extension: String?): String = when (extension) {
        ".zip" -> Ui.text("skysmapexposer.backup.xaeros")
        ".png" -> Ui.text("skysmapexposer.backup.journeymap")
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
    ) {
        val created: String get() = origin?.created?.let { SHOWN.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(it), ZoneId.systemDefault())) }
            ?: name.take(16).replace('_', ' ').let { if (it.length == 16) it.substring(0, 13) + ":" + it.substring(14) else name }
    }

    /**
     * What restoring copy [name] out of [root] would do, or why it cannot be done. [plain] is a
     * `/mapexposer restore` with no name, which never takes a copy that does not say where it came
     * from; [server] is the server you are on, and [shown] the map on screen.
     */
    fun preview(root: Path, name: String, plain: Boolean, server: String, shown: Target?, nameOf: (String) -> String = { it }): Pair<Preview?, String?> {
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
            if (!Files.isDirectory(origin.folder)) return null to Ui.text("skysmapexposer.backup.map_folder_that_copy", origin.folder)
            Target(origin.dimensionId, origin.layer, origin.folder)
        }
        val regions = try {
            Files.list(batch).use { entries ->
                entries.toList().map { it.fileName.toString() }.filter { regionOf(it.removeSuffix(ABSENT)) != null }.sorted()
            }
        } catch (e: Exception) {
            Log.error("Could not read the copy '$name'", e)
            return null to Ui.text("skysmapexposer.backup.could_not_read_copy_2", name)
        }
        if (regions.isEmpty()) return null to Ui.text("skysmapexposer.backup.copy_has_no_regions", name)
        if (origin == null) Log.warn("Restoring '{}', which does not say where it came from, into the {}", name, nameOf(target.dimensionId))
        return Preview(name, batch, origin, target, regions) to null
    }

    /** What [putBack] did: the regions put back, and the copy of what they were before. */
    class Restored(val regions: List<Pair<Int, Int>>, val before: String)

    /** Whether a restore, undo or redo is putting files back off the game thread; nothing else writes into a map meanwhile. */
    @Volatile
    var restoring = false
        private set

    /**
     * [putBack] off the game thread, so a big copy never freezes the game; [done] is told on the game
     * thread what was put back, or what went wrong. Only one at a time ([restoring]).
     */
    fun putBackInBackground(
        root: Path, preview: Preview, server: String,
        current: (from: Path, into: Path, region: String) -> Unit = ::copyAside,
        putBackOne: (batch: Path, target: Path, entry: String) -> Unit = ::putBackFile,
        done: (Restored?, Throwable?) -> Unit,
    ) {
        restoring = true
        background("SkysMapExposer map restore") {
            val result = runCatching { putBack(root, preview, server, current = current, putBackOne = putBackOne) }
            Minecraft.getInstance().execute {
                restoring = false
                done(result.getOrNull(), result.exceptionOrNull())
            }
        }
    }

    /**
     * Puts [preview]'s regions back, keeping their file dates, after copying what is there now into
     * a new folder of [root] (with its own [INFO]) to undo it with; nothing is changed if that copy
     * cannot be made. [current] copies one region as it is now (by default its file; a map holding
     * newer of it in memory copies that); [putBackOne] puts one back (by default the file, or no
     * file for an [ABSENT] one).
     */
    fun putBack(
        root: Path, preview: Preview, server: String, now: LocalDateTime = LocalDateTime.now(),
        current: (from: Path, into: Path, region: String) -> Unit = ::copyAside,
        putBackOne: (batch: Path, target: Path, entry: String) -> Unit = ::putBackFile,
    ): Restored {
        val target = preview.target
        val label = preview.name.removeRange(0, minOf(preview.name.length, 20)).removePrefix("full-").let {
            var rest = it
            while (rest.startsWith(BEFORE_RESTORE)) rest = rest.removePrefix(BEFORE_RESTORE)
            rest.ifEmpty { "map" }
        }
        var before = "${now.format(STAMP)}-$BEFORE_RESTORE$label"
        var n = 2
        while (Files.exists(root.resolve(before))) before = "${now.format(STAMP)}-$BEFORE_RESTORE$label-${n++}"
        val aside = root.resolve(before)
        val files = preview.regions.map { it.removeSuffix(ABSENT) }
        try {
            for (region in files) current(target.folder, aside, region)
            Origin(target.dimensionId, target.layer, target.folder, preview.origin?.server ?: server, now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
                .write(aside)
        } catch (e: Throwable) {
            throw IOException(Ui.text("skysmapexposer.backup.could_not_copy_your", e.message), e)
        }
        val restored = ArrayList<Pair<Int, Int>>()
        for (entry in preview.regions) {
            putBackOne(preview.batch, target.folder, entry)
            regionOf(entry.removeSuffix(ABSENT))?.let(restored::add)
        }
        return Restored(restored, before)
    }

    /** Puts one region back into [target] from [batch]: its copy, or no file for an [ABSENT] one. */
    fun putBackFile(batch: Path, target: Path, entry: String) {
        val region = entry.removeSuffix(ABSENT)
        if (entry.endsWith(ABSENT)) Files.deleteIfExists(target.resolve(region))
        else Files.copy(batch.resolve(entry), target.resolve(region), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
    }

    // ---- the commands, for both maps ----

    /**
     * `backup` copies the whole map on screen; `backups` lists the copies; `restore [name]` says what
     * putting a copy back (the newest, without a name) would do, with a button, and `restore <name>
     * confirm` does it; `undo` is `restore` of the newest.
     */
    fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {
        root
            .then(ClientCommands.literal("backup").executes { context ->
                val adapter = MapMods.adapter ?: return@executes Ui.reply(context, Ui.text("skysmapexposer.backup.no_map_mod"))
                val now = adapter.backUpWholeMap { done -> Minecraft.getInstance().player?.sendSystemMessage(Component.literal(done)) }
                if (now.isNotEmpty()) Ui.reply(context, now) else 1
            })
            .then(ClientCommands.literal("backups").executes(::list))
            .then(ClientCommands.literal("undo").executes { undo(it, redo = false, confirmed = false) }
                .then(ClientCommands.literal("confirm").executes { undo(it, redo = false, confirmed = true) }))
            .then(ClientCommands.literal("redo").executes { undo(it, redo = true, confirmed = false) }
                .then(ClientCommands.literal("confirm").executes { undo(it, redo = true, confirmed = true) }))
            .then(
                ClientCommands.literal("restore")
                    .executes { restore(it, newest(), plain = true, confirmed = false) }
                    .then(
                        ClientCommands.argument("name", StringArgumentType.string())
                            .suggests { _, builder ->
                                names().filter { it.startsWith(builder.remaining) }.forEach(builder::suggest)
                                builder.buildFuture()
                            }
                            .executes { restore(it, StringArgumentType.getString(it, "name"), plain = false, confirmed = false) }
                            .then(ClientCommands.literal("confirm").executes {
                                restore(it, StringArgumentType.getString(it, "name"), plain = false, confirmed = true)
                            })
                    )
            )
    }

    /**
     * Why copy [preview] is not of the map with region files ending [extension] (Xaero's `.zip`,
     * JourneyMap's `.png`), so not this map's to put back; null when it is.
     */
    fun otherMap(preview: Preview, extension: String): String? {
        if (preview.regions.all { it.removeSuffix(ABSENT).endsWith(extension) }) return null
        val (copyOf, mod) = if (extension == ".zip") Ui.text("skysmapexposer.backup.journeymaps") to Ui.text("skysmapexposer.backup.journeymap") else Ui.text("skysmapexposer.backup.xaeros") to Ui.text("skysmapexposer.backup.xaeros_world_map")
        return Ui.text("skysmapexposer.backup.that_copy_map_put", copyOf, mod)
    }

    /**
     * The [Undo] button for a job's end message: takes back the last change to the map, which right
     * after a job is that job (the preview names it first), so it can be redone afterwards.
     */
    fun undoButton(): Component = ChatButton.of(Ui.text("skysmapexposer.backup.undo_2"), "/mapexposer undo", Ui.text("skysmapexposer.backup.takes_this_back_mapexposer"))

    /** This map's newest copy: one of the other map's would only be refused. */
    private fun newest(): String? = MapMods.adapter?.regionExtension?.let(::newestOf)

    private fun list(context: CommandContext<FabricClientCommandSource>): Int {
        val root = backupRoot()
        // A copy with no regions in it has nothing to put back.
        val all = root?.let { r -> names(r).filter { extensionOf(r, it) != null } }.orEmpty()
        if (root == null || all.isEmpty()) return Ui.reply(context, Ui.text("skysmapexposer.backup.no_copies_map_yet"))
        context.source.sendFeedback(Component.translatable("skysmapexposer.backup.copies_map_newest_first"))
        all.take(10).forEach { context.source.sendFeedback(Component.translatable("skysmapexposer.backup.b_7", it, mapName(extensionOf(root, it)))) }
        if (all.size > 10) Ui.reply(context, Ui.text("skysmapexposer.backup.7and_more", all.size - 10))
        return 1
    }

    /**
     * Says what putting copy [name] back would do, with a button; [confirmed], does it, through the
     * map's own [MapAdapter.restore]. [plain] is `restore` with no name, which never takes a copy
     * that does not say where it came from.
     */
    private fun restore(context: CommandContext<FabricClientCommandSource>, name: String?, plain: Boolean, confirmed: Boolean): Int {
        val adapter = MapMods.adapter ?: return Ui.reply(context, Ui.text("skysmapexposer.backup.no_map_mod"))
        if (name == null) {
            context.source.sendError(Component.translatable("skysmapexposer.backup.there_are_no_copies"))
            return 0
        }
        val root = backupRoot()
        if (root == null) {
            context.source.sendError(Component.translatable("skysmapexposer.backup.this_server_has_no"))
            return 0
        }
        val (preview, why) = preview(root, name, plain, server(), adapter.backupTarget()) { Ui.dimensionName(it) ?: it }
        if (preview == null) {
            context.source.sendError(Component.literal(why!!))
            return 0
        }
        otherMap(preview, adapter.regionExtension)?.let {
            context.source.sendError(Component.literal(it))
            return 0
        }
        val target = preview.target
        val where = Ui.text("skysmapexposer.backup.the", if (target.layer == MapLayers.SURFACE) "" else Ui.text("skysmapexposer.backup.cave_layer_2", target.layer), Ui.dimensionName(target.dimensionId) ?: target.dimensionId)
        val count = preview.regions.size
        if (!confirmed) {
            val notes = buildString {
                if (preview.origin == null) append(Ui.text("skysmapexposer.backup.ethis_copy_from_before"))
                val unsaved = preview.origin?.unsaved?.size ?: 0
                if (unsaved > 0) append(Ui.text("skysmapexposer.backup.7_its_regions_were", unsaved))
            }
            context.source.sendFeedback(
                Component.literal(Ui.plural("skysmapexposer.backup.restore_ask", count, where, preview.created, notes))
                    .append(ChatButton.of(Ui.text("skysmapexposer.backup.restore_2"), "/mapexposer restore \"$name\" confirm", Ui.text("skysmapexposer.backup.puts_back_now", name)))
            )
            return 1
        }
        val refused = adapter.restore(preview) { restored, note ->
            if (restored == null) {
                context.source.sendError(Component.literal(note!!))
                return@restore
            }
            changed(adapter.regionExtension, Ui.text("skysmapexposer.backup.restore_3", name), restored.before)
            context.source.sendFeedback(
                Component.translatable("skysmapexposer.backup.put_b_r_regions", restored.regions.size, where, name)
                    .append(ChatButton.of(Ui.text("skysmapexposer.backup.undo_2"), "/mapexposer undo", Ui.text("skysmapexposer.backup.puts_back_your_map")))
            )
            note?.let { context.source.sendFeedback(Component.translatable("skysmapexposer.backup.7", it)) }
        }
        if (refused != null) {
            context.source.sendError(Component.literal(refused))
            return 0
        }
        context.source.sendFeedback(Component.literal(Ui.plural("skysmapexposer.backup.putting_back", count, where)))
        return 1
    }

    // ---- undo and redo ----

    private const val HISTORY = "history.json"

    private fun history(root: Path): UndoHistory = try {
        val file = root.resolve(HISTORY)
        if (Files.notExists(file)) UndoHistory() else UndoHistory.fromJson(Files.readString(file))
    } catch (e: Exception) {
        Log.warn("Could not read {}: {}; undo starts afresh", HISTORY, e.toString())
        UndoHistory()
    }

    private fun save(root: Path, history: UndoHistory) {
        try {
            SafeFiles.writeString(root.resolve(HISTORY), history.toJson())
        } catch (e: Exception) {
            Log.error("Could not save $HISTORY", e)
        }
    }

    /**
     * A job ([what]) changed the map with region files ending [extension], its copy of before being
     * batch [batch]: the newest change for `undo` ([UndoHistory]).
     */
    fun changed(extension: String, what: String, batch: String) {
        val root = backupRoot() ?: return
        val history = history(root)
        // With its time, so two of the same kind can be told apart.
        history.changed(extension, "$what at ${java.time.LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))}", batch)
        save(root, history)
    }

    /**
     * `undo` takes back the last change to this map ([UndoHistory.toUndo]), `redo` puts back the last
     * one undone ([UndoHistory.toRedo]): what it would do, with a button; [confirmed], does it.
     */
    private fun undo(context: CommandContext<FabricClientCommandSource>, redo: Boolean, confirmed: Boolean): Int {
        val adapter = MapMods.adapter ?: return Ui.reply(context, Ui.text("skysmapexposer.backup.no_map_mod"))
        val root = backupRoot() ?: return Ui.reply(context, Ui.text("skysmapexposer.backup.this_server_has_no"))
        val history = history(root)
        val word = if (redo) "redo" else "undo"
        val step = (if (redo) history.toRedo(adapter.regionExtension) else history.toUndo(adapter.regionExtension))
            ?: return Ui.reply(context, if (redo) Ui.text("skysmapexposer.backup.nothing_redo") else Ui.text("skysmapexposer.backup.nothing_undo_mapexposer_backups"))
        val name = (if (redo) step.redo else step.batch) ?: return Ui.reply(context, Ui.text("skysmapexposer.backup.nothing", word))
        // Its copy deleted by hand: left out, so the changes before it can still be undone.
        if (!hasCopies(root.resolve(name))) {
            history.drop(step)
            save(root, history)
            context.source.sendError(Component.translatable("skysmapexposer.backup.copy_with_gone_so", word, step.what, word))
            return 0
        }
        val (preview, why) = preview(root, name, false, server(), adapter.backupTarget()) { Ui.dimensionName(it) ?: it }
        if (preview == null) {
            context.source.sendError(Component.literal(why!!))
            return 0
        }
        val count = preview.regions.size
        val regions = Ui.plural("skysmapexposer.backup.regions_of", count, Ui.dimensionName(preview.target.dimensionId) ?: preview.target.dimensionId)
        val title = Ui.text(if (redo) "skysmapexposer.backup.redo" else "skysmapexposer.backup.undo")
        if (!confirmed) {
            context.source.sendFeedback(
                Component.literal(Ui.plural(if (redo) "skysmapexposer.backup.redo_ask" else "skysmapexposer.backup.undo_ask", count, title, step.what, regions))
                    .append(ChatButton.of("[$title]", "/mapexposer $word confirm", Ui.text("skysmapexposer.backup.now", title)))
            )
            return 1
        }
        // Nothing else can change the history meanwhile: no job or other restore starts while this runs.
        val refused = adapter.restore(preview) { restored, note ->
            if (restored == null) {
                context.source.sendError(Component.literal(note!!))
                return@restore
            }
            if (redo) history.redone(step, restored.before) else history.undone(step, restored.before)
            save(root, history)
            val other = if (redo) "undo" else "redo"
            context.source.sendFeedback(
                Component.literal(Ui.text(if (redo) "skysmapexposer.backup.redid" else "skysmapexposer.backup.undid", step.what, regions))
                    .append(ChatButton.of("[${Ui.text(if (redo) "skysmapexposer.backup.undo" else "skysmapexposer.backup.redo")}]", "/mapexposer $other", if (redo) Ui.text("skysmapexposer.backup.takes_back_again") else Ui.text("skysmapexposer.backup.puts_back_again")))
            )
            note?.let { context.source.sendFeedback(Component.translatable("skysmapexposer.backup.7", it)) }
        }
        if (refused != null) {
            context.source.sendError(Component.literal(refused))
            return 0
        }
        return 1
    }
}
