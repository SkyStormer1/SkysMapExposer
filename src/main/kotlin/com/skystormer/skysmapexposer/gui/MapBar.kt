package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.biomes.BiomePicks
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.tiles.MapRefresh
import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BiomeTags
import net.minecraft.world.level.biome.Biome

/**
 * The bar on the world map, Xaero's or JourneyMap's full-screen one: this mod's switches, and a
 * biome finder.
 *
 * - The header folds the bar down to itself when clicked and moves it when dragged; **Refresh**
 *   downloads the BlueMap tiles in view again (once every 30 seconds) and **Settings** opens
 *   the settings.
 * - The switches turn BlueMap's terrain, markers, borders and players on and off, for every
 *   server, as the settings do; **List** opens the player list.
 * - Below them, every biome of the dimension the map is showing, with a search box. Clicking one
 *   tints the map wherever that map knows it is ([BiomePicks]); each picked biome gets its own
 *   colour, shown beside its name. **Clear** unpicks them all.
 *
 * The list scrolls with the wheel. Moving, docking under another panel, the grips and the size
 * are [DockPanel]'s, and what it shares with [FindPanel] is [SearchPanel]'s; all of it is remembered.
 */
object MapBar {

    private const val ROW = DockPanel.ROW

    /** The bar's id among the panels docked together ([DockPanel]). */
    const val ID = "skysmapexposer:bar"

    private val PLACE = SearchPanel.Place(
        Config::barOpen, Config::barLeft, Config::barTop, Config::barLeftShare, Config::barTopShare,
        Config::barRows, Config::barScale, Config::barExtra, Config::barUnder,
    )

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

    private class Biomes(val dimension: String?, val unknownVersion: Int, val all: List<Pair<ResourceKey<Biome>, String>>)

    class Panel(screen: Screen) : SearchPanel(
        screen, ID, TITLE, SearchBox("skysmapexposer.bar.search_biomes", "skysmapexposer.bar.search_biomes_hint"), PLACE,
    ) {

        private var biomes = Biomes(null, 0, emptyList())

        override val searchRow = 2
        override val listTop = ROW * 3 + 1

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
            if (shown != biomes.dimension) scrollOffset = 0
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

        private fun switchesWidth() = SWITCHES.sumOf { switchWidth(it.label) + PAD } + PAD

        override fun naturalWidth(): Int {
            val header = 3 + font.width("- $TITLE") + 8 + switchWidth(REFRESH) + PAD + switchWidth(SET) + PAD
            return maxOf(header, switchesWidth(), 120)
        }

        override fun itemCount() = listed().size

        override fun searchWidth() = baseWidth - 6 - (if (BiomePicks.any) switchWidth(CLEAR) + PAD else 0)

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
            drawSearch(graphics, lx, ly, partialTick)
            val searchTop = ROW * searchRow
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
                val (biome, name) = listed.getOrNull(i + scrollOffset) ?: break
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
                    if (row in 0 until shownRows) listed.getOrNull(row + scrollOffset)?.let { BiomePicks.toggle(it.first) }
                }
            }
            search.isFocused = false
            return Click.DONE
        }
    }
}
