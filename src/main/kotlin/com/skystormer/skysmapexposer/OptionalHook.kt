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
    )

    /** Once at start: says in the log what each missing hook costs, the map's [hooks] and the game's, and keeps them for [line]. */
    fun check(hooks: List<OptionalHook>) {
        missing = (hooks + SHARED).filter { !MapExposerClient.injected(it.type, it.hook) }
        for (hook in missing) Log.warn("Could not hook {}; {}", hook.type.substringAfterLast('.'), hook.lost)
    }

    /** For `/mapexposer`, the same line on either map. */
    fun line(): String =
        if (missing.isEmpty()) "Optional hooks: §aall applied"
        else "Optional hooks: §c${missing.size} missing§r (${missing.joinToString { it.hook }}); the log says what each costs"
}
