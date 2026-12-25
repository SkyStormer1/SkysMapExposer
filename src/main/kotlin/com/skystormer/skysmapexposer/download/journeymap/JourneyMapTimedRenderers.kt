package com.skystormer.skysmapexposer.download.journeymap

import journeymap.client.cartography.render.BiomeRenderer
import journeymap.client.cartography.render.NetherCaveRenderer
import journeymap.client.cartography.render.SurfaceRenderer
import journeymap.client.cartography.render.TopoRenderer
import journeymap.client.log.StatTimer

/*
 * JourneyMap's renderers with timers of their own: JourneyMap's are one for all, and warn in its log
 * when two renderers run at once. Where its timers are not as expected, making one is a [LinkageError].
 */

internal class TimedRenderer : SurfaceRenderer() {
    init {
        renderSurfaceTimer = StatTimer.getDisposable("SkysMapExposer.renderSurface")
        renderSurfacePrepassTimer = StatTimer.getDisposable("SkysMapExposer.renderSurface-prepass")
    }
}

internal class TimedTopoRenderer : TopoRenderer() {
    init {
        renderTopoTimer = StatTimer.getDisposable("SkysMapExposer.renderTopo")
    }
}

internal class TimedBiomeRenderer : BiomeRenderer() {
    init {
        renderTopoTimer = StatTimer.getDisposable("SkysMapExposer.renderBiome")
    }
}

internal class TimedNetherCaveRenderer : NetherCaveRenderer() {
    init {
        renderCaveTimer = StatTimer.getDisposable("SkysMapExposer.renderCave")
    }
}

/** The [timed] one, or, where JourneyMap's timers are not as expected, the [plain] one. */
internal inline fun <T> timedOr(timed: () -> T, plain: () -> T): T = try {
    timed()
} catch (e: LinkageError) {
    plain()
}
