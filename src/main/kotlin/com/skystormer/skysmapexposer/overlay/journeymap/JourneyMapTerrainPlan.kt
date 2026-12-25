package com.skystormer.skysmapexposer.overlay.journeymap

import com.skystormer.skysmapexposer.overlay.CoverDates
import com.skystormer.skysmapexposer.overlay.TerrainRules
import com.mojang.blaze3d.platform.NativeImage
import com.skystormer.skysmapexposer.tiles.TileStore
import java.util.BitSet

/**
 * One square of BlueMap's terrain on JourneyMap's map, worked out on a builder thread: what it is
 * made from ([Job]), which of its cells show BlueMap ([wanted]) and their pixels ([paint]).
 * [JourneyMapTerrain] decides which squares to build and when, and puts the pictures up.
 */
internal object JourneyMapTerrainPlan {
    /** What a picture shows: its cells showing BlueMap, its scale, and the versions of its tiles. */
    class Made(val wanted: BitSet, val scale: Int, val versions: LongArray) {
        fun matches(other: Made): Boolean =
            scale == other.scale && wanted == other.wanted && versions.contentEquals(other.versions)
    }

    /**
     * The tiles under a square for its picture: a grid of the finest tiles from ([firstX], [firstZ]),
     * each READY, or the coarsest one standing in for it where [standIn], or null.
     */
    class Sources(val firstX: Int, val firstZ: Int, val across: Int, val down: Int, val tiles: Array<TileStore.Tile?>, val standIn: BooleanArray) {
        val versions = LongArray(tiles.size) { i ->
            val version = tiles[i]?.pictureVersion ?: 0L
            if (standIn[i]) -version else version
        }

        fun current(): Boolean = tiles.indices.all { i ->
            val tile = tiles[i]
            tile == null || tile.state == TileStore.State.READY &&
                tile.pictureVersion == if (standIn[i]) -versions[i] else versions[i]
        }

        fun at(blockX: Int, blockZ: Int, tileSize: Int): Int {
            val x = Math.floorDiv(blockX, tileSize) - firstX
            val z = Math.floorDiv(blockZ, tileSize) - firstZ
            return if (x !in 0 until across || z !in 0 until down) -1 else z * across + x
        }
    }

    /** Everything a square's picture is worked out from, gathered on the client thread for a builder. */
    class Job(
        val square: JourneyMapTerrain.Square, val sources: Sources, val tileSize: Int, val scale: Int,
        /** What JourneyMap shows of each region of the square (z by x), by chunk. */
        val regions: Array<BitSet>,
        /** When you last saw each chunk, for the regions JourneyMap shows anything of; null for the rest. */
        val seen: Array<IntArray?>,
        /**
         * When JourneyMap last wrote each region's picture in the map shown ([Clock] minutes), 0 for
         * none; null while that map's folder is still being listed.
         */
        val regionMinutes: IntArray?,
        val dates: CoverDates, val preferBlueMap: Boolean,
        /** The square's picture now, if any: a picture the same as it is not built again. */
        val old: Made?,
        val generation: Int,
    )

    /**
     * Off the client thread: which cells of [job]'s square show BlueMap, by [JourneyMapTerrain]'s
     * rules: where JourneyMap shows nothing, where it is from before the season, or where it is out of
     * date and BlueMap is newer. A cell is a chunk close up, and a pixel once a pixel covers a chunk or
     * more, so a far-out square costs what its picture does, not what its chunks do.
     */
    fun wanted(job: Job): BitSet {
        val square = job.square
        val sources = job.sources
        val size = job.tileSize
        val scale = job.scale
        val group = square.group
        val byPixel = scale >= 16
        // Rounded up: a tile size's factor need not divide the square; the last pixel runs a little past it.
        val side = (square.span + scale - 1) / scale
        val cells = if (byPixel) side else square.span / 16
        val wanted = BitSet(cells * cells)
        val firstChunkX = square.westX shr 4
        val firstChunkZ = square.northZ shr 4
        for (cz in 0 until cells) for (cx in 0 until cells) {
            val chunkX = if (byPixel) (square.westX + cx * scale) shr 4 else firstChunkX + cx
            val chunkZ = if (byPixel) (square.northZ + cz * scale) shr 4 else firstChunkZ + cz
            val middleX = (chunkX shl 4) + 8
            val middleZ = (chunkZ shl 4) + 8
            val slot = sources.at(middleX, middleZ, size)
            if (slot < 0) continue
            val tile = sources.tiles[slot] ?: continue
            val regionX = Math.floorDiv(chunkX, 32) - square.x * group
            val regionZ = Math.floorDiv(chunkZ, 32) - square.z * group
            if (regionX !in 0 until group || regionZ !in 0 until group) continue
            val inRegion = Math.floorMod(chunkZ, 32) * 32 + Math.floorMod(chunkX, 32)
            val region = regionZ * group + regionX
            // By the rule both maps share ([TerrainRules.wanted]): a gap is where JourneyMap shows nothing,
            // and ground you have not seen is dated by JourneyMap's picture of its region in the map shown.
            // Painting still tests pixel coverage, including partial chunks at BlueMap's edge.
            val shown = TerrainRules.wanted(
                tile, middleX, middleZ, sources.standIn[slot], job.preferBlueMap,
                job.dates, job.seen[region]?.get(inRegion) ?: 0, job.regionMinutes?.get(region),
            ) { !job.regions[region][inRegion] }
            if (shown) wanted.set(cz * cells + cx)
        }
        return wanted
    }

    /**
     * Off the client thread: the picture of [job]'s square, BlueMap in the [wanted] cells and
     * see-through elsewhere, from [tiles]' drawn pictures; closed again if it fails part way.
     */
    fun paint(job: Job, wanted: BitSet, tiles: TileStore): NativeImage {
        val square = job.square
        val sources = job.sources
        val size = job.tileSize
        val scale = job.scale
        val byPixel = scale >= 16
        val side = (square.span + scale - 1) / scale
        val cells = if (byPixel) side else square.span / 16
        val image = NativeImage(side, side, true)
        // Each tile's picture as read for this one: (pixels, blocks a pixel), or [NO_PICTURE] if it has
        // none, so a tile without one is read once rather than again for every pixel over it.
        val pictures = HashMap<TileStore.Tile, Pair<IntArray, Int>>()
        try {
            for (py in 0 until side) {
                val blockZ = square.northZ + py * scale
                for (px in 0 until side) {
                    val blockX = square.westX + px * scale
                    val cell = if (byPixel) py * cells + px else ((blockZ - square.northZ) shr 4) * cells + ((blockX - square.westX) shr 4)
                    if (!wanted[cell]) continue
                    val slot = sources.at(blockX, blockZ, size)
                    if (slot < 0) continue
                    val tile = sources.tiles[slot] ?: continue
                    val per = tile.blocksPerPixel
                    val reach = tile.tileSize * per
                    val inX = Math.floorDiv(blockX - tile.key.x * reach, per)
                    val inZ = Math.floorDiv(blockZ - tile.key.z * reach, per)
                    if (inX !in 0 until tile.tileSize || inZ !in 0 until tile.tileSize || !tile.hasDataAt(inX, inZ)) continue
                    val picture = pictures.getOrPut(tile) {
                        // The finest tile's own smaller copy when it has one at this scale, else its
                        // full one, sampled; a coarsest tile standing in, as it is. Sea floor in, either way.
                        val smaller = if (sources.standIn[slot] || scale == 1) null else tiles.drawnPicture(tile, scale)
                        smaller?.let { it to scale } ?: tiles.drawnPicture(tile, 1)?.let { it to 1 } ?: NO_PICTURE
                    }
                    if (picture === NO_PICTURE) continue
                    val (pixels, factor) = picture
                    val pictureSide = tile.tileSize / factor
                    val colour = pixels[(inZ / factor).coerceAtMost(pictureSide - 1) * pictureSide + (inX / factor).coerceAtMost(pictureSide - 1)]
                    if (colour != 0) image.setPixel(px, py, colour or OPAQUE)
                }
            }
        } catch (e: Exception) {
            image.close()
            throw e
        }
        return image
    }

    private const val OPAQUE = 0xFF000000.toInt()

    /** Stands for a tile with no picture in [paint]'s table, which a stored null would not: it reads as absent. */
    private val NO_PICTURE: Pair<IntArray, Int> = IntArray(0) to 0
}
