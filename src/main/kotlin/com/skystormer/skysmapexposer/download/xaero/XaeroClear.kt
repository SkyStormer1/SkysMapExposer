package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.backups.xaero.XaeroBackups
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import xaero.map.MapProcessor
import xaero.map.region.MapBlock

/**
 * Taking parts of your Xaero map off it, in the dimension and layer the world map is showing:
 * what [ClearRules] says goes (chunks from before the season began, or wholly beyond the world
 * border), asked and planned there the same as on JourneyMap's map.
 *
 * It runs as a [XaeroRegionJob] job that writes nothing and clears instead, region by region, each
 * region copied aside just before it is changed, so `/mapexposer restore` puts it all back.
 */
object XaeroClear {

    /** The map the world map shows, or why it can't be cleared. */
    fun target(): Pair<ClearRules.Target?, String?> {
        // Xaero builds its single-player map from the world's save, so cleared chunks would only come back.
        if (Minecraft.getInstance().hasSingleplayerServer()) {
            return null to Ui.text("skysmapexposer.edit.clearing_goes_into_xaeros")
        }
        val (shown, why) = XaeroWriter.shown()
        shown ?: return null to why
        val folder = shown.folder
        return ClearRules.Target(shown.dimensionId, shown.layer, { XaeroWriter.regions(shown) }, folder) { XaeroBackups.age(shown.dimensionId, folder) } to null
    }

    /** Starts clearing [rule]'s chunks off [regions]; null once started, else why not. */
    fun start(target: ClearRules.Target, rule: ClearRules.Rule, regions: List<Pair<Int, Int>>): String? =
        XaeroRegionJob.startLocal(
            regions.map { (x, z) -> Triple(x, z) { Clearing(x, z, rule.clears) as XaeroWriter.Pixels? } },
            target.dimensionId, target.layer, false, RegionJob.Kind.clearing(rule), target.folder,
        )

    /** Nothing to write, and chunks to take off. */
    private class Clearing(override val regionX: Int, override val regionZ: Int, private val clear: (Int, Int) -> Boolean) : XaeroWriter.Pixels {
        override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int) = 0
        override fun block(processor: MapProcessor, px: Int, pz: Int, old: MapBlock?, tally: XaeroWriter.Tally): MapBlock? = null
        override fun clears(chunkX: Int, chunkZ: Int) = clear(chunkX, chunkZ)
    }
}
