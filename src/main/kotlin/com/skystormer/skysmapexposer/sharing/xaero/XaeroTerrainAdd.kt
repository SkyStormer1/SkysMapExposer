package com.skystormer.skysmapexposer.sharing.xaero

import com.skystormer.skysmapexposer.download.xaero.XaeroWriter
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.Ui
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import net.minecraft.network.chat.Component
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainSave
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainFormat
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.UnreadableRegion
import net.minecraft.client.Minecraft
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.startLocal
import com.skystormer.skysmapexposer.download.xaero.XaeroRegionJob.SINGLE_PLAYER
import com.skystormer.skysmapexposer.sharing.xaero.XaeroTerrainSave.worker

/** Adding a shared map file to Xaero's map ([XaeroTerrainSave] writes them). JourneyMap's is `JourneyMapTerrainAdd`. */
internal object XaeroTerrainAdd {

    // ---- adding ----

    /**
     * Adds opened file [id] to your map; with [unexploredOnly], only into chunks you have never
     * mapped. Returns what to tell the player, or null when it has asked in chat instead.
     *
     * A file writes into the cave layer it was saved from. If the world map shows another layer of
     * that dimension, the import would work but show nothing there, so unless [confirmed] this asks
     * first.
     */
    fun add(file: SharedTerrain.Opened, id: Int, unexploredOnly: Boolean, confirmed: Boolean = false): String? {
        val shown = XaeroWriter.shown().first
        if (!confirmed && shown != null && shown.dimensionId == file.dimensionId && shown.layer != file.layer) {
            val name = Ui.dimensionName(file.dimensionId) ?: file.dimensionId
            val command = "/mapexposer shared $id ${if (unexploredOnly) "blank" else "all"} confirm"
            Ui.tell(
                Component.translatable("skysmapexposer.edit.layer_mismatch", SharedTerrain.layerName(file.layer), name, SharedTerrain.layerName(shown.layer), SharedTerrain.layerName(file.layer))
                    .append(ChatButton.of(Ui.text("skysmapexposer.edit.add_anyway"), command, Ui.text("skysmapexposer.edit.adds", SharedTerrain.layerName(file.layer))))
            )
            return null
        }
        val ahead = ReadAhead(file)
        val regions = file.entries.mapIndexed { index, entry -> Triple(entry.regionX, entry.regionZ) { ahead.get(index) } }
        return startShared(regions, file.dimensionId, file.layer, file.from, unexploredOnly)
    }

    /**
     * Reads [file]'s regions on [worker], a few ahead of the one being written, so that the
     * client thread only ever picks up a region that is ready. Used on the client thread only.
     */
    private class ReadAhead(val file: SharedTerrain.Opened) {
        private val reads = HashMap<Int, Future<XaeroWriter.Pixels>>()

        /** Region [index], or null while it is still being read; [UnreadableRegion] if it cannot be. */
        fun get(index: Int): XaeroWriter.Pixels? {
            for (i in index..minOf(index + AHEAD, file.entries.lastIndex)) {
                reads.getOrPut(i) { worker.submit(Callable { XaeroTerrainFormat.SharedRegion(SharedTerrain.region(file, file.entries[i])) }) }
            }
            val read = reads.getValue(index)
            if (!read.isDone) return null
            reads.remove(index)
            return try {
                read.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
    }

    /**
     * Writes [regions] — a map [from] shared, each region's position and how to read it when its
     * turn comes — into [dimensionId], which the world map has to be showing; with
     * [unexploredOnly], only into chunks you have never mapped. Returns what to tell the player.
     */
    private fun startShared(regions: List<Triple<Int, Int, () -> XaeroWriter.Pixels?>>, dimensionId: String, layer: Int, from: String, unexploredOnly: Boolean): String =
        if (Minecraft.getInstance().hasSingleplayerServer()) SINGLE_PLAYER
        else startLocal(regions, dimensionId, layer, unexploredOnly, RegionJob.Kind.adding(from)) ?: Ui.text("skysmapexposer.download.adding_players_map", from)

    /** Regions of an opened file read ahead of the one being written into your map. */
    private const val AHEAD = 2
}
