package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter
import com.skystormer.skysmapexposer.xaero.XaeroAdapter
import net.fabricmc.loader.api.FabricLoader

/** Which map mods are installed, asked in one place. Loaded mods can't change while the game runs. */
object MapMods {

    private fun loaded(vararg ids: String) = ids.any(FabricLoader.getInstance()::isModLoaded)

    val xaeroWorldMap: Boolean by lazy { loaded("xaeroworldmap") }

    /** Xaero's Minimap, or its Fair-Play build: the same code with a different mod id. */
    val xaeroMinimap: Boolean by lazy { loaded("xaerominimap", "xaerominimapfair") }

    val journeyMap: Boolean by lazy { loaded("journeymap") }

    /** Voxy Server Side, or LOD Server Support, the same mod under its first name: chunks for Voxy sent by the server. */
    val voxyServerSide: Boolean by lazy { landMod && loaded("voxy") }

    /** The same mod, with or without Voxy. It asks the server for land itself, so this mod leaves its messages to it. */
    val landMod: Boolean by lazy { loaded("lss", "vss", "voxy-server-side") }

    /** Bobby Server Side, which does for Bobby what this mod does now, and uses the same messages. */
    val bobbyServerSide: Boolean by lazy { loaded("bobbyserverside") }

    val bobby: Boolean by lazy { loaded("bobby") }

    /** Whether any map this mod draws on is installed; without one it only says which to get. */
    val any: Boolean get() = xaeroWorldMap || journeyMap

    /** What the map of [adapter] is called in this mod's files. */
    val mapWord: String? get() = if (xaeroWorldMap) "xaero" else if (journeyMap) "journeymap" else null

    /** What the map of [adapter] is called. */
    val mapName: String? get() = if (xaeroWorldMap) "Xaero's World Map" else if (journeyMap) "JourneyMap" else null

    /**
     * The installed map, for everything that needs one; null with none. With both installed,
     * Xaero's: this mod draws on one map at a time.
     */
    val adapter: MapAdapter? by lazy {
        when {
            xaeroWorldMap -> XaeroAdapter
            journeyMap -> JourneyMapAdapter
            else -> null
        }
    }

    /** The dimension the map shows, else the one you are in. */
    fun shownDimension(): String? = adapter?.shownDimension() ?: MapExposerClient.here()
}
