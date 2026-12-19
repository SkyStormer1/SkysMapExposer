package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.Ui
import net.fabricmc.loader.api.FabricLoader

/**
 * Sky's Map Shapes, when installed: its add-a-shape window, for a shape centred on a pin. Found by
 * name, so that mod is never needed to build or run this one.
 */
object MapShapes {

    private val installed: Boolean by lazy { FabricLoader.getInstance().isModLoaded("skysmapshapes") }

    /** Whether a shape can be added on [map]: Map Shapes is installed and draws on it ([MapAdapter.takesShapes]). */
    fun canAddOn(map: MapAdapter): Boolean = installed && map.takesShapes

    /**
     * Opens Map Shapes' add window for a shape on [pin]'s block of [dimension], named after it. An
     * older Map Shapes without that window (or one that fails to load) is expected, so it is only
     * noted in the log; anything going wrong in the window itself is logged in full.
     */
    fun addOn(pin: Markers.Pin, dimension: String) {
        val method = try {
            Class.forName("com.skystormer.skysmapshapes.ShapesApi")
                .getMethod("openNewShape", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
        } catch (e: Throwable) {
            // Not only a missing method: a Map Shapes that fails to load (a LinkageError) must also
            // end in a chat line here, not in an error from inside the map's menu code.
            Log.warn("Sky's Map Shapes has no add window to open for {}: {}", pin.label, e.toString())
            Ui.tell(Ui.text("skysmapexposer.pin.this_needs_newer_skys"))
            return
        }
        try {
            val opened = method.invoke(null, dimension, pin.blockX, pin.blockY, pin.blockZ, pin.label) as Boolean
            if (!opened) Ui.tell(Ui.text("skysmapexposer.pin.skys_map_shapes_could"))
        } catch (e: Throwable) {
            Log.error("Could not open Sky's Map Shapes for ${pin.label}", e)
            Ui.tell(Ui.text("skysmapexposer.pin.skys_map_shapes_could"))
        }
    }
}
