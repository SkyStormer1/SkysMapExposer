package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.sharing.TerrainSave
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path

/** A restore and a terrain file save refuse the same way on Xaero's map and JourneyMap: one check, one wording, in shared code. */
class SharedRefusalsTest {

    @Test
    fun `a restore waits while a copy of the map is being made, and says so`() {
        val folder = Path.of("map")
        val preview = Backups.Preview("2026-12-17_10-00-old", Path.of("copy"), null, Backups.Target("minecraft:overworld", 0, folder), listOf("0_0.zip"))
        Backups.copying = true
        try {
            var told = false
            val refused = Backups.putBackInBackground(preview, after = { null }) { _, _ -> told = true }
            assertEquals("A copy of the map is being made; try again in a moment", refused)
            assertFalse(Backups.restoring, "nothing is put back")
            assertFalse(told)
        } finally {
            Backups.copying = false
        }
    }

    @Test
    fun `a save says the map's reason when there is nothing to save, and Stop saving with none going says so`() {
        val why = "Nothing of your map there to save: you have not mapped those chunks"
        val answer = TerrainSave.save(confirmed = false) { null to why }
        assertEquals(why, answer.text)
        assertFalse(answer.confirm)
        assertFalse(TerrainSave.busy)
        assertNull(TerrainSave.status())
        assertEquals("No terrain file is being saved", TerrainSave.cancel())
    }
}
