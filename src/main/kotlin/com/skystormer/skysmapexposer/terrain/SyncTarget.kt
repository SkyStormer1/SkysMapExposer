package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.lruMap
import com.skystormer.skysmapexposer.overlay.VisitLog
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.PalettedContainerFactory

/** The records live sync keeps for one far terrain mod: what it wrote into each chunk, and what BlueMap's flat tiles looked like then. */
class SyncRecords(val index: SyncIndex, val flat: FlatRecord)

/** What a far terrain mod has at a chunk that live sync has no record of. */
internal enum class Has {
    NOTHING,

    /** BlueMap's land, put there by this mod. */
    BLUEMAPS,

    /** Land you or the server brought there, or it can't be told. */
    OTHERS,
}

/** A chunk made ready for a mod, or why it does not get it. */
internal sealed interface Write {
    /** [give] hands it over, and says whether the mod took it. Quick, as the game may have to wait for it. */
    class Ready(val give: () -> Boolean) : Write

    /** The mod is still taking in another one for this place. */
    data object Later : Write

    /** What the mod has there can't be changed without losing some of it. */
    data object Never : Write
}

/**
 * A far terrain mod as live sync writes BlueMap's land into it. The rules are the same for all of them ([LiveSyncFar], [deliver]);
 * this is only how each says what it has and takes something in. What the server sends goes in through
 * [com.skystormer.skysmapexposer.serverdata.LandTarget]. Live sync's thread, but where noted.
 */
internal interface SyncTarget {
    /** As in the settings. */
    val name: String
    val records: SyncRecords

    /** Why the mod can't be kept up to date (any more), or null. Client thread, now and then. */
    fun unfit(): String? = null

    /** Whether it still has much to take in. */
    fun isBehind(): Boolean = false

    /** What it has at each of [positions]. Throws when it can't tell now. */
    fun has(positions: List<ChunkPos>): List<Has>

    /** How new the land is that you or the server brought to a chunk with sync record [synced], or 0 ([SyncPolicy]). */
    fun seenMillis(pos: ChunkPos, synced: Int): Long

    /** Whether real land may be there, so that only what BlueMap shows may change. */
    fun mayHoldReal(pos: ChunkPos, synced: Int): Boolean

    /** All of [chunk], in place of whatever is there. Null if the mod does not take it. */
    fun whole(chunk: BuiltChunk, planned: SyncChunk, emptySection: LevelChunkSection): Write?

    /** What is there, with only what BlueMap shows of [chunk] changed ([mergeSeen]). Null if it did not work out. */
    fun merged(chunk: BuiltChunk, planned: SyncChunk, canWrite: () -> Boolean): Write?

    /** It took the chunk, and [record] is noted for it. [whole]: not merged. */
    fun taken(pos: ChunkPos, planned: SyncChunk, record: Int, whole: Boolean) {}

    /** About once a second: looks whether what was given has been taken in. */
    fun settle() {}

    /** Client thread, every tick. */
    fun tick() {}

    fun close() {}

    /** Thrown when the mod has closed its world, as it does while you leave: nothing can be told, and nothing is wrong. */
    class Closed(message: String) : IllegalStateException(message)
}

/** How giving a chunk to a mod went. */
internal enum class Delivered {
    TAKEN,

    /** Not taken, or you have been there since it was planned. */
    REFUSED,

    /** Worth another try soon ([Write.Later]). */
    LATER,

    /** Left as it is, for good ([Write.Never]). */
    LEFT,
}

/**
 * Gives [chunk] to the mod and records it as synced: whole where the mod has nothing or only BlueMap's land, and only what
 * BlueMap shows ([SeenGround]) where it may hold real land. The same for every mod.
 */
internal fun SyncTarget.deliver(
    visits: VisitLog,
    dimension: String,
    chunk: BuiltChunk,
    planned: SyncChunk,
    hash24: Int,
    hires3d: Boolean,
    emptySection: LevelChunkSection,
    canStillIngest: () -> Boolean,
): Delivered {
    val index = records.index
    val synced = planned.synced
    // Nor over what the server sent since the plan was made.
    val canIngest = { canStillIngest() && seenMillis(chunk.pos, synced) <= planned.seenMs }
    val whole = planned.action == SyncPolicy.ChunkAction.FILL_EMPTY || !mayHoldReal(chunk.pos, synced)
    // Reading what the mod has can wait on the disk, so not under the visit log's lock, which the client thread needs.
    if (!index.isCurrent(visits, dimension, chunk.pos, synced, planned.seenMs) || !canIngest()) return Delivered.REFUSED
    val ready = when (val write = if (whole) whole(chunk, planned, emptySection) else merged(chunk, planned, canIngest)) {
        is Write.Ready -> write
        Write.Later -> return Delivered.LATER
        Write.Never -> {
            index.markExternal(dimension, chunk.pos.x(), chunk.pos.z())
            return Delivered.LEFT
        }
        null -> return Delivered.REFUSED
    }
    if (!index.ingestIfCurrent(visits, dimension, chunk, synced, planned.seenMs, hash24, hires3d, canIngest, ready.give)) return Delivered.REFUSED
    taken(chunk.pos, planned, SyncIndex.pack(hash24, chunk.maxOccupiedSection, hires3d), whole)
    return Delivered.TAKEN
}

/** A far terrain mod live sync keeps up to date in one job. Trouble with it stays with it ([guard]). */
internal class SyncedMod(sync: SyncTarget, warn: (String) -> Unit) {
    val name = sync.name

    /** The mod as it is open now; another one once it was opened anew ([SyncGuard.reopen]). */
    @Volatile var sync = sync

    /** Everything asked of [sync] on live sync's thread goes through this. */
    val guard = SyncGuard(name, warn = warn) { isBack = true }

    /** It works again after it was left alone: the ground it missed is to be gone through again. Live sync's thread. */
    var isBack = false

    /** When it was last tried to open it anew ([System.nanoTime]). Client thread. */
    var openedAt = System.nanoTime()
    val index: SyncIndex get() = sync.records.index
    val flat: FlatRecord get() = sync.records.flat
    val checkedNotNewer = lruMap<Pair<Int, Int>, Long>(MAX_CHECKED_TILES)

    private companion object {
        const val MAX_CHECKED_TILES = 16_384
    }
}

/** Opens far terrain mods for live sync. */
internal object SyncTargets {
    /** [mod], by its name in the settings, for [level]; or why it can't be kept up to date now. Client thread. */
    fun open(mod: String, session: Session, level: ClientLevel): Result<SyncTarget> = FillTarget.opening {
        val made: Result<FillTarget> = when (mod) {
            "Voxy" -> VoxyTarget.create(level)
            "Bobby" -> BobbyTarget.create(level, PalettedContainerFactory.create(level.registryAccess()))
            else -> DhTarget.live(level)
        }
        made.map { checkNotNull(it.sync(session, MapExposerClient.dimensionOf(level))) }
    }
}
