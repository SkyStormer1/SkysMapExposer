package com.skystormer.skysmapexposer.mixin.settings;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.skystormer.skysmapexposer.gui.SettingsTooltip;
import me.shedaniel.clothconfig2.api.AbstractConfigEntry;
import me.shedaniel.clothconfig2.gui.entries.TooltipListEntry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Suppresses tooltips while hovering or dragging a slider control (or its Reset button) on this
 * mod's settings screen, and records the hovered row's bounds so {@link ClothScreenTooltipMixin}
 * places the tooltip cleanly below or above the row instead of over its controls.
 * <p>
 * Optional: a Cloth Config that lays its entries out differently only falls back to default tooltip
 * placement.
 */
@Mixin(TooltipListEntry.class)
public abstract class ClothTooltipMixin {

    @WrapOperation(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lme/shedaniel/clothconfig2/gui/entries/TooltipListEntry;isMouseInside(IIIIII)Z"
            ),
            require = 0
    )
    private boolean skysmapexposer$gateTooltip(
            TooltipListEntry<?> instance,
            int mouseX, int mouseY, int x, int y, int width, int height,
            Operation<Boolean> original
    ) {
        boolean inside = original.call(instance, mouseX, mouseY, x, y, width, height);
        return inside && SettingsTooltip.shouldShow((AbstractConfigEntry<?>) (Object) this, mouseX, mouseY, x, y, width, height);
    }
}
