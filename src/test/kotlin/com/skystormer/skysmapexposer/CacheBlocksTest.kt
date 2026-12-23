package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.journeymap.JourneyMapChunkCache
import net.minecraft.SharedConstants
import net.minecraft.core.Direction
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.Half
import net.minecraft.world.level.block.state.properties.Property
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

/** The blocks read from JourneyMap's chunk cache, by the names this Minecraft version has for their parts. */
class CacheBlocksTest {

    @Test
    fun `a block reads back from the cache as itself, whatever this game calls its parts`() {
        for (block in listOf(
            Blocks.STONE.defaultBlockState(), Blocks.WATER.defaultBlockState(),
            Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST).setValue(BlockStateProperties.HALF, Half.TOP),
        )) {
            val properties = CompoundTag()
            for (property in block.properties) properties.putString(property.name, block.valueOf(property))
            assertEquals(block, JourneyMapChunkCache.blockState(BuiltInRegistries.BLOCK, BuiltInRegistries.BLOCK.getKey(block.block).toString(), properties))
        }
        assertEquals(Blocks.AIR.defaultBlockState(), JourneyMapChunkCache.blockState(BuiltInRegistries.BLOCK, "nomod:nothing", CompoundTag()))
    }

    private fun <T : Comparable<T>> BlockState.valueOf(property: Property<T>): String = property.getName(getValue(property))

    companion object {
        @BeforeAll
        @JvmStatic
        fun boot() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }
}
