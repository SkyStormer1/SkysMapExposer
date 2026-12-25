package com.skystormer.skysmapexposer

import com.mojang.authlib.GameProfile
import net.minecraft.client.Minecraft
import java.util.UUID

/** Who is on the server now, by the game's own list of players. Client thread. */
object OnlinePlayers {

    private fun all(): List<GameProfile> = Minecraft.getInstance().connection?.onlinePlayers.orEmpty().map { it.profile }

    /** Everyone but you, whatever name the server gives you. */
    fun others(): List<GameProfile> {
        val me = Minecraft.getInstance().player?.uuid
        return all().filter { it.id() != me }
    }

    /** The names of those of the [others] that [wanted] picks, by name. */
    fun names(wanted: (UUID) -> Boolean = { true }): List<String> = others().filter { wanted(it.id()) }.map { it.name() }.sortedBy { it.lowercase() }

    /** The player called [name], you too, whatever its capitals. */
    fun find(name: String): GameProfile? = all().firstOrNull { it.name().equals(name, ignoreCase = true) }
}
