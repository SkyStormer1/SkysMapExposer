package com.skystormer.skysmapexposer

import com.mojang.serialization.Lifecycle
import com.skystormer.skysmapexposer.terrain.HiresTile
import com.skystormer.skysmapexposer.terrain.TextureBlocks
import net.minecraft.SharedConstants
import net.minecraft.core.MappedRegistry
import net.minecraft.core.RegistrationInfo
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.biome.BiomeGenerationSettings
import net.minecraft.world.level.biome.BiomeSpecialEffects
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.biome.MobSpawnSettings
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO

/** BlueMap's 3D tiles made up for tests, from the faces they show, with the few textures and biomes those need. */
internal object TestGround {

    /** One block face: the block it belongs to, the way it looks, its texture and light. */
    class Face(val x: Int, val y: Int, val z: Int, val dx: Int, val dy: Int, val dz: Int, val texture: String, val sky: Int = 15)

    fun top(x: Int, y: Int, z: Int, texture: String, sky: Int = 15) = Face(x, y, z, 0, 1, 0, texture, sky)

    fun tile(faces: List<Face>): HiresTile = HiresTile.read(tileBytes(faces))

    /** The same as BlueMap sends it. */
    fun tileBytes(faces: List<Face>): ByteArray {
        val corners = faces.size * 6
        val buffer = ByteBuffer.allocate(256 + corners * 21 + faces.size * 12).order(ByteOrder.LITTLE_ENDIAN)
        fun u24(v: Int) { buffer.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte()) }
        fun attribute(name: String, type: Int) {
            buffer.put(name.toByteArray()).put(0).put(type.toByte())
            while (buffer.position() % 4 != 0) buffer.put(0)
        }
        buffer.put(1).put(6)
        u24(corners)
        u24(0)
        attribute("position", 0x21)
        for (f in faces) for ((a, b) in listOf(0 to 0, 1 to 0, 1 to 1, 0 to 0, 1 to 1, 0 to 1)) {
            val at = when {
                f.dy != 0 -> Triple(a, maxOf(f.dy, 0), b)
                f.dx != 0 -> Triple(maxOf(f.dx, 0), a, b)
                else -> Triple(a, b, maxOf(f.dz, 0))
            }
            buffer.putFloat((f.x + at.first).toFloat()).putFloat((f.y + at.second).toFloat()).putFloat((f.z + at.third).toFloat())
        }
        attribute("normal", 0x23)
        for (f in faces) repeat(6) { buffer.put((f.dx * 127).toByte()).put((f.dy * 127).toByte()).put((f.dz * 127).toByte()) }
        attribute("color", 0x23)
        repeat(corners * 3) { buffer.put(-1) }
        attribute("ao", 0x07)
        repeat(corners) { buffer.put(-1) }
        attribute("sunlight", 0x03)
        for (f in faces) repeat(6) { buffer.put(f.sky.toByte()) }
        attribute("blocklight", 0x03)
        repeat(corners) { buffer.put(0) }
        while (buffer.position() % 4 != 0) buffer.put(0)
        faces.forEachIndexed { i, f -> buffer.putInt(NAMES.indexOf("minecraft:block/${f.texture}").also { check(it >= 0) }).putInt(i * 6).putInt(6) }
        buffer.putInt(-1)
        return buffer.array().copyOf(buffer.position())
    }

    val NAMES = listOf("grass_block_top", "grass_block_side", "dirt", "stone", "oak_planks", "water_still").map { "minecraft:block/$it" }
    /** A flat tile of BlueMap's: `(size + 1)` square of colour over the same of height and light. */
    fun png(size: Int, colourAt: (Int, Int) -> Int, heightAt: (Int, Int) -> Int, lightAt: (Int, Int) -> Int = { _, _ -> 0 }): ByteArray {
        val side = size + 1
        val image = BufferedImage(side, side * 2, BufferedImage.TYPE_INT_ARGB)
        for (z in 0 until side) for (x in 0 until side) {
            image.setRGB(x, z, colourAt(x, z))
            image.setRGB(x, side + z, (0xFF shl 24) or ((lightAt(x, z) and 0xFF) shl 16) or (heightAt(x, z) and 0xFFFF))
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    lateinit var registries: RegistryAccess
        private set
    lateinit var blocks: TextureBlocks
        private set

    fun start() {
        if (::registries.isInitialized) return
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val biomes = MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable())
        for (key in listOf(Biomes.PLAINS, Biomes.DESERT)) {
            val biome = Biome.BiomeBuilder().hasPrecipitation(false).temperature(1f).downfall(0f)
                .specialEffects(BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build()
            biomes.register(key, biome, RegistrationInfo.BUILT_IN)
        }
        biomes.bindAllTagsToEmpty()
        registries = RegistryAccess.ImmutableRegistryAccess(listOf(biomes.freeze()))
        fun names(vararg short: String) = short.map { "minecraft:block/$it" }.toSet()
        val textures: Map<Block, Set<String>> = mapOf(
            Blocks.GRASS_BLOCK to names("grass_block_top", "grass_block_side", "dirt"), Blocks.DIRT to names("dirt"),
            Blocks.STONE to names("stone"), Blocks.OAK_PLANKS to names("oak_planks"), Blocks.OAK_STAIRS to names("oak_planks"),
            Blocks.WATER to names("water_still"),
        )
        blocks = TextureBlocks(textures, textures.entries.flatMap { (b, t) -> t.map { it to b } }.groupBy({ it.first }, { it.second }))
    }
}
