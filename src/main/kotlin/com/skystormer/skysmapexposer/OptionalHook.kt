package com.skystormer.skysmapexposer

/**
 * A hook into a map mod (or the game) that may not apply to another version of it (`require = 0`):
 * the class it goes into, the handler's name, and what goes without it. Each map lists its own
 * ([MapAdapter.optionalHooks]); they are checked once at start, the same way for both maps.
 */
data class OptionalHook(val type: String, val hook: String, val lost: String)

object OptionalHooks {

    /** Those that did not apply, found by [check]. */
    @Volatile
    var missing: List<OptionalHook> = emptyList()
        private set

    /** Hooks into the game itself, the same whichever map is in use. */
    private val SHARED = listOf(
        OptionalHook("net.minecraft.client.gui.components.ChatComponent", "clickableCoords", "positions written in chat will not be clickable"),
        OptionalHook("net.minecraft.client.gui.components.WidgetTooltipHolder", "keepOnScreen", "this mod's tooltips may run off the edge of the screen"),
        // Into Cloth Config, which the settings screen is built with.
        OptionalHook("me.shedaniel.clothconfig2.gui.entries.BooleanListEntry", "narrowStart", "on a small screen the settings' switches may cover their names"),
        OptionalHook("me.shedaniel.clothconfig2.gui.entries.BooleanListEntry", "narrowColumn", "on a small screen the settings' switches may cover their names"),
        OptionalHook("me.shedaniel.clothconfig2.gui.entries.TextFieldListEntry", "narrowBox", "on a small screen the settings' text boxes may cover their names"),
        OptionalHook("me.shedaniel.clothconfig2.gui.entries.TooltipListEntry", "gateTooltip", "tooltips may appear while hovering sliders on the settings screen"),
        OptionalHook("me.shedaniel.clothconfig2.gui.AbstractConfigScreen", "placeBelowRow", "tooltips may appear over controls on the settings screen"),
    )

    /** Into Voxy Server Side, where it is installed. */
    private val SERVER_SIDE = listOf(
        OptionalHook("dev.vox.lss.compat.VoxyCompat", "keepExplored", "chunks the server sends for Voxy may replace ores and chests you saw by plain stone"),
    )

    /** Into Bobby, where it is installed. */
    private val BOBBY = listOf(
        OptionalHook("de.johni0702.minecraft.bobby.ChunkSerializer", "noteServerLand", "where land from the server is kept off maps, no chunk Bobby shows is mapped"),
    )

    /** Once at start: says in the log what each missing hook costs, the map's [hooks] and the game's, and keeps them for [line]. */
    fun check(hooks: List<OptionalHook>) {
        missing = (hooks + SHARED + (if (MapMods.voxyServerSide) SERVER_SIDE else emptyList()) + if (MapMods.bobby) BOBBY else emptyList()).filter { !MapExposerClient.injected(it.type, it.hook) }
        for (hook in missing) Log.warn("Could not hook {}; {}", hook.type.substringAfterLast('.'), hook.lost)
    }

    /** For `/mapexposer`, the same line on either map. */
    fun line(): String =
        if (missing.isEmpty()) Ui.text("skysmapexposer.core.hooks_all_applied")
        else Ui.text("skysmapexposer.core.hooks_missing", missing.size, missing.joinToString { it.hook })
}
