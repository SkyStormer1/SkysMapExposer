package com.skystormer.skysmapexposer.overlay

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Seasons
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.download.MapBorder
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.network.chat.Component
import java.nio.file.Files
import java.nio.file.Path

/**
 * Whether what your map shows of a chunk is from before the season began: before its dimension's
 * [Config.Server.coverBefore] date ("Cover map before" in the settings). The same rule for both maps.
 *
 * A map left over from an old season still has that season's land and biomes, so downloads and
 * maps shared with you write over it even when only filling what you have not explored, sharing
 * your map leaves it out, and a clear ([ClearRules]) can take it off your map altogether.
 *
 * A chunk's date is when you last had it loaded ([VisitLog], kept since this mod was installed),
 * or else the date of the map's file for its region ([regionFile]), which is the newest thing
 * anywhere in its 512 × 512 blocks. So a chunk this mod has never seen counts as this season's if
 * anything near it was mapped this season.
 *
 * Region dates are taken the first time a region is asked about and kept, so one made for a job
 * still knows a region's date after the job has written into it. Any thread, as [VisitLog].
 */
class MapAge private constructor(
    private val visits: VisitLog,
    private val dimensionId: String,
    /** The map's file for a region, Xaero's or JourneyMap's. */
    private val regionFile: (Int, Int) -> Path,
    /** The season start, in [Clock] minutes. */
    val seasonStart: Int,
) {
    // Also asked from map readers and writers off the client thread.
    private val regionMinutes = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /** Whether chunk ([chunkX], [chunkZ]) was last mapped before [seasonStart], dated as the overlay dates it ([CoverDates.chunkDate]). */
    fun isOld(chunkX: Int, chunkZ: Int): Boolean {
        val seen = visits.lastSeen(dimensionId, chunkX, chunkZ)
        val date = CoverDates.chunkDate(seen, if (seen != 0) 0 else regionMinute(chunkX shr 5, chunkZ shr 5))
        return date != 0 && date < seasonStart
    }

    /**
     * Whether region ([regionX], [regionZ]) may hold chunks from before [seasonStart]: its file
     * is older, or a chunk in it was last seen before then.
     */
    fun mayHoldOld(regionX: Int, regionZ: Int): Boolean {
        val region = regionMinute(regionX, regionZ)
        if (region == 0) return false
        if (region < seasonStart) return true
        for (i in 0 until 32 * 32) {
            val seen = visits.lastSeen(dimensionId, regionX * 32 + i / 32, regionZ * 32 + i % 32)
            if (seen != 0 && seen < seasonStart) return true
        }
        return false
    }

    /** The minute the map's file for the region was last written, or 0 if there is none. */
    private fun regionMinute(regionX: Int, regionZ: Int): Int =
        regionMinutes.getOrPut(packXZ(regionX, regionZ)) {
            try {
                val file = regionFile(regionX, regionZ)
                if (Files.exists(file)) Clock.minutesOf(Files.getLastModifiedTime(file).toMillis()) else 0
            } catch (e: Exception) {
                0
            }
        }

    companion object {
        /**
         * Season dates for [dimensionId], whose map keeps region (x, z) in [regionFile]; null when no
         * "Cover map before" date is set for it, or this server is not set up.
         */
        fun of(dimensionId: String, regionFile: (Int, Int) -> Path): MapAge? {
            val session = Session.current ?: return null
            val start = CoverDates.coverBefore(session, dimensionId).takeIf { it != 0 } ?: return null
            return MapAge(session.visits, dimensionId, regionFile, start)
        }
    }
}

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
    )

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
     * layer it shows, the folder of its region files, and the dates of its chunks ([age]).
     */
    class Target(val dimensionId: String, val layer: Int, val folder: Path, val age: () -> MapAge?)

    private class Plan(val target: Target, val rule: Rule, val regions: List<Pair<Int, Int>>)

    /** What clearing [kind] takes off [dimension]'s map (null: the one shown), and the regions that may hold any; or why not. */
    private fun plan(kind: Kind, box: MapBorder.Box?, map: MapAdapter, dimension: String?): Pair<Plan?, String?> {
        val (target, notShown) = map.clearTarget(dimension)
        target ?: return null to notShown
        val name = Ui.dimensionName(target.dimensionId) ?: target.dimensionId
        val (rule, why) = of(kind, box, target.dimensionId, name, target.age)
        rule ?: return null to why
        val all = Backups.regionsIn(target.folder)
        val regions = all.filter { (x, z) -> rule.mayHold(x, z) }
        Log.info("Clear of {} in the {}: {} of {} regions may hold any", kind.word, name, regions.size, all.size)
        return Plan(target, rule, regions) to null
    }

    /**
     * What clearing [kind] would take off [dimension]'s map (null: the one shown), with a button to
     * go ahead for that map; or why it can't. The same on every map.
     */
    fun preview(kind: Kind, box: MapBorder.Box? = null, dimension: String? = null): Component {
        val map = MapMods.adapter ?: return Component.translatable("skysmapexposer.chat.no_map_mod")
        val (plan, why) = plan(kind, box, map, dimension)
        plan ?: return Component.literal(why!!)
        val rule = plan.rule
        if (plan.regions.isEmpty()) return Component.literal(rule.nothing)
        // The button is for this map: a map that clears only the one it shows refuses it there once it shows another ([mismatch]).
        val command = "/mapexposer clear ${kind.word}${box?.let { " " + it.words } ?: ""} confirm \"${plan.target.dimensionId}\" ${plan.target.layer}"
        return Component.translatable("skysmapexposer.edit.clear_up_regions_are", rule.what, rule.shape?.let { Ui.text("skysmapexposer.edit.border_used", it) } ?: "", plan.regions.size)
            .append(ChatButton.of(Ui.text("skysmapexposer.edit.clear"), command, Ui.text("skysmapexposer.edit.takes_off_your_map")))
    }

    /**
     * Starts clearing [kind] off the map shown, through the map's own [MapAdapter.startClear].
     * [previewed] is the dimension and layer the preview's button was for, which is cleared; if the
     * map can only clear the one it shows, and that is another now, nothing is. What to tell you.
     * The same on every map.
     */
    fun confirm(kind: Kind, box: MapBorder.Box?, previewed: Pair<String, Int>?): String {
        val map = MapMods.adapter ?: return Ui.text("skysmapexposer.chat.no_map_mod")
        val (plan, why) = plan(kind, box, map, previewed?.first)
        plan ?: return why!!
        val target = plan.target
        if (previewed != null) {
            mismatch(previewed.first, previewed.second, target.dimensionId, target.layer) { Ui.dimensionName(it) ?: it }?.let { return it }
        }
        if (plan.regions.isEmpty()) return plan.rule.nothing
        map.startClear(target, plan.rule, plan.regions)?.let { return it }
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
     * `confirm "<dimension>" <layer>`, as the button sends it, refuses if the map has moved on since.
     * `clear border <radius> [<centerX> <centerZ>]` gives the border by hand. The same on both maps.
     */
    fun command(): LiteralArgumentBuilder<FabricClientCommandSource> {
        fun box(context: CommandContext<FabricClientCommandSource>, centred: Boolean) = MapBorder.Box(
            IntegerArgumentType.getInteger(context, "radius"),
            if (centred) IntegerArgumentType.getInteger(context, "centerX") else 0,
            if (centred) IntegerArgumentType.getInteger(context, "centerZ") else 0,
        )
        fun show(context: CommandContext<FabricClientCommandSource>, kind: Kind, box: MapBorder.Box?): Int {
            context.source.sendFeedback(preview(kind, box))
            return 1
        }
        fun confirmNode(kind: Kind, box: (CommandContext<FabricClientCommandSource>) -> MapBorder.Box?) =
            ClientCommands.literal("confirm")
                .executes { Ui.reply(it, confirm(kind, box(it), null)) }
                .then(ClientCommands.argument("dimension", StringArgumentType.string())
                    .then(ClientCommands.argument("layer", IntegerArgumentType.integer()).executes {
                        val previewed = StringArgumentType.getString(it, "dimension") to IntegerArgumentType.getInteger(it, "layer")
                        Ui.reply(it, confirm(kind, box(it), previewed))
                    }))
        val clear = ClientCommands.literal("clear")
        for (kind in Kind.entries) {
            val node = ClientCommands.literal(kind.word)
                .executes { show(it, kind, null) }
                .then(confirmNode(kind) { null })
            if (kind == Kind.BORDER) {
                node.then(ClientCommands.argument("radius", IntegerArgumentType.integer(1))
                    .executes { show(it, kind, box(it, false)) }
                    .then(confirmNode(kind) { box(it, false) })
                    .then(ClientCommands.argument("centerX", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("centerZ", IntegerArgumentType.integer())
                            .executes { show(it, kind, box(it, true)) }
                            .then(confirmNode(kind) { box(it, true) }))))
            }
            clear.then(node)
        }
        return clear
    }
}
