package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.VisitLog
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** A terrain fill never writes over what you explored. */
class SafeFillTest {

    private val direct = java.util.concurrent.Executor { it.run() }
    private val world = "minecraft:overworld"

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

    @Test
    fun `a fill sees that you walked through after it was planned`(@TempDir folder: Path) {
        val visits = VisitLog(folder, direct)
        val planned = 1_000_000_000L
        assertFalse(visits.seenSince(world, 0, 0, planned), "never there")
        visits.record(world, 0, 0, 1, planned - 10 * 60_000L)
        assertFalse(visits.seenSince(world, 0, 0, planned), "long before: the mod was asked what it has")
        visits.record(world, 0, 0, 2, planned - 30_000L)
        assertTrue(visits.seenSince(world, 0, 0, planned), "it may not have been saved yet when planned")
        visits.record(world, 0, 0, 3, planned + 5 * 60_000L)
        assertTrue(visits.seenSince(world, 0, 0, planned))
    }
}
