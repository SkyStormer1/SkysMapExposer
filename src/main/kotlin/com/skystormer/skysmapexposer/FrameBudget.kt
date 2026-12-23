package com.skystormer.skysmapexposer

import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The game-thread time one frame (or tick) may spend putting pictures up and working out what to
 * draw, the same for both maps: once [sliceNanos] have gone by since it was made the rest wait,
 * though at least one of each goes in so a slow game still fills in. Never more than [maxUploads]
 * and [maxMasks] at once, since an upload's cost on the graphics card comes later than the call
 * that starts it. Xaero's map uses it each frame ([com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrainPlan]),
 * JourneyMap's pictures each tick ([PictureUploads]).
 */
class FrameBudget(
    private val sliceNanos: Long = WORLD_MAP_SLICE_NS,
    private val maxUploads: Int = 8,
    private val maxMasks: Int = 8,
    private val clock: () -> Long = System::nanoTime,
) {
    private val started = clock()
    var uploads = 0
        private set
    var masks = 0
        private set

    private fun inTime() = clock() - started < sliceNanos

    /** Whether one more texture may go up this frame; counts it if so. */
    fun upload(): Boolean = (uploads < maxUploads && (uploads == 0 || inTime())).also { if (it) uploads++ }

    /** Whether one more mask may be built this frame; counts it if so. */
    fun mask(): Boolean = (masks < maxMasks && (masks == 0 || inTime())).also { if (it) masks++ }

    companion object {
        /** The full-screen map, on both maps: Xaero's each frame, JourneyMap's terrain gathering its squares each tick. */
        const val WORLD_MAP_SLICE_NS = 4_000_000L
        /** The minimap, on both maps, is drawn all through play, so it gets less. */
        const val MINIMAP_SLICE_NS = 1_000_000L
    }
}

/**
 * JourneyMap's finished pictures (terrain and biome tint), put up within a [FrameBudget] each tick
 * rather than all in the frame they happen to finish in. Added from the picture threads; each
 * entry puts its picture up, or frees it if it is no longer wanted.
 */
object PictureUploads {
    private val waiting = ConcurrentLinkedQueue<() -> Unit>()

    fun add(upload: () -> Unit) {
        waiting.add(upload)
    }

    /** Client thread, each tick: as many as fit. Runs even with no world, so stale ones are freed. */
    fun tick(budget: FrameBudget = FrameBudget()) {
        while (budget.upload()) (waiting.poll() ?: return).invoke()
    }
}
