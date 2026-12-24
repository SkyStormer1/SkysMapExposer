package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/**
 * A screen with a list shown a page at a time: the arrows and the mouse wheel turn it, and closing
 * the screen goes back to [parent]. The base of the lists ([ListScreen]), the share pickers
 * ([PickerScreen]) and the menu editor ([MenuEditScreen]).
 */
abstract class PagedScreen(protected val parent: Screen?, title: Component) : Screen(title) {

    internal val pages = Pages()

    /** Shows the page [pages] is on now. */
    protected abstract fun showPage()

    /** The arrow that turns [by] pages: "<" for back, ">" for on. */
    protected fun arrow(by: Int, x: Int, y: Int, width: Int, height: Int): Button =
        addRenderableWidget(Button.builder(Component.literal(if (by < 0) "<" else ">")) { pages.page += by; showPage() }.bounds(x, y, width, height).build())

    /** A search box named [name] for the narrator, saying [hint] while empty (both keys): starts with [value], and tells [typed] as you type. */
    protected fun searchBox(
        x: Int, y: Int, width: Int, height: Int, name: String, hint: String, value: String, maxLength: Int = 32, typed: (String) -> Unit,
    ): EditBox = addRenderableWidget(EditBox(font, x, y, width, height, Component.translatable(name))).apply {
        setHint(Component.translatable(hint))
        setMaxLength(maxLength)
        setValue(value)
        setResponder(typed)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (!pages.scroll(scrollY)) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
        showPage()
        return true
    }

    override fun onClose() {
        Ui.open(parent)
    }
}
