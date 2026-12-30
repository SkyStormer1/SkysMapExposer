package com.skystormer.skysmapexposer

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.tree.ArgumentCommandNode
import com.mojang.brigadier.tree.CommandNode
import com.skystormer.skysmapexposer.download.DownloadOffer
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Every `/mapexposer` command there is, so that none is lost or renamed by accident: chat buttons, notes and players' own habits go by them. */
class CommandTreeTest {

    companion object {
        /** The whole command, with what every map mod has. Xaero's own `debug regions` is not in it. */
        fun whole(): CommandNode<FabricClientCommandSource> = Commands.tree(null)
            .then(DownloadOffer.command())
            .then(ClearRules.command())
            .then(SharedTerrain.command { _, _ -> error("not run") })
            .build()
    }

    /** An argument with its type, and `?` where it suggests something of its own. */
    private fun word(node: CommandNode<*>): String {
        if (node !is ArgumentCommandNode<*, *>) return node.name
        val type = (node.type as? StringArgumentType)?.type?.name?.lowercase() ?: node.type.toString()
        return "<${node.name}: $type${if (node.customSuggestions != null) "?" else ""}>"
    }

    /** What can be typed after [node], a line each; words that can be followed by the same are on one, as `a|b`. */
    private fun after(node: CommandNode<*>): List<String> {
        val after = node.children.sortedBy(::word).groupBy({ child -> after(child) }, ::word)
        return (if (node.command == null) emptyList() else listOf("")) +
            after.flatMap { (rest, words) -> rest.map { "${words.joinToString("|")} $it".trim() } }
    }

    @Test
    fun `every command is still there, under its own name`() {
        assertEquals(EXPECTED.trimIndent().trim(), after(whole()).joinToString("\n") { "/mapexposer $it".trim() })
    }
}

private const val EXPECTED = """
/mapexposer
/mapexposer backup|off|on|players|reload|skipped
/mapexposer backups
/mapexposer backups limit none|yes
/mapexposer biome
/mapexposer biome <biome: greedy_phrase?>|clear
/mapexposer cavenotice off|on
/mapexposer chatpos <id: integer(0)>
/mapexposer chatpos <id: integer(0)> save|temp
/mapexposer clear border
/mapexposer clear border <radius: integer(1)>
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()>
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> confirm
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> confirm <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none <map: single_word>
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> with all|explored|none
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> with all|explored|none <dimension: quotable_phrase>
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> with all|explored|none <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear border <radius: integer(1)> <centerX: integer()> <centerZ: integer()> with all|explored|none <dimension: quotable_phrase> <layer: integer()> <map: single_word>
/mapexposer clear border <radius: integer(1)> confirm
/mapexposer clear border <radius: integer(1)> confirm <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear border <radius: integer(1)> confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none
/mapexposer clear border <radius: integer(1)> confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none <map: single_word>
/mapexposer clear border <radius: integer(1)> with all|explored|none
/mapexposer clear border <radius: integer(1)> with all|explored|none <dimension: quotable_phrase>
/mapexposer clear border <radius: integer(1)> with all|explored|none <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear border <radius: integer(1)> with all|explored|none <dimension: quotable_phrase> <layer: integer()> <map: single_word>
/mapexposer clear border confirm
/mapexposer clear border confirm <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear border confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none
/mapexposer clear border confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none <map: single_word>
/mapexposer clear border with all|explored|none
/mapexposer clear border with all|explored|none <dimension: quotable_phrase>
/mapexposer clear border with all|explored|none <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear border with all|explored|none <dimension: quotable_phrase> <layer: integer()> <map: single_word>
/mapexposer clear oldseason
/mapexposer clear oldseason confirm
/mapexposer clear oldseason confirm <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear oldseason confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none
/mapexposer clear oldseason confirm <dimension: quotable_phrase> <layer: integer()> all|explored|none <map: single_word>
/mapexposer clear oldseason with all|explored|none
/mapexposer clear oldseason with all|explored|none <dimension: quotable_phrase>
/mapexposer clear oldseason with all|explored|none <dimension: quotable_phrase> <layer: integer()>
/mapexposer clear oldseason with all|explored|none <dimension: quotable_phrase> <layer: integer()> <map: single_word>
/mapexposer download all|cancel|unexplored
/mapexposer download area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()>
/mapexposer download area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()> all
/mapexposer download go|no <question: integer()>
/mapexposer download in <dimension: quotable_phrase> all|unexplored
/mapexposer download in <dimension: quotable_phrase> area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()>
/mapexposer download in <dimension: quotable_phrase> area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()> all
/mapexposer download in <dimension: quotable_phrase> region <x: integer()> <z: integer()>
/mapexposer download in <dimension: quotable_phrase> region <x: integer()> <z: integer()> all
/mapexposer download offer all|explored|none
/mapexposer download region <x: integer()> <z: integer()>
/mapexposer download region <x: integer()> <z: integer()> all
/mapexposer download with all|explored|none all|unexplored
/mapexposer download with all|explored|none area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()>
/mapexposer download with all|explored|none area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()> all
/mapexposer download with all|explored|none in <dimension: quotable_phrase> all|unexplored
/mapexposer download with all|explored|none in <dimension: quotable_phrase> area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()>
/mapexposer download with all|explored|none in <dimension: quotable_phrase> area <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()> all
/mapexposer download with all|explored|none in <dimension: quotable_phrase> region <x: integer()> <z: integer()>
/mapexposer download with all|explored|none in <dimension: quotable_phrase> region <x: integer()> <z: integer()> all
/mapexposer download with all|explored|none question <question: integer()>
/mapexposer download with all|explored|none region <x: integer()> <z: integer()>
/mapexposer download with all|explored|none region <x: integer()> <z: integer()> all
/mapexposer ping
/mapexposer ping <x: integer()> <z: integer()>
/mapexposer pingto
/mapexposer pingto add|remove <player: single_word?>
/mapexposer prepare
/mapexposer prepare cancel
/mapexposer redo|undo
/mapexposer redo|undo confirm
/mapexposer redo|undo confirm <what: greedy_phrase>
/mapexposer refresh
/mapexposer refresh all|cancel
/mapexposer restore
/mapexposer restore <name: quotable_phrase?>
/mapexposer restore <name: quotable_phrase?> confirm
/mapexposer season
/mapexposer season remove
/mapexposer season set <time: greedy_phrase>
/mapexposer setup
/mapexposer setup find|link|notworld|same <offer: single_word>
/mapexposer setup off
/mapexposer setup off <offer: single_word>
/mapexposer share <player: single_word?> waypoints
/mapexposer share cancel
/mapexposer shared <id: integer(0)> all|blank
/mapexposer shared <id: integer(0)> all|blank confirm
/mapexposer shared <id: integer(0)> waypoints
/mapexposer shared <id: integer(0)> with all|explored|none
/mapexposer stale <days: double(0.0, 3650.0)>
/mapexposer surface <dimension: greedy_phrase>
/mapexposer terrain cancel
/mapexposer terrain open <file: greedy_phrase?>
/mapexposer terrain save <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()>
/mapexposer terrain save <x1: integer()> <z1: integer()> <x2: integer()> <z2: integer()> confirm
/mapexposer terrain save all
/mapexposer terrain save all confirm
/mapexposer trust
/mapexposer trust <player: single_word?>
/mapexposer untrust <player: single_word?>
/mapexposer voxy
/mapexposer voxy off|on
/mapexposer voxy radius <blocks: integer(250, 10000)>|full
/mapexposer worldmap
/mapexposer worldmap off|on
"""
