package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config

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
        val host = splitAddresses(addresses).firstOrNull()?.substringBefore(':')?.takeIf { it.isNotBlank() } ?: return typed
        return "http://$host:$port/"
    }

    /**
     * The map of [maps] (id, name) for [dimension]: one named for the Nether or the End, and for the
     * Overworld "world" or "overworld", else the first that is neither of the others.
     */
    fun guessMap(dimension: String, maps: List<Pair<String, String>>): String? {
        fun words(map: Pair<String, String>) = (map.first + " " + map.second).lowercase().replace('_', ' ').replace('-', ' ')
        fun nether(map: Pair<String, String>) = "nether" in words(map)
        fun end(map: Pair<String, String>) = Regex("""\bend\b""").containsMatchIn(words(map))
        return when (dimension) {
            Config.NETHER -> maps.firstOrNull(::nether)?.first
            Config.END -> maps.firstOrNull { end(it) && !nether(it) }?.first
            else -> (maps.firstOrNull { it.first.lowercase() in setOf("world", "overworld") }
                ?: maps.firstOrNull { !nether(it) && !end(it) })?.first
        }
    }

    /** A number of days as the box shows it: whole days without ".0". */
    fun formatDays(days: Double): String =
        if (days == Math.floor(days)) days.toLong().toString() else days.toString()
}
