package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.Ui
import net.fabricmc.loader.api.FabricLoader
import kotlin.math.floor

/**
 * Sky's Map Shapes, when installed: its add-a-shape window, for a shape centred on a pin. Found by
 * name, so that mod is never needed to build or run this one.
 */
object MapShapes {

    private val installed: Boolean by lazy { FabricLoader.getInstance().isModLoaded("skysmapshapes") }

    /** Whether a shape can be added on [map]: Map Shapes is installed and draws on it ([MapAdapter.takesShapes]). */
    fun canAddOn(map: MapAdapter): Boolean = installed && map.takesShapes

    /** Opens Map Shapes' add window for a shape on [pin] of [dimension], named after it. */
    fun addOn(pin: Markers.Pin, dimension: String) {
        try {
            val opened = Class.forName("com.skystormer.skysmapshapes.ShapesApi")
                .getMethod("openNewShape", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
                .invoke(null, dimension, floor(pin.x).toInt(), floor(pin.y).toInt(), floor(pin.z).toInt(), pin.label) as Boolean
            if (!opened) Ui.say(Ui.text("skysmapexposer.pin.skys_map_shapes_could"))
        } catch (e: Throwable) {
            Log.error("Could not open Sky's Map Shapes for ${pin.label}", e)
            Ui.say(Ui.text("skysmapexposer.pin.this_needs_newer_skys"))
        }
    }
}
