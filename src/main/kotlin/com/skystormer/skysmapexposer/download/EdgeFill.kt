package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Worlds
import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.serverdata.ShownLayer
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.serverdata.MapEdge
import com.skystormer.skysmapexposer.serverdata.MapLand
import com.skystormer.skysmapexposer.serverdata.MapQueue
import com.skystormer.skysmapexposer.serverdata.Protocol
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.SurfaceColumns
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.terrain.LiveSync
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.SectionPos
import net.minecraft.world.level.LightLayer
import java.util.BitSet
import java.util.concurrent.Executors

/**
 * Fills in the ring your map leaves empty around the loaded chunks ([MapEdge]), from those chunks themselves. Runs wherever
 * this mod may write into your map anyway ([mayFill]), with or without land from the server. The map's live writer takes the
 * chunks from [nextPatch], copies the region first, and only fills what is empty. You are there, so the land is yours like
 * any other, and no record is made of it. In a dimension with a ceiling it goes on the layer the map shows ([ShownLayer]).
 */
internal object EdgeFill {

    /** The one for the dimension you are in. Null while nothing may be filled in. */
    @Volatile private var current: Ring? = null

    /**
     * Whether the ring may be filled in: only with something on that writes into your map, [liveSync] of the map or the
     * [serverLand], on a map that takes land where you are, and if neither you nor the server want your maps left alone.
     */
    fun mayFill(liveSync: Boolean, serverLand: Boolean, mapTakesLand: Boolean, mapsAllowed: Boolean): Boolean = (liveSync || serverLand) && mapTakesLand && mapsAllowed

    private fun mayFill(level: ClientLevel): Boolean = mayFill(
        liveSync = LiveSync.keepsMap(MapExposerClient.dimensionOf(level)),
        // Not on a server that sends none: then nothing is to change your map by itself.
        serverLand = MapLand.current != null && ServerData.range != null && ServerData.onMaps && !ServerData.paused,
        mapTakesLand = MapMods.adapter?.takesServerLand(level) == true,
        mapsAllowed = ServerData.mayFillMaps,
    )

    /** Client thread, every tick. */
    fun tick(client: Minecraft) {
        val level = client.level
        val records = ServerRecords.current
        if (level == null || records == null || Worlds.waiting || !mayFill(level)) return forget()
        val dimension = MapExposerClient.dimensionOf(level)
        val drawn = if (level.dimensionType().hasCeiling()) ShownLayer.now(level) ?: return else null
        val ring = current?.takeIf { it.dimension == dimension && it.records === records && it.drawn?.folder == drawn?.folder } ?: Ring(dimension, records, drawn).also {
            forget()
            current = it
        }
        ring.tick(client, level)
    }

    /** Drops what is not written yet. */
    fun forget() {
        current?.clear()
        current = null
    }

    /** The next region for the map to write, or null. Client thread. */
    fun nextPatch(): LivePatch? = current?.nextPatch()

    /** What is on its way for a chunk, for the shading of the land beside it. Any thread. */
    fun columnsAt(dimension: String, chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? = current?.takeIf { it.dimension == dimension }?.columnsAt(chunkX, chunkZ)

    /** A chunk of the ring: what the surface shows of it, or its blocks where there are layers. */
    private class Seen(val columns: SharedTerrain.SharedChunk?, val sections: Array<Section>?)

    private class Ring(val dimension: String, val records: ServerRecords, val drawn: MapLayers.Drawn?) {
        private val queue = MapQueue<Seen>(if (drawn == null) MOST_WAITING else MOST_WITH_BLOCKS)
        private val prepared = PreparedPatch(WORKER)
        private val edge = MapEdge()
        private var toFill: List<Long> = emptyList()
        private var ticks = 0

        /** A few chunks each tick, and now and then a look at which are at the edge. */
        fun tick(client: Minecraft, level: ClientLevel) {
            val waiting = toFill
            if (waiting.isNotEmpty()) {
                toFill = waiting.drop(PER_TICK)
                for (at in waiting.take(PER_TICK)) fill(level, Protocol.x(at), Protocol.z(at))
            }
            if (++ticks % LOOK_TICKS != 0 || queue.isFull) return
            val at = client.player?.chunkPosition() ?: return
            val atEdge = MapEdge.of(at.x(), at.z(), client.options.effectiveRenderDistance + 1) { x, z -> MapExposerClient.hasServersChunk(level, x, z) }
            toFill = edge.next(atEdge, System.currentTimeMillis(), MOST_AT_ONCE)
        }

        /** The blocks are copied here, as the game may change them, and looked through on a thread of its own. */
        private fun fill(level: ClientLevel, x: Int, z: Int) {
            if (queue.find(x, z) != null || !MapExposerClient.hasServersChunk(level, x, z)) return
            val chunk = level.chunkSource.getChunk(x, z, false) ?: return
            val light = level.lightEngine.getLayerListener(LightLayer.BLOCK)
            val sections = Array(chunk.sections.size) {
                val y = level.minSectionY + it
                Section(y, chunk.sections[it].copy(), light.getDataLayerData(SectionPos.of(x, y, z))?.copy(), null)
            }
            WORKER.execute {
                Log.guarded("Could not fill in a chunk at the edge of your map") {
                    val seen = if (drawn != null) Seen(null, sections) else SurfaceColumns.of(sections)?.let { Seen(it, null) }
                    if (seen != null && current === this) queue.add(x, z, seen, System.currentTimeMillis())
                }
            }
        }

        fun nextPatch(): LivePatch? {
            val client = Minecraft.getInstance()
            val at = client.player?.chunkPosition() ?: return null
            fun next(on: MapLayers.Drawn?) = queue.next(at.x(), at.z(), System.currentTimeMillis())?.let { Patch(this, it, on) }
            if (drawn == null) return next(null)
            // As it is just now: where it starts goes with your height.
            val now = client.level?.let(ShownLayer::now)?.takeIf { it.folder == drawn.folder } ?: return null
            return prepared.next { next(now) }
        }

        fun columnsAt(chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? = queue.find(chunkX, chunkZ)?.columns

        fun sectionsAt(chunkX: Int, chunkZ: Int): Array<Section>? = queue.find(chunkX, chunkZ)?.sections

        fun clear() = queue.clear()

        /** The map has something at chunk ([x], [z]) now. */
        fun done(x: Int, z: Int) = edge.done(Protocol.pack(x, z))

        fun done(batch: MapQueue.Batch<Seen>) = queue.done(batch, System.currentTimeMillis())

        fun putBack(batch: MapQueue.Batch<Seen>, failed: Boolean) = queue.putBack(batch, System.currentTimeMillis(), failed)
    }

    /** One region of the ring for the map's live writer. */
    private class Patch(private val ring: Ring, private val batch: MapQueue.Batch<Seen>, override val drawn: MapLayers.Drawn?) :
        LandPatch(ring.dimension, batch.regionX, batch.regionZ, { batch[it]?.columns }) {

        init {
            for (index in 0 until CHUNKS_PER_REGION) if (batch[index] != null) fillEmpty.set(index)
        }

        override val records: ServerRecords get() = ring.records
        override val isCurrent: Boolean get() = ServerRecords.current === ring.records

        /** Asked again, as a setting may have changed since the last tick. */
        override val switchedOn: Boolean get() = current === ring && Minecraft.getInstance().level?.let(::mayFill) == true

        override fun sectionsAt(chunkX: Int, chunkZ: Int): Array<Section>? = ring.sectionsAt(chunkX, chunkZ)

        override fun beside(chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? =
            ring.columnsAt(chunkX, chunkZ) ?: MapLand.current?.columnsAt(dimension, chunkX, chunkZ)

        /** Never: it is the real chunk, and it only goes where the map has nothing. */
        override fun leaveAlone(level: ClientLevel?, chunkX: Int, chunkZ: Int): Boolean = false

        override fun wrote(chunks: Collection<Pair<Int, Int>>, newBiomes: Collection<Pair<Int, Int>>) = chunks.forEach { (x, z) -> ring.done(x, z) }

        override fun recordOutcome(synced: BitSet, external: BitSet) {
            external.stream().forEach { ring.done(InRegion.x(regionX, it), InRegion.z(regionZ, it)) }
            ring.done(batch)
        }

        override fun putBack(failed: Boolean) = ring.putBack(batch, failed)
    }

    /** About 7 KB each. */
    private const val MOST_WAITING = 1000

    /** About 40 KB each. The ring itself is hardly ever more than 200. */
    private const val MOST_WITH_BLOCKS = 300
    private const val LOOK_TICKS = 40
    private const val PER_TICK = 2
    private const val MOST_AT_ONCE = 60
    private val WORKER = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer map edge"))
}
