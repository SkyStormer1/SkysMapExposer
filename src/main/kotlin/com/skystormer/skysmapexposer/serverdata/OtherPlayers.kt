package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.serverdata.lss.FarPlayerWire
import java.lang.reflect.Method

/**
 * For when LOD Server Support is installed on your side too: it gets the messages about players, so they are read from its
 * own list. Another version of that mod may keep them elsewhere. Then BlueMap is used, and the log says so once.
 */
internal object OtherPlayers {
    private var off = false
    /** That mod's own list. Its class is packed inside that mod, so it can only be used by name. */
    private var source: Any? = null
    private val getters = HashMap<Pair<Class<*>, String>, Method>()
    private var stamp = 0L

    /** Reads everything again next time, also if nothing changed there. */
    fun again() {
        stamp = -1L
    }

    /** Every tick, so it only looks further if that mod has heard something since. */
    fun read(into: FarPlayerTracker, now: Long, here: String?) {
        if (off) return
        try {
            val from = source ?: theirs().also { source = it }
            val heard = from.get<Long>("updatesApplied") + from.get<Long>("rostersApplied")
            if (heard == stamp) return
            stamp = heard
            val dimension = from.find("dimension") as String?
            into.copyFrom(
                dimension,
                from.get<Map<*, Any>>("snapshot").values.map {
                    val at = it.get<Any>("latest")
                    FarPlayerTracker.Other(
                        it.get("uuid"), it.get("name"),
                        FarPlayerWire.dequantizePos(at.get("quantX")), FarPlayerWire.dequantizePos(at.get("quantY")), FarPlayerWire.dequantizePos(at.get("quantZ")),
                        it.get("receivedAtMillis"),
                    )
                },
                now,
                heardIn = if (heard > 0L) dimension ?: here else null,
            )
        } catch (e: ReflectiveOperationException) {
            giveUp(into, e)
        } catch (e: RuntimeException) {
            giveUp(into, e)
        } catch (e: LinkageError) {
            giveUp(into, e)
        }
    }

    private fun theirs(): Any {
        val getter = Class.forName("dev.vox.lss.networking.client.FarPlayerClientSupport").getDeclaredMethod("tracker")
        getter.isAccessible = true
        return checkNotNull(getter.invoke(null)) { "it has no list of players" }
    }

    private fun Any.find(name: String): Any? = getters.getOrPut(javaClass to name) { javaClass.getMethod(name) }.invoke(this)

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> Any.get(name: String): T = checkNotNull(find(name)) { name } as T

    private fun giveUp(into: FarPlayerTracker, why: Throwable) {
        off = true
        source = null
        getters.clear()
        into.clear()
        Log.warn("Can't read players from this version of Voxy Server Side, so they come from BlueMap: {}", why.toString())
    }
}
