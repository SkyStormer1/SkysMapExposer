package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import dev.vox.lss.api.LSSApi
import dev.vox.lss.api.VoxelColumnConsumer
import dev.vox.lss.api.VoxelColumnData
import dev.vox.lss.config.LSSClientConfig
import dev.vox.lss.networking.client.ClientNetGlue
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level

/**
 * For when LOD Server Support (Voxy Server Side) is installed on your side too. It then asks the server itself, gives
 * Voxy its land itself ([com.skystormer.skysmapexposer.terrain.ServerSideChunks] looks after what you explored), and
 * hands each chunk to every mod that signed up, like this one. It asks for no chunk twice. So for land it got before
 * this mod was there, you have to use its own `/lss reset`.
 */
internal object OtherMod {
    /** At this backlog it stops asking the server. */
    private const val STOP = 6144
    private const val SECTION_BYTES = 8192L
    private var saidNoAnswer = false

    fun listen() = LSSApi.registerColumnConsumer(object : VoxelColumnConsumer {
        override fun onVoxelColumnReceived(level: ClientLevel, dimension: ResourceKey<Level>, chunkX: Int, chunkZ: Int, column: VoxelColumnData) {
            if (!ServerData.takesFromOther) return
            // It thinks a chunk was delivered unless it is told otherwise, and then never sends it again.
            val handle = LSSApi.captureIngestFailureHandle()
            val release = handle?.deferAcceptance()
            val done: (Boolean) -> Unit = { saved ->
                if (!saved) handle?.report()
                release?.run()
            }
            val land = ServerData.land?.takeIf { it.level === level } ?: return done(false)
            // Copied, because every mod is given the same ones.
            val sent = column.sections().map { Section(it.sectionY(), it.section().copy(), it.blockLight(), it.skyLight()) }
            land.accept(chunkX, chunkZ, column.columnTimestamp(), sent.size * SECTION_BYTES, done) { land.complete(sent) }
        }

        // Counted in sections. That mod slows down as this grows.
        override fun pendingIngestBacklog(): Int = when {
            !ServerData.takesFromOther -> 0
            MemoryGuard.game.low || ServerData.paused || ServerData.land?.full == true -> STOP
            else -> ServerData.land?.let { it.inWork * it.level.sectionsCount } ?: 0
        }
    })

    fun serverEnabled(): Boolean = LSSApi.isServerEnabled()

    /** How far that mod asks for land: as far as the server sends it, or less if you set less there. */
    fun serverDistance(): Int {
        val sends = LSSApi.getServerLodDistance()
        val mine = try {
            LSSClientConfig.CONFIG.lodDistanceChunks()
        } catch (_: LinkageError) {
            0
        }
        return if (mine > 0) minOf(sends, mine) else sends
    }

    /** Whether the server sends that mod land. */
    fun hasLand(): Boolean = try {
        serverEnabled()
    } catch (_: LinkageError) {
        false
    }

    /** Whether the server has said by now what it allows. */
    fun hasAnswer(): Boolean = try {
        serverEnabled()
    } catch (_: LinkageError) {
        true
    }

    /** Whether the server wants its land kept off map mods. If that mod does not say any more, we act as if it does. */
    fun noMaps(): Boolean = try {
        !ClientNetGlue.serverAllowsMapIngestion()
    } catch (e: LinkageError) {
        if (!saidNoAnswer) Log.warn("Voxy Server Side does not say whether this server allows its land on maps, so it is kept off: {}", e.toString())
        saidNoAnswer = true
        true
    }
}
