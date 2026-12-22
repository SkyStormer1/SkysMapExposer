package com.skystormer.skysmapexposer

import de.johni0702.minecraft.bobby.StandInChunk
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServersChunkTest {

    @Test
    fun `only a chunk the server sent counts as loaded, not a missing one or one Bobby shows`() {
        assertTrue(MapExposerClient.isServersChunk(Any()))
        assertFalse(MapExposerClient.isServersChunk(null))
        assertFalse(MapExposerClient.isServersChunk(StandInChunk()))
    }
}
