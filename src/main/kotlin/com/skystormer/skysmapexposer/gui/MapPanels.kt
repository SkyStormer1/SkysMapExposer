package com.skystormer.skysmapexposer.gui

import com.mojang.blaze3d.platform.InputConstants
import com.skystormer.skysmapexposer.widgetVisible
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import java.lang.ref.WeakReference

/**
 * This mod's panels on the full-screen map, the bar ([MapBar]) and Find markers ([FindPanel]), put
 * on Xaero's map ([addTo]) or JourneyMap's ([attachTo]). The panels are the same on both.
 */
object MapPanels {

    /** The panels of the map screen open now, for the scroll hook in `GuiMapMixin`. Held weakly, as they hold their screen. */
    private var current: List<WeakReference<SearchPanel>> = emptyList()

    private fun panels(screen: Screen): List<SearchPanel> = listOf(MapBar.Panel(screen), FindPanel(screen))

    /** On a screen that draws and handles its widgets as the game does. */
    fun addTo(screen: Screen) {
        val widgets = Screens.getWidgets(screen)
        val panels = panels(screen)
        for (panel in panels) {
            // The panel before the box, so the box hears its own clicks once the panel passes them on.
            widgets.add(panel)
            widgets.add(panel.search)
        }
        current = panels.map(::WeakReference)
    }

    /**
     * The panels on a screen that draws and handles only its own widgets (JourneyMap's full-screen
     * map, which takes every widget of its screen for one of its buttons): kept off the screen's
     * widget list, drawn after the screen and offered the mouse and keys first, through Fabric's
     * screen events. What a panel or its search box takes, the map underneath never sees.
     */
    fun attachTo(screen: Screen) {
        // Back to front: the one clicked last goes to the end, as on Xaero's map.
        val panels = ArrayList(panels(screen))
        current = panels.map(::WeakReference)
        under = emptyList()
        //? if >=26.4 {
        /*ScreenEvents.afterExtract(screen).register { _, graphics ->
            panels.forEach { it.extractRenderState(graphics) }
            // The screen drew its tooltip before this: the panels' own would be dropped with the
            // frame, so it is drawn now, over them.
            graphics.extractDeferredElements()
        }
        *///?} else {
        ScreenEvents.afterExtract(screen).register { _, graphics, mouseX, mouseY, partialTick ->
            panels.forEach { it.extractRenderState(graphics, mouseX, mouseY, partialTick) }
            // The screen drew its tooltip before this: the panels' own would be dropped with the
            // frame, so it is drawn now, over them.
            graphics.extractDeferredElements(mouseX, mouseY, partialTick)
        }
        //?}
        ScreenMouseEvents.allowMouseClick(screen).register { _, event ->
            fun inBox(panel: SearchPanel) = panel.search.widgetVisible && panel.search.isMouseOver(event.x(), event.y())
            // Any button over a panel is the panel's, as on Xaero's map ([XaeroPanelClicks]), so a
            // right-click there does not open JourneyMap's menu for the spot under it. Only the
            // left button does anything in one. The one in front, also over a search box behind it.
            val panel = panels.lastOrNull { inBox(it) || it.widgetVisible && it.isMouseOver(event.x(), event.y()) }
            val box = panel?.takeIf(::inBox)
            for (other in panels) if (other !== panel) other.search.isFocused = false
            if (panel == null) return@register true
            if (box != null) {
                box.search.isFocused = true
                box.search.mouseClicked(event, false)
            } else {
                panel.mouseClicked(event, false)
            }
            panels.remove(panel)
            panels.add(panel)
            false
        }
        ScreenMouseEvents.allowMouseDrag(screen).register { _, event, dragX, dragY -> panels.none { it.mouseDragged(event, dragX, dragY) } }
        ScreenMouseEvents.allowMouseRelease(screen).register { _, event -> panels.none { it.mouseReleased(event) } }
        ScreenMouseEvents.allowMouseScroll(screen).register { _, mouseX, mouseY, _, vertical -> !scrolled(mouseX, mouseY, vertical) }
        // While a search box has the focus, typing is the box's, not the map's keys.
        ScreenKeyboardEvents.allowKeyPress(screen).register { _, event ->
            val search = panels.firstOrNull { it.search.isFocused }?.search ?: return@register true
            if (event.key() == InputConstants.KEY_ESCAPE) search.isFocused = false else search.keyPressed(event)
            false
        }
        ScreenKeyboardEvents.allowCharType(screen).register { _, event ->
            val search = panels.firstOrNull { it.search.isFocused }?.search ?: return@register true
            search.charTyped(event)
            false
        }
    }

    /**
     * The panels on a menu that opens over the map as a screen of its own (JourneyMap's right-click
     * menu): drawn under the menu, by [drawUnder] from the menu's own drawing, and not offered the
     * mouse, so the menu is never covered or has its clicks taken.
     */
    fun showUnder(screen: Screen) {
        under = panels(screen).map(::WeakReference)
    }

    private var under: List<WeakReference<SearchPanel>> = emptyList()

    /** Draws the panels of [showUnder] for [screen], before the menu on it is drawn. */
    @JvmStatic
    fun drawUnder(screen: Any, graphics: GuiGraphicsExtractor, partialTick: Float) {
        for (panel in under.mapNotNull { it.get() }.filter { it.isOn(screen) }) {
            // The mouse far away: nothing under the menu lights up or shows a tooltip.
            //? if >=26.4 {
            /*graphics.extractWithoutMouse { panel.extractRenderState(graphics) }
            *///?} else {
            panel.extractRenderState(graphics, -10_000, -10_000, partialTick)
            //?}
        }
    }

    /** Whether the mouse is over a panel of the map open now, or its search box. */
    @JvmStatic
    fun isOver(mouseX: Double, mouseY: Double): Boolean = current.mapNotNull { it.get() }.any {
        it.widgetVisible && it.isMouseOver(mouseX, mouseY) || it.search.widgetVisible && it.search.isMouseOver(mouseX, mouseY)
    }

    /**
     * Called before the map zooms, Xaero's through its hook or JourneyMap's through [attachTo]: true
     * when the wheel was over a panel of the map open now, and scrolled it.
     */
    @JvmStatic
    fun scrolled(mouseX: Double, mouseY: Double, amount: Double): Boolean {
        val panel = current.mapNotNull { it.get() }.firstOrNull { it.widgetVisible && it.isMouseOver(mouseX, mouseY) } ?: return false
        panel.scroll(amount)
        return true
    }
}
