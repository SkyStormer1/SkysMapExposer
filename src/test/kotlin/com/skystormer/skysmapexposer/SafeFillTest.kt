package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.BobbyTarget
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A terrain fill never writes over what you explored. */
class SafeFillTest {

    @Test
    fun `a fill never writes over what you explored in another Minecraft version`() {
        fun saved(version: Int, ours: Boolean) = CompoundTag().apply {
            putInt("DataVersion", version)
            if (ours) putBoolean(BobbyTarget.MARKER, true)
        }
        assertTrue(BobbyTarget.mayFill(null, 5000))
        assertFalse(BobbyTarget.mayFill(saved(5000, ours = false), 5000))
        assertFalse(BobbyTarget.mayFill(saved(4900, ours = false), 5000), "Bobby can't load it, but it can still be upgraded")
        assertFalse(BobbyTarget.mayFill(CompoundTag(), 5000))
        assertFalse(BobbyTarget.mayFill(saved(5000, ours = true), 5000))
        assertTrue(BobbyTarget.mayFill(saved(4900, ours = true), 5000), "ours, and Bobby can't show it")
    }
}
