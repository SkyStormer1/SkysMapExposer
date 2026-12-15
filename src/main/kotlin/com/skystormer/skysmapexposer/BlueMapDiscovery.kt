package com.skystormer.skysmapexposer

import com.google.common.net.HostAndPort
import com.skystormer.skysmapexposer.gui.ServerFields
import java.net.IDN
import java.net.URI

internal object BlueMapDiscovery {
    private val ports = listOf(8100, 25566, 25567, 443, 80, 8080, 8123)

    data class Found(val url: URI, val maps: Map<String, String>)

    /** The hostname the player joined, including IPv6 literals and internationalized domains. */
    fun hostOf(address: String): String? = runCatching {
        val parsed = HostAndPort.fromString(address.trim())
        val host = parsed.host
        if (':' in host) host else IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun candidates(address: String): List<URI> {
        val host = hostOf(address) ?: return emptyList()
        return ports.mapNotNull { port ->
            runCatching { URI(if (port == 443) "https" else "http", null, host, port, "/", null, null) }
                .getOrNull()?.takeIf { it.host != null }
        }
    }

    /** Checks the connected server's web-map endpoints off the client thread. */
    fun find(address: String): Found? = find(candidates(address))

    internal fun find(candidates: List<URI>): Found? {
        for (url in candidates) {
            if (Thread.currentThread().isInterrupted) return null
            val maps = runCatching {
                BlueMap(url.toString(), replyDeadlineMs = 1_500, bodyLimit = 256 * 1024, followRedirects = false).use {
                    it.discoverMaps()
                }
            }.getOrNull().orEmpty()
            val dimensions = listOf(Config.OVERWORLD, Config.NETHER, Config.END).mapNotNull { dimension ->
                ServerFields.guessMap(dimension, maps)?.let { dimension to it }
            }.toMap()
            if (dimensions.isNotEmpty()) return Found(url, dimensions)
        }
        return null
    }
}
