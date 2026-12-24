package com.skystormer.skysmapexposer

import net.minecraft.network.chat.Component
import java.util.function.BooleanSupplier

/**
 * The hooks into the maps' drawing (Xaero's and JourneyMap's) run every frame, the minimap's all
 * through normal play, so an error in one would crash the game, possibly straight after every join.
 * Each hook catches it and hands it here: the feature is switched off until you rejoin, the full
 * error goes to the log once, and you are told once in chat. Other features keep going.
 *
 * The hooks into the game's input (clicks, the mouse wheel, files dropped on the window) and the few
 * that decide what a map draws hand theirs to [skipped] instead, which switches nothing off.
 */
object HookErrors {

    /** Xaero's world map and minimap. */
    const val WORLD_MAP = "world map overlay"
    const val MINIMAP = "minimap overlay"
    /** JourneyMap's maps, kept apart from Xaero's: with both map mods installed, an error in one's drawing leaves the other's on. */
    const val JOURNEYMAP = "JourneyMap overlay"
    const val OTHER_DIMENSION = "other dimension's coordinates"

    private val off = LinkedHashSet<String>()

    @JvmStatic
    fun isOff(feature: String): Boolean = feature in off

    /** Runs [block] unless [feature] is off; an error in it switches [feature] off ([failed]). */
    inline fun guard(feature: String, block: () -> Unit) {
        if (isOff(feature)) return
        try {
            block()
        } catch (e: Throwable) {
            failed(feature, e)
        }
    }

    @JvmStatic
    fun failed(feature: String, e: Throwable) {
        if (!off.add(feature)) return
        Log.error("The $feature hit an error and is off until you rejoin", e)
        Ui.notice(
            Component.translatable("skysmapexposer.chat.hook_error", label(feature))
        )
    }

    /** What [part], a hook's yes or no about one event, says; no if it hits an error ([skipped]). */
    @JvmStatic
    fun handled(hook: String, part: BooleanSupplier): Boolean = try {
        part.asBoolean
    } catch (e: Throwable) {
        skipped(hook, e)
        false
    }

    /** What is switched off, for `/mapexposer`; empty when nothing is. */
    fun switchedOff(): List<String> = off.map(::label)

    /** [feature] as the player reads it; the constants above stay English, as names in the log. */
    private fun label(feature: String): String = when (feature) {
        WORLD_MAP -> Ui.text("skysmapexposer.hook.world_map")
        MINIMAP -> Ui.text("skysmapexposer.hook.minimap")
        JOURNEYMAP -> Ui.text("skysmapexposer.hook.journeymap")
        OTHER_DIMENSION -> Ui.text("skysmapexposer.hook.other_dimension")
        else -> feature
    }

    /** On leaving a world: a rejoin gives everything another go. */
    fun forget() = off.clear()

    /** The [skipped] hooks whose error has been logged. Not cleared on leaving: kept for the game, so they never fill the log. */
    private val skippedSaid: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    /**
     * For a hook whose error would reach the game's own input handling or a map's drawing and crash
     * the game: the hook hands the one event that failed back to the game (or the map) as if this mod
     * were not there. Nothing is switched off, so the next event tries this mod's part again and a
     * failure that comes and goes costs only the events it hit; the full error goes to the log the
     * first time for each [hook] in a game, never again, so a hook that fails on every event cannot
     * fill the log.
     */
    @JvmStatic
    fun skipped(hook: String, e: Throwable) {
        if (skippedSaid.add(hook)) Log.error("The $hook hit an error and was skipped for that event (it is tried again each time; later errors are not logged)", e)
    }
}
