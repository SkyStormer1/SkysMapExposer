package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.bluemap.BlueMap
import net.minecraft.world.level.ChunkPos

/** Far terrain this mod filled in that live sync keeps up to date: Bobby's or Distant Horizons'. Called on live sync's thread but where noted. */
interface LiveCopy {
    val name: String

    /** What BlueMap's flat tiles looked like when this mod's ground was last up to date. */
    val flat: FlatRecord

    enum class Written {
        WRITTEN,

        /** Handed over, but the mod has not taken it in yet and may still drop it: to be looked at again. */
        GIVEN,
        SAME,
        NOT_OURS,
        LATER,
    }

    /** Why the mod cannot be kept up to date (any more), or null. Asked now and then: its answer may change while you play. */
    fun unfit(): String? = null

    /** Thrown when the mod has closed its world, as it does while you leave: nothing can be told, and nothing is wrong. */
    class Closed(message: String) : IllegalStateException(message)

    /** Of [positions], the ones that hold what this mod wrote. Throws when that cannot be told now. */
    fun ours(positions: List<ChunkPos>): Set<ChunkPos>

    /**
     * Writes [chunk] over what this mod wrote there. Looked at once more just before: ground that is not ours any
     * more stays, and so does all of it when [canWrite] says no. LATER when the mod is still taking in the last one.
     */
    fun replace(chunk: BuiltChunk, canWrite: () -> Boolean): Written

    /** Client thread, every tick: shows a few of the chunks written. */
    fun tick() {}

    fun close() {}
}

/**
 * Live sync for [copies]. Unlike with Voxy, nothing new is filled and only ground this mod wrote is
 * replaced, so it needs no dates: what BlueMap has now is always at least as new.
 */
internal class CopySync(
    private val dimension: String,
    val copies: List<LiveCopy>,
    /** Whether you are still in the level the [copies] are of. Elsewhere nothing can be told, which is never "nothing of ours". */
    private val here: () -> Boolean = { true },
    private val warn: (String) -> Unit = { Log.warn("{}", it) },
    private val isLoaded: (ChunkPos) -> Boolean,
) {

    /** A square of a flat tile that is not as [LiveCopy.flat] has it, with ground of ours in it. */
    class Cell(val copy: LiveCopy, val tx: Int, val tz: Int, val cell: Int, val cells: Int, val hash: Int, val seenAt: Long)

    /** A 3D tile, or none where BlueMap has none or it [failed] to download. */
    class Got(val tile: ChunkRebuilder.Tile?, val failed: Boolean = false)

    /** Whether all that is ours under a tile is up to date; whether something [failed]; whether to come back [later]. */
    class Looked(val settled: Boolean, val failed: Boolean = false, val later: Boolean = false)

    val cells = ArrayDeque<Cell>()

    /** Chunks written since live sync started. */
    @Volatile var written = 0
        private set

    /**
     * Compares a flat tile downloaded at [at] with each copy's record, and puts the squares that differ and
     * have ground of ours on [cells]. A tile not on record, filled by a version that recorded nothing, is only
     * recorded: looking at all of it would download the 3D tiles of the whole fill again. False when a copy could not say what is ours.
     */
    fun compare(tx: Int, tz: Int, size: Int, hashes: IntArray, at: Long): Boolean {
        var all = true
        for (copy in copies) {
            if (!here()) return false
            if (!copy.flat.has(dimension, tx, tz, size)) copy.flat.start(dimension, tx, tz, hashes, at) { false }
            val differing = copy.flat.differing(dimension, tx, tz, hashes)
            if (differing.isEmpty()) continue
            val chunks = differing.associateWith { chunksIn(tx, tz, size, it) }
            val ours = oursOf(copy, chunks.values.flatten().distinct())
            if (ours == null) {
                all = false
                continue
            }
            for ((cell, under) in chunks) {
                if (under.none { it in ours }) copy.flat.set(dimension, tx, tz, hashes.size, cell, hashes[cell], at)
                else {
                    cells.removeIf { it.copy === copy && it.tx == tx && it.tz == tz && it.cell == cell }
                    cells += Cell(copy, tx, tz, cell, hashes.size, hashes[cell], at)
                }
            }
        }
        return all
    }

    /** Rebuilds what is ours in [among] under 3D tile ([hx], [hz]). Nothing is downloaded when there is none. */
    fun update(
        among: List<LiveCopy>,
        layout: BlueMap.HiresLayout,
        hx: Int,
        hz: Int,
        tileAt: (Int, Int) -> Got,
        build: (List<ChunkPos>, List<ChunkRebuilder.Tile>) -> List<BuiltChunk>,
        stopped: () -> Boolean,
    ): Looked {
        val x = layout.blockX(hx)
        val z = layout.blockZ(hz)
        if (!here()) return Looked(false)
        val under = chunksOver(x..x + layout.tileSize - 1, z..z + layout.tileSize - 1).filterNot(isLoaded)
        var failed = false
        val ours = among.mapNotNull { copy ->
            val chunks = oursOf(copy, under)
            if (chunks == null) failed = true
            if (chunks.isNullOrEmpty()) null else copy to chunks
        }
        if (ours.isEmpty()) return Looked(!failed, failed)

        val got = HashMap<Pair<Int, Int>, Got>()
        val whole = ours.flatMapTo(LinkedHashSet()) { it.second }.filter { pos ->
            val over = tilesOver(pos, layout).map { at -> got.getOrPut(at) { tileAt(at.first, at.second) } }
            if (over.any { it.failed }) failed = true
            over.all { it.tile != null }
        }
        if (whole.isEmpty() || stopped()) return Looked(!failed && !stopped(), failed)

        var later = false
        for (chunk in build(whole, got.values.mapNotNull { it.tile })) for ((copy, chunks) in ours) {
            if (stopped()) return Looked(false)
            if (chunk.pos !in chunks) continue
            when (attempt(copy) { copy.replace(chunk) { !stopped() && !isLoaded(chunk.pos) } }) {
                LiveCopy.Written.WRITTEN -> written++
                LiveCopy.Written.GIVEN -> {
                    written++
                    later = true
                }
                LiveCopy.Written.LATER -> later = true
                LiveCopy.Written.SAME, LiveCopy.Written.NOT_OURS -> {}
                null -> failed = true
            }
        }
        return Looked(!failed && !later && here(), failed, later)
    }

    /** Null when that cannot be told: also while you change dimension or leave, when every chunk counts as loaded. */
    private fun oursOf(copy: LiveCopy, positions: List<ChunkPos>): Set<ChunkPos>? {
        val far = positions.filterNot(isLoaded)
        val ours = if (far.isEmpty()) emptySet() else attempt(copy) { copy.ours(far) }
        return ours.takeIf { here() }
    }

    /** One mod's trouble never stops the others, nor live sync. */
    private fun <T> attempt(copy: LiveCopy, work: () -> T): T? = try {
        work()
    } catch (e: InterruptedException) {
        throw e
    } catch (e: Exception) {
        trouble(copy, e)
        null
    } catch (e: LinkageError) {
        trouble(copy, e)
        null
    }

    private fun trouble(copy: LiveCopy, e: Throwable) {
        if (e !is LiveCopy.Closed) warn("${copy.name} live sync: $e")
    }

    companion object {
        /** The chunks with some of square [cell] of a flat tile in them. */
        fun chunksIn(tx: Int, tz: Int, size: Int, cell: Int): List<ChunkPos> {
            val (x, z) = FlatRecord.blocks(tx, tz, size, cell)
            return chunksOver(x, z)
        }

        private fun chunksOver(x: IntRange, z: IntRange): List<ChunkPos> = buildList {
            for (cz in (z.first shr 4)..(z.last shr 4)) for (cx in (x.first shr 4)..(x.last shr 4)) add(ChunkPos(cx, cz))
        }

        private fun tilesOver(pos: ChunkPos, layout: BlueMap.HiresLayout): List<Pair<Int, Int>> =
            FlatRecord.hiresOver(pos.minBlockX..pos.maxBlockX, pos.minBlockZ..pos.maxBlockZ, layout)
    }
}
