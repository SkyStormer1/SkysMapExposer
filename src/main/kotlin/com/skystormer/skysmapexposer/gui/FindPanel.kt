package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.VersionCompat
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.pins.MarkerFilter
import com.skystormer.skysmapexposer.pins.MarkerFilter.Dye
import com.skystormer.skysmapexposer.pins.MarkerFilter.Kind
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen

/**
 * Find markers, the panel under the bar on the full-screen map, Xaero's or JourneyMap's: finds
 * BlueMap's markers and your waypoints, and leaves the rest off the map ([MarkerFilter]).
 *
 * - The title says how many match while a filter is on, folded or not, so it is never forgotten.
 *   **List** opens them as a list ([MarkerListScreen]); **Clear** takes the filter off.
 * - The search box finds words anywhere in a name, a set or the coordinates.
 * - Then what they are, their colour, and how far away, saved or not, and the minimap.
 * - The list is what matches, nearest first; clicking one shows it on the map. **Sets** lists the
 *   waypoint sets (JourneyMap's groups) to pick from instead.
 *
 * It starts folded, docked under the bar and anything already docked there.
 */
class FindPanel(screen: Screen) : SearchPanel(
    screen, "skysmapexposer:find", Ui.text("skysmapexposer.find.title"),
    SearchBox("skysmapexposer.find.search", "skysmapexposer.find.search_hint"), PLACE,
) {
    init {
        search.value = MarkerFilter.rules.search
    }

    /** The list shows the waypoint sets instead of what matches. */
    private var showSets = false

    private val rules get() = MarkerFilter.rules

    private fun change(rules: MarkerFilter.Rules) {
        MarkerFilter.rules = rules
        scrollOffset = 0
    }

    override fun searched() {
        super.searched()
        if (search.value != rules.search) MarkerFilter.rules = rules.copy(search = search.value)
    }

    private fun dimension(): String? = MapMods.adapter?.shownDimension()
    private fun found(): List<MarkerFilter.Item> = dimension()?.let(MarkerFilter::matching).orEmpty()
    private fun sets(): List<String> = dimension()?.let(MarkerFilter::setsIn).orEmpty()

    override val searchRow = 1
    override val headRows = 5
    /** None while folded: it is asked for every frame, and finding what matches is work. */
    override fun itemCount() = if (!open) 0 else if (showSets) sets().size else found().size

    // ---- the rows of buttons ----

    /** White even when not picked, which most are: grey is hard to read over snow. */
    private fun chip(label: String, tip: String, on: Boolean, press: () -> Unit) = Chip(label, tip, on, lit = true, press = press)

    private fun kinds(): List<Chip> = Kind.entries.map { kind ->
        chip(kind.label, kind.tip, kind in rules.kinds) { change(rules.copy(kinds = MarkerFilter.toggled(rules.kinds, kind))) }
    }

    private fun more(): List<Chip> = listOfNotNull(
        chip(distanceLabel(), Ui.text("skysmapexposer.find.distance_tip"), rules.within > 0) {
            val distances = MarkerFilter.DISTANCES
            change(rules.copy(within = distances[(distances.indexOf(rules.within) + 1) % distances.size]))
        },
        chip(Ui.text("skysmapexposer.find.unsaved"), Ui.text("skysmapexposer.find.unsaved_tip"), rules.unsaved) { change(rules.copy(unsaved = !rules.unsaved)) },
        chip(
            if (rules.sets.isEmpty()) Ui.text("skysmapexposer.find.sets") else Ui.text("skysmapexposer.find.sets_picked", rules.sets.size),
            Ui.text("skysmapexposer.find.sets_tip"), showSets || rules.sets.isNotEmpty(),
        ) {
            showSets = !showSets
            scrollOffset = 0
        },
        // Only with a minimap to leave them off, as in the bar.
        if (MapMods.adapter?.tintsMinimap != true) null
        else chip(Ui.text("skysmapexposer.bar.minimap"), Ui.text("skysmapexposer.find.minimap_tip"), Config.filterMinimap) {
            Config.filterMinimap = !Config.filterMinimap
            Config.save()
        },
    )

    private fun distanceLabel() =
        if (rules.within == 0) Ui.text("skysmapexposer.find.any_distance") else Ui.text("skysmapexposer.find.within", Ui.number(rules.within))

    private fun dyeAt(lx: Double): Dye? = if (lx < PAD) null else Dye.entries.getOrNull(((lx - PAD) / SWATCH).toInt())

    override fun naturalWidth(): Int =
        maxOf(chipsWidth(kinds()), chipsWidth(more()), PAD * 2 + Dye.entries.size * SWATCH, 3 + widthOf("- " + title()) + 8 + switchWidth(LIST) + PAD)

    override val clearable get() = rules.active

    private val listLeft get() = baseWidth - PAD - switchWidth(LIST)

    /** "Find markers", and how many of how many while a filter is on. Not [open]'s sign: asking for that asks for the width, which asks for this. */
    private fun title(): String {
        val name = Ui.text("skysmapexposer.find.title")
        val dimension = dimension()
        if (!rules.active || dimension == null) return name
        return name + "  " + Ui.text("skysmapexposer.find.count", Ui.number(MarkerFilter.matching(dimension).size), Ui.number(MarkerFilter.all(dimension).size))
    }

    override fun drawLocal(graphics: GuiGraphicsExtractor, lx: Int, ly: Int, mouseX: Int, mouseY: Int, idle: Boolean, partialTick: Float) {
        // The filter can change elsewhere (a pin's menu, the list): the box follows.
        if (search.value != rules.search) search.value = rules.search
        val mx = lx.toDouble()
        var tip: String? = null

        val overHeader = onRow(0, lx, ly)
        val overList = overHeader && mx >= listLeft
        if (overHeader && !overList) graphics.fill(0, 0, listLeft - 1, row, HOVER)
        graphics.text(font, (if (open) "- " else "+ ") + title(), 3, textTop, if (rules.active) FILTERED else WHITE, false)
        button(graphics, LIST, listLeft, 0, true, overList)
        if (overList) tip = Ui.text("skysmapexposer.find.list_tip") else if (overHeader) tip = Ui.text("skysmapexposer.find.title_tip")
        if (!open) return finish(graphics, tip, mouseX, mouseY, idle)

        if (drawSearch(graphics, lx, ly, partialTick)) tip = Ui.text("skysmapexposer.find.clear_tip")
        for ((at, chips) in listOf(2 to kinds(), 4 to more())) drawChips(graphics, chips, at, lx, ly)?.let { tip = it.fullTip }

        val overDye = if (onRow(3, lx, ly)) dyeAt(mx) else null
        val dyeTop = row * 3 + textTop
        for (dye in Dye.entries) {
            val left = PAD + dye.ordinal * SWATCH
            val picked = dye in rules.dyes
            if (picked || dye == overDye) graphics.fill(left, dyeTop - 1, left + 9, dyeTop + 8, if (picked) WHITE else 0x80FFFFFF.toInt())
            graphics.fill(left + 1, dyeTop, left + 8, dyeTop + 7, dye.rgb or OPAQUE)
        }
        if (overDye != null) tip = Ui.text("skysmapexposer.find.colour_tip", overDye.label) + onOrOff(overDye in rules.dyes)

        val hovered = if (idle) rowUnder(lx, ly) else -1
        tip = (if (showSets) drawSets(graphics, hovered) else drawFound(graphics, hovered)) ?: tip
        finish(graphics, tip, mouseX, mouseY, idle)
    }

    private fun finish(graphics: GuiGraphicsExtractor, tip: String?, mouseX: Int, mouseY: Int, idle: Boolean) {
        if (idle && tip != null) tooltip(graphics, tip, mouseX, mouseY)
    }

    /** What matches, row [hovered] under the mouse; that row's tooltip. */
    private fun drawFound(graphics: GuiGraphicsExtractor, hovered: Int): String? {
        val you = dimension()?.let(MarkerFilter::you)
        val empty = { Ui.text(if (rules.active) "skysmapexposer.find.nothing_matches" else "skysmapexposer.find.nothing_here") }
        return drawList(graphics, found(), hovered, empty) { item, top ->
            picture(graphics, item, 3, top + textTop - 1, 9)
            val far = you?.let { Ui.number(MarkerFilter.distance(item, it).toInt()) + Ui.text("skysmapexposer.screen.metres_away") }.orEmpty()
            val right = baseWidth - 6 - font.width(far)
            graphics.text(font, font.plainSubstrByWidth(item.name, right - 18), 14, top + textTop, TEXT, false)
            graphics.text(font, far, right, top + textTop, OFF, false)
        }?.let { describe(it) + Ui.text("skysmapexposer.find.click_to_show") }
    }

    /** The waypoint sets to pick from, as [drawFound]. */
    private fun drawSets(graphics: GuiGraphicsExtractor, hovered: Int): String? {
        val empty = { MapMods.adapter?.waypointsUnavailable() ?: Ui.text("skysmapexposer.find.no_waypoints_here") }
        return drawList(graphics, sets(), hovered, empty) { set, top -> drawPick(graphics, top, set, if (set in rules.sets) WHITE else null) }
            ?.let { Ui.text("skysmapexposer.find.set_tip", it) }
    }

    override fun clickLocal(lx: Double, ly: Double): Click {
        search.isFocused = false
        when ((ly / row).toInt()) {
            0 -> {
                if (lx < listLeft) return Click.MOVE
                Ui.open(MarkerListScreen(screen))
            }
            1 -> if (onClear(lx)) MarkerFilter.clear()
            2 -> chipAt(kinds(), lx)?.press?.invoke()
            3 -> dyeAt(lx)?.let { change(rules.copy(dyes = MarkerFilter.toggled(rules.dyes, it))) }
            4 -> chipAt(more(), lx)?.press?.invoke()
            else -> if (showSets) clicked(sets(), ly)?.let { MarkerFilter.rules = rules.copy(sets = MarkerFilter.toggled(rules.sets, it)) }
            else clicked(found(), ly)?.let { MapPins.goTo(it.dimension, it.x, it.z, screen, null) }
        }
        return Click.DONE
    }

    // ---- finding its first place ----

    private var framesSeen = 0

    /**
     * The first time ever, it docks under the bar, or under the last of the panels already docked
     * there, whichever mod's they are; they say where they are only once they have been drawn, so it
     * waits a frame before it is drawn itself.
     */
    private fun placed(): Boolean {
        if (Config.findUnder != Config.FIND_UNPLACED) return true
        if (framesSeen++ == 0) return false
        val records = (FabricLoader.getInstance().objectShare.get(PANELS) as? Map<*, *>)?.values.orEmpty()
            .mapNotNull { it as? Map<*, *> }.filter { it["screen"] == System.identityHashCode(screen) }
        val bar = records.firstOrNull { it["id"] == MapBar.ID }
        Config.findUnder = lastUnder(MapBar.ID, records.associate { it["under"] to it["id"] })
        // The stack's size, so docking does not change it.
        (bar?.get("scale") as? Number)?.let { Config.findScale = it.toFloat() }
        (bar?.get("extra") as? Number)?.let { Config.findExtra = it.toInt() }
        Config.save()
        return true
    }

    //? if >=26.4 {
    /*override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor) {
        if (placed()) super.extractWidgetRenderState(graphics)
    }
    *///?} else {
    override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (placed()) super.extractWidgetRenderState(graphics, mouseX, mouseY, partialTick)
    }
    //?}

    companion object {
        private val PLACE = Place(
            Config::findOpen, Config::findLeft, Config::findTop, Config::findLeftShare, Config::findTopShare,
            Config::findRows, Config::findScale, Config::findExtra, Config::findUnder,
        )

        private val LIST get() = Ui.text("skysmapexposer.bar.list")

        private const val SWATCH = 10
        private const val OPAQUE = 0xFF000000.toInt()
        /** The title while a filter is on, so it stands out folded too. */
        private const val FILTERED = 0xFFFFE070.toInt()

        /** The panels' shared records ([DockPanel]). */
        private const val PANELS = "skysmaps:panels"

        /** The last panel of the stack under [top], by who is docked [under] whom (above to below); [top] itself with none. */
        internal fun lastUnder(top: String, under: Map<Any?, Any?>): String {
            var last = top
            val seen = hashSetOf(top)
            while (true) {
                val next = under[last] as? String ?: return last
                if (!seen.add(next)) return last
                last = next
            }
        }

        /** [item]'s name, then what it is or its set, and where. */
        fun describe(item: MarkerFilter.Item): String =
            Ui.text("skysmapexposer.find.item_tip", item.name, if (item.kind.waypoint) item.set else item.kind.label, coordinates(item))

        fun coordinates(item: MarkerFilter.Item): String = listOfNotNull(item.x, item.y, item.z).joinToString()

        /** [item]'s BlueMap icon, or its colour as a square, [size] across at ([x], [y]). */
        fun picture(graphics: GuiGraphicsExtractor, item: MarkerFilter.Item, x: Int, y: Int, size: Int) {
            val icon = item.point?.let(MapPins::picture)
            if (icon == null) {
                graphics.fill(x + 1, y + 1, x + size - 1, y + size - 1, OPAQUE)
                graphics.fill(x + 2, y + 2, x + size - 2, y + size - 2, (item.dye?.rgb ?: 0x55FFFF) or OPAQUE)
                return
            }
            val longest = maxOf(icon.width, icon.height).coerceAtLeast(1)
            val w = (size * icon.width / longest).coerceAtLeast(1)
            val h = (size * icon.height / longest).coerceAtLeast(1)
            graphics.blit(
                VersionCompat.GUI_TEXTURED, icon.texture, x + (size - w) / 2, y + (size - h) / 2, icon.x.toFloat(), icon.y.toFloat(),
                w, h, icon.width, icon.height, icon.textureWidth, icon.textureHeight, -1,
            )
        }
    }
}
