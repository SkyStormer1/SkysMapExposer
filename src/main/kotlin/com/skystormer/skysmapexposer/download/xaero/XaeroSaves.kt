package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.Log
import xaero.map.region.MapRegion
import java.nio.file.Path

/**
 * The regions Xaero was asked to save and has not yet, each with what is to be known of it then: [saved] is told once it is in
 * its file, and [notSaved] if Xaero could not save it, or not within [wait] milliseconds ([XaeroWait]), which is logged as [late]. Client thread.
 */
internal class XaeroSaves<T>(
    private val wait: Long, private val late: String,
    private val saved: (T) -> Unit, private val notSaved: (region: MapRegion, of: T) -> Unit,
) {
    private class Waiting<T>(val save: XaeroWriter.Save, val of: T, val given: XaeroWait)

    private val waiting = ArrayList<Waiting<T>>()

    val size: Int get() = waiting.size

    /** Has Xaero save [region], whose files are in [folder], by [ask]. */
    fun ask(region: MapRegion, folder: Path, of: T, ask: () -> Unit) {
        val save = XaeroWriter.Save(region, folder)
        ask()
        waiting.add(Waiting(save, of, XaeroWait(wait)))
    }

    /** Looks at how each stands, and is done with those saved, failed or late. */
    fun look() {
        waiting.removeAll { each ->
            val region = each.save.region
            val state = each.save.state()
            if (state == XaeroWriter.SaveState.SAVED) return@removeAll true.also { saved(each.of) }
            val isLate = each.given.over
            if (state == XaeroWriter.SaveState.WAITING && !isLate) return@removeAll false
            if (isLate) Log.warn(late, region.regionX, region.regionZ, wait / 1000)
            notSaved(region, each.of)
            true
        }
    }

    /** Whether region ([x], [z]) is still being saved. */
    fun isAt(x: Int, z: Int): Boolean = waiting.any { it.save.region.regionX == x && it.save.region.regionZ == z }

    /** Waits no more for those [which]. */
    fun drop(which: (T) -> Boolean) {
        waiting.removeAll { which(it.of) }
    }

    /** Waits for none of them any more, and gives back what they were asked for. */
    fun takeAll(): List<T> = waiting.map { it.of }.also { waiting.clear() }
}
