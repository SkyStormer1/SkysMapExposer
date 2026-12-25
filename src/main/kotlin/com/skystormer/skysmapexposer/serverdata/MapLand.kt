package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.isSameFolder
import com.skystormer.skysmapexposer.InRegion
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.download.EdgeFill
import com.skystormer.skysmapexposer.download.LandPatch
import com.skystormer.skysmapexposer.download.LivePatch
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.PreparedPatch
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Your map: Xaero's World Map or JourneyMap, whichever this mod draws on. Chunks are turned into what the map shows of them
 * ([SurfaceColumns]) and wait here by region ([MapQueue]). The map's live writer takes them from [nextPatch] and copies each
 * region before it writes, as it does for BlueMap.
 *
 * Only the surface is written, except in a dimension with a ceiling. A map has a layer there for every 16 blocks of height,
 * and what goes on it is the one it shows ([ShownLayer]). So the chunks themselves are kept there ([kept]), and as soon as
 * the map shows another layer, that one is drawn from them. What waits is then only which chunks to draw.
 */
internal class MapLand(private val dimension: String, private val records: ServerRecords, private val kept: LayerLand? = null) : LandTarget {
    override val name = NAME

    /** What a chunk shows on a map, and the second the server's copy of it is from. No columns where the chunk is [kept]: they are looked for later. */
    class Seen(val columns: SharedTerrain.SharedChunk?, val time: Long, val biomesKnown: Boolean)

    /** What waits for one layer of the map, [drawn], or for the surface. */
    class Line(val drawn: MapLayers.Drawn?, most: Int) {
        val queue = MapQueue<Seen>(most)
        val prepared = PreparedPatch(Land.WORKERS)
    }

    /** With [kept] it has no layer until the map shows one. */
    @Volatile private var line = Line(null, MOST_WAITING)

    /** Came while there was no room, and asked for again later. Only while the map is stuck ([full]). */
    private val leftOut = ConcurrentHashMap.newKeySet<Long>()

    /** Chunks a cave layer turned out to have already, from who knows where. Not tried again until you rejoin. By the layer's folder. */
    private val leftAlone = ConcurrentHashMap<Any, MutableSet<Long>>()

    init {
        current = this
    }

    /**
     * A map that is slow holds the server back. One that is stuck, because a big download is running or it shows another
     * dimension, must not keep land from Bobby and the others, so it does not count. Nor does one whose land is [kept].
     */
    override val full: Boolean get() = kept == null && line.queue.isFull && System.currentTimeMillis() - line.queue.movedAt < STUCK_AFTER_MS

    override fun held(positions: List<ChunkPos>): List<Held> = positions.map { pos ->
        // You may have been there, but at another height. So the server is asked for all it has, and each layer then decides for itself.
        if (kept != null) return@map kept.time(pos.x(), pos.z(), at).let { if (it == 0L) Held.NOTHING else Held(Origin.SERVER, it) }
        line.queue.find(pos.x(), pos.z())?.let { Held(Origin.SERVER, it.time) } ?: ServerGround.held(records, dimension, pos.x(), pos.z(), map)
    }

    override fun write(chunk: SentChunk, merge: Boolean, mayWrite: () -> Boolean): Boolean {
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        if (kept != null) {
            if (chunk.allAir || !mayWrite()) return true
            kept.put(x, z, chunk.time, chunk.sections, at)
            line.takeIf { it.drawn != null }?.queue?.add(x, z, Seen(null, chunk.time, true), System.currentTimeMillis())
            return true
        }
        // Nothing but air leaves the map as it is.
        val columns = SurfaceColumns.of(chunk.sections) ?: return true
        if (!mayWrite()) return true
        val seen = Seen(columns, chunk.time, !SurfaceColumns.hasUnknownBiome(columns))
        if (!line.queue.add(x, z, seen, System.currentTimeMillis())) leftOut.add(Protocol.pack(x, z))
        return true
    }

    override fun settle(dropped: (ChunkPos) -> Unit) {
        fun drop(at: Long) = dropped(ChunkPos(Protocol.x(at), Protocol.z(at)))
        // One that is still kept is drawn when its layer is shown again.
        line.queue.takeDropped().filter { kept == null || kept.time(Protocol.x(it), Protocol.z(it)) == 0L }.forEach(::drop)
        if (leftOut.isEmpty() || line.queue.size > MOST_WAITING / 2) return
        for (at in leftOut.take(ASK_AGAIN)) if (leftOut.remove(at)) drop(at)
    }

    /** Whether the map turned to another of the server's worlds since the chunks here were kept. Client thread. */
    fun isOfAnotherMap(): Boolean = kept != null && MapMods.adapter?.mappedFolder(dimension)?.let(ServerRecords::mapKey).let { it != null && it != kept.map }

    /** The map [held] last answered for; null while it did not say which it is. Client thread. */
    private var answeredFor: Path? = MapMods.adapter?.mappedFolder(dimension)

    /**
     * Whether the map has turned to another of the server's worlds since, or only now says which it shows: what it has is to be
     * looked up again then, or that world stays black. True once for each. With layers it is opened anew ([isOfAnotherMap]). Client thread.
     */
    fun turned(): Boolean {
        val now = (if (kept == null) MapMods.adapter?.mappedFolder(dimension) else null) ?: return false
        if (isSameFolder(answeredFor, now)) return false
        answeredFor = now
        map = now
        return true
    }

    override fun close() {
        if (current === this) current = null
        line.queue.clear()
        kept?.close()
        if (kept != null) Land.WORKERS.execute { kept.closeFiles() }
    }

    /** The folder of the map's surface in this dimension, of whichever world it shows; null until it says. For the working threads. */
    @Volatile private var map: Path? = MapMods.adapter?.mappedFolder(dimension)

    /** Where you are, for the working threads. */
    @Volatile private var at = Minecraft.getInstance().player?.chunkPosition()?.let { it.x() to it.z() } ?: (0 to 0)

    /** Has the layer the map shows drawn from now on. What waited for the one before is dropped, as it is still [kept]. Client thread. */
    private fun follow(drawn: MapLayers.Drawn): Line {
        line.takeIf { it.drawn?.folder == drawn.folder }?.let { return it }
        val next = Line(drawn, MOST_KEPT)
        line = next
        Land.WORKERS.execute {
            val now = System.currentTimeMillis()
            kept?.forEach { x, z, time -> if (line === next && !isDone(drawn, x, z)) next.queue.add(x, z, Seen(null, time, true), now) }
        }
        return next
    }

    /** Whether there is nothing to draw at a chunk that is [kept] on the layer [drawn]. */
    private fun isDone(drawn: MapLayers.Drawn, x: Int, z: Int): Boolean =
        ServerGround.isDrawn(ServerGround.onLayer(records, dimension, x, z, drawn.folder), kept?.cameAt(x, z) ?: 0) || leftAlone[drawn.folder]?.contains(Protocol.pack(x, z)) == true

    /** The next region for the map to write, or null. Client thread. */
    fun nextPatch(): LivePatch? {
        if (!ServerData.onMaps || ServerData.paused) return null
        val client = Minecraft.getInstance()
        val player = client.player?.chunkPosition() ?: return null
        at = player.x() to player.z()
        MapMods.adapter?.mappedFolder(dimension)?.let { map = it }
        if (kept == null) return patchOf(line, client.level)
        val level = client.level?.takeIf { MapExposerClient.dimensionOf(it) == dimension } ?: return null
        // Its start goes with your height, so it is the one of just now that counts.
        val drawn = ShownLayer.now(level) ?: return null
        val line = follow(drawn)
        return line.prepared.next { patchOf(line, level, drawn) }
    }

    private fun patchOf(line: Line, level: ClientLevel?, drawn: MapLayers.Drawn? = null): Patch? {
        val now = System.currentTimeMillis()
        val batch = line.queue.next(at.first, at.second, now) ?: return null
        val patch = Patch(line, batch, drawn)
        for (index in 0 until MapQueue.CHUNKS) {
            val seen = batch[index] ?: continue
            val (x, z) = InRegion.x(batch.regionX, index) to InRegion.z(batch.regionZ, index)
            if (isRealNow(level, x, z)) continue
            if (mayReplace(patch.drawn, x, z, seen.time)) patch.replace.set(index)
            else if (patch.isCave || !records.worldMapSyncIndex.isExternal(dimension, x, z)) patch.fillEmpty.set(index)
        }
        if (!patch.replace.isEmpty || !patch.fillEmpty.isEmpty) return patch
        line.queue.done(batch, now)
        return null
    }

    /** Whether the server's copy from second [time] may go over what the map has there, on the layer [drawn] or on the surface. */
    private fun mayReplace(drawn: MapLayers.Drawn?, x: Int, z: Int, time: Long): Boolean =
        if (drawn == null || drawn.layer == MapLayers.SURFACE) ServerGround.mayReplace(records, dimension, x, z, time, map)
        else ServerGround.mayReplace(ServerGround.onLayer(records, dimension, x, z, drawn.folder), time)

    private fun isRealNow(level: ClientLevel?, x: Int, z: Int) =
        level != null && MapExposerClient.dimensionOf(level) == dimension && MapExposerClient.hasServersChunk(level, x, z)

    /** What is on its way for a chunk, for the shading at the edge of the region beside it. Any thread. */
    fun columnsAt(chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? = line.queue.find(chunkX, chunkZ)?.columns

    /** [columnsAt], if it is for [dimension]. */
    fun columnsAt(dimension: String, chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? = if (dimension == this.dimension) columnsAt(chunkX, chunkZ) else null

    /** One region of the server's land for the map's live writer. */
    inner class Patch(private val line: Line, private val batch: MapQueue.Batch<Seen>, override val drawn: MapLayers.Drawn?) :
        LandPatch(dimension, batch.regionX, batch.regionZ, { batch[it]?.columns }) {

        /** It goes on a cave layer, which the records of the whole chunk say nothing about ([ServerGround.OnLayer]). */
        val isCave: Boolean get() = layer != MapLayers.SURFACE

        /** Chunks JourneyMap may still name an older biome in ([JourneyMapLiveSync][com.skystormer.skysmapexposer.download.journeymap.JourneyMapLiveSync]). */
        @Volatile var oldBiomes: BitSet? = null

        override val records: ServerRecords get() = this@MapLand.records
        // Also in another dimension by now: what was written there still has to be noted.
        override val isCurrent: Boolean get() = ServerRecords.current === records
        override val switchedOn: Boolean get() = current === this@MapLand && ServerData.onMaps

        override fun sectionsAt(chunkX: Int, chunkZ: Int): Array<Section>? = kept?.read(chunkX, chunkZ)

        override fun beside(chunkX: Int, chunkZ: Int): SharedTerrain.SharedChunk? = columnsAt(chunkX, chunkZ) ?: EdgeFill.columnsAt(dimension, chunkX, chunkZ)

        /** The game has the real chunk now, or you were there since this was put together. */
        override fun leaveAlone(level: ClientLevel?, chunkX: Int, chunkZ: Int): Boolean {
            if (isRealNow(level, chunkX, chunkZ)) return true
            val index = MapQueue.indexOf(chunkX, chunkZ)
            return replace.get(index) && !mayReplace(drawn, chunkX, chunkZ, batch[index]?.time ?: return true)
        }

        override fun wrote(chunks: Collection<Pair<Int, Int>>, newBiomes: Collection<Pair<Int, Int>>) {
            for ((x, z) in chunks) {
                val index = MapQueue.indexOf(x, z)
                val seen = batch[index] ?: continue
                if (isCave) {
                    map?.let { records.writtenIn(it).note(dimension, x, z, Clock.nowMinutes()) }
                    continue
                }
                val known = seen.biomesKnown && land.chunks[index]?.let(SurfaceColumns::hasUnknownBiome) != true
                ServerGround.note(records, dimension, x, z, seen.time, known && oldBiomes?.get(index) != true, map)
            }
        }

        /** The map turned out to name no older biome in [chunks] after all. Client thread. */
        fun biomesAreRight(chunks: BitSet) = chunks.stream().forEach { index ->
            val seen = batch[index] ?: return@forEach
            val (x, z) = InRegion.x(regionX, index) to InRegion.z(regionZ, index)
            // Not if something else was written there since.
            if (seen.biomesKnown && records.mapServed.lastSeen(dimension, x, z) == -seen.time.toInt()) ServerGround.note(records, dimension, x, z, seen.time, biomesKnown = true, map)
        }

        override fun recordOutcome(synced: BitSet, external: BitSet) {
            val level = Minecraft.getInstance().level
            val left = ArrayList<Int>()
            for (index in 0 until MapQueue.CHUNKS) {
                if (!replace.get(index) && !fillEmpty.get(index)) continue
                val (x, z) = InRegion.x(regionX, index) to InRegion.z(regionZ, index)
                when {
                    // Noted in [wrote].
                    synced.get(index) -> Unit
                    external.get(index) ->
                        if (isCave) drawn?.let { leftAlone.computeIfAbsent(it.folder) { ConcurrentHashMap.newKeySet() }.add(Protocol.pack(x, z)) }
                        else if (!ServerGround.isServers(records, dimension, x, z)) records.worldMapSyncIndex.markExternal(dimension, x, z)
                    !leaveAlone(level, x, z) -> left += index
                }
            }
            line.queue.done(batch, System.currentTimeMillis(), left)
        }

        override fun putBack(failed: Boolean) = line.queue.putBack(batch, System.currentTimeMillis(), failed)
    }

    companion object {
        /** What it is called among the mods the server's land goes to. */
        const val NAME = "Map"

        /** The one land is being taken for now. */
        @Volatile var current: MapLand? = null
            private set

        /** About 7 KB each. */
        private const val MOST_WAITING = 6000

        /** Next to nothing each, as their land is on disk. */
        private const val MOST_KEPT = 200_000
        private const val STUCK_AFTER_MS = 60_000L
        private const val ASK_AGAIN = 256
    }
}
