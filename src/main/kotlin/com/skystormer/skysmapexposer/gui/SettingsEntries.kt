package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Ui
import me.shedaniel.clothconfig2.api.AbstractConfigListEntry
import me.shedaniel.clothconfig2.api.ConfigBuilder
import me.shedaniel.clothconfig2.api.Requirement
import me.shedaniel.clothconfig2.gui.entries.BooleanListEntry
import me.shedaniel.clothconfig2.gui.entries.IntegerSliderEntry
import me.shedaniel.clothconfig2.gui.entries.SelectionListEntry
import me.shedaniel.clothconfig2.impl.builders.AbstractFieldBuilder
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import kotlin.math.roundToInt

/**
 * The kinds of rows the settings screen ([SettingsScreen]) is made of, each a line there: a switch,
 * a slider, a choice, a button, a group. An entry names its text and its tooltip in the language
 * file, then the setting it edits, whose default and value come from [edits].
 */
internal abstract class SettingsEntries(parent: Screen?) {

    protected val minecraft: Minecraft = Minecraft.getInstance()
    protected val config: ConfigBuilder = ConfigBuilder.create()
        .setParentScreen(parent)
        .setTitle(Component.translatable("skysmapexposer.settings.skys_map_exposer"))
    protected val entries = config.entryBuilder()

    /** The settings as changed here, put into effect by Save. */
    protected val edits = Config.edits()

    // ---- Tabs and groups ----

    /** The entries of a tab or a group: `+entry` puts one at the end, and gives it back to be used by others. */
    protected class Rows {
        val all = ArrayList<AbstractConfigListEntry<*>>()
        operator fun <E : AbstractConfigListEntry<*>> E.unaryPlus(): E = also { all += it }
    }

    /** A muted inline explanation line inside a tab or group, so settings make sense without hovering. */
    protected fun hint(key: String): StatusEntry = StatusEntry({ Ui.text(key) }, StatusEntry.HINT)

    /** A tab, after those made before it. */
    protected fun tab(key: String, rows: Rows.() -> Unit) {
        val tab = config.getOrCreateCategory(Component.translatable(key))
        Rows().apply(rows).all.forEach(tab::addEntry)
    }

    /** Entries in a group that folds away, open to start with when [expanded]. */
    protected fun group(key: String, expanded: Boolean, rows: Rows.() -> Unit): AbstractConfigListEntry<*> = group(name(key), expanded, rows)

    protected fun group(title: Component, expanded: Boolean, rows: Rows.() -> Unit): AbstractConfigListEntry<*> =
        entries.startSubCategory(title, Rows().apply(rows).all).setExpanded(expanded).build()

    // ---- Entries ----

    /** What an entry or a group is called: one that is not finished yet says so after its name. */
    private fun name(key: String): Component = Component.translatable(key).let {
        if (key in EXPERIMENTAL) Component.translatable("skysmapexposer.settings.experimental_name", it) else it
    }

    /** An entry's tooltip, with the warning after it if it is not finished yet. */
    private fun entryTip(key: String, tipKey: String): Array<Component> =
        if (key in EXPERIMENTAL) lines(Ui.text(tipKey) + "\n\n" + Ui.text("skysmapexposer.settings.these_may_get_you")) else tip(tipKey)

    /** For an entry's `needs`: it is greyed out unless every one of [switches] is on. */
    protected fun on(vararg switches: BooleanListEntry): Requirement = Requirement.all(*switches.map { Requirement.isTrue(it) }.toTypedArray())

    /** Finishes an entry: its tooltip, what [save] does with its value, and what it [needs]. */
    protected fun <T, E : AbstractConfigListEntry<*>, B : AbstractFieldBuilder<T, E, B>> B.finish(tip: Array<Component>, needs: Requirement? = null, save: (T) -> Unit): E {
        setTooltip(*tip)
        setSaveConsumer { save(it) }
        if (needs != null) setRequirement(needs)
        return build()
    }

    /** An on/off switch for a setting. */
    protected fun toggle(key: String, tipKey: String, setting: String, needs: Requirement? = null): BooleanListEntry =
        entries.startBooleanToggle(name(key), edits[setting])
            .setDefaultValue(edits.default<Boolean>(setting))
            .finish(entryTip(key, tipKey), needs) { edits[setting] = it }

    /** A slider from [min] to [max], at [shown] and with [default] for its Reset, each place shown by [text]. */
    private fun sliderAt(
        key: String, tipKey: String, shown: Int, min: Int, max: Int, default: Int, needs: Requirement? = null, text: (Int) -> Component, save: (Int) -> Unit,
    ): IntegerSliderEntry =
        entries.startIntSlider(name(key), shown, min, max)
            .setDefaultValue(default)
            .setTextGetter { text(it) }
            .finish(entryTip(key, tipKey), needs, save)

    /** A whole number from [min] to [max] for a setting, shown by [text]. */
    protected fun slider(key: String, tipKey: String, setting: String, min: Int, max: Int, needs: Requirement? = null, text: (Int) -> String): IntegerSliderEntry =
        sliderAt(key, tipKey, edits.get<Int>(setting).coerceIn(min, max), min, max, edits.default(setting), needs, { Component.literal(text(it)) }) { edits[setting] = it }

    /**
     * A size, shown in percent from [min] to [max], for a setting. Saved only if the slider was
     * moved, so a size set finer elsewhere (dragging the map bar's corner) is not rounded by any Save.
     */
    protected fun percent(key: String, tipKey: String, setting: String, min: Int, max: Int, needs: Requirement? = null): IntegerSliderEntry {
        val shown = (edits.get<Float>(setting) * 100).roundToInt().coerceIn(min, max)
        return sliderAt(
            key, tipKey, shown, min, max, (edits.default<Float>(setting) * 100).roundToInt(), needs, { Component.translatable("skysmapexposer.settings.percent", it) },
        ) { if (it != shown) edits[setting] = it / 100f }
    }

    /** A slider through [steps], at [shown] and with [default] for its Reset, both places among them; each step shown by [text]. */
    protected fun stepSlider(key: String, tipKey: String, steps: List<Int>, shown: Int, default: Int, text: (Int) -> String, save: (Int) -> Unit = {}): IntegerSliderEntry =
        sliderAt(key, tipKey, shown, 0, steps.lastIndex, default, null, { Component.literal(text(steps[it])) }, save)

    /** One of [steps] for a setting, as a slider: [place] finds a value's place among them. Saved only if it was moved, as [percent] is. */
    protected fun steps(key: String, tipKey: String, setting: String, steps: List<Int>, place: (Int) -> Int = { steps.indexOf(it) }, text: (Int) -> String): IntegerSliderEntry {
        val shown = place(edits[setting])
        return stepSlider(key, tipKey, steps, shown, place(edits.default(setting)), text) { if (it != shown) edits[setting] = steps[it] }
    }

    /** One of [values] for a setting, shown by [label]. */
    protected fun <T : Any> selector(key: String, tipKey: String, setting: String, values: Array<T>, needs: Requirement? = null, label: (T) -> String): SelectionListEntry<T> =
        entries.startSelector(name(key), values, edits.get<T>(setting))
            .setDefaultValue(edits.default<T>(setting))
            .setNameProvider { Component.literal(label(it)) }
            .finish(entryTip(key, tipKey), needs) { edits[setting] = it }

    protected fun <T : Config.Choice> selector(key: String, tipKey: String, setting: String, values: Array<T>, needs: Requirement? = null): SelectionListEntry<T> =
        selector(key, tipKey, setting, values, needs) { it.label }

    /** One of [choices] (and whatever the file has, if it is none of them) for a setting, shown by [label]. */
    protected fun choice(key: String, tipKey: String, setting: String, choices: List<Int>, label: (Int) -> String): SelectionListEntry<Int> =
        selector(key, tipKey, setting, choices(choices, edits[setting]).toTypedArray(), label = label)

    /** [choices] with [current] among them, smallest first and 0 (off, or no limit) last. */
    protected fun choices(choices: List<Int>, current: Int): List<Int> {
        val sorted = (choices + current).distinct().sorted()
        return sorted.filter { it != 0 } + sorted.filter { it == 0 }
    }

    /** A row called [key] with one button; see [RowButton]. */
    protected fun button(key: String, text: () -> String, tip: () -> String?, active: () -> Boolean = { true }, press: () -> Unit) =
        ButtonsEntry(Component.translatable(key), RowButton(text, tip, active, press))

    /** [button] for one that always says the same, [textKey] and [tipKey] in the language file. */
    protected fun button(key: String, textKey: String, tipKey: String, active: () -> Boolean = { true }, press: () -> Unit) =
        button(key, { Ui.text(textKey) }, { Ui.text(tipKey) }, active, press)

    // ---- Tooltips ----

    protected fun tip(key: String, vararg args: Any?): Array<Component> = lines(Ui.text(key, *args))

    /** [text] cut into lines a tooltip's width, which Cloth Config would otherwise stretch across the screen. */
    //? if >=26.4 {
    /*private fun lines(text: String): Array<Component> =
        minecraft.font.splitter.splitLines(text, TIP_WIDTH, Style.EMPTY).map { Component.literal(it.getString(Int.MAX_VALUE)) }.toTypedArray()
    *///?} else {
    private fun lines(text: String): Array<Component> =
        minecraft.font.splitter.splitLines(text, TIP_WIDTH, Style.EMPTY).map { Component.literal(it.string) }.toTypedArray()
    //?}

    private companion object {
        /** The entries and groups that are not finished yet. The Far terrain tab has the warning once at the top instead of in its tooltips. */
        val EXPERIMENTAL = setOf(
            "skysmapexposer.settings.sea_floor", "skysmapexposer.settings.far_heads",
            "skysmapexposer.settings.download_quality", "skysmapexposer.settings.detailed_look",
            "skysmapexposer.settings.server_data_group", "skysmapexposer.settings.live_sync_group", "skysmapexposer.settings.far_terrain",
        )
        const val TIP_WIDTH = 220
    }
}
