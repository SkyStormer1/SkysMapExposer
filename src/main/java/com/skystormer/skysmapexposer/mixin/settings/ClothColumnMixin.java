package com.skystormer.skysmapexposer.mixin.settings;

import com.skystormer.skysmapexposer.gui.SettingsColumn;
import me.shedaniel.clothconfig2.api.AbstractConfigEntry;
import me.shedaniel.clothconfig2.gui.entries.BooleanListEntry;
import me.shedaniel.clothconfig2.gui.entries.IntegerSliderEntry;
import me.shedaniel.clothconfig2.gui.entries.SelectionListEntry;
import me.shedaniel.clothconfig2.gui.entries.TextFieldListEntry;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Cloth Config always gives a switch, slider, choice or text box and its Reset button the last 150
 * pixels of a row (148 for a box) and writes the row's name under whatever is left, so on a small
 * screen the buttons cover the names. On this mod's settings screen that column narrows to leave
 * the name room ({@link SettingsColumn}); other mods' screens keep their 150.
 * <p>
 * Optional: a Cloth Config that lays its rows out another way only brings back the covered names.
 */
@Mixin({BooleanListEntry.class, IntegerSliderEntry.class, SelectionListEntry.class, TextFieldListEntry.class})
public abstract class ClothColumnMixin {

    /** This row's column, worked out as it starts drawing. */
    @Unique
    private int skysmapexposer$column = SettingsColumn.FULL;

    @Inject(method = "extractRenderState", at = @At("HEAD"), require = 0)
    //? if >=26.4 {
    /*// Cloth Config 26.4 leaves the mouse and partial tick to the graphics, as Minecraft does.
    private void skysmapexposer$narrowStart(GuiGraphicsExtractor graphics, int index, int y, int x, int entryWidth, int entryHeight,
                                            boolean hovered, CallbackInfo ci) {
    *///?} else {
    private void skysmapexposer$narrowStart(GuiGraphicsExtractor graphics, int index, int y, int x, int entryWidth, int entryHeight,
                                            int mouseX, int mouseY, boolean hovered, float delta, CallbackInfo ci) {
    //?}
        skysmapexposer$column = SettingsColumn.of((AbstractConfigEntry<?>) (Object) this, entryWidth);
    }

    @ModifyConstant(method = "extractRenderState", constant = @Constant(intValue = 150), require = 0)
    private int skysmapexposer$narrowColumn(int full) {
        return skysmapexposer$column;
    }

    // A text box's column is two narrower, so its edge lines up with a button's.
    @ModifyConstant(method = "extractRenderState", constant = @Constant(intValue = 148), require = 0)
    private int skysmapexposer$narrowBox(int full) {
        return skysmapexposer$column - 2;
    }
}
