package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.sharing.ChatCoords
import com.google.gson.JsonParser
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.locale.Language
import net.minecraft.network.chat.Component
import java.text.NumberFormat
import java.util.IllegalFormatException
import java.util.Locale
import kotlin.math.floor

/** Small things every part of the mod says or shows, whichever map is installed. */
object Ui {

    /** True while [tell], [say] or [progress] is showing a line, which passes through the same chat events as the server's. */
    var saying = false
        private set

    /**
     * The player's language's text for [key] in `assets/skysmapexposer/lang`, with [args] put in for
     * its `%s`, as `I18n.get` gives it. Where the game has no language loaded yet (early start-up,
     * tests), the mod's own `en_us.json`. Every player-facing line goes through this or
     * `Component.translatable`; a test checks it. Arguments are `%s` only, which is all
     * `Component.translatable` understands; a number worth grouping goes in as [number].
     */
    fun text(key: String, vararg args: Any?): String {
        val language = try { Language.getInstance() } catch (_: Throwable) { null }
        val pattern = if (language != null && language.has(key)) language.getOrDefault(key) else english[key] ?: key
        return try { String.format(gameLocale(), pattern, *args) } catch (_: IllegalFormatException) { pattern }
    }

    /** [text] of `key.one` for 1 and `key.other` for any other [n], with [n] (as [number]) and [args] put in. */
    fun plural(key: String, n: Number, vararg args: Any?): String =
        text(if (n.toLong() == 1L && n.toDouble() == 1.0) "$key.one" else "$key.other", number(n), *args)

    /**
     * [n] as the game's language writes numbers, for a `%s`: digits grouped (1,234 in English, 1.234
     * in German), at most two decimals and none for a whole number. Not `%,d`, which follows the
     * computer's language rather than the game's.
     */
    fun number(n: Number): String = NumberFormat.getNumberInstance(gameLocale()).apply { maximumFractionDigits = 2 }.format(n)

    private fun gameLocale(): Locale = try {
        Locale.forLanguageTag(Minecraft.getInstance().languageManager.selected.replace('_', '-'))
    } catch (_: Throwable) {
        Locale.ROOT
    }

    private val english: Map<String, String> by lazy {
        try {
            Ui::class.java.getResourceAsStream("/assets/skysmapexposer/lang/en_us.json")!!.reader(Charsets.UTF_8).use { reader ->
                JsonParser.parseReader(reader).asJsonObject.entrySet().associate { it.key to it.value.asString }
            }
        } catch (e: Throwable) {
            Log.error("Could not read the mod's en_us.json", e)
            emptyMap()
        }
    }

    /** [text] in chat as a command's reply; 1, the command's result. */
    fun reply(context: CommandContext<FabricClientCommandSource>, text: String): Int {
        context.source.sendFeedback(Component.literal(text))
        return 1
    }

    // Where a line goes, the same on every map: one rule, here.
    //  - [tell]: a result, refusal or error. Chat, where it stays to be read after a map screen closes.
    //  - [notice]: [tell] for a line nobody asked for, after the mod's name so it is clear who says it.
    //  - [say]: a short note on something just done. Above the hotbar in the world; in chat while a
    //    screen (a map) hides the hotbar, as it would otherwise go unseen.
    //  - [progress]: how a long job is going. Above the hotbar only, and not while a screen covers it.

    /** A result, refusal or error, in chat, which only this client sees. Any thread. */
    fun tell(message: String) = tell(Component.literal(message))

    /** A line the mod says of its own accord, not as a command's answer: [tell], after the mod's name. Any thread. */
    fun notice(message: String) = notice(Component.literal(message))

    /** [notice] for a line with buttons or styles. Any thread. */
    fun notice(message: Component) = tell(Component.translatable("skysmapexposer.chat.prefix").append(message))

    /** [tell] for a line with buttons or styles. Any thread. */
    fun tell(message: Component) {
        val minecraft = Minecraft.getInstance()
        minecraft.execute { shown { minecraft.player?.sendSystemMessage(message) } }
    }

    /** A short note on something just done: above the hotbar, or in chat while a screen hides the hotbar. Client thread. */
    fun say(message: String) {
        if (Minecraft.getInstance().gui.screen() != null) return tell(message)
        shown { Minecraft.getInstance().player?.sendOverlayMessage(Component.literal(message)) }
    }

    /** How a long job is going, above the hotbar; nothing while a screen covers it. Client thread. */
    fun progress(line: String) {
        if (Minecraft.getInstance().gui.screen() != null) return
        shown { Minecraft.getInstance().player?.sendOverlayMessage(Component.literal(line)) }
    }

    private inline fun shown(show: () -> Unit) {
        saying = true
        try {
            show()
        } finally {
            saying = false
        }
    }

    fun open(screen: Screen?) {
        Minecraft.getInstance().gui.setScreen(screen)
    }

    /** [dimensionName] for one that is known. */
    fun nameOf(dimension: String): String = checkNotNull(dimensionName(dimension))

    /** "Overworld", "Nether", "End", or the id without `minecraft:` for any other dimension. */
    fun dimensionName(dimension: String?): String? = when (dimension) {
        null -> null
        Config.OVERWORLD -> Ui.text("skysmapexposer.dimension.overworld")
        Config.NETHER -> Ui.text("skysmapexposer.dimension.nether")
        Config.END -> Ui.text("skysmapexposer.dimension.end")
        else -> dimension.removePrefix("minecraft:")
    }

    /**
     * Puts a position on the clipboard as JourneyMap's Chat Position writes it,
     * `[name:"Base", x:-350, y:72, z:200, dim:minecraft:overworld]` ([ChatCoords]), so pasted in
     * chat it is clickable for players of either map: to save as a waypoint, or to show on the map.
     *
     * Answers on the action bar, which only this client sees.
     */
    fun copy(x: Double, y: Double?, z: Double, dimension: String?, name: String? = null) =
        copy(floor(x).toInt(), y?.let { floor(it).toInt() }, floor(z).toInt(), dimension, name)

    fun copy(x: Int, y: Int?, z: Int, dimension: String?, name: String? = null) {
        val where = dimension ?: Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf) ?: Config.OVERWORLD
        val text = ChatCoords.format(name, x, y, z, where)
        try {
            Minecraft.getInstance().keyboardHandler.setClipboard(text)
            say(Ui.text("skysmapexposer.chat.copied_in_paste_in", name?.let { "$it, " } ?: "", x, y ?: "~", z, dimensionName(where)))
        } catch (e: Throwable) {
            Log.error("Could not copy $text to the clipboard", e)
            tell(Ui.text("skysmapexposer.chat.could_not_copy_clipboard", text))
        }
    }
}
