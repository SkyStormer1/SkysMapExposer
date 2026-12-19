package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.MapLayers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The overlay's shared parts, which Xaero's maps and JourneyMap's both go through. */
class OverlayParityTest {

    @Test
    fun `every layer BlueMap's picture is not drawn over has one reason, naming neither map mod`() {
        val cave = 2
        val cases = listOf(
            Triple(cave, false, null) to "the map shows caves, and BlueMap only has the surface",
            Triple(MapLayers.SURFACE, true, null) to "checking whether BlueMap map 'nether' shows the roof or the inside",
            Triple(cave, true, MapLayers.View.ROOF) to "BlueMap map 'nether' shows the roof, and the map is showing the inside",
            Triple(MapLayers.SURFACE, true, MapLayers.View.INSIDE) to "BlueMap map 'nether' shows the inside, and the map is showing the roof",
        )
        for ((case, said) in cases) {
            val (shown, ceiling, view) = case
            assertNull(MapLayers.blueMapLayer(shown, { ceiling }) { view }, "not drawn over: $case")
            val reason = MapLayers.notShownReason("nether", ceiling, view)
            assertEquals(said, reason)
            assertFalse("Xaero" in reason || "JourneyMap" in reason, reason)
        }
    }
}
