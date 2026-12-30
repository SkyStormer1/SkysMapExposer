package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.terrain.FarStores.Shown
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MapSkipTest {

    @Test
    fun `only Bobbys chunks from the server are kept off maps`() {
        assertTrue(MapSkip.skips(bobbys = true, bobbyTells = true) { true })
        assertFalse(MapSkip.skips(bobbys = true, bobbyTells = true) { false }, "yours, or from BlueMap")
        assertFalse(MapSkip.skips(bobbys = false, bobbyTells = true) { true }, "the real chunk is always mapped")
        assertFalse(MapSkip.skips(bobbys = false, bobbyTells = false) { true })
    }

    @Test
    fun `none of Bobbys chunks is mapped if nothing says where they are from`() {
        assertTrue(MapSkip.skips(bobbys = true, bobbyTells = false) { false })
    }

    @Test
    fun `where Bobby mixes worlds only this mod's land for the main one goes on the map`() {
        for (ours in listOf(true, false)) {
            assertFalse(MapSkip.isAnothers(Shown.THIS_ONES, ours))
            assertTrue(MapSkip.isAnothers(Shown.ANOTHERS, ours))
        }
        assertFalse(MapSkip.isAnothers(Shown.MIXED, ours = true))
        assertTrue(MapSkip.isAnothers(Shown.MIXED, ours = false), "you may have seen it in another world")
    }

    @Test
    fun `a saved chunk says whether the server sent it`() {
        val servers = CompoundTag().also { SavedChunk.noteServer(it, 1000L, overSeen = false) }
        val overYours = CompoundTag().also { SavedChunk.noteServer(it, 1000L, overSeen = true) }
        val blueMaps = CompoundTag().also { it.putBoolean(SavedChunk.BLUEMAP, true) }
        assertTrue(SavedChunk.isServers(servers))
        assertTrue(SavedChunk.isServers(overYours))
        assertFalse(SavedChunk.isServers(blueMaps))
        assertFalse(SavedChunk.isServers(CompoundTag()), "a chunk Bobby saved itself is yours")
    }
}
