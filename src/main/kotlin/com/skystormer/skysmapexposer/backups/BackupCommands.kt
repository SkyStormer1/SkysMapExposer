package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.skystormer.skysmapexposer.backups.Backups.ABSENT
import com.skystormer.skysmapexposer.backups.Backups.Preview
import com.skystormer.skysmapexposer.backups.Backups.backupRoot
import com.skystormer.skysmapexposer.backups.Backups.extensionOf
import com.skystormer.skysmapexposer.backups.Backups.hasCopies
import com.skystormer.skysmapexposer.backups.Backups.mapName
import com.skystormer.skysmapexposer.backups.Backups.names
import com.skystormer.skysmapexposer.backups.Backups.newestOf
import com.skystormer.skysmapexposer.backups.Backups.preview
import com.skystormer.skysmapexposer.backups.Backups.server
import java.nio.file.Files
import java.nio.file.Path
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.network.chat.Component

/**
 * The commands for copies of the map: `backup`, `backups`, `restore`, `undo` and `redo`, and the
 * history `undo` and `redo` walk, kept apart from how copies are made and put back ([Backups]).
 */
object BackupCommands {
    /**
     * `backup` copies the whole map on screen; `backups` lists the copies; `restore [name]` says what
     * putting a copy back (the newest, without a name) would do, with a button, and `restore <name>
     * confirm` does it; `undo` takes back the last change to this map and `redo` puts back the last
     * one undone, walking the history of changes ([UndoHistory]).
     */
    fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {
        root
            .then(ClientCommands.literal("backup").executes { context ->
                val adapter = MapMods.adapter ?: return@executes Ui.reply(context, Ui.text("skysmapexposer.common.no_map_mod"))
                // Not while anything is being written into the map, the same check on every map.
                val now = RegionJob.busy() ?: adapter.backUpWholeMap()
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
        // The copy is of the other map: JourneyMap's beside Xaero's `.zip`, and the other way round.
        return Ui.text("skysmapexposer.backup.that_copy_map_put", Ui.text(if (extension == ".zip") "skysmapexposer.screen.journeymap" else "skysmapexposer.screen.xaeros_world_map"))
    }

    /**
     * The [Undo] button for a job's end message: takes back the last change to the map, which right
     * after a job is that job (the preview names it first), so it can be redone afterwards.
     */
    fun undoButton(): Component = ChatButton.of(Ui.text("skysmapexposer.backup.undo_button"), "/mapexposer undo", Ui.text("skysmapexposer.backup.takes_this_back_mapexposer"))

    /** This map's newest copy: one of the other map's would only be refused. */
    private fun newest(): String? = MapMods.adapter?.regionExtension?.let(::newestOf)

    private fun list(context: CommandContext<FabricClientCommandSource>): Int {
        val root = backupRoot()
        // A copy with no regions in it has nothing to put back. Each copy's kind is looked up once,
        // as it means reading its folder.
        val all = root?.let { r -> names(r).mapNotNull { n -> extensionOf(r, n)?.let { n to it } } }.orEmpty()
        if (all.isEmpty()) return Ui.reply(context, Ui.text("skysmapexposer.backup.no_copies_map_yet"))
        context.source.sendFeedback(Component.translatable("skysmapexposer.backup.copies_map_newest_first"))
        all.take(10).forEach { (name, extension) -> context.source.sendFeedback(Component.literal("  §b$name§7  (${mapName(extension)})")) }
        if (all.size > 10) Ui.reply(context, Ui.text("skysmapexposer.backup.and_more", all.size - 10))
        return 1
    }

    /**
     * Says what putting copy [name] back would do, with a button; [confirmed], does it, through the
     * map's own [MapAdapter.restore]. [plain] is `restore` with no name, which never takes a copy
     * that does not say where it came from.
     */
    private fun restore(context: CommandContext<FabricClientCommandSource>, name: String?, plain: Boolean, confirmed: Boolean): Int {
        val adapter = MapMods.adapter ?: return Ui.reply(context, Ui.text("skysmapexposer.common.no_map_mod"))
        if (name == null) {
            context.source.sendError(Component.translatable("skysmapexposer.backup.there_are_no_copies"))
            return 0
        }
        val root = backupRoot()
        if (root == null) {
            context.source.sendError(Component.translatable("skysmapexposer.common.no_copies_folder"))
            return 0
        }
        val (preview, why) = preview(root, name, plain, server(), adapter.backupTarget(), adapter.home()) { Ui.dimensionName(it) ?: it }
        if (preview == null) {
            context.source.sendError(Component.literal(why!!))
            return 0
        }
        otherMap(preview, adapter.regionExtension)?.let {
            context.source.sendError(Component.literal(it))
            return 0
        }
        val target = preview.target
        val where = Ui.text("skysmapexposer.backup.the", if (target.layer == MapLayers.SURFACE) "" else Ui.text("skysmapexposer.backup.cave_layer_of", target.layer), Ui.dimensionName(target.dimensionId) ?: target.dimensionId)
        val count = preview.regions.size
        if (!confirmed) {
            val notes = buildString {
                if (preview.origin == null) append(Ui.text("skysmapexposer.backup.ethis_copy_from_before"))
                val unsaved = preview.origin?.unsaved?.size ?: 0
                if (unsaved > 0) append(Ui.text("skysmapexposer.backup.regions_without_newest", unsaved))
            }
            context.source.sendFeedback(
                Component.literal(Ui.plural("skysmapexposer.backup.restore_ask", count, where, preview.created, notes))
                    .append(ChatButton.of(Ui.text("skysmapexposer.backup.restore_button"), "/mapexposer restore \"$name\" confirm", Ui.text("skysmapexposer.backup.puts_back_now", name)))
            )
            return 1
        }
        // In the history from its first region on: after a crash, undo would else take back the change before it.
        preview.started = { before ->
            changed(adapter.regionExtension, Ui.text("skysmapexposer.backup.the_restore_of", name), before, root = root)
            UnfinishedUndo.forget(root)
        }
        UnfinishedUndo(adapter.regionExtension, name, redo = false, restore = true).write(root)
        val refused = adapter.restore(preview) { restored, note ->
            UnfinishedUndo.forget(root)
            if (restored == null) {
                context.source.sendError(Component.literal(note!!))
                return@restore
            }
            if (restored.failed != null) return@restore stoppedPartWay(context, restored, note)
            context.source.sendFeedback(
                Component.literal(Ui.plural("skysmapexposer.backup.put_back_regions", restored.regions.size, where, name))
                    .append(ChatButton.of(Ui.text("skysmapexposer.backup.undo_button"), "/mapexposer undo", Ui.text("skysmapexposer.backup.puts_back_your_map")))
            )
            note?.let { context.source.sendFeedback(Component.literal("§7$it")) }
        }
        if (refused != null) {
            UnfinishedUndo.forget(root)
            context.source.sendError(Component.literal(refused))
            return 0
        }
        context.source.sendFeedback(Component.literal(Ui.plural("skysmapexposer.backup.putting_back", count, where)))
        return 1
    }

    /**
     * A restore, undo or redo stopped part way ([Backups.Restored.failed]), the same for all three:
     * what it put back stays, and is the newest change in the history, so `undo` takes it back.
     */
    private fun stoppedPartWay(context: CommandContext<FabricClientCommandSource>, restored: Backups.Restored, note: String?) {
        context.source.sendError(
            Component.literal(Ui.plural("skysmapexposer.backup.stopped_part_way", restored.of, restored.regions.size, restored.failed))
                .append(ChatButton.of(Ui.text("skysmapexposer.backup.undo_button"), "/mapexposer undo", Ui.text("skysmapexposer.backup.puts_back_your_map"))),
        )
        note?.let { context.source.sendFeedback(Component.literal("§7$it")) }
    }

    // ---- undo and redo ----

    /** You joined a server: says so once if you left it before an undo or restore you confirmed had begun, or part way through its first half. Client thread. */
    fun joined() {
        // It goes on without you once the files are being put back.
        if (Backups.restoring) return
        val root = backupRoot() ?: return
        val left = UnfinishedUndo.read(root)?.takeIf { it.map == MapMods.adapter?.regionExtension } ?: return
        UnfinishedUndo.forget(root)
        val said = Ui.text(if (left.restore) "skysmapexposer.backup.not_restored" else if (left.redo) "skysmapexposer.backup.not_redone" else "skysmapexposer.backup.not_undone", left.what)
        // Asks again first: you may have explored there since.
        val command = if (left.restore) "/mapexposer restore \"${left.what}\"" else if (left.redo) "/mapexposer redo" else "/mapexposer undo"
        val button = if (left.restore) Ui.text("skysmapexposer.backup.restore_button") else "[${Ui.text(if (left.redo) "skysmapexposer.backup.redo" else "skysmapexposer.backup.undo")}]"
        Ui.notice(Component.literal(said).append(ChatButton.of(button, command, Ui.text("skysmapexposer.backup.tries_again"))))
    }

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
     * batch [batch]: the newest change for `undo` ([UndoHistory]). [root] is the server's backups, once you have left it.
     */
    @Synchronized
    fun changed(extension: String, what: String, batch: String, keepRedo: Boolean = false, root: Path? = backupRoot()) {
        root ?: return
        val history = history(root)
        // With its time, so two of the same kind can be told apart.
        history.changed(extension, Ui.text("skysmapexposer.backup.what_at", what, java.time.LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))), batch, keepRedo)
        save(root, history)
    }

    /**
     * To be told the copy of before once an undo, or a [redo], of [what] has put its first region back: noted as a change of
     * its own right then, so if the game closes on it, undo still finds what was there. Once only.
     */
    internal fun beginning(root: Path, extension: String, what: String, redo: Boolean): (String) -> Unit {
        val noted = AtomicBoolean()
        return { before ->
            if (noted.compareAndSet(false, true)) {
                changed(extension, Ui.text(if (redo) "skysmapexposer.backup.unfinished_redo" else "skysmapexposer.backup.unfinished_undo", what), before, keepRedo = true, root = root)
            }
        }
    }

    /**
     * `undo` takes back the last change to this map ([UndoHistory.toUndo]), `redo` puts back the last
     * one undone ([UndoHistory.toRedo]): what it would do, with a button; [confirmed], does it.
     */
    private fun undo(context: CommandContext<FabricClientCommandSource>, redo: Boolean, confirmed: Boolean): Int {
        val adapter = MapMods.adapter ?: return Ui.reply(context, Ui.text("skysmapexposer.common.no_map_mod"))
        val root = backupRoot() ?: return Ui.reply(context, Ui.text("skysmapexposer.common.no_copies_folder"))
        val history = history(root)
        val word = if (redo) "redo" else "undo"
        val nothing = Ui.text(if (redo) "skysmapexposer.backup.nothing_redo" else "skysmapexposer.backup.nothing_undo_mapexposer_backups")
        val step = (if (redo) history.toRedo(adapter.regionExtension) else history.toUndo(adapter.regionExtension)) ?: return Ui.reply(context, nothing)
        val name = (if (redo) step.redo else step.batch) ?: return Ui.reply(context, nothing)
        // Its copy deleted by hand: left out, so the changes before it can still be undone.
        if (!hasCopies(root.resolve(name))) {
            history.drop(step)
            save(root, history)
            context.source.sendError(Component.translatable("skysmapexposer.backup.copy_with_gone_so", word, step.what))
            return 0
        }
        val (preview, why) = preview(root, name, false, server(), adapter.backupTarget(), adapter.home()) { Ui.dimensionName(it) ?: it }
        if (preview == null) {
            context.source.sendError(Component.literal(why!!))
            return 0
        }
        // Every copy in the history says which map it is of; one that no longer does is damaged, and
        // never goes into whatever map is on screen. `restore` by name can still, with its warning.
        if (preview.origin == null) {
            context.source.sendError(Component.literal(Ui.text("skysmapexposer.backup.history_copy_no_origin", name, name)))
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
        // Nothing else can change the history meanwhile: no job or other restore starts while this runs. Once it is
        // over, [history] is saved over what is noted while it is not.
        val begun = beginning(root, adapter.regionExtension, step.what, redo)
        preview.started = {
            begun(it)
            UnfinishedUndo.forget(root)
        }
        UnfinishedUndo(adapter.regionExtension, step.what, redo).write(root)
        val refused = adapter.restore(preview) { restored, note ->
            UnfinishedUndo.forget(root)
            if (restored == null) {
                context.source.sendError(Component.literal(note!!))
                return@restore
            }
            if (restored.failed != null) {
                // Not undone or redone after all: what it did put back is a change of its own, undone
                // first; what could be redone, this step included, still can be.
                begun(restored.before)
                return@restore stoppedPartWay(context, restored, note)
            }
            if (redo) history.redone(step, restored.before) else history.undone(step, restored.before)
            save(root, history)
            val other = if (redo) "undo" else "redo"
            context.source.sendFeedback(
                Component.literal(Ui.text(if (redo) "skysmapexposer.backup.redid" else "skysmapexposer.backup.undid", step.what, regions))
                    .append(ChatButton.of("[${Ui.text(if (redo) "skysmapexposer.backup.undo" else "skysmapexposer.backup.redo")}]", "/mapexposer $other", if (redo) Ui.text("skysmapexposer.backup.takes_back_again") else Ui.text("skysmapexposer.backup.puts_back_again")))
            )
            note?.let { context.source.sendFeedback(Component.literal("§7$it")) }
        }
        if (refused != null) {
            UnfinishedUndo.forget(root)
            context.source.sendError(Component.literal(refused))
            return 0
        }
        return 1
    }
}
