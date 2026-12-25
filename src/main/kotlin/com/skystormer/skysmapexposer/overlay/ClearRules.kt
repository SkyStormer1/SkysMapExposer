package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Seasons
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.BackUpChoice
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.blockArguments
import com.skystormer.skysmapexposer.download.MapBorder
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.eachBackUp
import com.skystormer.skysmapexposer.int
import com.skystormer.skysmapexposer.plain
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.string
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.network.chat.Component

/**
 * What each clear takes off your map, the same on both maps: which regions to look at and which
 * chunks go. The maps differ only in how they find their regions and take the chunks off.
 */
object ClearRules {

    enum class Kind(val word: String) { OLD_SEASON("oldseason"), BORDER("border") }

    class Rule(
        /** Your map from before the season / beyond the border, for the messages. */
        val what: String,
        /** Whether region (x, z) may hold any chunk that goes; the rest are not looked at. */
        val mayHold: (Int, Int) -> Boolean,
        /** Whether chunk (x, z) goes. */
        val clears: (Int, Int) -> Boolean,
        /** What to say when no region may hold any. */
        val nothing: String = Ui.text("skysmapexposer.chat.nothing_clear_you_have", what),
        /** For a border, which shape is used and how big it is, so the preview shows what it goes by. */
        val shape: String? = null,
        /** Set where this is part of an undo. */
        val undo: Undo? = null,
    )

    /** For an undo: [done] is told each region (x, z) once its chunks are off, and which it got to, and [ended] why it stopped too early, or null. Client thread. */
    class Undo(val done: (Int, Int, (Int, Int) -> Boolean) -> Unit, val ended: (String?) -> Unit)

    /**
     * The rule for clearing [kind] off the map of [dimensionId] ([name]), whose season dates come
     * from [age]; or why there is none. [box] is a border picked by hand.
     */
    fun of(kind: Kind, box: MapBorder.Box?, dimensionId: String, name: String, age: () -> MapAge?): Pair<Rule?, String?> = when (kind) {
        Kind.OLD_SEASON -> {
            val dates = age() ?: return null to Ui.text("skysmapexposer.chat.no_season_start_set", name)
            Rule(Ui.text("skysmapexposer.chat.map_from_before", name, Seasons.format(dates.seasonStart)), dates::mayHoldOld, dates::isOld) to null
        }
        Kind.BORDER -> {
            val (shape, why) = MapBorder.border(box, dimensionId, name)
            shape ?: return null to why
            Rule(
                shape.what,
                { x, z -> !shape.inside(x * 512.0, z * 512.0, x * 512.0 + 512, z * 512.0 + 512) },
                { cx, cz -> shape.beyond(cx * 16.0, cz * 16.0, cx * 16.0 + 16, cz * 16.0 + 16) },
                shape.nothing,
                shape.from,
            ) to null
        }
    }

    /**
     * The map a clear works on, as the map gives it ([MapAdapter.clearTarget]): the dimension and
     * layer it shows, its [regions], those not saved to a file yet too, and the dates of its chunks ([age]).
     */
    class Target(val dimensionId: String, val layer: Int, val regions: () -> List<Pair<Int, Int>>,
        /** The map folder it has to be, null for whichever is shown: a network can have several worlds with the same dimensions. */
        val folder: java.nio.file.Path? = null,
        val age: () -> MapAge?,
    )

    private class Plan(val target: Target, val rule: Rule, val regions: List<Pair<Int, Int>>)

    /** What clearing [kind] takes off [dimension]'s map (null: the one shown), and the regions that may hold any; or why not. */
    private fun plan(kind: Kind, box: MapBorder.Box?, map: MapAdapter, dimension: String?, layer: Int? = null): Pair<Plan?, String?> {
        val (target, notShown) = map.clearTarget(dimension, layer)
        target ?: return null to notShown
        val name = Ui.nameOf(target.dimensionId)
        val (rule, why) = of(kind, box, target.dimensionId, name, target.age)
        rule ?: return null to why
        val all = target.regions()
        val regions = all.filter { (x, z) -> rule.mayHold(x, z) }
        Log.info("Clear of {} in the {}: {} of {} regions may hold any", kind.word, name, regions.size, all.size)
        return Plan(target, rule, regions) to null
    }

    /** The map a button of a [preview] is for: [folder] is the [folderKey] of its folder, null in a command typed by hand. */
    class Previewed(val dimensionId: String, val layer: Int, val folder: String? = null)

    /** Tells one map folder from another in a command. */
    internal fun folderKey(folder: java.nio.file.Path): String = Integer.toHexString(folder.plain().toString().hashCode())

    /** Why [previewed]'s clear can't go ahead on [target], or null. */
    internal fun mismatch(previewed: Previewed, target: Target, nameOf: (String) -> String): String? =
        mismatch(previewed.dimensionId, previewed.layer, target.dimensionId, target.layer, nameOf)
            ?: if (previewed.folder == null || target.folder == null || previewed.folder == folderKey(target.folder)) null else Ui.text("skysmapexposer.chat.this_clear_other_world")

    /**
     * What clearing [kind] would take off [dimension]'s map (null: the one shown), with a button to
     * go ahead for that map; or why it can't. With what is backed up first ([what]), and buttons to choose otherwise. The
     * same on every map. [say] is told, on the client thread, once it is known how much that takes. [before] is the map of the
     * preview this one takes the place of.
     */
    fun preview(kind: Kind, box: MapBorder.Box? = null, dimension: String? = null, what: Config.BackUp = Config.backUpBefore, before: Previewed? = null, say: (Component) -> Unit) {
        val map = MapMods.adapter ?: return say(Component.translatable("skysmapexposer.common.no_map_mod"))
        val (plan, why) = plan(kind, box, map, before?.dimensionId ?: dimension, before?.layer)
        plan ?: return say(Component.literal(why!!))
        before?.let { was -> mismatch(was, plan.target) { Ui.nameOf(it) } }?.let { return say(Component.literal(it)) }
        val rule = plan.rule
        if (plan.regions.isEmpty()) return say(Component.literal(rule.nothing))
        // The button is for this map: a map that clears only the one it shows refuses it there once it shows another ([mismatch]).
        val clear = "/mapexposer clear ${kind.word}${box?.let { " " + it.words } ?: ""}"
        val target = plan.target
        val key = target.folder?.let { " " + folderKey(it) }.orEmpty()
        val command = "$clear confirm \"${target.dimensionId}\" ${target.layer} ${what.word}$key"
        val friends = if (what != Config.BackUp.EXPLORED) 0 else VisitedLand.friendsNotCopied(
            ServerRecords.current, target.dimensionId, plan.regions, target.folder ?: map.mappedFolder(target.dimensionId), Backups.isSure(target.dimensionId, target.layer), rule.clears,
        )
        BackUpChoice.measure(target.dimensionId, target.layer, plan.regions, target.folder) { sizes ->
            say(
                Component.literal(Ui.plural("skysmapexposer.edit.clear_up_regions_are", plan.regions.size, rule.what, rule.shape?.let { Ui.text("skysmapexposer.edit.border_used", it) } ?: ""))
                    .append(if (target.layer == MapLayers.SURFACE && !SeaFloor.hasCeiling(target.dimensionId)) "" else "\n" + Ui.text("skysmapexposer.edit.clear_only_layer", SharedTerrain.layerName(target.layer)))
                    .append(if (friends == 0) "" else "\n" + Ui.plural("skysmapexposer.backup.friends_ask", friends))
                    .append("\n").append(BackUpChoice.line(what, sizes) { "$clear with ${it.word} \"${target.dimensionId}\" ${target.layer}$key" })
                    .append("\n").append(ChatButton.of(Ui.text("skysmapexposer.edit.clear"), command, Ui.text("skysmapexposer.edit.takes_off_your_map")))
            )
        }
    }

    /**
     * Starts clearing [kind] off the map shown, through the map's own [MapAdapter.startClear].
     * [previewed] is the map the preview's button was for, which is cleared; if the
     * map can only clear the one it shows, and that is another now, nothing is. What to tell you.
     * The same on every map.
     */
    fun confirm(kind: Kind, box: MapBorder.Box?, previewed: Previewed?, what: Config.BackUp = Config.backUpBefore): String {
        val map = MapMods.adapter ?: return Ui.text("skysmapexposer.common.no_map_mod")
        val (plan, why) = plan(kind, box, map, previewed?.dimensionId, previewed?.layer)
        plan ?: return why!!
        val target = plan.target
        if (previewed != null) mismatch(previewed, target) { Ui.nameOf(it) }?.let { return it }
        if (plan.regions.isEmpty()) return plan.rule.nothing
        // Not seen in a preview, then.
        if (previewed == null && what == Config.BackUp.NONE) Ui.tell(BackUpChoice.says(what, null))
        RegionJob.with(what) { map.startClear(target, plan.rule, plan.regions) }?.let { return it }
        return Ui.text("skysmapexposer.edit.clearing_started", plan.rule.what)
    }

    /**
     * Why a clear previewed for [dimensionId]'s [layer] cannot go ahead while the map shows
     * [shownDimension]'s [shownLayer]; null when they are the same map.
     */
    fun mismatch(dimensionId: String, layer: Int, shownDimension: String, shownLayer: Int, nameOf: (String) -> String): String? {
        val name = nameOf(dimensionId)
        return when {
            dimensionId != shownDimension -> Ui.text("skysmapexposer.chat.this_clear_for_switch", name)
            layer != shownLayer -> Ui.text("skysmapexposer.chat.this_clear_for_but", SharedTerrain.layerName(layer), name, SharedTerrain.layerName(shownLayer))
            else -> null
        }
    }

    /**
     * `clear <kind>` says what would go, with a button; `clear <kind> confirm` takes it off, and
     * `confirm "<dimension>" <layer> <backup> <map>`, as the button sends it, refuses if the map has moved on since.
     * `clear border <radius> [<centerX> <centerZ>]` gives the border by hand. The same on both maps.
     */
    fun command(): LiteralArgumentBuilder<FabricClientCommandSource> {
        fun box(context: CommandContext<FabricClientCommandSource>, centred: Boolean) = MapBorder.Box(
            context.int("radius"),
            if (centred) context.int("centerX") else 0,
            if (centred) context.int("centerZ") else 0,
        )
        fun show(context: CommandContext<FabricClientCommandSource>, kind: Kind, box: MapBorder.Box?): Int {
            preview(kind, box) { context.source.sendFeedback(it) }
            return 1
        }
        fun previewed(context: CommandContext<FabricClientCommandSource>, map: String? = null) = Previewed(context.string("dimension"), context.int("layer"), map)
        // Another backup than the preview had, by its buttons: the preview again, with that.
        fun withNode(kind: Kind, box: (CommandContext<FabricClientCommandSource>) -> MapBorder.Box?) = ClientCommands.literal("with").eachBackUp { what ->
            fun show(context: CommandContext<FabricClientCommandSource>, dimension: String?, before: Previewed? = null): Int {
                preview(kind, box(context), dimension, what, before) { context.source.sendFeedback(it) }
                return 1
            }
            executes { show(it, null) }.then(ClientCommands.argument("dimension", StringArgumentType.string()).executes { show(it, it.string("dimension")) }
                .then(ClientCommands.argument("layer", IntegerArgumentType.integer()).executes { show(it, null, previewed(it)) }
                    .then(ClientCommands.argument("map", StringArgumentType.word()).executes { show(it, null, previewed(it, it.string("map"))) })))
        }
        fun confirmNode(kind: Kind, box: (CommandContext<FabricClientCommandSource>) -> MapBorder.Box?) =
            ClientCommands.literal("confirm")
                .executes { Ui.reply(it, confirm(kind, box(it), null)) }
                .then(ClientCommands.argument("dimension", StringArgumentType.string())
                    .then(ClientCommands.argument("layer", IntegerArgumentType.integer()).also { node ->
                        node.executes { Ui.reply(it, confirm(kind, box(it), previewed(it))) }
                            .eachBackUp { what ->
                                executes { Ui.reply(it, confirm(kind, box(it), previewed(it), what)) }
                                    .then(ClientCommands.argument("map", StringArgumentType.word()).executes { Ui.reply(it, confirm(kind, box(it), previewed(it, it.string("map")), what)) })
                            }
                    }))
        // What it would take off, and `confirm` and `with` after it.
        fun <T : ArgumentBuilder<FabricClientCommandSource, T>> T.clears(kind: Kind, box: (CommandContext<FabricClientCommandSource>) -> MapBorder.Box?): T =
            executes { show(it, kind, box(it)) }.then(confirmNode(kind, box)).then(withNode(kind, box))
        val clear = ClientCommands.literal("clear")
        for (kind in Kind.entries) {
            val node = ClientCommands.literal(kind.word).clears(kind) { null }
            if (kind == Kind.BORDER) {
                node.then(ClientCommands.argument("radius", IntegerArgumentType.integer(1))
                    .clears(kind) { box(it, false) }
                    .then(blockArguments("centerX", "centerZ") { clears(kind) { box(it, true) } }))
            }
            clear.then(node)
        }
        return clear
    }
}
