package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.ServerRecords
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.MutableComponent
import java.nio.file.Path

/**
 * What is backed up before a download, a clear or a friend's file changes your map. It starts as the setting has it
 * ([Config.backUpBefore]), and the line in chat has a button for each of the other choices, for that one job.
 */
object BackUpChoice {

    /** How many bytes the copies may take: of the regions with explored land, and of all of them. */
    class Sizes(val explored: Long, val all: Long) {
        fun of(what: Config.BackUp): Long = when (what) {
            Config.BackUp.EXPLORED -> explored
            Config.BackUp.ALL -> all
            Config.BackUp.NONE -> 0L
        }
    }

    /** The [Sizes] for [regions] of the map with files ending [extension] in [folder]. Not on the client thread. */
    fun sizes(folder: Path, regions: Collection<Pair<Int, Int>>, extension: String, records: ServerRecords?, dimension: String, sure: Boolean): Sizes {
        val names = regions.map { (x, z) -> if (extension == ".zip") "${x}_$z$extension" else "$x,$z$extension" }
        return Sizes(Backups.estimate(folder, names, records, dimension, sure), Backups.sizeOf(folder, names))
    }

    /** [sizes] of the map in use, worked out off the client thread; [then] is told on it. Null where they can't be told. Client thread. */
    fun measure(dimension: String, layer: Int, regions: Collection<Pair<Int, Int>>, folder: Path?, then: (Sizes?) -> Unit) {
        val map = MapMods.adapter
        val at = folder ?: if (layer == MapLayers.SURFACE) map?.mappedFolder(dimension) else null
        if (map == null || at == null) return then(null)
        val records = ServerRecords.current
        val sure = Backups.isSure(dimension, layer)
        background("SkysMapExposer backup sizes") {
            val sizes = try {
                sizes(at, regions, map.regionExtension, records, dimension, sure)
            } catch (e: Exception) {
                Log.warn("Could not tell how much room the copies take: {}", e.toString())
                null
            }
            Minecraft.getInstance().execute { then(sizes) }
        }
    }

    /** What is backed up with [what] and about how much it takes, or what it means if nothing is. */
    fun says(what: Config.BackUp, sizes: Sizes?): String = when (what) {
        Config.BackUp.NONE -> Ui.text("skysmapexposer.backup.first_none")
        Config.BackUp.EXPLORED -> Ui.text("skysmapexposer.backup.first_explored", upTo(what, sizes))
        Config.BackUp.ALL -> Ui.text("skysmapexposer.backup.first_all", upTo(what, sizes))
    }

    private fun upTo(what: Config.BackUp, sizes: Sizes?): String =
        if (sizes == null) "" else Ui.text("skysmapexposer.backup.first_up_to", SharedTerrain.size(sizes.of(what)))

    /** [says], and a button for each other choice, which runs what [command] gives for it. */
    fun line(what: Config.BackUp, sizes: Sizes?, command: (Config.BackUp) -> String): MutableComponent {
        val line = Component.literal(says(what, sizes))
        for (other in Config.BackUp.entries) if (other != what) line.append(" ").append(ChatButton.of("[${other.label}]", command(other), says(other, sizes).replace(COLOURS, "")))
        return line
    }

    private val COLOURS = Regex("§.")
}
