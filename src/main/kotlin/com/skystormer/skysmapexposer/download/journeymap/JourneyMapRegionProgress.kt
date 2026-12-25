package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.zOf
import com.skystormer.skysmapexposer.xOf
import com.skystormer.skysmapexposer.packXZ
import java.util.concurrent.ConcurrentHashMap

/**
 * How far [JourneyMapOtherMaps] is with each region of each dimension: which maps it is done for,
 * which are tried again later, and which changed while a worker was at them. Any thread.
 */
internal class JourneyMapRegionProgress(private val maxTries: Int, private val retryMs: Long) {

    /** How a worker left a region: done, or with something not to be had yet. */
    enum class Outcome { DONE, MISSED }

    /** Which maps each region has been done for since it last changed, by dimension. */
    private val done = ConcurrentHashMap<String, ConcurrentHashMap<Long, Int>>()

    /** Regions not finished last time, by dimension: how many times, and not tried again before when. */
    private val unfinished = ConcurrentHashMap<String, ConcurrentHashMap<Long, Pair<Int, Long>>>()

    /** Regions changed since a worker last began on them: not done, whatever it drew. */
    private val changedSince = ConcurrentHashMap.newKeySet<Pair<String, Long>>()

    /** Whether region [region] of [dimension] is still to be done for some of the maps [wanted], and may be tried at [now]. */
    fun isNeeded(dimension: String, region: Long, wanted: Int, now: Long): Boolean =
        (done[dimension]?.get(region) ?: 0) and wanted != wanted && (unfinished[dimension]?.get(region)?.second ?: 0L) <= now

    /** A worker begins on it: what changes from here on is looked at again. */
    fun begin(dimension: String, region: Long) {
        changedSince.remove(dimension to region)
    }

    fun changedSinceBegun(dimension: String, region: Long): Boolean = dimension to region in changedSince

    /** Its land changed: to be done again. */
    fun changed(dimension: String, region: Long) {
        // Noted first: a worker ending just now looks at the note after it has written the region down as done.
        changedSince.add(dimension to region)
        done[dimension]?.remove(region)
        unfinished[dimension]?.remove(region)
    }

    /** A worker ended with it. Missed too often, it counts as done until it changes; changed meanwhile, never. */
    fun ended(dimension: String, region: Long, wanted: Int, outcome: Outcome, now: Long) {
        val later = unfinished.getOrPut(dimension) { ConcurrentHashMap() }
        val tries = (later[region]?.first ?: 0) + 1
        if (outcome == Outcome.DONE || tries >= maxTries) {
            later.remove(region)
            done.getOrPut(dimension) { ConcurrentHashMap() }.merge(region, wanted, Int::or)
        } else {
            later[region] = tries to now + retryMs
        }
        if (changedSinceBegun(dimension, region)) {
            done[dimension]?.remove(region)
            later.remove(region)
        }
    }

    fun forget() {
        changedSince.clear()
        done.clear()
        unfinished.clear()
    }

    companion object {
        /** Whether region ([x], [z]) is one of [busy] ([packXZ]) or touches one, corners too. */
        fun isBeside(busy: Collection<Long>, x: Int, z: Int): Boolean =
            busy.any { kotlin.math.abs(xOf(it) - x) <= 1 && kotlin.math.abs(zOf(it) - z) <= 1 }
    }
}
