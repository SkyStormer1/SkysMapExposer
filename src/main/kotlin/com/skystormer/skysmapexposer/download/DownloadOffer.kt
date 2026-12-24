package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.backups.BackUpChoice
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.network.chat.Component

/**
 * Downloading BlueMap into your map from its right-click menu, the same on Xaero's and JourneyMap's:
 * "Download BlueMap…" closes the map and asks in chat ([offer]), where the buttons run the
 * `download` command ([command]), which hands the job to the map installed ([MapAdapter.download]).
 * Each choice comes as "only where your map has nothing" and "over your own map too".
 */
object DownloadOffer {

    /**
     * Asks in chat what to download, after a right-click at block ([x], [z]) of [dimension]'s map
     * (null for the one shown): [picked], the chunks dragged over, when there are any, else the
     * 512-block region there ([region] says which); or everything. The buttons name [dimension], as
     * the map that was clicked on may be closed by then and show another (JourneyMap's goes back to yours).
     */
    fun offer(x: Int, z: Int, picked: ShareFormat.Area?, dimension: String?, region: String = Ui.text("skysmapexposer.chat.512_block_region_you")) {
        Ui.open(null)
        again = { what -> ask(x, z, picked, dimension, region, what) }
        ask(x, z, picked, dimension, region, Config.backUpBefore)
    }

    /** Offers the same once more, with another backup. Client thread. */
    private var again: ((Config.BackUp) -> Unit)? = null

    private fun ask(x: Int, z: Int, picked: ShareFormat.Area?, dimension: String?, region: String, what: Config.BackUp) {
        val download = "/mapexposer download with ${what.word}" + (dimension?.let { " in \"$it\"" } ?: "")
        val here = if (picked != null) {
            val blocks = "${picked.left * 16} ${picked.top * 16} ${picked.right * 16 + 15} ${picked.bottom * 16 + 15}"
            val size = Ui.text("skysmapexposer.chat.chunks_you_picked", picked.width, picked.height)
            ChatButton.of(Ui.text("skysmapexposer.chat.picked_area_unexplored"), "$download area $blocks", Ui.text("skysmapexposer.chat.only_where_your_map", size))
                .copy().append(" ")
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.picked_area"), "$download area $blocks all", Ui.text("skysmapexposer.chat.all_over_your_own", size)))
        } else {
            ChatButton.of(Ui.text("skysmapexposer.chat.this_region_unexplored"), "$download region $x $z", Ui.text("skysmapexposer.chat.only_where_your_map", region))
                .copy().append(" ")
                .append(ChatButton.of(Ui.text("skysmapexposer.chat.this_region"), "$download region $x $z all", Ui.text("skysmapexposer.chat.all_over_your_own", region)))
        }
        val message = Component.translatable("skysmapexposer.chat.download_bluemap_into_your")
            .append(here)
            .append(" ")
            .append(ChatButton.of(Ui.text("skysmapexposer.chat.everything_unexplored"), "$download unexplored", everythingTip("skysmapexposer.chat.download_unexplored_tip")))
            .append(" ")
            .append(ChatButton.of(Ui.text("skysmapexposer.chat.everything"), "$download all", everythingTip("skysmapexposer.chat.everywhere_bluemap_has_map")))
            // How much room it takes is only known once one of them is chosen.
            .append("\n").append(BackUpChoice.line(what, null) { "/mapexposer download offer ${it.word}" })
        Ui.tell(message)
    }

    private fun everythingTip(key: String): String {
        val text = Ui.text(key)
        return if (Config.downloadQuality != Config.DownloadQuality.STANDARD) Ui.text("skysmapexposer.chat.download_detailed_full_tip", text) else text
    }

    /**
     * `download all|unexplored`, `download region <x> <z> [all]`, `download area <x1> <z1> <x2> <z2> [all]`
     * and `download cancel`; without `all`, only where your map has nothing. After `in "<dimension>"`,
     * as [offer]'s buttons send it, for that dimension's map rather than the one shown. After `with explored|all|none`,
     * that is what is backed up first, rather than what the settings say.
     */
    fun command(): LiteralArgumentBuilder<FabricClientCommandSource> {
        val download = ClientCommands.literal("download")
        addChoices(download, null)
        val with = ClientCommands.literal("with")
        val offer = ClientCommands.literal("offer")
        for (what in Config.BackUp.entries) {
            val node = ClientCommands.literal(what.word)
            addChoices(node, what)
            // The buttons under a job's question.
            node.then(ClientCommands.literal("question").then(ClientCommands.argument("question", IntegerArgumentType.integer()).executes {
                val asking = asked(it) ?: return@executes Ui.reply(it, Ui.text("skysmapexposer.download.nothing_asked"))
                asking.backUp = what
                asking.changedChoice = true
                1
            }))
            with.then(node)
            offer.then(ClientCommands.literal(what.word).executes {
                val offer = again ?: return@executes Ui.reply(it, Ui.text("skysmapexposer.download.nothing_asked"))
                offer(what)
                1
            })
        }
        return download.then(with).then(offer)
            // The answer to a job's question in chat ([RegionJob.checkBeforeWriting]).
            // Each with the question's number, so an old button in chat answers nothing else.
            .then(ClientCommands.literal("go").then(ClientCommands.argument("question", IntegerArgumentType.integer()).executes {
                val asking = asked(it)
                if (asking != null) asking.goAhead = true
                Ui.reply(it, asking?.words?.going ?: Ui.text("skysmapexposer.download.nothing_asked"))
            }))
            .then(ClientCommands.literal("no").then(ClientCommands.argument("question", IntegerArgumentType.integer()).executes {
                val asking = asked(it)
                asking?.decline()
                Ui.reply(it, asking?.words?.stopped ?: Ui.text("skysmapexposer.download.nothing_asked"))
            }))
            .then(ClientCommands.literal("cancel").executes {
                Ui.reply(it, if (RegionJob.cancelRunning()) Ui.text("skysmapexposer.common.stopping_after_region") else Ui.text("skysmapexposer.chat.nothing_being_written_into"))
            })
    }

    /** `all`, `unexplored`, `region` and `area` under [root], and `in "<dimension>"` with the same, for a download that backs up [what]; null for what the settings say. */
    private fun addChoices(root: LiteralArgumentBuilder<FabricClientCommandSource>, what: Config.BackUp?) {
        val inDimension = ClientCommands.argument("dimension", StringArgumentType.string())
        val choices: List<Pair<ArgumentBuilder<FabricClientCommandSource, *>, (CommandContext<FabricClientCommandSource>) -> String?>> =
            listOf(root to { _ -> null }, inDimension to { c -> StringArgumentType.getString(c, "dimension") })
        for ((node, dimension) in choices) {
            fun start(context: CommandContext<FabricClientCommandSource>, unexploredOnly: Boolean, area: ShareFormat.Area?): Int =
                Ui.reply(context, RegionJob.with(what) { MapMods.adapter?.download(unexploredOnly, area, dimension(context)) } ?: Ui.text("skysmapexposer.chat.no_map_mod_download"))
            node.then(ClientCommands.literal("all").executes { start(it, false, null) })
                .then(ClientCommands.literal("unexplored").executes { start(it, true, null) })
                .then(ClientCommands.literal("region").then(
                    ClientCommands.argument("x", IntegerArgumentType.integer()).then(
                        ClientCommands.argument("z", IntegerArgumentType.integer())
                            .executes { start(it, true, regionOf(it)) }
                            .then(ClientCommands.literal("all").executes { start(it, false, regionOf(it)) })
                    )
                ))
                // The chunks between two block positions: the area picked on the map.
                .then(ClientCommands.literal("area").then(ClientCommands.argument("x1", IntegerArgumentType.integer())
                    .then(ClientCommands.argument("z1", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("x2", IntegerArgumentType.integer())
                            .then(ClientCommands.argument("z2", IntegerArgumentType.integer())
                                .executes { start(it, true, SharedTerrain.areaOf(it)) }
                                .then(ClientCommands.literal("all").executes { start(it, false, SharedTerrain.areaOf(it)) }))))))
        }
        root.then(ClientCommands.literal("in").then(inDimension))
    }

    /** The job waiting for an answer to the question named by the command's `question`; null if none is. */
    private fun asked(context: CommandContext<FabricClientCommandSource>): RegionJob<*>? =
        RegionJob.asking?.takeIf { it.questionId == IntegerArgumentType.getInteger(context, "question") }

    /** The chunks of the 512-block region holding the block given as `x` and `z`. */
    private fun regionOf(context: CommandContext<FabricClientCommandSource>): ShareFormat.Area {
        val rx = Math.floorDiv(IntegerArgumentType.getInteger(context, "x"), BlueMapPicture.REGION)
        val rz = Math.floorDiv(IntegerArgumentType.getInteger(context, "z"), BlueMapPicture.REGION)
        return ShareFormat.Area(rx * 32, rz * 32, rx * 32 + 31, rz * 32 + 31)
    }
}
