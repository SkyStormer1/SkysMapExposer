package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.backups.xaero.MapBackup
import com.skystormer.skysmapexposer.overlay.ClearRules
import com.skystormer.skysmapexposer.download.MapBorder
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Log
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import xaero.map.MapProcessor
import xaero.map.region.MapBlock

/**
 * Taking parts of your Xaero map off it, in the dimension and layer the world map is showing:
 * what [ClearRules] says goes: chunks from before the season began, or wholly beyond the world border.
 *
 * Asked for in two steps: the first says what would go and offers a button, the second does it.
 * It runs as a [BlueMapDownload] job that writes nothing and clears instead, region by region, each
 * region copied aside just before it is changed, so `/mapexposer restore` puts it all back.
 */
object MapClear {

    /** What clearing [kind] would take off the map on screen, with a button to go ahead; or why it can't. */
    fun preview(kind: ClearRules.Kind, box: MapBorder.Box? = null): Component {
        val (plan, why) = plan(kind, box)
        plan ?: return Component.literal(why!!)
        val rule = plan.rule
        if (plan.regions.isEmpty()) return Component.literal(rule.nothing)
        // The button is for this map: clicked while the world map shows another, it refuses.
        val command = ClearRules.confirmCommand(kind, box, plan.dimensionId, plan.layer)
        return Component.translatable("skysmapexposer.edit.clear_up_regions_are", rule.what, rule.shape?.let { Ui.text("skysmapexposer.edit.border_used", it) } ?: "", plan.regions.size)
            .append(ChatButton.of(Ui.text("skysmapexposer.edit.clear"), command, Ui.text("skysmapexposer.edit.takes_off_your_map")))
    }

    /**
     * Starts clearing what [kind] covers. [previewed] is the dimension and layer the preview's
     * button was for; if the world map now shows another, nothing is cleared. Returns what to tell
     * the player.
     */
    fun confirm(kind: ClearRules.Kind, box: MapBorder.Box? = null, previewed: Pair<String, Int>? = null): String {
        val (plan, why) = plan(kind, box)
        plan ?: return why!!
        val rule = plan.rule
        if (previewed != null) {
            ClearRules.mismatch(previewed.first, previewed.second, plan.dimensionId, plan.layer) { Ui.dimensionName(it) ?: it }?.let { return it }
        }
        if (plan.regions.isEmpty()) return rule.nothing
        val regions = plan.regions.map { (x, z) -> Triple(x, z) { Clearing(x, z, rule.clears) as XaeroWriter.Pixels? } }
        var label = ""
        label = BlueMapDownload.startLocal(
            regions, plan.dimensionId, plan.layer, false,
            title = Ui.text("skysmapexposer.edit.clearing", rule.what), doing = Ui.text("skysmapexposer.edit.clearing", rule.what), source = "",
        ) { tally ->
            if (tally.cleared == 0) Ui.text("skysmapexposer.edit.nothing_clear_you_have", rule.what)
            else {
                val batch = com.skystormer.skysmapexposer.backups.Backups.batchName(label)
                // The action bar is gone in seconds, and the batch name is needed to undo this.
                Minecraft.getInstance().player?.sendSystemMessage(
                    Component.translatable("skysmapexposer.edit.cleared_chunks", tally.cleared, rule.what).let { message ->
                        if (batch == null) message
                        else message.append(com.skystormer.skysmapexposer.backups.BackupCommands.undoButton())
                    }
                )
                Ui.text("skysmapexposer.edit.xaero_cleared_chunks", tally.cleared, rule.what, if (batch != null) Ui.text("skysmapexposer.edit.mapexposer_undo_puts_them") else "")
            }
        } ?: return BlueMapDownload.lastRefusal
        return Ui.text("skysmapexposer.edit.xaero_clearing", rule.what)
    }

    private class Plan(val dimensionId: String, val layer: Int, val regions: List<Pair<Int, Int>>, val rule: ClearRules.Rule)

    private fun plan(kind: ClearRules.Kind, box: MapBorder.Box?): Pair<Plan?, String?> {
        // Xaero builds its single-player map from the world's save, so cleared chunks would only come back.
        if (Minecraft.getInstance().hasSingleplayerServer()) {
            return null to Ui.text("skysmapexposer.edit.clearing_goes_into_xaeros")
        }
        val (shown, why) = XaeroWriter.shown()
        shown ?: return null to why
        val folder = shown.folder
        val (rule, noRule) = ClearRules.of(kind, box, shown.dimensionId, shown.name) { MapBackup.age(shown.dimensionId, folder) }
        rule ?: return null to noRule
        val all = com.skystormer.skysmapexposer.backups.Backups.regionsIn(folder)
        val regions = all.filter { (x, z) -> rule.mayHold(x, z) }
        Log.info("Clear of {} in the {}: {} of {} regions may hold any", kind.word, shown.name, regions.size, all.size)
        return Plan(shown.dimensionId, shown.layer, regions, rule) to null
    }

    /** Nothing to write, and chunks to take off. */
    private class Clearing(override val regionX: Int, override val regionZ: Int, private val clear: (Int, Int) -> Boolean) : XaeroWriter.Pixels {
        override fun countInChunk(chunkInRegionX: Int, chunkInRegionZ: Int) = 0
        override fun block(processor: MapProcessor, px: Int, pz: Int, old: MapBlock?, tally: XaeroWriter.Tally): MapBlock? = null
        override fun clears(chunkX: Int, chunkZ: Int) = clear(chunkX, chunkZ)
    }
}
