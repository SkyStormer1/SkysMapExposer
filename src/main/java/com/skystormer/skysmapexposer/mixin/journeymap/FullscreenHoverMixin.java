package com.skystormer.skysmapexposer.mixin.journeymap;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.skystormer.skysmapexposer.HookErrors;
import com.skystormer.skysmapexposer.gui.MapPanels;
import journeymap.client.ui.fullscreen.Fullscreen;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * JourneyMap's own buttons under one of this mod's panels show no highlight or tooltip while the mouse is over the
 * panel, which has the click ({@link MapPanels#attachTo}), as on Xaero's map ({@code ScreenHoverMixin}): they are told the
 * mouse is far away. Optional (require = 0): without it they only light up.
 */
@Mixin(value = Fullscreen.class, remap = false)
public abstract class FullscreenHoverMixin {

    //? if >=26.4 {
    /*@WrapOperation(
        method = "extractRenderState",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/Button;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V")
    )
    private void skysmapexposer$noHoverUnderPanels(Button button, GuiGraphicsExtractor graphics, Operation<Void> original) {
        if (skysmapexposer$isUnderPanel(graphics.mouseX(), graphics.mouseY())) graphics.extractWithoutMouse(() -> original.call(button, graphics));
        else original.call(button, graphics);
    }
    *///?} else {
    @WrapOperation(
        method = "extractRenderState",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/Button;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V")
    )
    private void skysmapexposer$noHoverUnderPanels(Button button, GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick, Operation<Void> original) {
        if (skysmapexposer$isUnderPanel(mouseX, mouseY)) original.call(button, graphics, -10_000, -10_000, partialTick);
        else original.call(button, graphics, mouseX, mouseY, partialTick);
    }
    //?}

    /** Its tooltip. */
    @WrapOperation(
        method = "extractRenderState",
        at = @At(value = "INVOKE", target = "Ljourneymap/client/ui/component/buttons/Button;mouseOver(DD)Z")
    )
    private boolean skysmapexposer$noTooltipUnderPanels(journeymap.client.ui.component.buttons.Button button, double mouseX, double mouseY, Operation<Boolean> original) {
        return !skysmapexposer$isUnderPanel(mouseX, mouseY) && original.call(button, mouseX, mouseY);
    }

    private static boolean skysmapexposer$isUnderPanel(double mouseX, double mouseY) {
        return HookErrors.handled("hover under the map bar's panels", () -> MapPanels.isOver(mouseX, mouseY));
    }
}
