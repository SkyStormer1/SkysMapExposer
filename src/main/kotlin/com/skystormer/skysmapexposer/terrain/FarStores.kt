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

    /** No mod: the seed number of each world, noted the same way, to tell one whose spawn was moved ([hasMainsSeed]). */
    private const val SEED = "seed"

    /** Whose the land is that Bobby shows where you are. */
    enum class Shown {
        /** This world's, as far as is known. */
        THIS_ONES,

        /** Also that of other worlds you were in. What this mod put there is this world's. */
        MIXED,

        /** Another world's, or it can't be told apart from that. */
        ANOTHERS,
    }

    /** For any thread. */
    @Volatile var bobbyShows = Shown.THIS_ONES
        private set

    private const val EVERY_TICKS = 20
    private var ticks = 0
    private var last: Any? = null

    /** You are about to go on in another world: until it is known what Bobby shows there, none of it goes on the map. */
    fun changing() {
        bobbyShows = Shown.ANOTHERS
        last = null
    }

    /** Notes whose the stores in use are, as soon as that is known: some mods open theirs a while after you join. Client thread. */
    fun tick(level: ClientLevel?) {
        val worlds = Worlds.current
        val dimension = level?.let(MapExposerClient::dimensionOf)
        if (worlds == null || dimension == null || !worlds.told) {
            bobbyShows = Shown.THIS_ONES
            last = null
            return
        }
        // At once in another world, before the map draws there what is not of it.
        val here = Triple(level, dimension, worlds.others[dimension])
        if (here != last) ticks = 0
        last = here
        if (ticks++ % EVERY_TICKS != 0) return
        if (FarWorlds.APART) seedOf(level)?.let { worlds.claim(SEED, dimension, it) }
        for (mod in listOf(BOBBY, VOXY, DH)) if (FillTarget.isInstalled(mod)) {
            val store = of(mod, level)
            if (store != null) worlds.claim(mod, dimension, store)
            if (mod == BOBBY) bobbyShows = when {
                store == null -> Shown.THIS_ONES
                !worlds.mayFill(mod, dimension, store) -> Shown.ANOTHERS
                worlds.isShared(mod, dimension, store) -> Shown.MIXED
                else -> Shown.THIS_ONES
            }
        }
    }

    /** Whether [level], in another world by its spawn, has the main world's seed: then it is most likely that one, with its spawn moved. */
    fun hasMainsSeed(level: ClientLevel): Boolean {
        val worlds = Worlds.current ?: return false
        return FarWorlds.APART && seedOf(level)?.let { worlds.isMainsStore(SEED, MapExposerClient.dimensionOf(level), it) } == true
    }

    private fun seedOf(level: ClientLevel): String? = FarWorlds.idOf(level).takeIf { it != FarWorlds.UNKNOWN }?.toString()

    /** Why nothing of [level] may go into [mod] now, or null if it may. */
    fun whyNot(mod: String, level: ClientLevel): String? {
        val worlds = Worlds.current ?: return null
        val dimension = MapExposerClient.dimensionOf(level)
        // Where the mods can't tell worlds apart this one's land could go in with the main world's, before it is known to be another.
        if (Worlds.waiting || (!FarWorlds.APART && !worlds.settled)) return Ui.text("skysmapexposer.common.which_world")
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
                else -> seedOf(level)
            },
        )
    }.getOrNull()
}
