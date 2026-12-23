package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.biomes.LowresSource
import com.skystormer.skysmapexposer.bluemap.BlueMap
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.download.DownloadedGround
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapSyncPolicy
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.overlay.SeaFloor
import com.skystormer.skysmapexposer.serverdata.MapLand
import com.skystormer.skysmapexposer.serverdata.Rules
import com.skystormer.skysmapexposer.serverdata.ServerData
import com.skystormer.skysmapexposer.serverdata.ServerGround
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.serverdata.ServerRange
import com.skystormer.skysmapexposer.tiles.FramePacer
import com.skystormer.skysmapexposer.tiles.MapPrep
import com.skystormer.skysmapexposer.tiles.TileStore
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory
import java.util.BitSet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import com.skystormer.skysmapexposer.terrain.LiveSyncArea.isLoadedNow

/** Live sync at work in one dimension ([LiveSyncJob]), and what it hands around: tiles as read, what came of a fetch, and of a look at a tile. */
internal object LiveSyncJobs {

    internal class DecodedSurface(val tile: BlueMapPicture.Tile, val modifiedAtMs: Long, val fetchedAt: Long = System.currentTimeMillis())

    internal class DecodedHires(val tile: ChunkRebuilder.Tile, val hash24: Int, val modifiedAtMs: Long, val fetchedAt: Long)

    /** A square of a flat tile that is not as [FlatRecord] has it: its 3D ground is to be looked at again. */
    internal class ChangedCell(val tx: Int, val tz: Int, val cell: Int, val cells: Int, val hash: Int, val seenAt: Long, val changedAfter: Long)

    internal sealed interface FetchResult<out T> {
        class Hit<T>(val value: T) : FetchResult<T>
        object NotModified : FetchResult<Nothing>
        object Empty : FetchResult<Nothing>
        object Failed : FetchResult<Nothing>
    }

    /**
     * What came of a tile: whether every chunk under it that is Voxy's to have was looked at and, where it changed,
     * written; whether it [failed] to download; and when to look again, as you were there too
     * recently to believe a tile without a date ([VoxySyncPolicy.lookAgainAt]), or 0.
     */
    internal class Looked(val settled: Boolean, val failed: Boolean = false, val againAt: Long = 0L) {
        /** Whether it may go on record as up to date: nothing is left to do, now or later. */
        val done: Boolean get() = settled && againAt == 0L

        /** Both, as one. */
        operator fun plus(other: Looked) = Looked(settled && other.settled, failed || other.failed, maxOf(againAt, other.againAt))
    }

    internal class LiveSyncJob(
        val session: Session,
        val dimension: String,
        val map: String,
        val source: Config.TerrainFillSource,
        val target: VoxyTarget?,
        val factory: PalettedContainerFactory?,
        val registries: RegistryAccess,
        val standingBiome: Holder<Biome>?,
        val vanillaColors: ((BlockState) -> Int)?,
        val textureBlocks: TextureBlocks?,
        val minY: Int,
        val height: Int,
        val worldMapEnabled: Boolean,
        val level: ClientLevel,
        /** The names in [Config] of the copies wanted, those not [ready][copies] included. */
        val copiesWanted: List<String>,
        val copies: List<LiveCopy>,
        /** Why a copy wanted is not ready. */
        val copyNotes: List<String>,
        /** Voxy is to be synced, whether or not it could be opened ([voxyEnabled]). */
        val wantVoxy: Boolean,
    ) {
        val voxyEnabled: Boolean get() = target != null
        /** Whether Voxy gets 3D ground: [CopySync] uses the 3D tiles whatever Voxy's [source] is. */
        val voxy3d: Boolean get() = voxyEnabled && source != Config.TerrainFillSource.SURFACE
        val copySync = CopySync(dimension, copies, here = ::isHere, covered = { copy, at -> ServerData.covers(copy.name, dimension, at.x(), at.z()) }) { isLoadedNow(dimension, it.x(), it.z()) }

        /** The mods kept in sync, by the names [ServerRange] knows them by. */
        val farMods = listOfNotNull("Voxy".takeIf { voxyEnabled }) + copies.map { it.name }
        val mods = farMods + listOfNotNull(MapLand.NAME.takeIf { worldMapEnabled })

        /** What BlueMap's flat tiles looked like, for each of them. */
        val flats = listOfNotNull(session.flatRecord.takeIf { voxyEnabled }) + copies.map { it.flat } + listOfNotNull(session.records.mapFlat.takeIf { worldMapEnabled })

        /** Whether it still works for the level you are in; not once you changed dimension or left, before it is [stopped]. */
        fun isHere(): Boolean = !stopped && Minecraft.getInstance().level === level
        @Volatile var no3dTiles = false
        val blueMap = BlueMap(session.server.url)
        val liveQueue = VoxySyncIndex.DebounceQueue()
        val liveHiresQueue = VoxySyncIndex.DebounceQueue()
        val shared = ScreenTiles<DecodedSurface>(MAX_SHARED_DECODED, MAX_SHARED_UPDATES)

        /** The live 3D tile being dealt with, and when BlueMap told of it. */
        @Volatile var hiresInWork: Pair<Pair<Int, Int>, Long>? = null

        /** Whether BlueMap tells which 3D tiles it changes: it did. */
        @Volatile var hears3d = false

        /** The sizes of BlueMap's tiles, once known. */
        @Volatile var flatTileSize = 0
        @Volatile var hiresLayout: BlueMap.HiresLayout? = null
        /** Whether BlueMap sends its 3D tiles without a date, as its own web server does; null until one came. */
        @Volatile var hiresUndated: Boolean? = null

        /** From when until when BlueMap was listened to without a gap, not yet put on [FlatRecord]; 0 for neither. */
        @Volatile var heardSince = 0L
        @Volatile var heardUntil = 0L
        val startedAt = System.currentTimeMillis()
        val checkedNotNewerHires = lruMap<Pair<Int, Int>, Long>(MAX_CHECKED_TILES)
        val checkedNotNewerSurface = lruMap<Pair<Int, Int>, Long>(MAX_CHECKED_TILES)
        val syncedNow = AtomicInteger()
        /** Tiles that could not be had, tried again later rather than missed until the next full check. */
        val hiresRetry = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)
        val surfaceRetry = RetryLater<Pair<Int, Int>>(RETRY_WAITS_MS)
        @Volatile var stopped = false
        /** It stopped on an error: not started again at once ([restarts]). */
        @Volatile var failed = false
        /** When Voxy, wanted, last could not be opened ([System.nanoTime]). Client thread. */
        var voxyTriedAt = System.nanoTime()
        @Volatile var thread: Thread? = null
        @Volatile var totalTiles = 0
        @Volatile var doneTiles = 0
        @Volatile var caughtUp = false
        @Volatile var totalSurfaceTiles = 0
        @Volatile var doneSurfaceTiles = 0
        @Volatile var worldMapCaughtUp = false
        @Volatile var revalidateRequested = false
        @Volatile var error: String? = null
    }

    private const val MAX_SHARED_DECODED = 16
    private const val MAX_SHARED_UPDATES = 64
    private const val MAX_CHECKED_TILES = 16_384
    private val RETRY_WAITS_MS = listOf(60_000L, 5 * 60_000L, 15 * 60_000L)
}
