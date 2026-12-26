package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.serverdata.Section
import com.skystormer.skysmapexposer.Ui
import me.cortex.voxy.common.world.WorldSection
import me.cortex.voxy.common.world.other.Mapper
import me.cortex.voxy.common.world.service.VoxelIngestService
import me.cortex.voxy.commonImpl.VoxyCommon
import me.cortex.voxy.commonImpl.WorldIdentifier
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LevelChunkSection

/**
 * Voxy: each section goes straight into Voxy's own ingest, with the light BlueMap drew. A chunk is
 * only filled when Voxy has nothing but air for it: Voxy keeps the world in 32-block cubes, and the
 * chunk's quarter of each is looked at.
 */
internal class VoxyTarget private constructor(
    private val world: WorldIdentifier,
    private val minY: Int,
    private val height: Int,
    private val hasSky: Boolean,
    /** Which of the server's worlds this is ([FarWorlds]). */
    internal val worldId: Int,
) : FillTarget {
    override val name = "Voxy"
    override fun sync(session: Session, dimension: String) = VoxySync(session, dimension, this)
    @Volatile private var closed = false

    fun close() {
        closed = true
    }

    override fun wants(pos: ChunkPos): Boolean {
        if (closed) return false
        return isEmptyIn(wantsSectionColumn(pos.x() shr 1, pos.z() shr 1), pos)
    }

    /**
     * Returns a 4-bit mask (`bit = ((z and 1) shl 1) or (x and 1)`) of the chunks inside the 2×2
     * Voxy section column ([sectionX], [sectionZ]) that are completely air. Acquires each 32-block
     * cube once instead of four times.
     */
    fun wantsSectionColumn(sectionX: Int, sectionZ: Int): Int {
        if (closed) return 0
        // Voxy's world not loaded is not knowing what it has, never "nothing".
        val engine = world.nullable ?: throw IllegalStateException(Ui.text("skysmapexposer.fill.cant_tell_what_it_has"))
        var emptyMask = ALL_FOUR
        for (cubeY in Math.floorDiv(minY, 32)..Math.floorDiv(minY + height - 1, 32)) {
            if (closed) return 0
            val cube = engine.acquireIfExists(0, sectionX, cubeY, sectionZ) ?: continue
            try {
                if (cube.nonEmptyBlockCount == 0) continue
                val data = cube._unsafeGetRawDataArray()
                for (q in 0 until 4) {
                    val bit = 1 shl q
                    if ((emptyMask and bit) == 0) continue
                    val offsetX = (q and 1) * 16
                    val offsetZ = (q shr 1) * 16
                    loop@ for (y in 0 until 32) for (z in offsetZ until offsetZ + 16) for (x in offsetX until offsetX + 16) {
                        if (!Mapper.isAir(data[WorldSection.getIndex(x, y, z)])) {
                            emptyMask = emptyMask and bit.inv()
                            break@loop
                        }
                    }
                }
                if (emptyMask == 0) return 0
            } finally {
                cube.release()
            }
        }
        return emptyMask
    }

    override fun accept(chunk: BuiltChunk, prepared: Any?) {
        accept(chunk, clearAboveMaxSectionY = null, emptySection = null, replaceExisting = false)
    }

    /**
     * Ingests [chunk] into Voxy, returning `true` only if the target is still open and every
     * required section (including any clearing sections when upgrading/downgrading quality) was
     * accepted by [VoxelIngestService.rawIngest].
     */
    fun accept(
        chunk: BuiltChunk,
        clearAboveMaxSectionY: Int? = null,
        emptySection: LevelChunkSection? = null,
        replaceExisting: Boolean = false,
    ): Boolean {
        if (closed || world.nullable == null) return false
        // Submit the replacement terrain before clearing any old sections. If Voxy rejects the
        // new data, retain the old sections and let the next sync retry the chunk.
        for (i in chunk.sections.indices) {
            if (closed) return false
            val section = chunk.sections[i]
            if (section.hasOnlyAir() && chunk.blockLight[i].isEmpty) continue
            if (!give(
                    world, section, chunk.pos.x(), chunk.minSectionY + i, chunk.pos.z(),
                    chunk.blockLight[i], chunk.skyLight[i],
                )
            ) {
                return false
            }
        }
        if (replaceExisting && emptySection != null) {
            val minSy = chunk.minSectionY
            val maxSy = maxOf(minSy + height / 16 - 1, clearAboveMaxSectionY ?: Int.MIN_VALUE)
            for (sy in minSy..maxSy) {
                if (closed) return false
                val idx = sy - minSy
                if (idx in chunk.sections.indices && (!chunk.sections[idx].hasOnlyAir() || !chunk.blockLight[idx].isEmpty)) continue
                if (!give(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)) return false
            }
            return true
        }
        if (clearAboveMaxSectionY != null && emptySection != null) {
            val newMaxSy = chunk.minSectionY + maxOf(chunk.maxOccupiedSection, -1)
            for (sy in (newMaxSy + 1)..clearAboveMaxSectionY) {
                if (closed) return false
                if (!give(world, emptySection, chunk.pos.x(), sy, chunk.pos.z(), EMPTY_BLOCK_LIGHT, FULL_SKY_LIGHT)) {
                    return false
                }
            }
        }
        return true
    }

    /** Whether Voxy has nothing but air for each of [positions]. Throws when it can't tell. Not for the client thread. */
    internal fun empty(positions: List<ChunkPos>): List<Boolean> {
        if (closed) throw IllegalStateException(Ui.text("skysmapexposer.fill.cant_tell_what_it_has"))
        // Four chunks share each piece of Voxy's world, so they are looked at together.
        val masks = HashMap<Pair<Int, Int>, Int>()
        return positions.map {
            val mask = masks.getOrPut((it.x() shr 1) to (it.z() shr 1)) { wantsSectionColumn(it.x() shr 1, it.z() shr 1) }
            isEmptyIn(mask, it)
        }
    }

    /** Puts [sections] of the server's chunk ([x], [z]) in Voxy's queue as they are; false if not all were taken. */
    internal fun giveSent(x: Int, z: Int, sections: List<Section>): Boolean =
        sections.all { !closed && give(world, it.blocks, x, it.y, z, it.blockLight ?: EMPTY_BLOCK_LIGHT, it.skyLight ?: EMPTY_BLOCK_LIGHT) }

    /** Puts one section in Voxy's queue, its biomes made known first ([tellBiomes]); false if it is not taken. */
    private fun give(world: WorldIdentifier, section: LevelChunkSection, x: Int, y: Int, z: Int, blockLight: DataLayer, skyLight: DataLayer): Boolean {
        world.nullable?.mapper?.tellBiomes(section)
        return VoxelIngestService.rawIngest(world, section, x, y, z, blockLight, skyLight).also { if (it) VoxyInLine.game.gaveSection() }
    }

    /**
     * Writes only what BlueMap shows of [chunk] into what Voxy has there ([mergeSeen]). False if Voxy went
     * away or [canWrite] stopped it part way.
     */
    fun merge(chunk: BuiltChunk, canWrite: () -> Boolean): Boolean {
        val voxy = VoxyCommon.getInstance() ?: return false
        val engine = world.nullable ?: return false
        if (closed || !voxy.isIngestEnabled(world)) return false
        engine.acquireRef()
        try {
            return mergeSeen(engine, chunk, minY, height, hasSky) { !closed && canWrite() }
        } finally {
            engine.releaseRef()
        }
    }

    override fun busy(): Boolean = ingestQueueSize() > 2_000

    companion object {
        private const val ALL_FOUR = 0b1111
        private val EMPTY_BLOCK_LIGHT = DataLayer()
        private val FULL_SKY_LIGHT = DataLayer(ByteArray(2048) { 0xFF.toByte() })

        /** Whether chunk [pos] is one of the empty ones in [mask], what [wantsSectionColumn] said of its section column. */
        internal fun isEmptyIn(mask: Int, pos: ChunkPos): Boolean = mask and (1 shl (((pos.z() and 1) shl 1) or (pos.x() and 1))) != 0

        /** As [ingestQueueSize], but never "none" when Voxy is not running. */
        fun queued(): Int = VoxyCommon.getInstance()?.ingestService?.taskCount ?: Int.MAX_VALUE

        fun ingestQueueSize(): Int = VoxyCommon.getInstance()?.ingestService?.taskCount ?: 0

        fun create(level: ClientLevel): Result<VoxyTarget> {
            if (!VoxyCommon.isAvailable() || VoxyCommon.getInstance() == null) {
                return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.switched_off_in_its")))
            }
            val world = WorldIdentifier.of(level) ?: return Result.failure(IllegalStateException(Ui.text("skysmapexposer.fill.has_no_world_open")))
            FarStores.whyNot(FarStores.VOXY, level)?.let { return Result.failure(IllegalStateException(it)) }
            return Result.success(VoxyTarget(world, level.minY, level.height, level.dimensionType().hasSkyLight(), FarWorlds.idOf(level)))
        }
    }
}
