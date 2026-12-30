package com.skystormer.skysmapexposer

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.builder.RequiredArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource

// Parts that more than one `/mapexposer` command is put together from ([Commands]).

/** A command as it was typed. */
internal typealias Typed = CommandContext<FabricClientCommandSource>

/** The whole number given as [name]. */
internal fun Typed.int(name: String): Int = IntegerArgumentType.getInteger(this, name)

/** The text given as [name]. */
internal fun Typed.string(name: String): String = StringArgumentType.getString(this, name)

/** `on` and `off` after this, which [set] is told. */
internal fun <T : ArgumentBuilder<FabricClientCommandSource, T>> T.onOff(set: (Typed, Boolean) -> Int): T =
    then(ClientCommands.literal("on").executes { set(it, true) }).then(ClientCommands.literal("off").executes { set(it, false) })

/** Runs [run] for this, and for the same with `confirm` after it, which it is told. */
internal fun <T : ArgumentBuilder<FabricClientCommandSource, T>> T.orConfirmed(run: (Typed, Boolean) -> Int): T =
    executes { run(it, false) }.then(ClientCommands.literal("confirm").executes { run(it, true) })

/** As [orConfirmed], with what the `confirm` is for after that if it is given, as chat buttons do: an older one is then no yes to another question. */
internal fun <T : ArgumentBuilder<FabricClientCommandSource, T>> T.orConfirmedFor(run: (Typed, Boolean, String?) -> Int): T =
    executes { run(it, false, null) }.then(
        ClientCommands.literal("confirm").executes { run(it, true, null) }
            .then(ClientCommands.argument("what", StringArgumentType.greedyString()).executes { run(it, true, it.string("what")) }),
    )

/** A word for each choice of what is backed up first after this, finished by [each]. */
internal fun <T : ArgumentBuilder<FabricClientCommandSource, T>> T.eachBackUp(each: LiteralArgumentBuilder<FabricClientCommandSource>.(Config.BackUp) -> Unit): T {
    for (what in Config.BackUp.entries) then(ClientCommands.literal(what.word).apply { each(what) })
    return this
}

/** Suggests, for an argument being typed, what [names] gives at the time. */
internal fun suggesting(names: () -> List<String>) = SuggestionProvider<FabricClientCommandSource> { _, builder ->
    names().forEach(builder::suggest)
    builder.buildFuture()
}

/** The argument `player`, suggesting [names]. */
internal fun playerArgument(names: () -> List<String>): RequiredArgumentBuilder<FabricClientCommandSource, String> =
    ClientCommands.argument("player", StringArgumentType.word()).suggests(suggesting(names))

/** A block position: the arguments [x] and [z], the second finished by [last]. */
internal fun blockArguments(
    x: String, z: String, last: RequiredArgumentBuilder<FabricClientCommandSource, Int>.() -> Unit,
): RequiredArgumentBuilder<FabricClientCommandSource, Int> =
    ClientCommands.argument(x, IntegerArgumentType.integer()).then(ClientCommands.argument(z, IntegerArgumentType.integer()).apply(last))

/** Two block positions, `x1 z1 x2 z2`, the last finished by [last]; [com.skystormer.skysmapexposer.sharing.SharedTerrain.areaOf] reads them. */
internal fun areaArguments(last: RequiredArgumentBuilder<FabricClientCommandSource, Int>.() -> Unit): RequiredArgumentBuilder<FabricClientCommandSource, Int> =
    blockArguments("x1", "z1") { then(blockArguments("x2", "z2", last)) }
