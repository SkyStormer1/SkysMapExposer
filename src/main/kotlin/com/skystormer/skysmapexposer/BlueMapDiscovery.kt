package com.skystormer.skysmapexposer

import com.google.common.net.HostAndPort
import com.google.common.net.InternetDomainName
import com.skystormer.skysmapexposer.gui.ServerFields
import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Looks for the BlueMap of the server you are on, when you ask it to ([SetupPrompt]). There is no
 * standard place for one, as hosts hand out whatever spare port they have, so the likeliest places
 * are tried first ([candidates]):
 *
 * 1. The links the server sends for the pause menu (Minecraft's Server Links), where a server can
 *    list its map.
 * 2. Ports next to the game port, as hosts usually hand out extra ports in a row.
 * 3. `map.` and `bluemap.` names beside the server's (`mc.example.com` → `map.example.com`), and
 *    `/map/` and `/bluemap/` on its own web address: a map behind a web server, without a port.
 *    Beside it only for a server named like one on its owner's domain ([parentOf]), not one on a
 *    host's, whose own site that would be.
 * 4. BlueMap's own default port, 8100, and Dynmap's, 8123, where BlueMap is sometimes put instead.
 *
 * A place counts only if it answers as BlueMap does, with maps that have tiles. Nothing is asked of
 * an address on your own computer or home network unless the game server is there too.
 */
internal object BlueMapDiscovery {

    data class Found(val url: URI, val maps: Map<String, String>)

    /** What is known of the server you are on: its [host] as typed, the [gamePort] it plays on, and the [links] it sent. */
    data class Where(val host: String, val gamePort: Int, val links: List<URI> = emptyList())

    /** The hostname the player joined, including IPv6 literals and internationalized domains. */
    fun hostOf(address: String): String? = runCatching {
        val parsed = HostAndPort.fromString(address.trim())
        val host = parsed.host
        if (':' in host) host else IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The game port typed in [address], or Minecraft's own when none is. */
    fun portOf(address: String): Int = runCatching { HostAndPort.fromString(address.trim()).getPortOrDefault(DEFAULT_GAME_PORT) }
        .getOrDefault(DEFAULT_GAME_PORT)

    /** The places to look, likeliest first, without repeats. */
    fun candidates(where: Where): List<URI> {
        val host = where.host
        val out = LinkedHashSet<URI>()
        fun add(scheme: String, host: String, port: Int, path: String = "/") {
            runCatching { URI(scheme, null, host, port, path, null, null) }.getOrNull()?.takeIf { it.host != null }?.let(out::add)
        }
        // 1. The server's own links, as given and at their site's root.
        for (link in where.links.take(MAX_LINKS)) {
            val scheme = link.scheme?.lowercase()
            if (scheme != "http" && scheme != "https" || link.host == null || link.userInfo != null) continue
            val path = link.rawPath?.takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" } ?: "/"
            add(scheme, link.host, link.port, path)
            if (path != "/") add(scheme, link.host, link.port)
        }
        // 2. Ports next to the game port.
        for (step in 1..NEAR_PORTS) {
            for (port in intArrayOf(where.gamePort + step, where.gamePort - step)) if (port in 1..65535) add("http", host, port)
        }
        // 3. Map names beside the server's, and map paths on its web address.
        if (!isIpLiteral(host)) {
            val labels = host.split('.')
            val bases = listOfNotNull(parentOf(host), host.takeIf { labels.size >= 2 })
            for (base in bases) {
                for (name in MAP_NAMES) {
                    add("https", "$name.$base", -1)
                    add("http", "$name.$base", -1)
                }
            }
            for (base in bases) for (name in MAP_NAMES) add("https", base, -1, "/$name/")
        }
        // 4. The usual ports.
        for (port in DEFAULT_PORTS) add("http", host, port)
        return out.toList()
    }

    /**
     * Looks through [candidates] a few at a time, giving up after [deadlineMs], and returns the
     * likeliest that answers as BlueMap. Unless [allowPrivate], places on a private address are
     * skipped. Blocking; call it off the client thread.
     */
    fun find(candidates: List<URI>, allowPrivate: Boolean, deadlineMs: Long = DEADLINE_MS): Found? {
        val pool = Executors.newFixedThreadPool(PARALLEL) { work -> Thread(work, "SkysMapExposer find BlueMap").apply { isDaemon = true } }
        try {
            val asked: List<Future<Found?>> = candidates.map { url ->
                pool.submit<Found?> { if (!allowPrivate && isPrivate(url.host)) null else find(listOf(url)) }
            }
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs)
            // In order of likeliness: the first that answers wins, even if a less likely one answered sooner.
            for (answer in asked) {
                val left = until - System.nanoTime()
                if (left <= 0 || Thread.currentThread().isInterrupted) return null
                val found = try {
                    answer.get(left, TimeUnit.NANOSECONDS)
                } catch (e: ExecutionException) {
                    null
                } catch (e: TimeoutException) {
                    return null
                }
                if (found != null) return found
            }
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    /** Asks each of [candidates] in turn and returns the first that answers as BlueMap. Blocking. */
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

    /** Whether [host] is (or resolves to) this computer or a private network. True if it cannot be looked up. Blocking. */
    fun isPrivate(host: String?): Boolean {
        if (host.isNullOrBlank()) return true
        val addresses = runCatching { InetAddress.getAllByName(host.removePrefix("[").removeSuffix("]")) }.getOrNull() ?: return true
        return addresses.any(::isPrivate)
    }

    /** Whether [address] is this computer or on a private network. */
    fun isPrivate(address: InetAddress): Boolean =
        address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isAnyLocalAddress ||
            // IPv6 unique local addresses, fc00::/7, which Java does not count as site local.
            (address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC)

    /**
     * The domain above [host] whose `map.` and `bluemap.` names, and `/map/` path, are worth asking
     * about: only for a name like `mc.example.com` or `play.example.co.uk`, the usual way an owner
     * names a server on their own domain. A host's name for a customer's server
     * (`someserver.host.net`, `node-12.host.net`) gets none, as what is above it is the host's own
     * site. Nor does a parent that the public suffix list counts as shared between owners (`co.uk`,
     * and many hosts' own domains, which the list also names).
     */
    fun parentOf(host: String): String? {
        val labels = host.lowercase().split('.')
        if (labels.size < 3 || !SERVER_LABEL.matches(labels[0])) return null
        val parent = labels.drop(1).joinToString(".")
        val domain = runCatching { InternetDomainName.from(parent) }.getOrNull() ?: return null
        // At or below the domain one owner has: not a public suffix itself.
        return parent.takeIf { domain.isUnderPublicSuffix }
    }

    private fun isIpLiteral(host: String): Boolean = ':' in host || host.all { it.isDigit() || it == '.' }

    private const val DEFAULT_GAME_PORT = 25565
    private const val NEAR_PORTS = 5
    private const val MAX_LINKS = 8
    private const val PARALLEL = 8
    private const val DEADLINE_MS = 15_000L
    private val MAP_NAMES = listOf("map", "bluemap")
    /** First labels owners give a game server on their own domain: `mc`, `play2`, `smp`. */
    private val SERVER_LABEL = Regex("(mc|play|minecraft|server|srv|game|smp|survival|join|hub|java|mcserver)[0-9]?")
    private val DEFAULT_PORTS = listOf(8100, 8123)
}
