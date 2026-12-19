package com.skystormer.skysmapexposer.pins

/** Whether a position from another mod or a web map is one to put on the maps at all. */
object PinBounds {

    /** Within Minecraft's world border, with room to spare, and a real number. */
    fun onMap(value: Double) = value.isFinite() && value in -40_000_000.0..40_000_000.0
}
