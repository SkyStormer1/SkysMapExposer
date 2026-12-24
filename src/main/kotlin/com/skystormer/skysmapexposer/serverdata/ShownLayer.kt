package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.download.MapLayers
import net.minecraft.client.multiplayer.ClientLevel

/**
 * Which layer of your map land goes onto in a dimension with a ceiling: the one the map shows. As you climb, the map
 * goes from one to the next, so a new one only counts once it was shown for a moment. Client thread.
 */
internal object ShownLayer {
    private var level: ClientLevel? = null
    private var settling = Settling()
    private var lookedAt = 0L

    /** Null where the map shows nothing to draw on, or can't say. */
    fun now(level: ClientLevel): MapLayers.Drawn? {
        if (this.level !== level) {
            this.level = level
            settling = Settling()
            lookedAt = 0L
        }
        val now = System.currentTimeMillis()
        if (now - lookedAt >= LOOK_EVERY_MS) {
            lookedAt = now
            settling.look(MapMods.adapter?.drawnLayer(level), now)
        }
        return settling.settled
    }

    fun forget() {
        level = null
        settling = Settling()
    }

    /** Waits for the layer shown to stay the same. */
    internal class Settling {
        var settled: MapLayers.Drawn? = null
            private set
        private var next: MapLayers.Drawn? = null
        private var since = 0L

        fun look(shown: MapLayers.Drawn?, now: Long) {
            // The same one again, or the first: taken as it is now, since where it starts goes with your height.
            if (shown == null || settled == null || shown.folder == settled?.folder) {
                settled = shown
                next = null
                return
            }
            if (next?.folder != shown.folder) since = now
            next = shown
            if (now - since >= STAYS_MS) settled = shown
        }
    }

    private const val LOOK_EVERY_MS = 250L
    internal const val STAYS_MS = 1_500L
}
