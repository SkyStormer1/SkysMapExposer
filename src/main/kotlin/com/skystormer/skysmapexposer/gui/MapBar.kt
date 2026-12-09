package com.skystormer.skysmapexposer.gui

import com.mojang.blaze3d.platform.InputConstants
import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.tiles.MapRefresh
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.widgetVisible
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BiomeTags
import net.minecraft.world.level.biome.Biome
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * The bar on the world map, Xaero's or JourneyMap's full-screen one: this mod's switches, and a
 * biome finder.
 *
 * - The header folds the bar down to itself when clicked and moves it when dragged; **Refresh**
 *   downloads the BlueMap tiles in view again (once every 30 seconds) and **Set** opens
 *   the settings.
 * - The switches turn BlueMap's terrain, markers, borders and players on and off, for every
 *   server, as the settings do; **List** opens the player list.
 * - Below them, every biome of the dimension the map is showing, with a search box. Clicking one
 *   tints the map wherever that map knows it is ([BiomePicks]); each picked biome gets its own
 *   colour, shown beside its name. **Clear** unpicks them all.
 *
 * The list scrolls with the wheel. Moving, docking under another panel, the grips and the size
 * are [DockPanel]'s; all of it is remembered.
 */
object MapBar {

    private const val ROW = DockPanel.ROW
    private const val PAD = 2

    private const val BACKGROUND = 0x80000000.toInt()
    private const val HOVER = 0x30FFFFFF
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val OFF = 0xFF9A9A9A.toInt()

    private val TITLE get() = Ui.text("skysmapexposer.bar.title")
    private val SET get() = Ui.text("skysmapexposer.bar.set")
    private val REFRESH get() = Ui.text("skysmapexposer.bar.refresh")
    private val CLEAR get() = Ui.text("skysmapexposer.bar.clear")

    /**
     * One button of the bar's row, its words looked up when drawn so they follow the game's language.
     * [toggles] is false for one that only opens something (the list), which is never shown as off.
     */
    private class Switch(private val labelKey: String, private val tipKey: String, val on: () -> Boolean, val toggles: Boolean = true, val press: (Screen) -> Unit) {
        val label: String get() = Ui.text(labelKey)
        val tip: String get() = Ui.text(tipKey)
    }

    private val SWITCHES = listOfNotNull(
        Switch("skysmapexposer.bar.terrain", "skysmapexposer.bar.bluemaps_terrain_where_your", { Config.enabled }) {
            Config.enabled = !Config.enabled; Config.save()
        },
        Switch("skysmapexposer.bar.markers", "skysmapexposer.bar.bluemaps_markers_shops_banners", { Config.showMarkers }) {
            Config.showMarkers = !Config.showMarkers; Config.save()
        },
        Switch("skysmapexposer.bar.borders", "skysmapexposer.bar.bluemaps_outlines_world_border", { Config.showOutlines }) {
            Config.showOutlines = !Config.showOutlines; Config.save()
        },
        Switch("skysmapexposer.bar.players", "skysmapexposer.bar.other_players_heads_on", { Config.showPlayers }) {
            Config.showPlayers = !Config.showPlayers; Config.save()
        },
        // Only with a minimap that shows them: Xaero's Minimap (or Fair-Play), or JourneyMap's.
        if (MapMods.adapter?.tintsMinimap == true) {
            Switch("skysmapexposer.bar.minimap", "skysmapexposer.bar.biomes_you_pick_below", { Config.minimapBiomes }) {
                Config.minimapBiomes = !Config.minimapBiomes; Config.save()
            }
        } else null,
        Switch("skysmapexposer.bar.list", "skysmapexposer.bar.everyone_online_search_go", { true }, toggles = false) { screen ->
            Minecraft.getInstance().gui.setScreen(PlayerListScreen(screen))
        },
    )

    /** The bar on the map screen open now, for the scroll hook in `GuiMapMixin`. */
    private var current = WeakReference<Panel>(null)

    /** A bar for [screen] and its search box, wired to each other, as the bar of the map open now. */
    private fun newBar(screen: Screen): Pair<Panel, SearchBox> {
        val search = SearchBox()
        val panel = Panel(screen, search)
        search.setResponder { panel.searched() }
        search.covered = panel::covered
        current = WeakReference(panel)
        return panel to search
    }

    fun addTo(screen: Screen) {
        val widgets = Screens.getWidgets(screen)
        val (panel, search) = newBar(screen)
        // The panel before the box, so the box hears its own clicks once the panel passes them on.
        widgets.add(panel)
        widgets.add(search)
    }

    /**
     * The bar on a screen that draws and handles only its own widgets (JourneyMap's full-screen map,
     * which takes every widget of its screen for one of its buttons): kept off the screen's widget
     * list, drawn after the screen and offered the mouse and keys first, through Fabric's screen
     * events. What the bar or its search box takes, the map underneath never sees.
     */
    fun attachTo(screen: Screen) {
        val (panel, search) = newBar(screen)
        under = null
        //? if >=26.4 {
        /*ScreenEvents.afterExtract(screen).register { _, graphics ->
            panel.extractRenderState(graphics)
            // The screen drew its tooltip before this: the bar's own would be dropped with the
            // frame, so it is drawn now, over the bar.
            graphics.extractDeferredElements()
        }
        *///?} else {
        ScreenEvents.afterExtract(screen).register { _, graphics, mouseX, mouseY, partialTick ->
            panel.extractRenderState(graphics, mouseX, mouseY, partialTick)
            // The screen drew its tooltip before this: the bar's own would be dropped with the
            // frame, so it is drawn now, over the bar.
            graphics.extractDeferredElements(mouseX, mouseY, partialTick)
        }
        //?}
        ScreenMouseEvents.allowMouseClick(screen).register { _, event ->
            when {
                search.widgetVisible && search.isMouseOver(event.x(), event.y()) -> {
                    search.isFocused = true
                    search.mouseClicked(event, false)
                    false
                }
                // Any button over the bar is the bar's, as on Xaero's map ([PanelClicks]), so a
                // right-click there does not open JourneyMap's menu for the spot under it. Only the
                // left button does anything in the bar.
                panel.widgetVisible && panel.isMouseOver(event.x(), event.y()) -> {
                    panel.mouseClicked(event, false)
                    false
                }
                else -> {
                    search.isFocused = false
                    true
                }
            }
        }
        ScreenMouseEvents.allowMouseDrag(screen).register { _, event, dragX, dragY -> !panel.mouseDragged(event, dragX, dragY) }
        ScreenMouseEvents.allowMouseRelease(screen).register { _, event -> !panel.mouseReleased(event) }
        ScreenMouseEvents.allowMouseScroll(screen).register { _, mouseX, mouseY, _, vertical -> !scrolled(panel, mouseX, mouseY, vertical) }
        // While the search box has the focus, typing is the box's, not the map's keys.
        ScreenKeyboardEvents.allowKeyPress(screen).register { _, event ->
            if (!search.isFocused) return@register true
            if (event.key() == InputConstants.KEY_ESCAPE) search.isFocused = false else search.keyPressed(event)
            false
        }
        ScreenKeyboardEvents.allowCharType(screen).register { _, event ->
            if (!search.isFocused) return@register true
            search.charTyped(event)
            false
        }
    }

    /**
     * The bar on a menu that opens over the map as a screen of its own (JourneyMap's right-click
     * menu): drawn under the menu, by [drawUnder] from the menu's own drawing, and not offered the
     * mouse, so the menu is never covered or has its clicks taken.
     */
    fun showUnder(screen: Screen) {
        val panel = Panel(screen, SearchBox())
        under = WeakReference(panel)
    }

    private var under: WeakReference<Panel>? = null

    /** Draws the bar of [showUnder] for [screen], before the menu on it is drawn. */
    @JvmStatic
    fun drawUnder(screen: Any, graphics: GuiGraphicsExtractor, partialTick: Float) {
        val panel = under?.get()?.takeIf { it.isOn(screen) } ?: return
        // The mouse far away: nothing under the menu lights up or shows a tooltip.
        //? if >=26.4 {
        /*graphics.extractWithoutMouse { panel.extractRenderState(graphics) }
        *///?} else {
        panel.extractRenderState(graphics, -10_000, -10_000, partialTick)
        //?}
    }

    /**
     * Called before Xaero zooms the map, for the bar of the map open now: true when the wheel was
     * over the bar and scrolled it.
     */
    @JvmStatic
    fun scrolled(mouseX: Double, mouseY: Double, amount: Double): Boolean {
        val panel = current.get() ?: return false
        return scrolled(panel, mouseX, mouseY, amount)
    }

    /**
     * Called before the map zooms, Xaero's through the hook above or JourneyMap's through
     * [attachTo]: true when the wheel was over [panel] and scrolled it.
     */
    private fun scrolled(panel: Panel, mouseX: Double, mouseY: Double, amount: Double): Boolean {
        if (!panel.widgetVisible || !panel.isMouseOver(mouseX, mouseY)) return false
        panel.scroll(amount)
        return true
    }

    /**
     * The search box. A real widget of the screen, so that while it has the focus Xaero knows text
     * is being typed and keeps its own keys to itself, but drawn by the panel at the panel's size.
     */
    class SearchBox : EditBox(Minecraft.getInstance().font, 0, 0, 0, ROW, Component.translatable("skysmapexposer.bar.search_biomes")) {
        var covered: (Double, Double) -> Boolean = { _, _ -> false }
        private var drawing = false

        init {
            setBordered(false)
            setHint(Component.translatable("skysmapexposer.bar.search_biomes_hint"))
            setMaxLength(40)
        }

        //? if >=26.4 {
        /*override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor) {
            if (drawing) super.extractWidgetRenderState(graphics)
        }
        *///?} else {
        override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
            if (drawing) super.extractWidgetRenderState(graphics, mouseX, mouseY, partialTick)
        }
        //?}

        override fun isMouseOver(mouseX: Double, mouseY: Double): Boolean = super.isMouseOver(mouseX, mouseY) && !covered(mouseX, mouseY)

        /** Draws the box at the panel's own units, then puts back where it is on screen for the mouse. */
        fun drawAt(graphics: GuiGraphicsExtractor, left: Int, top: Int, boxWidth: Int, mouseX: Int, mouseY: Int, partialTick: Float) {
            val sx = x
            val sy = y
            val sw = width
            val sh = height
            x = left; y = top; width = boxWidth; height = ROW
            drawing = true
            try {
                //? if >=26.4 {
                /*extractWidgetRenderState(graphics)
                *///?} else {
                extractWidgetRenderState(graphics, mouseX, mouseY, partialTick)
                //?}
            } finally {
                drawing = false
                x = sx; y = sy; width = sw; height = sh
            }
        }
    }

    private class Biomes(val dimension: String?, val unknownVersion: Int, val all: List<Pair<ResourceKey<Biome>, String>>)

    class Panel(screen: Screen, private val search: SearchBox) : DockPanel(screen, "skysmapexposer:bar", TITLE) {

        private var offset = 0
        override var scrollOffset: Int
            get() = offset
            set(value) { offset = value }
        private var biomes = Biomes(null, 0, emptyList())

        private val font get() = Minecraft.getInstance().font

        // Kept as a share of the room the screen leaves (as well as in GUI units, for older
        // versions), so the bar stays in the same place on screen at every GUI scale. A place
        // saved only in GUI units (an older version) is taken as it is at the scale in use now.
        override fun savedLeft(width: Int): Int {
            val room = maxOf(0, screen.width - width)
            if (Config.barLeftShare < 0) {
                Config.barLeftShare = shareOf(Config.barLeft, room)
                Config.save()
                return Config.barLeft
            }
            return (Config.barLeftShare * room).roundToInt()
        }
        /** [place] as a share of [room], 0 to 1. */
        private fun shareOf(place: Int, room: Int) = if (room > 0) (place.toDouble() / room).coerceIn(0.0, 1.0) else 0.0

        override fun saveLeft(left: Int, width: Int) {
            Config.barLeft = left
            val room = screen.width - width
            Config.barLeftShare = shareOf(left, room)
        }
        override var savedTop: Int
            get() {
                val room = maxOf(0, screen.height - ROW)
                if (Config.barTopShare < 0) {
                    Config.barTopShare = shareOf(Config.barTop, room)
                    Config.save()
                    return Config.barTop
                }
                return (Config.barTopShare * room).roundToInt()
            }
            set(value) {
                Config.barTop = value
                val room = screen.height - ROW
                Config.barTopShare = shareOf(value, room)
            }
        override var savedRows: Int
            get() = Config.barRows
            set(value) { Config.barRows = value }
        override var savedOpen: Boolean
            get() = Config.barOpen
            set(value) { Config.barOpen = value }
        override var savedScale: Float
            get() = Config.barScale
            set(value) { Config.barScale = value }
        override var savedExtra: Int
            get() = Config.barExtra
            set(value) { Config.barExtra = value }
        override var savedUnder: String
            get() = Config.barUnder
            set(value) { Config.barUnder = value }
        override val maxScale get() = Config.panelMaxScale
        override fun save() = Config.save()

        override val background = BACKGROUND
        override val listTop = ROW * 3 + 1
        override val companions: List<AbstractWidget> get() = listOf(search)

        /**
         * The biomes that belong to the dimension the map is showing, by the game's own tags, by
         * name; every biome for a dimension without a tag. Biomes the map has that this game version
         * does not know are added as they are noticed ([BiomePicks.unknownIn]). Worked out again
         * when the map changes dimension or another of those turns up.
         */
        private fun allBiomes(): List<Pair<ResourceKey<Biome>, String>> {
            val shown = MapMods.adapter?.shownDimension()
            val version = BiomePicks.unknownVersion
            if (shown == biomes.dimension && version == biomes.unknownVersion && biomes.all.isNotEmpty()) return biomes.all
            val registry = Minecraft.getInstance().level?.registryAccess()?.lookupOrThrow(Registries.BIOME) ?: return emptyList()
            val tag = when (shown) {
                Config.NETHER -> BiomeTags.IS_NETHER
                Config.END -> BiomeTags.IS_END
                Config.OVERWORLD -> BiomeTags.IS_OVERWORLD
                else -> null
            }
            val holders = registry.listElements().toList()
            val inDimension = tag?.let { t -> holders.filter { it.`is`(t) } }?.ifEmpty { null } ?: holders
            val all = (inDimension.map { it.key() } + BiomePicks.unknownIn(shown)).distinct()
                .map { it to BiomePicks.nameOf(it) }.sortedBy { it.second.lowercase() }
            if (shown != biomes.dimension) offset = 0
            biomes = Biomes(shown, version, all)
            return all
        }

        /** What the list shows: the biomes matching the search, picked ones first. */
        // Asked for several times a frame: made again only when the search, the picks or the biomes change.
        private var listedSearch: String? = null
        private var listedPicks = -1
        private var listedFrom: List<Pair<ResourceKey<Biome>, String>>? = null
        private var listedCache: List<Pair<ResourceKey<Biome>, String>> = emptyList()

        private fun listed(): List<Pair<ResourceKey<Biome>, String>> {
            val all = allBiomes()
            val search = search.value
            if (search == listedSearch && BiomePicks.version == listedPicks && all === listedFrom) return listedCache
            val wanted = search.trim().lowercase()
            val matching = all.filter { wanted.isEmpty() || wanted in it.second.lowercase() }
            val (picked, rest) = matching.partition { BiomePicks.isPicked(it.first) }
            listedSearch = search
            listedPicks = BiomePicks.version
            listedFrom = all
            listedCache = picked + rest
            return listedCache
        }

        fun searched() {
            offset = 0
        }

        private fun switchWidth(label: String) = font.width(label) + 4

        private fun switchesWidth() = SWITCHES.sumOf { switchWidth(it.label) + PAD } + PAD

        override fun naturalWidth(): Int {
            val header = 3 + font.width("- $TITLE") + 8 + switchWidth(REFRESH) + PAD + switchWidth(SET) + PAD
            return maxOf(header, switchesWidth(), 120)
        }

        override fun itemCount() = listed().size

        /**
         * Not over the search box: the screen hands a click only to the first widget under the
         * mouse, so the panel has to leave the box's rectangle to the box.
         */
        override fun isMouseOver(mouseX: Double, mouseY: Double): Boolean =
            super.isMouseOver(mouseX, mouseY) && !(search.widgetVisible && search.isMouseOver(mouseX, mouseY))

        private fun searchWidth() = baseWidth - 6 - (if (BiomePicks.any) switchWidth(CLEAR) + PAD else 0)

        override fun afterLayout() {
            offset = offset.coerceIn(0, maxOf(0, itemCount() - shownRows))
            search.widgetVisible = open
            if (!open && search.isFocused) search.isFocused = false
            // Where the box is on screen, for the mouse: the whole row up to Clear. It is drawn by the panel.
            search.x = x + (3 * scale).toInt()
            search.y = y + (ROW * 2 * scale).toInt()
            search.width = (searchWidth() * scale).toInt()
            search.height = (ROW * scale).toInt()
        }

        fun scroll(amount: Double) {
            if (!open) return
            offset = (offset - Math.signum(amount).toInt()).coerceIn(0, maxOf(0, itemCount() - shownRows))
        }

        private val setLeft get() = baseWidth - PAD - switchWidth(SET)
        private val refreshLeft get() = setLeft - PAD - switchWidth(REFRESH)
        private val clearLeft get() = baseWidth - PAD - switchWidth(CLEAR)

        /** Which switch of the second row [lx] is on, or null. */
        private fun switchAt(lx: Double): Switch? {
            var left = PAD
            for (switch in SWITCHES) {
                val w = switchWidth(switch.label)
                if (lx >= left && lx < left + w) return switch
                left += w + PAD
            }
            return null
        }

        override fun drawLocal(graphics: GuiGraphicsExtractor, lx: Int, ly: Int, mouseX: Int, mouseY: Int, idle: Boolean, partialTick: Float) {
            val listed = listed()
            val inside = lx in 0 until baseWidth
            val mx = lx.toDouble()

            // Header: fold and move, and the settings.
            val overHeader = inside && ly in 0 until ROW
            val overSet = overHeader && mx >= setLeft
            val overRefresh = overHeader && !overSet && mx >= refreshLeft
            if (overHeader && !overSet && !overRefresh) graphics.fill(0, 0, refreshLeft - 1, ROW, HOVER)
            graphics.text(font, if (open) "- $TITLE" else "+ $TITLE", 3, 2, WHITE, false)
            // Greyed out while it cools down.
            button(graphics, REFRESH, refreshLeft, 0, Session.current != null && MapRefresh.secondsLeft() == 0, overRefresh)
            button(graphics, SET, setLeft, 0, true, overSet)
            if (idle && overSet) tooltip(graphics, Ui.text("skysmapexposer.bar.settings_servers_bluemap_addresses"), mouseX, mouseY)
            else if (idle && overRefresh) tooltip(graphics, MapRefresh.tip(), mouseX, mouseY)
            else if (idle && overHeader) tooltip(graphics, Ui.text("skysmapexposer.bar.click_fold_bar_away"), mouseX, mouseY)
            if (!open) return

            // The switches.
            val overSwitches = inside && ly in ROW until ROW * 2
            var left = PAD
            for (switch in SWITCHES) {
                val hovered = overSwitches && switchAt(mx) === switch
                button(graphics, switch.label, left, ROW, switch.on(), hovered, lit = switch.on() || !switch.toggles)
                if (idle && hovered) {
                    val state = if (!switch.toggles) "" else if (switch.on()) Ui.text("skysmapexposer.bar.on") else Ui.text("skysmapexposer.bar.off")
                    tooltip(graphics, switch.tip + state, mouseX, mouseY)
                }
                left += switchWidth(switch.label) + PAD
            }

            // The search box and the Clear button beside it.
            val searchTop = ROW * 2
            graphics.fill(2, searchTop + 1, baseWidth - 2, searchTop + ROW, 0x40000000)
            search.drawAt(graphics, 3, searchTop + 2, searchWidth(), lx, ly, partialTick)
            if (BiomePicks.any) {
                val overClear = inside && ly in searchTop until searchTop + ROW && mx >= clearLeft
                button(graphics, CLEAR, clearLeft, searchTop, false, overClear, lit = true)
                if (idle && overClear) tooltip(graphics, Ui.text("skysmapexposer.bar.stop_highlighting_every_biome"), mouseX, mouseY)
            }

            // The biomes, scrolled.
            val rows = shownRows
            if (listed.isEmpty()) {
                graphics.text(font, if (search.value.isBlank()) Ui.text("skysmapexposer.bar.no_biomes_known_yet") else Ui.text("skysmapexposer.bar.no_biome_matches"), 3, listTop + 2, OFF, false)
            }
            for (i in 0 until rows) {
                val (biome, name) = listed.getOrNull(i + offset) ?: break
                val top = listTop + i * ROW
                val colour = BiomePicks.colourOf(biome)
                val over = idle && inside && ly >= top && ly < top + ROW
                if (over) graphics.fill(0, top, baseWidth, top + ROW, HOVER)
                if (colour != null) graphics.fill(3, top + 2, 10, top + 9, colour or 0xFF000000.toInt())
                else graphics.outline(3, top + 2, 7, 7, 0x80FFFFFF.toInt())
                graphics.text(font, font.plainSubstrByWidth(name, baseWidth - 18), 14, top + 2, if (colour != null) WHITE else 0xFFD0D0D0.toInt(), false)
                if (over) tooltip(graphics, Ui.text(if (colour != null) "skysmapexposer.bar.stop_highlighting" else "skysmapexposer.bar.highlight", name), mouseX, mouseY)
            }
        }

        private fun button(graphics: GuiGraphicsExtractor, label: String, left: Int, top: Int, on: Boolean, hovered: Boolean, lit: Boolean = on) {
            val fill = when {
                on && hovered -> 0x80FFFFFF.toInt()
                on -> 0x60FFFFFF
                hovered -> 0x30FFFFFF
                else -> 0x20FFFFFF
            }
            graphics.fill(left, top + 1, left + switchWidth(label), top + ROW - 1, fill)
            graphics.text(font, label, left + 2, top + 2, if (lit) WHITE else OFF, false)
        }

        override fun clickLocal(lx: Double, ly: Double): Click {
            when {
                ly < ROW -> if (lx >= setLeft) {
                    Minecraft.getInstance().gui.setScreen(SettingsScreen.create(screen))
                    return Click.DONE
                } else if (lx >= refreshLeft) {
                    MapRefresh.press()
                    return Click.DONE
                } else {
                    search.isFocused = false
                    // The title: a drag moves the bar, a click without one folds it (on release).
                    return Click.MOVE
                }
                ly < ROW * 2 -> switchAt(lx)?.press?.invoke(screen)
                ly < ROW * 3 -> {
                    // The rest of this row is the search box's, which the mouse reaches directly.
                    if (BiomePicks.any && lx >= clearLeft) BiomePicks.clear()
                }
                else -> {
                    val row = ((ly - listTop) / ROW).toInt()
                    val listed = listed()
                    if (row in 0 until shownRows) listed.getOrNull(row + offset)?.let { BiomePicks.toggle(it.first) }
                }
            }
            search.isFocused = false
            return Click.DONE
        }
    }
}
