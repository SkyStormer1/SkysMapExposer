package com.skystormer.skysmapexposer.mixin.tooltip;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.skystormer.skysmapexposer.HookErrors;
import com.skystormer.skysmapexposer.gui.XaeroPanelClicks;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * On Xaero's world map, Xaero's buttons under a panel show no highlight or tooltip while the mouse
 * is over the panel, since the panel has the click ({@link XaeroPanelClicks}). They are told the mouse
 * is far away; the panels, and every other screen, are left alone. Not required: if it does not
 * apply, the buttons under a panel only light up as before. An error in this mod's part is caught
 * ({@link HookErrors#skipped}): that widget is drawn as if this mod were not there, and the next one
 * tries again.
 */
@Mixin(Screen.class)
public class ScreenHoverMixin {

    //? if >=26.4 {
    /*@WrapOperation(
            method = "extractRenderState",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/Renderable;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V")
    )
    private void skysmapexposer$noHoverUnderPanels(Renderable renderable, GuiGraphicsExtractor graphics, Operation<Void> original) {
        Screen screen = (Screen) (Object) this;
        boolean hidden = false;
        if (screen.getClass().getName().equals("xaero.map.gui.GuiMap")) {
            try {
                hidden = XaeroPanelClicks.hidesHover(screen, renderable, graphics.mouseX(), graphics.mouseY());
            } catch (Throwable e) {
                HookErrors.skipped("hover under the map bar's panels", e);
            }
        }
        if (hidden) {
            graphics.extractWithoutMouse(() -> original.call(renderable, graphics));
        } else {
            original.call(renderable, graphics);
        }
    }
    *///?} else {
    @WrapOperation(
            method = "extractRenderState",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/Renderable;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V")
    )
    private void skysmapexposer$noHoverUnderPanels(Renderable renderable, GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick, Operation<Void> original) {
        Screen screen = (Screen) (Object) this;
        boolean hidden = false;
        if (screen.getClass().getName().equals("xaero.map.gui.GuiMap")) {
            try {
                hidden = XaeroPanelClicks.hidesHover(screen, renderable, mouseX, mouseY);
            } catch (Throwable e) {
                HookErrors.skipped("hover under the map bar's panels", e);
            }
        }
        if (hidden) {
            original.call(renderable, graphics, -10_000, -10_000, partialTick);
        } else {
            original.call(renderable, graphics, mouseX, mouseY, partialTick);
        }
    }
    //?}
}
