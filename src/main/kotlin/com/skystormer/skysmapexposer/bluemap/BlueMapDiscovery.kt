package com.skystormer.skysmapexposer.bluemap

import com.skystormer.skysmapexposer.Config
import com.google.common.net.HostAndPort
import com.google.common.net.InternetDomainName
import com.skystormer.skysmapexposer.gui.ServerFields
import java.net.IDN
import java.net.Inet4Address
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
 * 2. Ports next to the game port, as hosts usually hand out extra ports in a row: on the name you
 *    typed and, where that name does not lead there itself (an SRV record sent the game on), on
 *    the address the game is connected to ([Where.connectedTo]).
 * 3. `map.` and `bluemap.` names beside the server's (`mc.example.com` → `map.example.com`), and
 *    `/map/` and `/bluemap/` on its own web address: a map behind a web server, without a port.
 *    Beside it only for a server named like one on its owner's domain ([parentOf]), not one on a
 *    host's, whose own site that would be. For a server joined by its IP address, the name its
 *    owner gave that address, where they gave it one ([ownName]).
 * 4. BlueMap's own default port, 8100, and Dynmap's, 8123, where BlueMap is sometimes put instead.
 *
 * A place counts only if it answers as BlueMap does, with maps that have tiles. A place whose name
 * looks up to your own computer or a private network ([isPrivate]) is skipped unless the game
 * server is there too, and no redirect is followed. The name is looked up once for that check and
 * again by the request itself, so a name whose answer changes in between (DNS rebinding) could
 * still reach such an address: all it is sent is a plain GET for BlueMap's settings, without
 * anything of yours, and a reply counts only if it is BlueMap's.
 */
internal object BlueMapDiscovery {

    data class Found(val url: URI, val maps: Map<String, String>)

    /**
     * What is known of the server you are on: its [host] as typed, the [gamePort] it plays on, and
     * the [links] it sent. [connectedTo]: the address the game is on, where [host] does not lead
     * there itself. [ownName]: for a [host] that is an IP address, the name its owner gave it.
     */
    data class Where(
        val host: String, val gamePort: Int, val links: List<URI> = emptyList(),
        val connectedTo: String? = null, val ownName: String? = null,
    )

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
            // Not the escaped one: [add] escapes it.
            val path = link.path?.takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" } ?: "/"
            add(scheme, link.host, link.port, path)
            if (path != "/") add(scheme, link.host, link.port)
        }
        val hosts = listOfNotNull(host, where.connectedTo?.takeUnless { it.equals(host, ignoreCase = true) })
        // 2. Ports next to the game port.
        for (on in hosts) for (step in 1..NEAR_PORTS) {
            for (port in intArrayOf(where.gamePort + step, where.gamePort - step)) if (port in 1..65535) add("http", on, port)
        }
        // 3. Map names beside the server's, and map paths on its web address.
        val named = if (!isIpLiteral(host)) host else where.ownName?.takeIf { parentOf(it) != null }
        if (named != null) {
            val labels = named.split('.')
            val bases = listOfNotNull(parentOf(named), named.takeIf { labels.size >= 2 })
            for (base in bases) {
                for (name in MAP_NAMES) {
                    add("https", "$name.$base", -1)
                    add("http", "$name.$base", -1)
                }
            }
            for (base in bases) for (name in MAP_NAMES) add("https", base, -1, "/$name/")
        }
        // 4. The usual ports.
        for (on in hosts) for (port in DEFAULT_PORTS) add("http", on, port)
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
            val dimensions = Config.DIMENSIONS.mapNotNull { dimension ->
                ServerFields.guessMap(dimension, maps)?.let { dimension to it }
            }.toMap()
            if (dimensions.isNotEmpty()) return Found(url, dimensions)
        }
        return null
    }

    /**
     * Whether [found] lists player [uuid] online, as its live player lists show them: true if one of
     * its maps does; false if it shares a list and none does (on shared hosting, the BlueMap next
     * door may be another customer's); null if it shares none, or did not say within [deadlineMs],
     * so nothing can be told. Blocking.
     */
    fun listsPlayer(found: Found, uuid: java.util.UUID, deadlineMs: Long = LIST_DEADLINE_MS): Boolean? {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs)
        var shared = false
        // Each reply too, settings.json included, must come by then: a slow one is cut off there.
        BlueMap(found.url.toString(), replyDeadlineMs = 1_500, bodyLimit = 256 * 1024, followRedirects = false, doneByNanos = until).use { blueMap ->
            for (map in found.maps.values.distinct()) {
                if (Thread.currentThread().isInterrupted || System.nanoTime() - until >= 0) return null
                val players = runCatching { blueMap.players(map) }.getOrNull() ?: continue
                shared = true
                if (listsUuid(players, uuid)) return true
            }
        }
        return if (shared) false else null
    }

    /**
     * Whether BlueMap may leave you off its player list for what you are doing now, as the game shows
     * it: [invisible] (hidden by default), a [spectator] or [sneaking] (as the server sets it). Then
     * [listsPlayer] is not asked: not being listed would say nothing. Hidden with `/bluemap toggle`
     * or by a vanish plugin cannot be seen from here; the warning names those instead.
     */
    fun hiddenFromList(invisible: Boolean, spectator: Boolean, sneaking: Boolean): Boolean = invisible || spectator || sneaking

    /** Whether BlueMap's `players.json` [players] has [uuid] in it, in this world or, marked foreign, another. */
    internal fun listsUuid(players: com.google.gson.JsonObject, uuid: java.util.UUID): Boolean =
        players.getAsJsonArray("players")?.any { entry ->
            runCatching { java.util.UUID.fromString(entry.asJsonObject.get("uuid").asString) == uuid }.getOrDefault(false)
        } == true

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
            (address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC) ||
            // Shared address space, 100.64.0.0/10: carrier-grade NAT, and Tailscale's private network.
            (address is Inet4Address && address.address[0].toInt() == 100 && (address.address[1].toInt() and 0xC0) == 64)

    /**
     * The domain above [host] whose `map.` and `bluemap.` names, and `/map/` path, are worth asking
     * about: only for a name like `mc.example.com` or `play.example.co.uk`, the usual way an owner
     * names a server on their own domain. A host's name for a customer's server
     * (`someserver.host.net`, `node-12.host.net`) gets none, as what is above it is the host's own
     * site. Nor does a parent that the public suffix list counts as shared between owners (`co.uk`,
     * and many hosts' own domains, which the list also names). With [numbered] false, a first label
     * with a number on the end (`mc3`) gets none either: for names found from an IP address, where
     * that is how hosts number their machines; an owner typing `mc2.example.com` meant it.
     */
    fun parentOf(host: String, numbered: Boolean = true): String? {
        val labels = host.lowercase().split('.')
        if (labels.size < 3) return null
        val first = SERVER_LABEL.matchEntire(labels[0]) ?: return null
        if (!numbered && first.groupValues[2].isNotEmpty()) return null
        val parent = labels.drop(1).joinToString(".")
        val domain = runCatching { InternetDomainName.from(parent) }.getOrNull() ?: return null
        // At or below the domain one owner has: not a public suffix itself.
        return parent.takeIf { domain.isUnderPublicSuffix }
    }

    /**
     * The address the game is on, as text for [Where.connectedTo], unless [host] (as typed) leads
     * there itself, when asking both would ask the same place twice. Blocking.
     */
    fun connectedTo(host: String, address: InetAddress): String? {
        val leads = runCatching { InetAddress.getAllByName(host) }.getOrNull()?.any { it == address } == true
        return if (leads) null else address.hostAddress.substringBefore('%')
    }

    /**
     * The name the owner of [address] gave it, for a server joined by its IP address: looked up
     * backwards from the address, and kept only if that name leads to the same address again
     * (forward-confirmed reverse DNS) and looks like an owner's name for a game server ([parentOf]).
     * A hosting company's name for its machine (`ns1234.ip-1-2-3.host.net`, `mc3.host.net`) is not,
     * so the host's own site is never asked. Null if there is none. Blocking.
     */
    fun ownName(address: InetAddress): String? {
        val name = runCatching { InetAddress.getByAddress(address.address).hostName.trimEnd('.').lowercase() }.getOrNull()
        if (name.isNullOrBlank() || isIpLiteral(name)) return null
        val ascii = runCatching { IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES) }.getOrNull() ?: return null
        if (parentOf(ascii, numbered = false) == null) return null
        val back = runCatching { InetAddress.getAllByName(ascii) }.getOrNull() ?: return null
        return ascii.takeIf { back.any { it == address } }
    }

    internal fun isIpLiteral(host: String): Boolean = ':' in host || host.all { it.isDigit() || it == '.' }

    private const val DEFAULT_GAME_PORT = 25565
    private const val NEAR_PORTS = 5
    private const val MAX_LINKS = 8
    private const val PARALLEL = 8
    private const val DEADLINE_MS = 15_000L
    /** How long a found BlueMap's player lists are waited for, all of them together ([listsPlayer]). */
    private const val LIST_DEADLINE_MS = 4_000L
    private val MAP_NAMES = listOf("map", "bluemap")
    /**
     * First labels owners give a game server on their own domain: `play`, `mc2`, `smp`. Not
     * `server`, `srv` or `game`, which hosts use for their machines too.
     */
    private val SERVER_LABEL = Regex("(play|mc|minecraft|join|smp|java|hub|lobby|survival)([0-9]?)")
    private val DEFAULT_PORTS = listOf(8100, 8123)
}
