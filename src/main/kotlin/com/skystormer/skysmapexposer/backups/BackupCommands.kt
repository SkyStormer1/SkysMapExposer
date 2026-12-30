package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.orConfirmed
import com.skystormer.skysmapexposer.orConfirmedFor
import com.skystormer.skysmapexposer.string
import com.skystormer.skysmapexposer.overlay.ClearRules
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
import net.minecraft.client.Minecraft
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
     * one undone, walking the history of changes ([UndoHistory]). Without a map mod, `backups` and `restore` are there for
     * the chunks kept from Bobby ([BobbyCopies]), and the rest says there is no map.
     */
    fun commands(root: LiteralArgumentBuilder<FabricClientCommandSource>) {
        root
            .then(ClientCommands.literal("backup").executes { context ->
                val adapter = MapMods.adapter ?: return@executes Ui.reply(context, Ui.text("skysmapexposer.common.no_map_mod"))
                // Not while anything is being written into the map, the same check on every map.
                val now = RegionJob.busy() ?: adapter.backUpWholeMap()
                if (now.isNotEmpty()) Ui.reply(context, now) else 1
            })
            .then(
                ClientCommands.literal("backups").executes(::list)
                    // The answer to the question about old copies ([BackupLimit]).
                    .then(ClientCommands.literal("limit")
                        .then(ClientCommands.literal("yes").executes { Ui.reply(it, BackupLimit.agree()) })
                        .then(ClientCommands.literal("none").executes { Ui.reply(it, BackupLimit.keepAll()) })),
            )
            .then(ClientCommands.literal("undo").orConfirmedFor { it, confirmed, copy -> undo(it, redo = false, confirmed, copy) })
            .then(ClientCommands.literal("redo").orConfirmedFor { it, confirmed, copy -> undo(it, redo = true, confirmed, copy) })
            .then(
                ClientCommands.literal("restore")
                    .executes { restore(it, newest(), plain = true, confirmed = false) }
                    .then(
                        ClientCommands.argument("name", StringArgumentType.string())
                            .suggests { _, builder ->
                                names().filter { it.startsWith(builder.remaining) }.forEach(builder::suggest)
                                builder.buildFuture()
                            }
                            .orConfirmed { it, confirmed -> restore(it, it.string("name"), plain = false, confirmed) }
                    )
            )
    }

    /**
     * Why copy [preview] is not of the map with region files ending [extension] (Xaero's `.zip`,
     * JourneyMap's `.png`), so not this map's to put back; null when it is.
     */
    fun otherMap(preview: Preview, extension: String): String? {
        if (preview.regions.all { it.removeSuffix(ABSENT).endsWith(extension) } && preview.notCopied.all { it.region.endsWith(extension) }) return null
        // The copy is of the other map: JourneyMap's beside Xaero's `.zip`, and the other way round.
        return Ui.text("skysmapexposer.backup.that_copy_map_put", Ui.text(if (extension == ".zip") "skysmapexposer.screen.journeymap" else "skysmapexposer.screen.xaeros_world_map"))
    }

    /**
     * Gives [say] the [Undo] or [Redo] button for a message that says a change is done, with [tip] on it: it takes the last
     * change to the map, which right after one is that one. Null where the command would do nothing ([next]), or where the
     * copies for it are about to be deleted for the limit. Any thread; [say] on the client thread, a moment later.
     */
    fun withButton(redo: Boolean, tip: String, say: (Component?) -> Unit) = Minecraft.getInstance().execute {
        val word = if (redo) "redo" else "undo"
        next(redo) { next ->
            val works = next is Next.Can && !next.plan.goesSoon
            say(if (works) ChatButton.of("[${Ui.text(if (redo) "skysmapexposer.backup.redo" else "skysmapexposer.backup.undo")}]", "/mapexposer $word", tip) else null)
        }
    }

    private fun restoreButton(name: String, tip: String): Component =
        ChatButton.of(Ui.text("skysmapexposer.backup.restore_button"), "/mapexposer restore \"$name\" confirm", tip)

    /** This map's newest copy: one of the other map's would only be refused. Bobby's newest if there is no map. */
    private fun newest(): String? {
        val map = MapMods.adapter ?: return backupRoot()?.let(::newestOfBobbys)
        return newestOf(map.regionExtension)
    }

    internal fun newestOfBobbys(root: Path): String? = names(root).firstOrNull { BobbyCopies.isOne(root.resolve(it)) }

    private fun list(context: CommandContext<FabricClientCommandSource>): Int {
        val root = backupRoot()
        // A copy with no regions in it has nothing to put back. Each copy's kind is looked up once,
        // as it means reading its folder.
        val all = root?.let { r -> names(r).mapNotNull { n -> (extensionOf(r, n) ?: BobbyCopies.KIND.takeIf { BobbyCopies.isOne(r.resolve(n)) })?.let { n to it } } }.orEmpty()
        if (all.isEmpty()) return Ui.reply(context, Ui.text(if (MapMods.any) "skysmapexposer.backup.no_copies_map_yet" else "skysmapexposer.backup.there_are_no_copies"))
        context.source.sendFeedback(Component.translatable("skysmapexposer.backup.copies_map_newest_first"))
        all.take(10).forEach { (name, extension) -> context.source.sendFeedback(Component.literal("  §b$name§7  (${if (extension == BobbyCopies.KIND) extension else mapName(extension)})")) }
        if (all.size > 10) Ui.reply(context, Ui.text("skysmapexposer.backup.and_more", all.size - 10))
        return 1
    }

    /**
     * Says what putting copy [name] back would do, with a button; [confirmed], does it, through the
     * map's own [MapAdapter.restore]. [plain] is `restore` with no name, which never takes a copy
     * that does not say where it came from.
     */
    private fun restore(context: CommandContext<FabricClientCommandSource>, name: String?, plain: Boolean, confirmed: Boolean): Int {
        val adapter = MapMods.adapter
        if (name == null) {
            context.source.sendError(Component.translatable("skysmapexposer.backup.there_are_no_copies"))
            return 0
        }
        val root = backupRoot()
        if (root == null) {
            context.source.sendError(Component.translatable("skysmapexposer.common.no_copies_folder"))
            return 0
        }
        if ((!plain || adapter == null) && name in names(root) && BobbyCopies.isOne(root.resolve(name))) {
            BobbyCopies.command(context, root.resolve(name), confirmed)
            return 1
        }
        adapter ?: return Ui.reply(context, Ui.text("skysmapexposer.common.no_map_mod"))
        val (preview, why) = preview(root, name, plain, server(), adapter.backupTarget(), adapter.home()) { Ui.nameOf(it) }
        if (preview == null) {
            context.source.sendError(Component.literal(why!!))
            return 0
        }
        otherMap(preview, adapter.regionExtension)?.let {
            context.source.sendError(Component.literal(it))
            return 0
        }
        val target = preview.target
        val elsewhere = if (Worlds.waiting) "skysmapexposer.common.which_world" else "skysmapexposer.backup.copy_other_world".takeUnless { Worlds.isHere(target.dimensionId, target.folder) }
        if (elsewhere != null) {
            context.source.sendError(Component.literal(Ui.text(elsewhere)))
            return 0
        }
        val where = Ui.text("skysmapexposer.backup.the", if (target.layer == MapLayers.SURFACE) "" else Ui.text("skysmapexposer.backup.cave_layer_of", target.layer), Ui.nameOf(target.dimensionId))
        if (!confirmed) {
            val notes = buildString {
                if (preview.origin == null) append(Ui.text("skysmapexposer.backup.ethis_copy_from_before"))
                val unsaved = preview.origin?.unsaved?.size ?: 0
                if (unsaved > 0) append(Ui.text("skysmapexposer.backup.regions_without_newest", unsaved))
            }
            plan(preview, redo = false) { plan ->
                context.source.sendFeedback(
                    Component.literal(Ui.text("skysmapexposer.backup.restore_ask", where, preview.created, plan.describe(redo = false), notes))
                        .append(restoreButton(name, Ui.text("skysmapexposer.backup.puts_back_now", name)))
                )
            }
            return 1
        }
        // In the history from its first region on: after a crash, undo would else take back the change before it.
        var inHistory = false
        val change = { before: String ->
            if (!inHistory) changed(adapter.regionExtension, Ui.text("skysmapexposer.backup.the_restore_of", name), before, root = root)
            inHistory = true
        }
        val unfinished = UnfinishedUndo(adapter.regionExtension, name, redo = false, restore = true)
        preview.started = {
            change(it)
            unfinished.begins(root)
        }
        plan(preview, redo = false) { plan ->
            unfinished.write(root)
            context.source.sendFeedback(Component.literal(Ui.text("skysmapexposer.backup.putting_back", where)))
            carryOut(adapter, plan) { restored, note ->
                UnfinishedUndo.forget(root)
                if (restored == null) {
                    context.source.sendError(Component.literal(note!!))
                    return@carryOut
                }
                if (restored.failed != null) return@carryOut stoppedPartWay(context, restored, note)
                change(restored.before)
                withButton(redo = false, Ui.text("skysmapexposer.backup.puts_back_your_map")) { button ->
                    context.source.sendFeedback(withIt(Ui.text("skysmapexposer.backup.put_back_regions", where, name, plan.done()), button))
                    note?.let { context.source.sendFeedback(Component.literal("§7$it")) }
                }
            }
        }
        return 1
    }

    private fun withIt(line: String, button: Component?): Component = Component.literal(line).also { if (button != null) it.append(button) }

    /**
     * Works out what putting [preview] back does, off the client thread as it reads records and files, and tells [then] on
     * it, or [failed] if it can't be read or you left.
     */
    private fun plan(preview: Preview, redo: Boolean, failed: () -> Unit = {}, then: (UndoPlan) -> Unit) {
        val records = ServerRecords.current
        val sure = Backups.isSure(preview.target.dimensionId, preview.target.layer)
        BackupLimit.hold(preview.batch)
        background("SkysMapExposer undo plan") {
            val plan = runCatching { UndoPlan.of(preview, records, sure, redo) }
            Minecraft.getInstance().execute {
                try {
                    // Not if you left or moved on to another server meanwhile.
                    if (ServerRecords.current !== records) return@execute failed()
                    plan.onSuccess(then).onFailure {
                        Log.error("Could not work out what putting '${preview.name}' back does", it)
                        Ui.tell(Ui.text("skysmapexposer.backup.could_not_read_copy", preview.name))
                        failed()
                    }
                } finally {
                    BackupLimit.letGo(preview.batch)
                }
            }
        }
    }

    /**
     * Does [plan]: first clears what was written into regions with no copy, as a job of the map in use, then puts the
     * copies back. If the first stops early nothing is put back yet, and it can be asked for again. [done] as for
     * [MapAdapter.restore]. Client thread.
     */
    private fun carryOut(adapter: MapAdapter, plan: UndoPlan, done: (Backups.Restored?, String?) -> Unit) {
        val target = plan.preview.target
        val root = plan.preview.batch.parent
        BackupLimit.hold(plan.preview.batch)
        // The copies of what is cleared first, once that is over.
        var cleared: Path? = null
        val ended = { restored: Backups.Restored?, note: String? ->
            BackupLimit.letGo(plan.preview.batch)
            cleared?.let(BackupLimit::letGo)
            done(restored, note)
        }
        // Nothing was put back after the clear: that is a change of its own then, so its copies are found by undo.
        val onlyCleared = {
            cleared?.let { changed(adapter.regionExtension, Ui.text("skysmapexposer.backup.unfinished_undo", Ui.nameOf(target.dimensionId)), it.fileName.toString(), keepRedo = true, root = root) }
        }
        val putBack = {
            val refused = adapter.restore(plan.preview.only(plan.files)) { restored, note ->
                if (restored == null) {
                    onlyCleared()
                    return@restore ended(null, note)
                }
                if (plan.clear.isEmpty()) return@restore ended(restored, note)
                // All in one copy of before, for a redo, or to take back what was done if it stopped part way.
                background("SkysMapExposer undo notes") {
                    Log.guarded("Could not keep what an undo cleared") {
                        Backups.takeIn(cleared, root.resolve(restored.before), plan.clear.keys.map { (x, z) -> Backups.regionFile(x, z, adapter.regionExtension) })
                    }
                    Minecraft.getInstance().execute { ended(restored, note) }
                }
            }
            if (refused != null) {
                onlyCleared()
                ended(null, refused)
            }
        }
        val records = ServerRecords.current
        if (plan.clear.isEmpty() || records == null) return putBack()
        val label = Backups.label(Ui.nameOf(target.dimensionId), target.layer)
        val rule = plan.rule(records) { why ->
            if (why != null) return@rule ended(null, Ui.text("skysmapexposer.backup.clear_stopped", why))
            cleared = Backups.batchName(label)?.let(root::resolve)?.also(BackupLimit::hold)
            putBack()
        }
        val regions = plan.clear.keys.toList()
        RegionJob.busy()?.let { return ended(null, it) }
        adapter.startClear(ClearRules.Target(target.dimensionId, target.layer, { regions }, target.folder) { null }, rule, regions)?.let { ended(null, it) }
    }

    /**
     * A restore, undo or redo stopped part way ([Backups.Restored.failed]), the same for all three:
     * what it put back stays, and is the newest change in the history, so `undo` takes it back.
     */
    private fun stoppedPartWay(context: CommandContext<FabricClientCommandSource>, restored: Backups.Restored, note: String?) =
        withButton(redo = false, Ui.text("skysmapexposer.backup.puts_back_your_map")) { button ->
            context.source.sendError(withIt(Ui.plural("skysmapexposer.backup.stopped_part_way", restored.of, restored.regions.size, restored.failed), button))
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
        // What it had put back by then is the newest change in the history ([beginning]), so undo takes that back.
        if (left.begun) return withButton(redo = false, Ui.text("skysmapexposer.backup.puts_back_your_map")) { Ui.notice(withIt(Ui.text("skysmapexposer.backup.closed_part_way", left.what), it)) }
        if (left.restore) {
            // Its copy may be gone by now.
            val button = if (hasCopies(root.resolve(left.what))) restoreButton(left.what, Ui.text("skysmapexposer.backup.tries_again")) else null
            return Ui.notice(withIt(Ui.text("skysmapexposer.backup.not_restored", left.what), button))
        }
        val said = Ui.text(if (left.redo) "skysmapexposer.backup.not_redone" else "skysmapexposer.backup.not_undone", left.what)
        withButton(left.redo, Ui.text("skysmapexposer.backup.tries_again")) { Ui.notice(withIt(said, it)) }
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
        // By the world it was made in, not the one you may be in by now.
        val inThisOne = isHere(root)
        val world = if (inThisOne(UndoHistory.Step(extension, what, batch))) null else worldOf(root, extension, batch)
        val here = if (world == null) inThisOne else { step -> step.next?.let { worldOf(root, extension, it) }.let { it == null || it == world } }
        // With its time, so two of the same kind can be told apart.
        history.changed(extension, Ui.text("skysmapexposer.backup.what_at", what, java.time.LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))), batch, keepRedo, here)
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

    /** Whether a change is one to the map of the world you are in ([Worlds.isHere]), by the copy it has in [root]. One whose copy does not say is. */
    private fun isHere(root: Path): (UndoHistory.Step) -> Boolean = { step ->
        Worlds.current?.several != true || step.next?.let { Backups.Origin.read(root.resolve(it)) }?.let { Worlds.isHere(it.dimensionId, folderNow(it)) } != false
    }

    /** The folder [origin] is of, in the game folder you are playing in, which may have been moved or copied since. */
    private fun folderNow(origin: Backups.Origin): Path = MapMods.adapter?.home()?.find(origin.dimensionId, origin.folder, origin.written)?.folder ?: origin.folder

    /** Which of the server's worlds the copy [batch] is of, for the map with region files ending [extension]. Null if it does not say. */
    private fun worldOf(root: Path, extension: String, batch: String): String? = Backups.Origin.read(root.resolve(batch))?.let {
        // JourneyMap has a folder for the world, with those of its dimensions in it, and the layers in those.
        val folder = folderNow(it)
        if (extension == ".zip") Worlds.xaeroIdOf(folder) else folder.parent?.parent?.fileName?.toString()
    }

    /** The copies `undo` would use now, for either map, in each of the server's worlds. */
    @Synchronized
    fun newestBatches(root: Path): Set<String> = history(root).let { h ->
        listOf(".zip", ".png").flatMapTo(HashSet()) { map -> h.undoable(map).distinctBy { worldOf(root, map, it.batch) }.map { it.batch } }
    }

    /** Leaves out the changes whose copies are gone, so they are not offered any more ([BackupLimit]). */
    @Synchronized
    fun forgetGone(root: Path) {
        val history = history(root)
        if (history.dropGone { hasCopies(root.resolve(it)) }) save(root, history)
    }

    /** What `undo` or `redo` comes to now. */
    private sealed interface Next {
        data class Can(val history: UndoHistory, val step: UndoHistory.Step, val preview: Preview, val plan: UndoPlan) : Next

        /** [never]: the step can't be done at all, so it is left out, for the one after it. */
        class Cannot(val why: String, val error: Boolean = true, val never: Pair<UndoHistory, UndoHistory.Step>? = null) : Next
    }

    /**
     * What `undo` ([UndoHistory.toUndo]) or `redo` ([UndoHistory.toRedo]) would do now, worked out whole: asked for the
     * button, for what the command says it would do, and for doing it, so that none offers what another refuses. Client
     * thread, and [then] is told on it, a moment later.
     */
    private fun next(redo: Boolean, then: (Next) -> Unit) {
        fun cannot(why: String, error: Boolean = true) = then(Next.Cannot(why, error))
        val adapter = MapMods.adapter ?: return cannot(Ui.text("skysmapexposer.common.no_map_mod"), error = false)
        val root = backupRoot() ?: return cannot(Ui.text("skysmapexposer.common.no_copies_folder"), error = false)
        // Its copy deleted, by hand or to stay under the limit: left out, so the changes before it can still be undone.
        forgetGone(root)
        if (Worlds.waiting) return cannot(Ui.text("skysmapexposer.common.which_world"), error = false)
        val asOf = history(root)
        val here = isHere(root)
        val step = if (redo) asOf.toRedo(adapter.regionExtension, here) else asOf.toUndo(adapter.regionExtension, here)
        val name = if (redo) step?.redo else step?.batch
        if (step == null || name == null) return cannot(Ui.text(if (redo) "skysmapexposer.backup.nothing_redo" else "skysmapexposer.backup.nothing_undo_mapexposer_backups"), error = false)
        val (preview, why) = preview(root, name, false, server(), adapter.backupTarget(), adapter.home()) { Ui.nameOf(it) }
        if (preview == null) return cannot(why!!)
        // Every copy in the history says which map it is of; one that no longer does is damaged, and
        // never goes into whatever map is on screen. `restore` by name can still, with its warning.
        if (preview.origin == null) return cannot(Ui.text("skysmapexposer.backup.history_copy_no_origin", name, name))
        plan(preview, redo, failed = { cannot("") }) { plan ->
            // Read again: a download may have ended while this was worked out.
            val history = history(root)
            val still = history.still(step, redo, here).takeUnless { Worlds.waiting } ?: return@plan cannot(Ui.text("skysmapexposer.backup.changed_meanwhile"))
            if (plan.any) return@plan then(Next.Can(history, still, preview, plan))
            // Nothing of it was yours, so nothing was kept.
            val said = if (redo) Ui.text("skysmapexposer.backup.cannot_redo", step.what) else Ui.text("skysmapexposer.backup.cannot_undo", step.what, plan.describe(redo = false).trim())
            then(Next.Cannot(said, error = false, never = history to still))
        }
    }

    /** `undo` takes back the last change to this map, `redo` puts back the last one undone: what it would do, with a button; [confirmed], does it, if [copy] is the one it is about or is not said. */
    private fun undo(context: CommandContext<FabricClientCommandSource>, redo: Boolean, confirmed: Boolean, copy: String?): Int {
        next(redo) { next ->
            when (next) {
                is Next.Can -> undo(context, next, redo, confirmed, copy)
                is Next.Cannot -> {
                    next.never?.let { (history, step) ->
                        history.drop(step)
                        backupRoot()?.let { save(it, history) }
                    }
                    if (next.error && next.why.isNotEmpty()) context.source.sendError(Component.literal(next.why))
                    else if (next.why.isNotEmpty()) Ui.reply(context, next.why)
                }
            }
        }
        return 1
    }

    /** The copy that the question asked last was about. */
    private var asked: String? = null

    private fun undo(context: CommandContext<FabricClientCommandSource>, next: Next.Can, redo: Boolean, sure: Boolean, copy: String?) {
        val adapter = MapMods.adapter ?: return
        val (history, step, preview, plan) = next
        val root = preview.batch.parent
        val where = Ui.nameOf(preview.target.dimensionId)
        // A yes to a question about another change, as you went to another of the server's worlds since, is none to this one. A button says which it was.
        val confirmed = sure && (copy ?: asked).let { it == null || it == preview.name }
        asked = if (confirmed) null else preview.name
        if (!confirmed) {
            val title = Ui.text(if (redo) "skysmapexposer.backup.redo" else "skysmapexposer.backup.undo")
            context.source.sendFeedback(
                Component.literal(Ui.text("skysmapexposer.backup.undo_ask", title, step.what, where, plan.describe(redo)))
                    .append(ChatButton.of("[$title]", "/mapexposer ${if (redo) "redo" else "undo"} confirm ${preview.name}", Ui.text("skysmapexposer.backup.now", title)))
            )
            return
        }
        // Nothing else can change the history meanwhile: no job or other restore starts while this runs. Once it is
        // over, [history] is saved over what is noted while it is not.
        val begun = beginning(root, adapter.regionExtension, step.what, redo)
        val unfinished = UnfinishedUndo(adapter.regionExtension, step.what, redo).also { it.write(root) }
        preview.started = {
            begun(it)
            unfinished.begins(root)
        }
        carryOut(adapter, plan) { restored, note ->
            UnfinishedUndo.forget(root)
            if (restored == null) {
                context.source.sendError(Component.literal(note!!))
                return@carryOut
            }
            if (restored.failed != null) {
                // Not undone or redone after all: what it did put back is a change of its own, undone
                // first; what could be redone, this step included, still can be.
                begun(restored.before)
                return@carryOut stoppedPartWay(context, restored, note)
            }
            if (redo) history.redone(step, restored.before) else history.undone(step, restored.before)
            save(root, history)
            withButton(!redo, Ui.text(if (redo) "skysmapexposer.backup.takes_back_again" else "skysmapexposer.backup.puts_back_again")) { button ->
                context.source.sendFeedback(withIt(Ui.text(if (redo) "skysmapexposer.backup.redid" else "skysmapexposer.backup.undid", step.what, where, plan.done()), button))
                note?.let { context.source.sendFeedback(Component.literal("§7$it")) }
            }
        }
    }
}
