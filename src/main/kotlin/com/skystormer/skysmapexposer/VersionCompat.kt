package com.skystormer.skysmapexposer

import net.minecraft.client.Minecraft
//? if >=26.4 {
/*import net.minecraft.client.gui.GuiPipeline
*///?} else {
import net.minecraft.client.renderer.RenderPipelines
//?}

/**
 * Small things that are spelt differently from one Minecraft version to the next, kept in one place
 * so the code that uses them reads the same on every version.
 */
object VersionCompat {

    /** The GUI's pipeline for a plain textured quad. */
    //? if >=26.4 {
    /*val GUI_TEXTURED: GuiPipeline get() = GuiPipeline.TEXTURED
    *///?} else {
    val GUI_TEXTURED get() = RenderPipelines.GUI_TEXTURED
    //?}

    /** Where the mouse is, in window pixels (not GUI units). */
    fun mouseX(): Double {
        val minecraft = Minecraft.getInstance()
        //? if >=26.4 {
        /*return minecraft.mouseHandler.getScaledXPos(minecraft.window) * minecraft.window.screenWidth / minecraft.window.guiScaledWidth
        *///?} else {
        return minecraft.mouseHandler.xpos()
        //?}
    }

    /** Where the mouse is, in window pixels (not GUI units). */
    fun mouseY(): Double {
        val minecraft = Minecraft.getInstance()
        //? if >=26.4 {
        /*return minecraft.mouseHandler.getScaledYPos(minecraft.window) * minecraft.window.screenHeight / minecraft.window.guiScaledHeight
        *///?} else {
        return minecraft.mouseHandler.ypos()
        //?}
    }
}

/** Whether a widget is drawn and takes the mouse: a public field before 26.4, a property since. */
var net.minecraft.client.gui.components.AbstractWidget.widgetVisible: Boolean
    //? if >=26.4 {
    /*get() = isVisible
    set(value) { isVisible = value }
    *///?} else {
    get() = visible
    set(value) { visible = value }
    //?}
