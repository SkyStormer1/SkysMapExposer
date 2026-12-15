package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.BlueMapDiscovery
import java.net.URI

/**
 * What the settings screen works out from what is typed, with nothing on screen: a server's
 * addresses, a BlueMap address given as just a port, which BlueMap map is which dimension's, and
 * a number of days as it is shown. Kept apart from [ConfigScreen] so it can be tested on its own.
 */
internal object ServerFields {
    /** A server's addresses as typed, one box with commas between them, each trimmed and none empty. */
    fun splitAddresses(text: String): List<String> =
        text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * [typed] as a BlueMap address: just a port ("25464" or ":25464") becomes
     * `http://<the server's first address>:<port>/`, as BlueMap usually runs on the same machine as
     * the game; anything else is left as typed.
     */
    fun withPort(typed: String, addresses: String): String {
        val port = Regex(""":?(\d{1,5})""").matchEntire(typed.trim())?.groupValues?.get(1)?.toInt() ?: return typed
        if (port !in 1..65535) return typed
        val host = splitAddresses(addresses).firstOrNull()?.let(BlueMapDiscovery::hostOf) ?: return typed
        return runCatching { URI("http", null, host, port, "/", null, null).toString() }.getOrDefault(typed)
    }

    /**
     * The map of [maps] (id, name) for [dimension]: one named for the Nether or the End, and for the
     * Overworld "world" or "overworld", else the first that is neither of the others.
     */
    fun guessMap(dimension: String, maps: List<Pair<String, String>>): String? {
        fun hasWord(map: Pair<String, String>, word: Regex) = word.containsMatchIn(map.first + " " + map.second)
        val nether = maps.filter { hasWord(it, NETHER_WORD) }
        val end = maps.filter { it !in nether && hasWord(it, END_WORD) }
        val overworld = maps.filter { it !in nether && it !in end }
        return when (dimension) {
            Config.NETHER -> (nether.firstOrNull { NETHER_ID.containsMatchIn(it.first) }
                ?: nether.firstOrNull { NETHER_WORD.containsMatchIn(it.first) } ?: nether.firstOrNull())?.first
            Config.END -> (end.firstOrNull { END_ID.containsMatchIn(it.first) }
                ?: end.firstOrNull { END_WORD.containsMatchIn(it.first) } ?: end.firstOrNull())?.first
            else -> (overworld.firstOrNull { it.first.equals("world", true) || it.first.equals("overworld", true) }
                ?: overworld.firstOrNull { hasWord(it, OVERWORLD_WORD) } ?: overworld.firstOrNull())?.first
        }
    }

    private val NETHER_WORD = Regex("(?<![a-z0-9])(?:nether|dim-1)(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val END_WORD = Regex("(?<![a-z0-9])(?:end|dim1)(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val OVERWORLD_WORD = Regex("(?<![a-z])overworld(?![a-z])", RegexOption.IGNORE_CASE)
    private val NETHER_ID = Regex("(?:^|[_-])(?:nether|dim-1)$", RegexOption.IGNORE_CASE)
    private val END_ID = Regex("(?:^|[_-])(?:end|dim1)$", RegexOption.IGNORE_CASE)

    /** A number of days as the box shows it: whole days without ".0". */
    fun formatDays(days: Double): String =
        if (days == Math.floor(days)) days.toLong().toString() else days.toString()
}
