package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PinBounds
import com.skystormer.skysmapexposer.serverdata.lss.FarPlayerWire
import java.util.UUID

/**
 * The players the server sends, and where they are. How the two kinds of messages fit together is from LOD Server
 * Support's own client (MIT, see THIRD-PARTY-NOTICES).
 *
 * The server only sends a player again once something about them changes. So one it has not mentioned for a while is
 * still there, and only leaves when the server says so.
 *
 * Every new position is a new [Markers.Player], and an unchanged one stays the same object: that is how the maps and the
 * smoothing see what is new. Times are in milliseconds. Client thread only.
 */
internal class FarPlayerTracker {
    private class Entry(var player: Markers.Player) {
        /** When the server stopped sending them, or [HERE] while it does. */
        var goneAt = HERE
        /** Only for players read from the other mod: when it heard of them last. */
        var stamp = 0L
    }

    private class Bound(val uuid: UUID, val name: String)

    private val byIndex = HashMap<Int, Bound>()
    private val indexOf = HashMap<UUID, Int>()
    private val entries = LinkedHashMap<UUID, Entry>()
    private var epoch = -1

    /** The dimension [entries] are in: always the one you were in when the server sent them. */
    var dimension: String? = null
        private set

    /** The dimension the server last said something about players in, also if it was only that nobody is there. */
    var heardIn: String? = null
        private set

    private var list: List<Markers.Player> = emptyList()
    private var changed = false
    /** When the first of the players that left is taken off the list. */
    private var nextExpiry = Long.MAX_VALUE

    /** [here] is the dimension you are in, as this message does not say. */
    fun onRoster(roster: FarPlayerWire.Roster, now: Long, here: String? = null) {
        if (roster.full) {
            byIndex.clear()
            indexOf.clear()
            entries.values.forEach { leave(it, now) }
            epoch = roster.epoch
        } else if (roster.epoch != epoch) return
        heardIn = here
        for (added in roster.added) {
            indexOf.put(added.uuid, added.index)?.takeIf { it != added.index }?.let(byIndex::remove)
            val before = byIndex.put(added.index, Bound(added.uuid, added.name.take(MAX_NAME)))
            if (before != null && before.uuid != added.uuid) unbind(before.uuid, now)
        }
        for (index in roster.removedIndices) byIndex.remove(index)?.let { unbind(it.uuid, now) }
        // Each message has a limit, but a broken server could keep adding. It sends a full list again later.
        if (byIndex.size > MAX_PLAYERS || entries.size > MAX_PLAYERS) clear()
    }

    private fun unbind(uuid: UUID, now: Long) {
        indexOf.remove(uuid)
        entries[uuid]?.let { leave(it, now) }
    }

    fun onUpdates(updates: FarPlayerWire.Updates, now: Long) {
        if (updates.epoch != epoch) return
        moveTo(updates.dimension)
        heardIn = updates.dimension
        for (update in updates.entries) {
            val who = byIndex[update.rosterIndex] ?: continue
            put(who.uuid, who.name, update.x, update.y, update.z, 0L)
        }
    }

    /** One player as the other mod has them. [stamp] changes with every position. */
    class Other(val uuid: UUID, val name: String, val x: Double, val y: Double, val z: Double, val stamp: Long)

    /** Takes over everything the other mod's own tracker has. [heardIn]: where the server last told it something, or null if it never did. */
    fun copyFrom(dimension: String?, players: List<Other>, now: Long, heardIn: String? = dimension) {
        if (dimension != null) moveTo(dimension)
        this.heardIn = heardIn
        val listed = players.mapTo(HashSet()) { it.uuid }
        for ((uuid, entry) in entries) if (uuid !in listed) leave(entry, now)
        for (it in players) {
            val known = entries[it.uuid]
            if (known == null || known.goneAt != HERE || known.stamp != it.stamp) put(it.uuid, it.name.take(MAX_NAME), it.x, it.y, it.z, it.stamp)
        }
    }

    private fun put(uuid: UUID, name: String, x: Double, y: Double, z: Double, stamp: Long) {
        if (!PinBounds.onMap(x) || !PinBounds.onMap(y) || !PinBounds.onMap(z)) return
        val player = Markers.Player(uuid, name, x, y, z, fromServer = true)
        val entry = entries.getOrPut(uuid) { Entry(player) }
        entry.player = player
        entry.goneAt = HERE
        entry.stamp = stamp
        changed = true
    }

    private fun leave(entry: Entry, now: Long) {
        if (entry.goneAt != HERE) return
        entry.goneAt = now
        nextExpiry = minOf(nextExpiry, now + KEEP_MS)
    }

    private fun moveTo(dimension: String) {
        if (this.dimension != dimension) forgetPlayers()
        this.dimension = dimension
    }

    /** You are in another dimension now. Who is who stays known, as the server may not say that again. */
    fun forgetPlayers() {
        if (entries.isNotEmpty()) changed = true
        entries.clear()
        nextExpiry = Long.MAX_VALUE
    }

    fun clear() {
        byIndex.clear()
        indexOf.clear()
        forgetPlayers()
        epoch = -1
        dimension = null
        heardIn = null
    }

    /**
     * Everyone the server sends now. Someone it stopped sending stays for a moment ([KEEP_MS]), because BlueMap's
     * position for them is a little old and would pull them back. The same list until something changes.
     */
    fun players(now: Long): List<Markers.Player> {
        if (now >= nextExpiry) {
            changed = entries.values.removeIf { it.goneAt != HERE && now - it.goneAt >= KEEP_MS } || changed
            nextExpiry = entries.values.filter { it.goneAt != HERE }.minOfOrNull { it.goneAt + KEEP_MS } ?: Long.MAX_VALUE
        }
        if (changed) {
            changed = false
            list = entries.values.map { it.player }
        }
        return list
    }

    companion object {
        const val KEEP_MS = 2_000L
        private const val HERE = Long.MIN_VALUE
        private const val MAX_PLAYERS = 4096
        private const val MAX_NAME = 32
    }
}
