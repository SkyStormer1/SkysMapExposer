package com.skystormer.skysmapexposer.terrain

import com.seibel.distanthorizons.api.DhApi
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.serverdata.Rules
import com.seibel.distanthorizons.api.interfaces.data.IDhApiTerrainDataCache
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper
import com.seibel.distanthorizons.core.api.internal.SharedApi
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector
import com.seibel.distanthorizons.core.pos.DhChunkPos
import com.seibel.distanthorizons.core.world.DhClientWorld
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.UpgradeData
import net.minecraft.world.ticks.LevelChunkTicks
import java.nio.file.Path
import com.seibel.distanthorizons.core.config.Config as DhConfig

/**
 * Distant Horizons: each chunk is handed to its API as a chunk of the level you are in, which DH
 * turns into its own far-away terrain as if the chunk had been loaded.
 *
 * What was given is noted with DH's own hash of it ([DhGround]), so live sync can tell it from ground you
 * explored. That hash is not in DH's API: a DH that has it no more is still filled, only not kept up to date.
 * Neither is one whose hashes say nothing: on a server that sends DH its terrain, or with DH's check for unchanged
 * chunks switched off ([whyNotKept]).
 */
class DhTarget private constructor(
    private val level: ClientLevel,
    private val wrapper: IDhApiLevelWrapper,
) : FillTarget, LiveCopy {
    override val name = "Distant Horizons"
    private val session = Session.current
    private val dimension = MapExposerClient.dimensionOf(level)

    /** Which of the server's worlds this is ([FarWorlds]). */
    internal val worldId = FarWorlds.idOf(level)

    override val flat: FlatRecord get() = checkNotNull(session).dhFlat

    override fun unfit(): String? = whyNotKept()

    /** A chunk in DH's form, with the hash DH will have for it, or null when it does not say. */
    private class Prepared(val chunk: LevelChunk, val hash: Int?) {
        /** The hash DH had there before, if ours is to be noted ([askFirst]). */
        var before: Int? = null
    }

    /**
     * DH's own cache of what it has, for this fill. DH answers no question about its terrain without
     * one ("Missing cache"), so without it every chunk looked empty and was built again on each run.
     */
    private val cache = DhApi.Delayed.terrainRepo.createSoftCache()
    private var saidNotRead = false

    /**
     * Only where DH has nothing but air for the chunk, and never a chunk the server sent you: DH takes
     * those in itself, but not at once, and until then it has nothing for them either.
     */
    override fun wants(pos: ChunkPos): Boolean = isEmpty(pos, cache)

    /** [wants], not from [cache], which goes on saying what DH had when it was first asked. */
    internal fun wantsNow(pos: ChunkPos): Boolean = freshly { isEmpty(pos, it) }

    /** [ask] with a cache of its own, so the answer is what DH has now. Slower, as DH reads its files again. */
    private fun <T> freshly(ask: (IDhApiTerrainDataCache) -> T): T {
        val fresh = DhApi.Delayed.terrainRepo.createSoftCache()
        return try {
            ask(fresh)
        } finally {
            fresh.close()
        }
    }

    private fun isEmpty(pos: ChunkPos, cache: IDhApiTerrainDataCache): Boolean {
        // Found in game: just after joining, the chunks around you were filled over.
        if (MapExposerClient.hasServersChunk(level, pos.x(), pos.z())) return false
        val result = DhApi.Delayed.terrainRepo.getAllTerrainDataAtChunkPos(wrapper, pos.x(), pos.z(), cache)
        if (!result.success) {
            // DH could not read this place (its file, or too busy): not knowing, never "nothing". Left alone,
            // as DH may have what you explored there, and the fill goes on elsewhere.
            if (result.message?.startsWith(DH_COULD_NOT_READ) == true) {
                if (!saidNotRead) Log.warn("Distant Horizons could not read what it has at chunk {}, {}: places like it are left out of this fill", pos.x(), pos.z())
                saidNotRead = true
                return false
            }
            // Any other failure (no world loaded yet, cancelled): the fill drops DH and says why.
            Log.warn("Distant Horizons could not say what it has at chunk {}, {}: {}", pos.x(), pos.z(), result.message)
            throw IllegalStateException(Ui.text("skysmapexposer.fill.cant_tell_what_it_has"))
        }
        // Succeeding with no columns is how DH says it has nothing there ("No data found.").
        val columns = result.payload ?: return true
        for (row in columns) for (column in row ?: continue) for (point in column ?: continue) {
            if (point != null && !point.blockStateWrapper.isAir) return false
        }
        return true
    }

    /**
     * The blocks DH has of the chunk, in [sectionCount] sections, in the order [DrawnGround.cell] gives. Null when it
     * can't give every block, as for land it only keeps roughly. Always as it is now: an older copy could be the server's,
     * without the ores you saw since.
     */
    internal fun blocks(pos: ChunkPos, sectionCount: Int): Array<BlockState>? {
        val result = freshly { DhApi.Delayed.terrainRepo.getAllTerrainDataAtChunkPos(wrapper, pos.x(), pos.z(), it) }
        val columns = result.payload?.takeIf { result.success && it.size == 16 } ?: return null
        val height = sectionCount * 16
        val blocks = Array(height * 256) { Blocks.AIR.defaultBlockState() }
        for (x in 0 until 16) for (z in 0 until 16) {
            val column = columns[x]?.getOrNull(z)?.takeIf { it.isNotEmpty() } ?: return null
            for (point in column) {
                if (point == null || point.detailLevel != 0.toByte()) return null
                if (point.blockStateWrapper.isAir) continue
                val state = point.blockStateWrapper.wrappedMcObject as? BlockState ?: return null
                for (y in point.bottomYBlockPos until point.topYBlockPos) {
                    if (y - level.minY in 0 until height) blocks[DrawnGround.cell(x, y - level.minY, z)] = state
                }
            }
        }
        return blocks
    }

    /** DH's hash of a chunk made by [prepare], or null when it does not say. */
    internal fun hashOfPrepared(prepared: Any): Int? = (prepared as Prepared).hash

    /** Gives DH the server's chunk. Not noted as BlueMap's, so live sync never writes over it. */
    internal fun giveSent(prepared: Any) {
        val result = DhApi.Delayed.terrainRepo.overwriteChunkDataAsync(wrapper, arrayOf<Any>((prepared as Prepared).chunk, level))
        if (!result.success) throw IllegalStateException(result.message)
    }

    /** [hashNow], or null when this DH does not say. */
    internal fun hashOrNull(pos: ChunkPos): Int? = orNull { hashNow(pos) }

    override fun finished() {
        cache.close()
    }

    override fun close() = finished()

    /** DH keeps the chunk it is given, so it gets its own copy of the sections, made on a rebuilding thread. */
    override fun prepare(chunk: BuiltChunk): Any {
        val sections = Array(chunk.sections.size) { chunk.sections[it].copy() }
        val copy = LevelChunk(level, chunk.pos, UpgradeData.EMPTY, LevelChunkTicks(), LevelChunkTicks(), 0L, sections, null, null)
        return Prepared(copy, orNull { hashOf(copy) })
    }

    /** DH may read its database for the hash, and the first look at our own record reads a file. */
    override fun askFirst(chunk: BuiltChunk, prepared: Any?) {
        prepared as Prepared
        if (prepared.hash == null || !isNoted(chunk.pos)) return
        prepared.before = orNull { hashNow(chunk.pos) }
        session?.dhGround?.knows(dimension, chunk.pos.x(), chunk.pos.z())
    }

    /**
     * DH holds a thousand chunks in line for each of its threads, then throws away the one farthest from you for each new one.
     * It has kept up in every fill tried (782 in line at most, of 4,000, in one of 22,000 chunks), so this is only for when it can't.
     */
    override fun busy(): Boolean = try {
        SharedApi.WORLD_CHUNK_UPDATE_MANAGER.getByLevelWrapper(wrapper as ILevelWrapper)?.let { it.queuedCount > maxOf(ENOUGH_IN_LINE, it.maxSize / 2) } ?: false
    } catch (e: LinkageError) {
        // Not in DH's API: a version without it is given chunks as fast as they are made.
        false
    }

    /** DH only puts the chunk in line here, which is quick. */
    override fun accept(chunk: BuiltChunk, prepared: Any?) {
        prepared as Prepared
        val before = prepared.before?.takeIf { isNoted(chunk.pos) }
        val result = DhApi.Delayed.terrainRepo.overwriteChunkDataAsync(wrapper, arrayOf<Any>(prepared.chunk, level))
        if (!result.success) throw IllegalStateException(result.message)
        if (prepared.hash != null && before != null) session?.dhGround?.gave(dimension, chunk.pos.x(), chunk.pos.z(), prepared.hash, before)
    }

    /** Whether DH's hash will tell this chunk is ours: not where the server sends terrain, nor while DH has another in line there, as it drops this one. */
    private fun isNoted(pos: ChunkPos): Boolean = try {
        !serverSendsTerrain() && !isInLine(pos)
    } catch (e: LinkageError) {
        noHash(e)
        false
    }

    internal fun isInLine(pos: ChunkPos): Boolean = SharedApi.isChunkAtChunkPosAlreadyUpdating(wrapper as ILevelWrapper, pos.x(), pos.z())

    /** The hash DH will have for [chunk], made the way it does: with its own height maps, as the hash looks at the blocks on top. */
    private fun hashOf(chunk: LevelChunk): Int {
        val wrapped = SingletonInjector.INSTANCE.get(IWrapperFactory::class.java).createChunkWrapper(arrayOf<Any>(chunk, level))
        wrapped.createDhHeightMaps()
        return wrapped.blockBiomeHashCode
    }

    /** DH's hash of the last chunk it took in there, 0 for none. DH writes it down only when it saves that ground, some seconds later. */
    private fun hashNow(pos: ChunkPos): Int =
        ((wrapper as ILevelWrapper).dhLevel ?: throw LiveCopy.Closed(Ui.text("skysmapexposer.fill.has_no_world_loaded"))).getChunkHash(DhChunkPos(pos.x(), pos.z()))

    /** What is not in DH's API may go with any version of it; the fill does without. */
    private fun orNull(ask: () -> Int): Int? = try {
        ask()
    } catch (e: Exception) {
        noHash(e)
    } catch (e: LinkageError) {
        noHash(e)
    }

    private fun noHash(why: Throwable): Int? {
        if (!saidNoHash) Log.warn("Distant Horizons does not say its chunk hashes ({}): live sync leaves what is filled now alone", why.toString())
        saidNoHash = true
        return null
    }

    override fun ours(positions: List<ChunkPos>): Set<ChunkPos> {
        val session = checkNotNull(session)
        whyNotKept()?.let { throw IllegalStateException(it) }
        return positions.filterTo(HashSet()) {
            session.dhGround.knows(dimension, it.x(), it.z()) && !session.visits.seenJustNow(dimension, it.x(), it.z()) && session.dhGround.isOurs(dimension, it.x(), it.z(), hashNow(it))
        }
    }

    /** Read from this mod's own records, as DH does not write down where its land is from. */
    override fun servers(positions: List<ChunkPos>): Map<ChunkPos, Long> {
        whyNotKept()?.let { throw IllegalStateException(it) }
        return positions.mapNotNull { pos -> serversFrom(pos)?.let { pos to it } }.toMap()
    }

    /** The second the server's copy is from, or null if there is something else, you were ever there, or it was sent in another world. */
    private fun serversFrom(pos: ChunkPos): Long? {
        val records = checkNotNull(session).records
        if (records.visits.lastSeen(dimension, pos.x(), pos.z()) != 0 || !records.dhWorlds.isAbout(dimension, pos.x(), pos.z(), worldId)) return null
        return records.dhServed.lastSeen(dimension, pos.x(), pos.z()).takeIf { it != 0 }?.let { kotlin.math.abs(it.toLong()) }
    }

    override fun replace(chunk: BuiltChunk, oldUntil: Long, canWrite: () -> Boolean): LiveCopy.Written {
        val session = checkNotNull(session)
        val (x, z) = chunk.pos.x() to chunk.pos.z()
        if (whyNotKept() != null) return LiveCopy.Written.LATER
        val hash = hashNow(chunk.pos)
        if (!session.dhGround.isOurs(dimension, x, z, hash) && !Rules.blueMapIsNewer(serversFrom(chunk.pos) ?: 0L, oldUntil)) return LiveCopy.Written.NOT_OURS
        // DH drops a chunk while it has another for the same place in line, whoever gave it: the fill, live sync or the game.
        if (session.dhGround.isTakingIn(dimension, x, z, hash) || isInLine(chunk.pos)) return LiveCopy.Written.LATER
        val prepared = prepare(chunk) as Prepared
        if (prepared.hash == null) return LiveCopy.Written.NOT_OURS
        if (hash == prepared.hash) return LiveCopy.Written.SAME
        val given = FillTarget.giveUnlessSeen(
            session.visits, { askFirst(chunk, prepared) }, { session.visits.seenJustNow(dimension, x, z) || !canWrite() },
        ) { accept(chunk, prepared) }
        if (!given) return LiveCopy.Written.NOT_OURS
        // On record only once DH has its hash: the next look finds it the SAME then.
        return LiveCopy.Written.GIVEN
    }

    companion object {
        /** Not waited for with fewer than this in line, half the least it holds. */
        private const val ENOUGH_IN_LINE = 500

        /** How DH begins its failure for a place it could not read, found in the code of 3.3.3, 3.3.4 and 3.4.1. */
        private const val DH_COULD_NOT_READ = "Unable to find/generate any data"

        @Volatile private var saidNoHash = false

        /**
         * Whether the server runs DH too and sends its terrain. That goes in without a hash, so ground of ours
         * it replaced would still look like ours. And DH takes each chunk only once a session then.
         */
        fun serverSendsTerrain(): Boolean = (SharedApi.tryGetDhClientWorld() as? DhClientWorld)?.networkState?.isReady == true

        /** Why DH's hashes do not say whose its ground is, or null when they do. */
        fun whyNotKept(): String? = when {
            serverSendsTerrain() -> Ui.text("skysmapexposer.copies.dh_server")
            DhConfig.Common.LodBuilding.disableUnchangedChunkCheck.get() -> Ui.text("skysmapexposer.copies.dh_no_check")
            else -> null
        }

        /** For live sync: only while DH says whose its ground is. */
        fun live(level: ClientLevel): Result<DhTarget> =
            whyNotKept()?.let { Result.failure(IllegalStateException(it)) } ?: create(level)

        private fun wrapperOf(level: ClientLevel): IDhApiLevelWrapper? = DhApi.Delayed.worldProxy.allLoadedLevelWrappers.firstOrNull { it.wrappedMcObject === level }

        /** Where DH keeps the land of [level]; null while it has not loaded it. Only with DH installed. */
        internal fun folderNow(level: ClientLevel): Path? =
            if (DhApi.Delayed.worldProxy?.worldLoaded() == true) wrapperOf(level)?.dhSaveFolder?.toPath() else null

        fun create(level: ClientLevel): Result<DhTarget> {
            val proxy = DhApi.Delayed.worldProxy
            if (proxy == null || !proxy.worldLoaded()) return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_no_world_loaded")))
            val wrapper = wrapperOf(level) ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_not_loaded_this")))
            FarStores.whyNot(FarStores.DH, level)?.let { return Result.failure(IllegalStateException(it)) }
            return Result.success(DhTarget(level, wrapper))
        }
    }
}
