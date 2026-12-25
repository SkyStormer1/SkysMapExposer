package com.skystormer.skysmapexposer.mixin.settings;

import com.skystormer.skysmapexposer.gui.SettingsTooltip;
import me.shedaniel.clothconfig2.api.Tooltip;
import me.shedaniel.clothconfig2.gui.AbstractConfigScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Repositions tooltips on this mod's settings screen cleanly below (or above) the hovered row so
 * they never cover sliders, buttons, toggles, or text boxes. Other mods' Cloth Config screens are
 * untouched. Optional.
 */
@Mixin(AbstractConfigScreen.class)
public abstract class ClothScreenTooltipMixin {

    @ModifyVariable(method = "addTooltip", at = @At("HEAD"), argsOnly = true, require = 0)
    private Tooltip skysmapexposer$placeBelowRow(Tooltip tooltip) {
        return SettingsTooltip.reposition(tooltip);
    }
}
