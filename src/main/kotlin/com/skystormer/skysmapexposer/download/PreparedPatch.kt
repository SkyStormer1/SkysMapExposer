package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMods
import net.minecraft.client.Minecraft
import java.util.concurrent.Executor

/**
 * The next region for a layer, on its way to the map's live writer. What it looks like takes a second or so to work out
 * ([com.skystormer.skysmapexposer.MapAdapter.prepareLand]), so that is done on [workers]. One at a time. Client thread.
 */
internal class PreparedPatch(private val workers: Executor) {
    private var ready: LandPatch? = null
    private var working = false

    /** The one that is ready, or null. Then the one [make] gives is worked out. */
    fun next(make: () -> LandPatch?): LandPatch? {
        ready?.let {
            ready = null
            return it
        }
        if (working) return null
        val adapter = MapMods.adapter ?: return null
        val patch = make() ?: return null
        working = true
        workers.execute {
            val done = try {
                adapter.prepareLand(patch)
                true
            } catch (e: Throwable) {
                Log.warn("Could not work out layer {} of region {}, {}: {}", patch.layer, patch.regionX, patch.regionZ, e.toString())
                false
            }
            Minecraft.getInstance().execute {
                working = false
                if (done) ready = patch else patch.putBack(failed = true)
            }
        }
        return null
    }
}
