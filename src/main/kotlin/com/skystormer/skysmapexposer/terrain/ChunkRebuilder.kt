package com.skystormer.skysmapexposer.terrain

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.core.Direction
import net.minecraft.core.Holder
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import net.minecraft.world.level.block.state.properties.SlabType
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.io.IOException
import kotlin.math.abs
import kotlin.math.floor

/** A chunk rebuilt from BlueMap: its sections, and the light of each (index 0 = the lowest section). */
class BuiltChunk(
    val pos: ChunkPos,
    val minSectionY: Int,
    val sections: Array<LevelChunkSection>,
    val skyLight: Array<DataLayer>,
    val blockLight: Array<DataLayer>,
    val minOccupiedSection: Int = sections.indexOfFirst { !it.hasOnlyAir() }.let { if (it < 0) 0 else it },
    val maxOccupiedSection: Int = sections.indexOfLast { !it.hasOnlyAir() },
    /** What of it BlueMap really showed; the rest is filling. */
    val seen: SeenGround? = null,
)

/**
 * Rebuilds chunks from the faces BlueMap drew over them.
 *
 * Every face belongs to one block: the one just behind it, so the face's centre nudged against its
 * normal lands in that block. That gives each block BlueMap shows, with every texture seen on it,
 * which [TextureBlocks] turns back into a block. It gives the whole visible surface, not just the
 * top: a farm in the sky keeps its floor and walls, and the ground under it stays at its own height.
 *
 * What BlueMap leaves out is filled in by what must be there:
 * - a block whose underside BlueMap did not draw is resting on something solid, so the column is
 *   filled below it, down to the next block that was drawn;
 * - water is filled from its surface down to the floor (kelp and the like stand in it);
 * - light is the light BlueMap drew on each face, given to the space the face looks into, with
 *   open sky above each column's top;
 * - biomes come from the tints of grass, leaves and water ([BiomePicker]).
 *
 * Works on one small area at a time ([build]), so memory stays small however far the fill goes.
 */
class ChunkRebuilder(
    private val blocks: TextureBlocks,
    private val biomes: BiomePicker,
    private val factory: PalettedContainerFactory,
    private val minY: Int,
    private val height: Int,
    private val filterDeepCaves: Boolean = true,
) {
    private class Voxel {
        val textures = HashSet<String>(4)
        var down = false
        var up = false
        var edge = false
        var yMin = 1f
        var yMax = 0f
        var grass = 0
        var foliage = 0
        var water = 0
        var maxSun = 0
        var topAxis: Direction.Axis? = null
    }

    /** One hires tile: its faces, and where its corner is in the world. */
    class Tile(val faces: HiresTile, val originX: Int, val originZ: Int)

    /**
     * A map's texture list, looked at once per fill rather than for every face: which entries are
     * block textures, and which tint (grass, foliage, water) each one carries. Immutable, so the
     * rebuilders on several threads share one.
     */
    class Textures(names: List<String>) {
        val size = names.size
        /** The name of each block texture; null for any other (entities, items...). */
        val block: Array<String?> = Array(names.size) { names[it].takeIf { name -> name.contains(":block/") } }
        val kind = ByteArray(names.size) { i ->
            val name = block[i] ?: return@ByteArray NONE
            val short = TextureBlocks.short(name)
            when {
                short in GRASS -> KIND_GRASS
                short in FOLIAGE -> KIND_FOLIAGE
                name == TextureBlocks.WATER -> KIND_WATER
                else -> NONE
            }
        }

        private companion object {
            const val NONE: Byte = 0
        }
    }

    /** Every block of the chunk being built, reused from chunk to chunk: one rebuilder works on one thread. */
    private val states = arrayOfNulls<BlockState>(16 * 16 * height)

    /**
     * Rebuilds [chunks] (all within a small area) from [tiles], whose texture numbers index
     * [textureNames]. Chunks BlueMap drew nothing in are left out.
     */
    fun build(chunks: List<ChunkPos>, tiles: List<Tile>, textureNames: Textures): List<BuiltChunk> {
        if (chunks.isEmpty()) return emptyList()
        val minX = chunks.minOf { it.minBlockX }
        val maxX = chunks.maxOf { it.maxBlockX }
        val minZ = chunks.minOf { it.minBlockZ }
        val maxZ = chunks.maxOf { it.maxBlockZ }
        val voxels = Long2ObjectOpenHashMap<Voxel>()
        val light = Long2IntOpenHashMap()
        for (tile in tiles) read(tile, textureNames, minX, maxX, minZ, maxZ, voxels, light)
        return chunks.mapNotNull { chunk(it, voxels, light) }
    }

    private fun read(
        tile: Tile, names: Textures, minX: Int, maxX: Int, minZ: Int, maxZ: Int,
        voxels: Long2ObjectOpenHashMap<Voxel>, light: Long2IntOpenHashMap,
    ) {
        val faces = tile.faces
        val n = FloatArray(3)
        val centre = FloatArray(3)
        for (t in 0 until faces.triangles) {
            val textureNumber = faces.texture(t)
            if (textureNumber < 0 || textureNumber >= names.size) continue
            val texture = names.block[textureNumber] ?: continue
            for (axis in 0..2) n[axis] = faces.normal(t, axis)
            centre[0] = (faces.x(t, 0) + faces.x(t, 1) + faces.x(t, 2)) / 3f + tile.originX
            centre[1] = (faces.y(t, 0) + faces.y(t, 1) + faces.y(t, 2)) / 3f
            centre[2] = (faces.z(t, 0) + faces.z(t, 1) + faces.z(t, 2)) / 3f + tile.originZ
            val bx = floor(centre[0] - n[0] * 0.01f).toInt()
            val by = floor(centre[1] - n[1] * 0.01f).toInt()
            val bz = floor(centre[2] - n[2] * 0.01f).toInt()
            if (bx < minX || bx > maxX || bz < minZ || bz > maxZ || by < minY || by >= minY + height) continue
            val key = pack(bx, by, bz)
            val voxel = voxels.get(key) ?: Voxel().also {
                // A real piece has tens of thousands; this many means tiles built to use up memory.
                if (voxels.size >= MAX_VOXELS) throw IOException("BlueMap's 3D tiles here have far more blocks than any real map")
                voxels.put(key, it)
            }
            voxel.textures += texture
            for (corner in 0..2) {
                val y = faces.y(t, corner) - by
                if (y < voxel.yMin) voxel.yMin = y
                if (y > voxel.yMax) voxel.yMax = y
            }
            // Faces square to an axis and lying on the block's edge tell what touches the block.
            var lightKey = key
            // The axis the face is most square to; written out, as this runs for every face of every tile.
            val axis = if (abs(n[0]) >= abs(n[1]) && abs(n[0]) >= abs(n[2])) 0 else if (abs(n[1]) >= abs(n[2])) 1 else 2
            if (abs(n[axis]) > 0.99f) {
                val origin = when (axis) { 0 -> bx; 1 -> by; else -> bz }
                val along = centre[axis] - origin
                if (abs(along) < 0.01f || abs(along - 1f) < 0.01f) {
                    voxel.edge = true
                    val step = if (n[axis] > 0) 1 else -1
                    lightKey = pack(bx + if (axis == 0) step else 0, by + if (axis == 1) step else 0, bz + if (axis == 2) step else 0)
                }
                if (axis == 1) { if (n[1] < 0) voxel.down = true else voxel.up = true }
                if (axis != 1 && voxel.topAxis == null) {
                    val shortTex = TextureBlocks.short(texture)
                    if (shortTex.endsWith("_top") || shortTex.endsWith("_end")) {
                        voxel.topAxis = if (axis == 0) Direction.Axis.X else Direction.Axis.Z
                    }
                }
            }
            val faceSun = faces.sunlight(t)
            if (faceSun > voxel.maxSun) voxel.maxSun = faceSun
            when (names.kind[textureNumber]) {
                KIND_GRASS -> if (voxel.grass == 0) voxel.grass = faces.color(t)
                KIND_FOLIAGE -> if (voxel.foliage == 0) voxel.foliage = faces.color(t)
                KIND_WATER -> if (voxel.water == 0) voxel.water = faces.color(t)
            }
            // The space the face looks into: the next block for a face on the edge, the block's
            // own space for faces inside it (a water surface, a plant).
            val value = (faceSun shl 4) or faces.blocklight(t)
            val old = if (light.containsKey(lightKey)) light.get(lightKey) else -1
            light.put(lightKey, if (old < 0) value else (maxOf(old shr 4, value shr 4) shl 4) or maxOf(old and 15, value and 15))
        }
    }

    private fun chunk(pos: ChunkPos, voxels: Long2ObjectOpenHashMap<Voxel>, light: Long2IntOpenHashMap): BuiltChunk? {
        val states = states
        states.fill(null)
        fun index(x: Int, y: Int, z: Int) = ((y - minY) * 16 + z) * 16 + x
        val topGrid = IntArray(18 * 18) { Int.MIN_VALUE }
        for (gz in 0 until 18) for (gx in 0 until 18) {
            val wx = pos.minBlockX + gx - 1
            val wz = pos.minBlockZ + gz - 1
            for (y in minY + height - 1 downTo minY) {
                if (voxels.containsKey(pack(wx, y, wz))) {
                    topGrid[gz * 18 + gx] = y
                    break
                }
            }
        }
        val marks = ByteArray(16 * 16 * height)
        val openSky = BooleanArray(16 * 16)
        val drawn = Int2ObjectOpenHashMap<Set<String>>()
        val tints = arrayOfNulls<BiomePicker.Tints>(16)
        var minPlacedY = Int.MAX_VALUE
        var maxPlacedY = Int.MIN_VALUE
        for (x in 0 until 16) for (z in 0 until 16) {
            val wx = pos.minBlockX + x
            val wz = pos.minBlockZ + z
            val ownTop = topGrid[(z + 1) * 18 + (x + 1)]
            if (ownTop == Int.MIN_VALUE) continue
            var minSurf = ownTop
            for (dz in -1..1) for (dx in -1..1) {
                val nTop = topGrid[(z + 1 + dz) * 18 + (x + 1 + dx)]
                if (nTop != Int.MIN_VALUE && nTop < minSurf) minSurf = nTop
            }
            val caveCutoff = if (filterDeepCaves) minSurf - DEEP_CAVE_DEPTH else minY
            var fill: BlockState? = null
            var last = minY + height
            openSky[z * 16 + x] = voxels.get(pack(wx, ownTop, wz)).maxSun >= 15
            // Whether the space under the last drawn block is known to be open, down to the next drawn floor.
            var openBelow = false
            for (y in ownTop downTo minY) {
                val voxel = voxels.get(pack(wx, y, wz)) ?: continue
                if (y < caveCutoff && voxel.maxSun == 0) {
                    openBelow = false
                    continue
                }
                if (fill != null) {
                    for (fy in y + 1 until last) {
                        states[index(x, fy, z)] = fill
                        if (fy < minPlacedY) minPlacedY = fy
                        if (fy > maxPlacedY) maxPlacedY = fy
                    }
                }
                if (openBelow && voxel.up) for (gap in y + 1 until last) marks[index(x, gap, z)] = DrawnGround.BETWEEN
                openBelow = false
                marks[index(x, y, z)] = DrawnGround.UNREAD
                last = y
                val half = voxel.edge && (voxel.yMax <= 0.51f || voxel.yMin >= 0.49f)
                val block = blocks.pick(voxel.textures, half) ?: continue
                val state = stateFor(block, voxel)
                states[index(x, y, z)] = state
                marks[index(x, y, z)] = DrawnGround.DRAWN
                drawn.put(index(x, y, z), voxel.textures)
                if (y < minPlacedY) minPlacedY = y
                if (y > maxPlacedY) maxPlacedY = y
                val cell = (z / 4) * 4 + x / 4
                val tint = tints[cell] ?: BiomePicker.Tints().also { tints[cell] = it }
                if (voxel.grass != 0) tint.grass(voxel.grass)
                if (voxel.foliage != 0) tint.foliage(voxel.foliage)
                if (voxel.water != 0) tint.water(voxel.water)
                fill = when {
                    block == Blocks.WATER || block == Blocks.LAVA -> block.defaultBlockState()
                    block in IN_WATER || state.getValueOrElse(BlockStateProperties.WATERLOGGED, false) == true -> Blocks.WATER.defaultBlockState()
                    voxel.edge && !voxel.down -> fillerFor(block, voxel)
                    else -> null
                }
                openBelow = voxel.down || fill?.block is LiquidBlock
            }
            if (fill != null) {
                for (fy in minY until last) {
                    states[index(x, fy, z)] = fill
                    if (fy < minPlacedY) minPlacedY = fy
                    if (fy > maxPlacedY) maxPlacedY = fy
                }
            }
            for (y in caveCutoff.coerceAtLeast(minY) until minY + height) {
                val key = pack(wx, y, wz)
                if (voxels.containsKey(key) || !light.containsKey(key)) continue
                val state = states[index(x, y, z)]
                if (state == null || state.block is LiquidBlock) marks[index(x, y, z)] = DrawnGround.LOOKED_INTO
            }
        }
        if (minPlacedY > maxPlacedY) return null
        val seen = DrawnGround(height, marks, openSky, ::goneIfNotDrawn) { cell, state -> blocks.fits(state, drawn.get(cell)) }

        val sectionCount = height / 16
        val minSectionY = Math.floorDiv(minY, 16)
        val occupied = SurfaceColumnMath.occupiedSectionRange(minSectionY, sectionCount, minPlacedY, maxPlacedY)
        val cellBiomes = arrayOfNulls<Holder<Biome>>(16)
        for (cell in 0 until 16) cellBiomes[cell] = tints[cell]?.let(biomes::pick)
        val fallback = cellBiomes.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: biomes.fallback
        val sections = Array(sectionCount) { s ->
            val blockStates = factory.createForBlockStates()
            val biomeStates = factory.createForBiomes()
            if (s in occupied) {
                for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                    val state = states[index(x, minY + s * 16 + y, z)] ?: continue
                    blockStates.getAndSetUnchecked(x, y, z, state)
                }
            }
            fillBiomes(biomeStates, cellBiomes, fallback)
            LevelChunkSection(blockStates, biomeStates).also { if (s in occupied) it.recalcBlockCounts() }
        }

        // Light: open sky above each column's top, then what BlueMap drew.
        val sky = Array(sectionCount) { DataLayer() }
        val blockLight = Array(sectionCount) { DataLayer() }
        for (x in 0 until 16) for (z in 0 until 16) {
            var top = minY - 1
            for (y in minY + height - 1 downTo minY) if (states[index(x, y, z)] != null) { top = y; break }
            for (y in top + 1 until minY + height) sky[(y - minY) shr 4].set(x, (y - minY) and 15, z, 15)
            for (y in minY until minY + height) {
                val key = pack(pos.minBlockX + x, y, pos.minBlockZ + z)
                if (!light.containsKey(key)) continue
                val value = light.get(key)
                val s = (y - minY) shr 4
                val ly = (y - minY) and 15
                sky[s].set(x, ly, z, maxOf(sky[s].get(x, ly, z), value shr 4))
                blockLight[s].set(x, ly, z, value and 15)
            }
        }
        return BuiltChunk(pos, minSectionY, sections, sky, blockLight, occupied.first, occupied.last, seen)
    }

    private fun stateFor(block: Block, voxel: Voxel): BlockState {
        var state = block.defaultBlockState()
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
            val upper = voxel.textures.any { TextureBlocks.short(it).endsWith("_top") }
            state = state.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, if (upper) DoubleBlockHalf.UPPER else DoubleBlockHalf.LOWER)
        }
        if (state.hasProperty(BlockStateProperties.SLAB_TYPE)) {
            val type = when {
                voxel.yMax <= 0.51f -> SlabType.BOTTOM
                voxel.yMin >= 0.49f -> SlabType.TOP
                else -> SlabType.DOUBLE
            }
            state = state.setValue(BlockStateProperties.SLAB_TYPE, type)
        }
        if (state.hasProperty(BlockStateProperties.AXIS) && voxel.topAxis != null) {
            state = state.setValue(BlockStateProperties.AXIS, voxel.topAxis!!)
        }
        if (state.hasProperty(BlockStateProperties.WATERLOGGED) && TextureBlocks.WATER in voxel.textures && block != Blocks.WATER) {
            state = state.setValue(BlockStateProperties.WATERLOGGED, true)
        }
        return state
    }

    /** What the hidden part of the column under [block] is most likely made of. */
    private fun fillerFor(block: Block, voxel: Voxel): BlockState {
        val name = BuiltInRegistries.BLOCK.getKey(block).path
        if (block in DIRT_TOPS || name.endsWith("_carpet")) return Blocks.DIRT.defaultBlockState()
        val whole = voxel.yMin <= 0.01f && voxel.yMax >= 0.99f
        if (whole && !name.endsWith("_stairs") && !name.endsWith("_slab") && !name.endsWith("_leaves")) return block.defaultBlockState()
        return Blocks.STONE.defaultBlockState()
    }

    private fun pack(x: Int, y: Int, z: Int): Long =
        ((x.toLong() and 0x3FFFFFF) shl 38) or ((z.toLong() and 0x3FFFFFF) shl 12) or (y.toLong() and 0xFFF)

    companion object {
        private const val MAX_VOXELS = 400_000
        private const val DEEP_CAVE_DEPTH = 20
        private const val KIND_GRASS: Byte = 1
        private const val KIND_FOLIAGE: Byte = 2
        private const val KIND_WATER: Byte = 3
        private val GRASS = setOf("grass_block_top", "short_grass", "tall_grass_top", "tall_grass_bottom", "fern", "large_fern_top")
        private val FOLIAGE = setOf("oak_leaves", "jungle_leaves", "acacia_leaves", "dark_oak_leaves", "mangrove_leaves", "vine")
        private val DIRT_TOPS = setOf(Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM, Blocks.DIRT_PATH, Blocks.FARMLAND, Blocks.SNOW, Blocks.MOSS_CARPET, Blocks.ROOTED_DIRT)
        private val IN_WATER = setOf(Blocks.KELP, Blocks.KELP_PLANT, Blocks.SEAGRASS, Blocks.TALL_SEAGRASS, Blocks.BUBBLE_COLUMN)
    }
}

/** Puts the biome of each 4 × 4 cell of columns ([cells], z * 4 + x; [fallback] where unknown) into a section, at every height. */
internal fun fillBiomes(into: PalettedContainer<Holder<Biome>>, cells: Array<Holder<Biome>?>, fallback: Holder<Biome>) {
    for (cell in 0 until 16) {
        val biome = cells[cell] ?: fallback
        val x = cell and 3
        val z = cell shr 2
        //? if >=26.4 {
        /*// 26.4 keeps a biome per block.
        into.fillUnchecked(x * 4, 0, z * 4, x * 4 + 3, 15, z * 4 + 3, biome)
        *///?} else {
        for (y in 0 until 4) into.getAndSetUnchecked(x, y, z, biome)
        //?}
    }
}
