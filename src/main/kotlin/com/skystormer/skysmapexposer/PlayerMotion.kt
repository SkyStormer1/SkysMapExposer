package com.skystormer.skysmapexposer

import net.minecraft.client.Minecraft
import java.util.UUID

/**
 * Where a player's head is drawn on the maps ([Markers.Player], from BlueMap or Sky's Map Sync).
 *
 * - **Near you**, while the game has the player loaded in the dimension shown, from the game's own
 *   position for them, smoothed between ticks: the same place, as fast, as the minimap's radar.
 * - **Further away**, from the positions BlueMap or Map Sync last gave, which come every couple of
 *   seconds: the head glides from where it was drawn to each new one over about as long as they
 *   take to come, rather than jumping. A jump of more than [SNAP_BLOCKS] (a teleport) is not glided.
 *
 * Client thread only.
 */
object PlayerMotion {

    private class Glide(var toX: Double, var toY: Double, var toZ: Double, now: Long) {
        var fromX = toX
        var fromY = toY
        var fromZ = toZ
        var startedAt = now
        var lasting = 1L
        var sampledAt = now
        var usedAt = now
        /**
         * BlueMap's position for the player while the game had them loaded: older than the game's,
         * so the head stays where the game last had it until BlueMap gives a new one, rather than
         * gliding back to it.
         */
        var staleX = Double.NaN
        var staleY = Double.NaN
        var staleZ = Double.NaN
    }

    private val glides = HashMap<UUID, Glide>()
    private var prunedAt = 0L

    /** Where to draw [player] in [dimension] now, as x, y, z. [partialTicks] as the map passes it. */
    fun position(player: Markers.Player, dimension: String?, partialTicks: Float): DoubleArray {
        val now = System.nanoTime()
        prune(now)
        val glide = glides.getOrPut(player.uuid) { Glide(player.x, player.y, player.z, now) }
        // Not drawn for a while (the map was closed): from where they are now, not a long glide from then.
        if (now - glide.usedAt > MAX_GLIDE_NS) glide.snapTo(player.x, player.y, player.z, now)
        glide.usedAt = now
        loaded(player.uuid, dimension)?.let { entity ->
            val at = entity.getPosition(partialTicks)
            // Gliding on from here when they leave range, not from where BlueMap last had them.
            glide.fromX = at.x
            glide.fromY = at.y
            glide.fromZ = at.z
            glide.toX = at.x
            glide.toY = at.y
            glide.toZ = at.z
            glide.startedAt = now
            glide.lasting = 1L
            glide.sampledAt = now
            glide.staleX = player.x
            glide.staleY = player.y
            glide.staleZ = player.z
            return doubleArrayOf(at.x, at.y, at.z)
        }
        if (player.x == glide.staleX && player.y == glide.staleY && player.z == glide.staleZ) return shownAt(glide, now)
        glide.staleX = Double.NaN
        if (player.x != glide.toX || player.y != glide.toY || player.z != glide.toZ) {
            val shown = shownAt(glide, now)
            val dx = player.x - shown[0]
            val dz = player.z - shown[2]
            val far = dx * dx + dz * dz > SNAP_BLOCKS * SNAP_BLOCKS
            glide.fromX = if (far) player.x else shown[0]
            glide.fromY = if (far) player.y else shown[1]
            glide.fromZ = if (far) player.z else shown[2]
            glide.toX = player.x
            glide.toY = player.y
            glide.toZ = player.z
            glide.lasting = (now - glide.sampledAt).coerceIn(MIN_GLIDE_NS, MAX_GLIDE_NS)
            glide.startedAt = now
            glide.sampledAt = now
        }
        return shownAt(glide, now)
    }

    private fun Glide.snapTo(x: Double, y: Double, z: Double, now: Long) {
        fromX = x; fromY = y; fromZ = z
        toX = x; toY = y; toZ = z
        startedAt = now
        lasting = 1L
        sampledAt = now
        staleX = Double.NaN
    }

    private fun shownAt(glide: Glide, now: Long): DoubleArray {
        val t = ((now - glide.startedAt).toDouble() / glide.lasting).coerceIn(0.0, 1.0)
        return doubleArrayOf(
            glide.fromX + (glide.toX - glide.fromX) * t,
            glide.fromY + (glide.toY - glide.fromY) * t,
            glide.fromZ + (glide.toZ - glide.fromZ) * t,
        )
    }

    /** The player as the game has them, if loaded in [dimension]; never you. */
    private fun loaded(uuid: UUID, dimension: String?) = Minecraft.getInstance().let { client ->
        val level = client.level ?: return@let null
        if (dimension == null || MapExposerClient.dimensionOf(level) != dimension) return@let null
        level.getPlayerByUUID(uuid)?.takeIf { it !== client.player }
    }

    /** Glides not asked about for a minute are let go: the player left, or is not shown anywhere. */
    private fun prune(now: Long) {
        if (now - prunedAt < PRUNE_EVERY_NS) return
        prunedAt = now
        glides.values.removeIf { now - it.usedAt > PRUNE_EVERY_NS }
    }

    /** Leaving a world. */
    fun forget() = glides.clear()

    private const val SNAP_BLOCKS = 128.0
    private const val MIN_GLIDE_NS = 250_000_000L
    private const val MAX_GLIDE_NS = 4_000_000_000L
    private const val PRUNE_EVERY_NS = 60_000_000_000L
}
