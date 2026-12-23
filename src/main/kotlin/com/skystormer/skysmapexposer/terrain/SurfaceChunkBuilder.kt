package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.packXZ
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.core.Direction
import net.minecraft.core.Holder
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BlockTags
import net.minecraft.util.RandomSource
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/**
 * Pure geometry and section-range math for compact surface-shell chunk reconstruction.
 * Kept free of Minecraft chunk classes so it can be unit-tested directly.
 */
object SurfaceColumnMath {

    const val DEFAULT_SHELL_THICKNESS = 3
    const val DEFAULT_BED_THICKNESS = 2
    const val MAX_LEAF_THICKNESS = 3

    /**
     * Lowest Y to fill under a land surface block at [topY] so flat terrain stays a thin
     * [minThickness]-block shell while cliffs and hills reach down to meet the lowest adjacent
     * surface ([northY], [southY], [eastY], [westY]) without leaving cracks.
     */
    fun shellBottom(
        topY: Int,
        northY: Int,
        southY: Int,
        eastY: Int,
        westY: Int,
        minY: Int,
        minThickness: Int = DEFAULT_SHELL_THICKNESS,
    ): Int {
        val minNeighbor = minOf(northY, southY, eastY, westY)
        return minOf(topY - minThickness + 1, minNeighbor - 1).coerceAtLeast(minY)
    }

    /** Lowest Y to fill under a water bed block at [bedY]. */
    fun waterBottom(bedY: Int, minY: Int, bedThickness: Int = DEFAULT_BED_THICKNESS): Int =
        (bedY - bedThickness + 1).coerceAtLeast(minY)

    /** Lowest Y to fill for a tree canopy so leaves don't turn into solid pillars down to the ground. */
    fun leafBottom(topY: Int, minY: Int, maxThickness: Int = MAX_LEAF_THICKNESS): Int =
        (topY - maxThickness + 1).coerceAtLeast(minY)

    /** Section indices (`0 until sectionCount`) covering [[minBlockY]..[maxBlockY]]. */
    fun occupiedSectionRange(minSectionY: Int, sectionCount: Int, minBlockY: Int, maxBlockY: Int): IntRange {
        if (minBlockY > maxBlockY || sectionCount <= 0) return IntRange.EMPTY
        val first = (Math.floorDiv(minBlockY, 16) - minSectionY).coerceIn(0, sectionCount - 1)
        val last = (Math.floorDiv(maxBlockY, 16) - minSectionY).coerceIn(0, sectionCount - 1)
        return first..last
    }
}

/**
 * Samples average top-face texture RGB colours directly from Minecraft's loaded block models and
 * resource pack PNGs, so [SurfaceChunkBuilder] works even when neither Xaero nor JourneyMap is installed.
 */
object VanillaBlockColors {

    /** Builds a thread-safe block-state colour lookup on the client thread. */
    fun build(minecraft: Minecraft): (BlockState) -> Int {
        val models = minecraft.modelManager.blockStateModelSet
        val resources = minecraft.resourceManager
        val random = RandomSource.create(42L)
        val parts = ArrayList<BlockStateModelPart>()
        val spriteColours = HashMap<Identifier, Int>()
        val stateColours = ConcurrentHashMap<BlockState, Int>()

        fun averageTexture(spriteId: Identifier): Int = spriteColours.getOrPut(spriteId) {
            val png = Identifier.fromNamespaceAndPath(spriteId.namespace, "textures/${spriteId.path}.png")
            val opened = runCatching { resources.getResource(png).orElse(null)?.open() }.getOrNull() ?: return@getOrPut 0
            opened.use { stream ->
                val img = runCatching { ImageIO.read(stream) }.getOrNull() ?: return@getOrPut 0
                var r = 0L
                var g = 0L
                var b = 0L
                var count = 0L
                for (y in 0 until img.height) {
                    for (x in 0 until img.width) {
                        val argb = img.getRGB(x, y)
                        val alpha = argb ushr 24
                        if (alpha < 32) continue
                        r += ((argb shr 16) and 0xFF) * alpha
                        g += ((argb shr 8) and 0xFF) * alpha
                        b += (argb and 0xFF) * alpha
                        count += alpha
                    }
                }
                if (count == 0L) 0 else (((r / count).toInt() shl 16) or ((g / count).toInt() shl 8) or (b / count).toInt())
            }
        }

        fun resolve(state: BlockState): Int {
            if (state.isAir) return 0
            val model = models.get(state)
            parts.clear()
            model.collectParts(random, parts)
            var sprite: Identifier? = null
            for (dir in PREFERRED_FACES) {
                for (part in parts) {
                    val quad = part.getQuads(dir).firstOrNull() ?: continue
                    sprite = quad.materialInfo().sprite().contents().name()
                    break
                }
                if (sprite != null) break
            }
            if (sprite == null) sprite = model.particleMaterial().sprite().contents().name()
            val rgb = averageTexture(sprite)
            return if (rgb != 0) rgb else state.block.defaultMapColor().col
        }

        return { state -> stateColours.computeIfAbsent(state, ::resolve) }
    }

    private val PREFERRED_FACES: Array<Direction?> = arrayOf(Direction.UP, null, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)
}

/**
 * Rebuilds compact surface-shell [BuiltChunk]s from BlueMap's 1:1 lowres tiles ([LowresSource]),
 * placing only a thin terrain shell (plus cliff skirts so hills have no holes) and skipping empty
 * Y-sections to keep Voxy's disk usage low.
 */
class SurfaceChunkBuilder(
    private val guesser: BlockGuesser,
    private val guide: BiomeGuide?,
    private val factory: PalettedContainerFactory,
    private val registries: net.minecraft.core.RegistryAccess,
    private val tileSize: Int,
    private val minY: Int,
    private val height: Int,
    private val fallbackBiome: Holder<Biome>,
) {
    private val biomeRegistry = registries.lookupOrThrow(Registries.BIOME)
    private val biomeHolders = HashMap<ResourceKey<Biome>, Holder<Biome>>()
    private val regionGuesses = lruMap<Long, BiomeGuide.Guess?>(KEEP_GUESSES)
    private val pixel = BlockGuesser.Pixel()

    /** Invalidates any cached region biome guess overlapping lowres tile ([tileX], [tileZ]). */
    fun invalidateTile(tileX: Int, tileZ: Int) {
        val minRx = Math.floorDiv(tileX * tileSize, 512)
        val maxRx = Math.floorDiv((tileX + 1) * tileSize - 1, 512)
        val minRz = Math.floorDiv(tileZ * tileSize, 512)
        val maxRz = Math.floorDiv((tileZ + 1) * tileSize - 1, 512)
        for (rx in minRx..maxRx) for (rz in minRz..maxRz) {
            regionGuesses.remove(packXZ(rx, rz))
        }
    }

    /** Clears all cached region biome guesses to release memory. */
    fun clearGuesses() {
        regionGuesses.clear()
    }

    fun build(chunks: List<ChunkPos>, source: LowresSource): List<BuiltChunk> {
        if (chunks.isEmpty()) return emptyList()
        return chunks.mapNotNull { buildChunk(it, source) }
    }

    private fun buildChunk(pos: ChunkPos, source: LowresSource): BuiltChunk? {
        val states = arrayOfNulls<BlockState>(16 * 16 * height)
        val topYs = IntArray(256) { Int.MIN_VALUE }
        val depths = IntArray(256)
        val blockLights = ByteArray(256)
        val cellBiomes = arrayOfNulls<Holder<Biome>>(16)
        var minPlacedY = Int.MAX_VALUE
        var maxPlacedY = Int.MIN_VALUE

        fun index(x: Int, y: Int, z: Int) = ((y - minY) * 16 + z) * 16 + x

        fun neighborHeight(wx: Int, wz: Int, defaultY: Int): Int {
            val tile = source.tile(Math.floorDiv(wx, tileSize), Math.floorDiv(wz, tileSize))?.tile ?: return defaultY
            val i = Math.floorMod(wz, tileSize) * tileSize + Math.floorMod(wx, tileSize)
            return if (tile.colour[i] == 0) defaultY else tile.height[i].toInt().coerceIn(minY, minY + height - 1)
        }

        val activeGuide = guide
        val guess = if (activeGuide != null) {
            val rx = pos.x() shr 5
            val rz = pos.z() shr 5
            val key = packXZ(rx, rz)
            if (regionGuesses.containsKey(key)) regionGuesses[key]
            else runCatching { activeGuide.guess(source, rx, rz) }.getOrNull().also { regionGuesses[key] = it }
        } else null

        for (z in 0 until 16) for (x in 0 until 16) {
            val wx = pos.minBlockX + x
            val wz = pos.minBlockZ + z
            val tile = source.tile(Math.floorDiv(wx, tileSize), Math.floorDiv(wz, tileSize))?.tile ?: continue
            val ti = Math.floorMod(wz, tileSize) * tileSize + Math.floorMod(wx, tileSize)
            val colour = tile.colour[ti]
            if (colour == 0) continue

            val topY = tile.height[ti].toInt().coerceIn(minY, minY + height - 1)
            val col = z * 16 + x
            topYs[col] = topY
            blockLights[col] = tile.light[ti]

            val biomeKey = guess?.at(wx and 511, wz and 511)?.let(guesser::biomeKey)
            guesser.decide(colour, topY, biomeKey, pixel)

            val cell = (z / 4) * 4 + (x / 4)
            if (cellBiomes[cell] == null) cellBiomes[cell] = holderOf(pixel.biome)

            if (pixel.water) {
                val bedY = (topY - pixel.depth).coerceAtLeast(minY)
                val bottomY = SurfaceColumnMath.waterBottom(bedY, minY)
                depths[col] = topY - bedY
                for (y in bottomY..bedY) states[index(x, y, z)] = pixel.state
                val waterState = Blocks.WATER.defaultBlockState()
                for (y in bedY + 1..topY) states[index(x, y, z)] = waterState
                if (bottomY < minPlacedY) minPlacedY = bottomY
                if (topY > maxPlacedY) maxPlacedY = topY
            } else if (pixel.state.`is`(BlockTags.LEAVES)) {
                val nY = neighborHeight(wx, wz - 1, topY)
                val sY = neighborHeight(wx, wz + 1, topY)
                val eY = neighborHeight(wx + 1, wz, topY)
                val wY = neighborHeight(wx - 1, wz, topY)
                val minNeighbor = minOf(nY, sY, eY, wY)
                val canopyBottom = SurfaceColumnMath.leafBottom(topY, minY)
                for (y in canopyBottom..topY) states[index(x, y, z)] = pixel.state
                if (canopyBottom < minPlacedY) minPlacedY = canopyBottom
                if (topY > maxPlacedY) maxPlacedY = topY
                if (minNeighbor < canopyBottom) {
                    val groundTop = minNeighbor.coerceIn(minY, canopyBottom - 1)
                    val groundBottom = (groundTop - 1).coerceAtLeast(minY)
                    states[index(x, groundTop, z)] = Blocks.GRASS_BLOCK.defaultBlockState()
                    if (groundBottom < groundTop) states[index(x, groundBottom, z)] = Blocks.DIRT.defaultBlockState()
                    if (groundBottom < minPlacedY) minPlacedY = groundBottom
                }
            } else {
                val nY = neighborHeight(wx, wz - 1, topY)
                val sY = neighborHeight(wx, wz + 1, topY)
                val eY = neighborHeight(wx + 1, wz, topY)
                val wY = neighborHeight(wx - 1, wz, topY)
                val bottomY = SurfaceColumnMath.shellBottom(topY, nY, sY, eY, wY, minY)
                states[index(x, topY, z)] = pixel.state
                for (y in bottomY until topY) states[index(x, y, z)] = skirtState(pixel.state, topY - y)
                if (bottomY < minPlacedY) minPlacedY = bottomY
                if (topY > maxPlacedY) maxPlacedY = topY
            }
        }

        if (minPlacedY > maxPlacedY) return null

        val sectionCount = height / 16
        val minSectionY = Math.floorDiv(minY, 16)
        val occupied = SurfaceColumnMath.occupiedSectionRange(minSectionY, sectionCount, minPlacedY, maxPlacedY)
        val defaultBiome = cellBiomes.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: fallbackBiome

        val sections = Array(sectionCount) { s ->
            val blockStates = factory.createForBlockStates()
            val biomeStates = factory.createForBiomes()
            if (s in occupied) {
                for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                    val state = states[index(x, minY + s * 16 + y, z)] ?: continue
                    blockStates.getAndSetUnchecked(x, y, z, state)
                }
            }
            fillBiomes(biomeStates, cellBiomes, defaultBiome)
            LevelChunkSection(blockStates, biomeStates).also { if (s in occupied) it.recalcBlockCounts() }
        }

        val sky = Array(sectionCount) { DataLayer() }
        val blockLight = Array(sectionCount) { DataLayer() }
        val minOccupiedBlockY = (minSectionY + occupied.first) * 16
        val maxOccupiedBlockY = (minSectionY + occupied.last) * 16 + 15
        for (z in 0 until 16) for (x in 0 until 16) {
            val col = z * 16 + x
            val topY = topYs[col]
            if (topY == Int.MIN_VALUE) continue
            for (y in (topY + 1)..maxOccupiedBlockY) {
                sky[(y - minY) shr 4].set(x, (y - minY) and 15, z, 15)
            }
            val depth = depths[col]
            if (depth > 0) {
                for (d in 0 until depth) {
                    val wy = topY - d
                    if (wy < minOccupiedBlockY) break
                    sky[(wy - minY) shr 4].set(x, (wy - minY) and 15, z, (15 - d).coerceAtLeast(0))
                }
            }
            val emitted = blockLights[col].toInt() and 0x0F
            if (emitted > 0) {
                if (topY in minOccupiedBlockY..maxOccupiedBlockY) {
                    blockLight[(topY - minY) shr 4].set(x, (topY - minY) and 15, z, emitted)
                }
                val above = topY + 1
                if (above in minOccupiedBlockY..maxOccupiedBlockY) {
                    blockLight[(above - minY) shr 4].set(x, (above - minY) and 15, z, emitted)
                }
            }
        }

        return BuiltChunk(pos, minSectionY, sections, sky, blockLight, occupied.first, occupied.last)
    }

    private fun holderOf(key: ResourceKey<Biome>): Holder<Biome> = biomeHolders.getOrPut(key) {
        biomeRegistry.get(key).map<Holder<Biome>> { it }.orElse(fallbackBiome)
    }

    private fun skirtState(surface: BlockState, depthBelow: Int): BlockState {
        val block = surface.block
        return when {
            block in DIRT_TOPS -> if (depthBelow == 1) Blocks.DIRT.defaultBlockState() else Blocks.STONE.defaultBlockState()
            block == Blocks.SAND -> Blocks.SANDSTONE.defaultBlockState()
            block == Blocks.RED_SAND -> Blocks.RED_SANDSTONE.defaultBlockState()
            surface.`is`(BlockTags.LEAVES) -> surface
            else -> surface
        }
    }

    companion object {
        private const val KEEP_GUESSES = 4
        private val DIRT_TOPS: Set<Block> = setOf(
            Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM,
            Blocks.DIRT_PATH, Blocks.FARMLAND, Blocks.SNOW,
            Blocks.MOSS_CARPET, Blocks.ROOTED_DIRT,
        )
    }
}
