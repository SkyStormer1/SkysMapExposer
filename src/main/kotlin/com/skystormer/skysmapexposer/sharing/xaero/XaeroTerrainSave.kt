package com.skystormer.skysmapexposer.sharing.xaero

import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.sharing.ChatShare
import com.skystormer.skysmapexposer.sharing.ShareFormat
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.sharing.TerrainSave
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainFormat.Step

/**
 * Sharing terrain by file on Xaero's map, as chat ([com.skystormer.skysmapexposer.sharing.ChatShare]) is far
 * too small for it: the chunks picked on the world map are saved, every block exactly as Xaero keeps
 * it, to a [SharedTerrain] file for you to send however you like. Whoever gets it drops it onto
 * their game window, and picks whether it fills only the chunks they have never mapped or replaces
 * their own map there too; each region is backed up just before it is changed
 * ([XaeroTerrainAdd]). Regions are read back one at a time as they are written into the
 * map, so a big file is never all in memory.
 */
object XaeroTerrainSave {

    /** Regions packed but not yet in the file; reading waits while this many are. */
    private const val QUEUED = 2

    /** A save ([TerrainSave]) being read from Xaero's map. */
    private class Saving(val reader: XaeroTerrainFormat.RegionReader, val save: TerrainSave) {
        /** Regions packed and not yet in the file, counted on [worker]. */
        val queued = AtomicInteger()
    }

    /**
     * Packing a region and writing it to the file, and reading an opened file's regions back:
     * slow, and none of it needs Xaero, so it is done here rather than on the client thread.
     */
    internal val worker = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer map file"))

    private var saving: Saving? = null

    /** Whether your map is being read to a file just now. */
    val readingMap: Boolean get() = saving != null

    /**
     * Saves the terrain of the chunks of [wanted] (inclusive), or of the whole map of the dimension
     * and layer shown when null, to a file, as [TerrainSave] says; read from your map a slice at a
     * time ([frame]).
     */
    fun save(wanted: ShareFormat.Area?, confirmed: Boolean, dimension: String? = null): SharedTerrain.Answer = TerrainSave.save(confirmed) {
        val (reader, why) = XaeroTerrainFormat.RegionReader.plan(ChatShare.me(), wanted, dimension)
        reader?.let { TerrainSave.Plan(it.dimensionId, it.layer, it.area, it.batches) { save -> saving = Saving(it, save) } } to why
    }

    /**
     * Your map is read on the client thread, where Xaero keeps it, in thin slices: one each frame
     * ([frame], from the HUD), so it never holds up a frame for long; or, while no frame has come
     * for a while (the HUD hidden with F1), a slice each tick.
     */
    private const val FRAME_BUDGET = 1_000_000L
    private const val TICK_BUDGET = 2_000_000L
    private const val FRAMES_GONE = 250_000_000L
    private var framedAt = 0L

    /** Each frame, from the HUD: a slice of reading. */
    fun frame() {
        val current = saving ?: return
        framedAt = System.nanoTime()
        advance(current, FRAME_BUDGET)
    }

    fun tick() {
        val current = saving ?: return
        if (System.nanoTime() - framedAt > FRAMES_GONE) advance(current, TICK_BUDGET)
    }

    private fun advance(current: Saving, budget: Long) {
        val save = current.save
        // Stopped, failed or left: what it asked Xaero to load is let go.
        if (save.ended) return stop(current)
        // The file is behind: let it catch up rather than hold more packed regions in memory.
        if (current.queued.get() >= QUEUED) return
        val reader = current.reader
        reader.budget = budget
        val step = reader.next()
        save.done = reader.batch
        when (step) {
            is Step.Waiting -> {}
            is Step.Failed -> save.fail(step.message)
            is Step.Done -> {
                stop(current)
                val old = reader.oldChunks
                val notLoaded = reader.skippedRegions
                worker.execute { save.end(old, notLoaded) }
            }
            is Step.Ready -> {
                val (rx, rz) = reader.regionsOf(step.batch).single()
                current.queued.incrementAndGet()
                worker.execute {
                    try {
                        save.write(rx, rz, step.count, step.bytes)
                    } catch (e: Exception) {
                        save.fail(e)
                    } finally {
                        current.queued.decrementAndGet()
                    }
                }
            }
        }
    }

    /** Done reading: what it asked Xaero to load is let go. Client thread. */
    private fun stop(current: Saving) {
        if (saving === current) saving = null
        current.reader.close()
    }

    /** Leaving the server: what the save asked Xaero to load is let go ([TerrainSave.forget] drops the file). */
    fun forget() {
        saving?.let(::stop)
    }
}
