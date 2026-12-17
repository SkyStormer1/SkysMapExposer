package com.skystormer.skysmapexposer

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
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
    /** The season start, in [Clock] minutes; [NO_SEASON] for none. */
    val seasonStart: Int,
    /**
     * Chunks a download's Standard pass just wrote ([alsoOld]), which its Detailed pass writes over
     * like old ones; a chunk you mapped yourself is never among them.
     */
    private val fresh: Set<Long> = emptySet(),
) {
    private val freshRegions: Set<Long> = fresh.mapTo(HashSet()) { packXZ((it shr 32).toInt() shr 5, it.toInt() shr 5) }

    // Also asked from Map Sync's readers off the client thread.
    private val regionMinutes = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /** Whether chunk ([chunkX], [chunkZ]) was last mapped before [seasonStart]. */
    fun isOld(chunkX: Int, chunkZ: Int): Boolean {
        if (fresh.isNotEmpty() && packXZ(chunkX, chunkZ) in fresh) return true
        if (seasonStart == NO_SEASON) return false
        val seen = visits.lastSeen(dimensionId, chunkX, chunkZ)
        if (seen != 0) return seen < seasonStart
        val region = regionMinute(chunkX shr 5, chunkZ shr 5)
        return region != 0 && region < seasonStart
    }

    /**
     * Whether region ([regionX], [regionZ]) may hold chunks from before [seasonStart]: its file
     * is older, or a chunk in it was last seen before then.
     */
    fun mayHoldOld(regionX: Int, regionZ: Int): Boolean {
        if (freshRegions.isNotEmpty() && packXZ(regionX, regionZ) in freshRegions) return true
        if (seasonStart == NO_SEASON) return false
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

    /** These dates, with [chunks] (packed chunk x, z) counting as old too. */
    fun alsoOld(chunks: Set<Long>): MapAge = MapAge(visits, dimensionId, regionFile, seasonStart, fresh + chunks)

    companion object {
        private const val NO_SEASON = Int.MIN_VALUE

        /** No season dates for [dimensionId], for [alsoOld] to add to; null when this server is not set up. */
        fun none(dimensionId: String): MapAge? =
            Session.current?.let { MapAge(it.visits, dimensionId, { _, _ -> Path.of("") }, NO_SEASON) }

        /**
         * Season dates for [dimensionId], whose map keeps region (x, z) in [regionFile]; null when no
         * "Cover map before" date is set for it, or this server is not set up.
         */
        fun of(dimensionId: String, regionFile: (Int, Int) -> Path): MapAge? {
            val session = Session.current ?: return null
            val start = session.server.coverBefore[dimensionId]?.let(Clock::minutesOf) ?: return null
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

    /** The command a preview's [Clear] button runs: for this map, so it refuses once the map shows another. */
    fun confirmCommand(kind: Kind, box: MapBorder.Box?, dimensionId: String, layer: Int): String =
        "/mapexposer clear ${kind.word}${box?.let { " " + it.words } ?: ""} confirm \"$dimensionId\" $layer"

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
        fun preview(context: CommandContext<FabricClientCommandSource>, kind: Kind, box: MapBorder.Box?): Int {
            MapMods.adapter?.let { context.source.sendFeedback(it.clearPreview(kind, box)) }
            return 1
        }
        fun confirm(kind: Kind, box: (CommandContext<FabricClientCommandSource>) -> MapBorder.Box?) =
            ClientCommands.literal("confirm")
                .executes { Ui.reply(it, MapMods.adapter?.clear(kind, box(it), null) ?: Ui.text("skysmapexposer.chat.no_map_mod")) }
                .then(ClientCommands.argument("dimension", StringArgumentType.string())
                    .then(ClientCommands.argument("layer", IntegerArgumentType.integer()).executes {
                        val previewed = StringArgumentType.getString(it, "dimension") to IntegerArgumentType.getInteger(it, "layer")
                        Ui.reply(it, MapMods.adapter?.clear(kind, box(it), previewed) ?: Ui.text("skysmapexposer.chat.no_map_mod"))
                    }))
        val clear = ClientCommands.literal("clear")
        for (kind in Kind.entries) {
            val node = ClientCommands.literal(kind.word)
                .executes { preview(it, kind, null) }
                .then(confirm(kind) { null })
            if (kind == Kind.BORDER) {
                node.then(ClientCommands.argument("radius", IntegerArgumentType.integer(1))
                    .executes { preview(it, kind, box(it, false)) }
                    .then(confirm(kind) { box(it, false) })
                    .then(ClientCommands.argument("centerX", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("centerZ", IntegerArgumentType.integer())
                            .executes { preview(it, kind, box(it, true)) }
                            .then(confirm(kind) { box(it, true) }))))
            }
            clear.then(node)
        }
        return clear
    }
}
