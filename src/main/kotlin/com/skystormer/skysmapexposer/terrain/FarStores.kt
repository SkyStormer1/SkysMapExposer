package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.Worlds
import net.minecraft.client.multiplayer.ClientLevel

/**
 * Where Bobby, Voxy and Distant Horizons keep the land of the world you are in. Each tells a server's worlds apart in its own
 * way, or not at all: from 26.4 on no server sends the number they go by, and worlds with one seed have the same one. The map
 * may tell them apart all the same ([Worlds]). Then a store is of the first world that used it, and this mod puts no other's land in there.
 */
internal object FarStores {
    const val BOBBY = "bobby"
    const val VOXY = "voxy"
    const val DH = "distanthorizons"

    private const val EVERY_TICKS = 20
    private var ticks = 0

    /** Notes whose the stores in use are, as soon as that is known: some mods open theirs a while after you join. Client thread. */
    fun tick(level: ClientLevel?) {
        val worlds = Worlds.current ?: return
        level ?: return
        if (!worlds.told) ticks = 0
        if (!worlds.told || ticks++ % EVERY_TICKS != 0) return
        val dimension = MapExposerClient.dimensionOf(level)
        for (mod in listOf(BOBBY, VOXY, DH)) if (FillTarget.isInstalled(mod)) of(mod, level)?.let { worlds.claim(mod, dimension, it) }
    }

    /** Why nothing of [level] may go into [mod] now, or null if it may. */
    fun whyNot(mod: String, level: ClientLevel): String? {
        val worlds = Worlds.current ?: return null
        val dimension = MapExposerClient.dimensionOf(level)
        if (dimension !in worlds.others) return null
        val store = of(mod, level) ?: return Ui.text("skysmapexposer.fill.has_no_world_loaded")
        return if (worlds.mayFill(mod, dimension, store)) null else Ui.text("skysmapexposer.fill.shared_by_worlds")
    }

    /** A short name for where [mod] keeps the land of [level], or null while that can't be told. */
    private fun of(mod: String, level: ClientLevel): String? = FillTarget.opening {
        Result.success(
            when (mod) {
                BOBBY -> BobbyTarget.folderNow(level)?.let(ServerRecords::mapKey)
                DH -> DhTarget.folderNow(level)?.let(ServerRecords::mapKey)
                else -> FarWorlds.idOf(level).takeIf { it != FarWorlds.UNKNOWN }?.toString()
            },
        )
    }.getOrNull()
}
