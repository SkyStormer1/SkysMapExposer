package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.download.LivePatch
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.LightLayer
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Your map: Xaero's World Map or JourneyMap, whichever this mod draws on. Chunks are turned into what the map shows of them
 * ([SurfaceColumns]) and wait here by region ([MapQueue]). The map's live writer takes them from [nextPatch] and copies each
 * region before it writes, as it does for BlueMap. Only the surface is written.
 */
internal class MapLand(private val dimension: String, private val records: ServerRecords) : LandTarget {
    override val name = NAME

    /** What a chunk shows on a map, and the second the server's copy of it is from. */
    class Seen(
        val columns: SharedTerrain.SharedChunk, val time: Long, val biomesKnown: Boolean,
        /** Not sent for far terrain, but the real chunk, at the edge of what the game has loaded ([MapEdge]). Only fills what is empty. */
        val atEdge: Boolean = false,
    )

    private val queue = MapQueue<Seen>(MOST_WAITING)

    /** Came while there was no room, and asked for again later. Only while the map is stuck ([full]). */
    private val leftOut = ConcurrentHashMap.newKeySet<Long>()

    init {
        current = this
    }

    /**
     * A map that is slow holds the server back. One that is stuck, because a big download is running or it shows another
     * dimension, must not keep land from Bobby and the others, so it does not count.
     */
    override val full: Boolean get() = queue.isFull && System.currentTimeMillis() - queue.movedAt < STUCK_AFTER_MS

    override fun held(positions: List<ChunkPos>): List<Held> = positions.map { pos ->
        queue.find(pos.x(), pos.z())?.let { Held(Origin.SERVER, it.time) } ?: ServerGround.held(records, dimension, pos.x(), pos.z())
    }

    override fun write(chunk: SentChunk, merge: Boolean, mayWrite: () -> Boolean): Boolean {
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        // Nothing but air leaves the map as it is.
        val columns = SurfaceColumns.of(chunk.sections) ?: return true
        if (!mayWrite()) return true
        val seen = Seen(columns, chunk.time, !SurfaceColumns.hasUnknownBiome(columns))
        if (!queue.add(x, z, seen, System.currentTimeMillis())) leftOut.add(Protocol.pack(x, z))
        return true
    }

    override fun settle(dropped: (ChunkPos) -> Unit) {
        fun drop(at: Long) = dropped(ChunkPos(Protocol.x(at), Protocol.z(at)))
        queue.takeDropped().forEach(::drop)
        if (leftOut.isEmpty() || queue.size > MOST_WAITING / 2) return
        for (at in leftOut.take(ASK_AGAIN)) if (leftOut.remove(at)) drop(at)
    }

    private val edge = MapEdge()
    private var ticks = 0

    /** Fills in the ring the map leaves empty around the loaded chunks, from those chunks themselves, a few each tick. */
    override fun tick() {
        val waiting = toFill
        if (waiting.isNotEmpty()) {
            toFill = waiting.drop(EDGE_PER_TICK)
            val level = Minecraft.getInstance().level ?: return
            for (at in waiting.take(EDGE_PER_TICK)) fill(level, Protocol.x(at), Protocol.z(at))
        }
        if (++ticks % EDGE_TICKS != 0 || !ServerData.onMaps || ServerData.paused || queue.isFull) return
        val client = Minecraft.getInstance()
        val level = client.level?.takeIf { MapExposerClient.dimensionOf(it) == dimension } ?: return
        val at = client.player?.chunkPosition() ?: return
        toFill = edge.next(MapEdge.of(at.x(), at.z(), client.options.effectiveRenderDistance + 1) { x, z -> MapExposerClient.hasServersChunk(level, x, z) }, System.currentTimeMillis(), MOST_AT_EDGE)
    }

    private var toFill: List<Long> = emptyList()

    /** The blocks are copied here, as the game may change them, and looked through on a thread of its own. */
    private fun fill(level: ClientLevel, x: Int, z: Int) {
        if (MapExposerClient.dimensionOf(level) != dimension || queue.find(x, z) != null || !isRealNow(level, x, z)) return
        val chunk = level.chunkSource.getChunk(x, z, false) ?: return
        val light = level.lightEngine.getLayerListener(LightLayer.BLOCK)
        val sections = Array(chunk.sections.size) {
            val y = level.minSectionY + it
            Section(y, chunk.sections[it].copy(), light.getDataLayerData(SectionPos.of(x, y, z))?.copy(), null)
        }
        EDGES.execute {
            Log.guarded("Could not fill in a chunk at the edge of your map") {
                val now = System.currentTimeMillis()
                val columns = SurfaceColumns.of(sections)
                if (columns != null && current === this) queue.add(x, z, Seen(columns, now / 1000L, biomesKnown = true, atEdge = true), now)
            }
        }
    }

    override fun close() {
        if (current === this) current = null
        queue.clear()
    }

    /** The next region for the map to write, or null. Client thread. */
    fun nextPatch(): LivePatch? {
        if (!ServerData.onMaps || ServerData.paused) return null
        val client = Minecraft.getInstance()
        val at = client.player?.chunkPosition() ?: return null
        val now = System.currentTimeMillis()
        val batch = queue.next(at.x(), at.z(), now) ?: return null
        val patch = Patch(batch)
        for (index in 0 until MapQueue.CHUNKS) {
            val seen = batch[index] ?: continue
            val (x, z) = batch.regionX * 32 + (index and 31) to batch.regionZ * 32 + (index shr 5)
            if (seen.atEdge) {
                patch.fillEmpty.set(index)
                continue
            }
            if (isRealNow(client.level, x, z)) continue
            if (ServerGround.mayReplace(records, dimension, x, z, seen.time)) patch.replace.set(index)
            else if (!records.worldMapSyncIndex.isExternal(dimension, x, z)) patch.fillEmpty.set(index)
        }
        if (!patch.replace.isEmpty || !patch.fillEmpty.isEmpty) return patch
        queue.done(batch, now)
        return null
    }

    private fun isRealNow(level: ClientLevel?, x: Int, z: Int) =
        level != null && MapExposerClient.dimensionOf(level) == dimension && MapExposerClient.hasServersChunk(level, x, z)

    /** What is on its way for a chunk, for the shading at the edge of the region beside it. Any thread. */
    fun columnsAt(chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? = queue.find(chunkX, chunkZ)?.columns

    /** One region of the server's land for the map's live writer. */
    inner class Patch(private val batch: MapQueue.Batch<Seen>) : LivePatch(dimension, batch.regionX, batch.regionZ, BitSet(CHUNKS_PER_REGION), BitSet(CHUNKS_PER_REGION)) {

        /** Its chunks as they go onto the map. */
        val land = SharedTerrain.Region(regionX, regionZ).also { for (index in 0 until MapQueue.CHUNKS) it.chunks[index] = batch[index]?.columns }

        /** Its picture for JourneyMap, where JourneyMap can't paint it itself. */
        @Volatile var picture: IntArray? = null

        /** Chunks JourneyMap may still name an older biome in ([JourneyMapLiveSync][com.skystormer.skysmapexposer.download.journeymap.JourneyMapLiveSync]). */
        @Volatile var oldBiomes: BitSet? = null

        override val records: ServerRecords get() = this@MapLand.records
        // Also in another dimension by now: what was written there still has to be noted.
        override val isCurrent: Boolean get() = ServerRecords.current === records
        override val switchedOn: Boolean get() = current === this@MapLand && ServerData.onMaps

        /** What is beside the region and also on its way. */
        fun beside(chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? = columnsAt(chunkX, chunkZ)

        override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int): Int = if (land.chunks[chunkInRegionZ * 32 + chunkInRegionX] != null) 256 else 0

        override fun flatColour(px: Int, pz: Int): Int = picture?.get(pz * SIDE + px) ?: 0

        /** The game has the real chunk now, or you were there since this was put together. */
        override fun leaveAlone(level: ClientLevel?, chunkX: Int, chunkZ: Int): Boolean {
            val index = MapQueue.indexOf(chunkX, chunkZ)
            // Its land is the real chunk's, and it only goes where the map has nothing.
            if (batch[index]?.atEdge == true) return false
            if (isRealNow(level, chunkX, chunkZ)) return true
            return replace.get(index) && !ServerGround.mayReplace(records, dimension, chunkX, chunkZ, batch[index]?.time ?: return true)
        }

        override fun wrote(chunks: Collection<Pair<Int, Int>>, newBiomes: Collection<Pair<Int, Int>>) {
            for ((x, z) in chunks) {
                val index = MapQueue.indexOf(x, z)
                val seen = batch[index] ?: continue
                // You are there, so it is yours like any other, and no record has to say more.
                if (seen.atEdge) {
                    edge.done(Protocol.pack(x, z))
                    continue
                }
                ServerGround.note(records, dimension, x, z, seen.time, seen.biomesKnown && oldBiomes?.get(index) != true, map)
            }
        }

        /** The map turned out to name no older biome in [chunks] after all. Client thread. */
        fun biomesAreRight(chunks: BitSet) = chunks.stream().forEach { index ->
            val seen = batch[index] ?: return@forEach
            val (x, z) = regionX * 32 + (index and 31) to regionZ * 32 + (index shr 5)
            // Not if something else was written there since.
            if (seen.biomesKnown && records.mapServed.lastSeen(dimension, x, z) == -seen.time.toInt()) ServerGround.note(records, dimension, x, z, seen.time, biomesKnown = true, map)
        }

        override fun recordOutcome(synced: BitSet, external: BitSet) {
            val level = Minecraft.getInstance().level
            val left = ArrayList<Int>()
            for (index in 0 until MapQueue.CHUNKS) {
                if (!replace.get(index) && !fillEmpty.get(index)) continue
                val (x, z) = regionX * 32 + (index and 31) to regionZ * 32 + (index shr 5)
                if (batch[index]?.atEdge == true) {
                    if (external.get(index)) edge.done(Protocol.pack(x, z))
                    continue
                }
                when {
                    // Noted in [wrote].
                    synced.get(index) -> Unit
                    external.get(index) -> if (!ServerGround.isServers(records, dimension, x, z)) records.worldMapSyncIndex.markExternal(dimension, x, z)
                    !leaveAlone(level, x, z) -> left += index
                }
            }
            queue.done(batch, System.currentTimeMillis(), left)
        }

        override fun putBack(failed: Boolean) = queue.putBack(batch, System.currentTimeMillis(), failed)
    }

    companion object {
        /** What it is called among the mods the server's land goes to. */
        const val NAME = "Map"

        /** The one land is being taken for now. */
        @Volatile var current: MapLand? = null
            private set

        /** About 7 KB each. */
        private const val MOST_WAITING = 6000
        private const val STUCK_AFTER_MS = 60_000L
        private const val ASK_AGAIN = 256

        private const val EDGE_TICKS = 40
        private const val EDGE_PER_TICK = 2
        private const val MOST_AT_EDGE = 60
        private val EDGES = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer map edge"))

        /** The pixels along one side of a region. */
        private const val SIDE = 512
    }
}
