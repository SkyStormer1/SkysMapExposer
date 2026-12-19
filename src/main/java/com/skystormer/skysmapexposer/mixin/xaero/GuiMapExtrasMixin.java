package com.skystormer.skysmapexposer.mixin.xaero;

import com.skystormer.skysmapexposer.MapExtras;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import xaero.map.MapProcessor;
import xaero.map.animation.SlowingAnimation;

/**
 * The few of Xaero's world map fields that only smaller parts of this mod need ({@link MapExtras}),
 * kept out of {@code GuiMapMixin}. A missing {@code @Shadow} field leaves out the whole mixin it is
 * in; with these here, a Xaero that renames or retypes one of them costs only the parts that use
 * them, not the backfill, the biome tint, the right-click menu, the arrow, the panels and Go to.
 *
 * <p>Fields rather than {@code @Accessor}s, on purpose: Mixin checks a {@code @Shadow} field before it
 * changes the class, so this mixin is then left out whole, {@link MapExtras} included, and
 * {@code instanceof MapExtras} says so. A missing {@code @Accessor} is only found after the interface
 * has been added, which would leave the screen claiming one it cannot answer.
 */
@Mixin(targets = "xaero.map.gui.GuiMap", remap = false)
public abstract class GuiMapExtrasMixin implements MapExtras {

    @Shadow private int mouseBlockPosX;
    @Shadow private int mouseBlockPosZ;
    @Shadow private SlowingAnimation cameraDestinationAnimX;
    @Shadow private SlowingAnimation cameraDestinationAnimZ;
    @Shadow private double prevPlayerDimDiv;
    @Shadow private Entity player;
    @Shadow private MapProcessor mapProcessor;

    @Override
    public int skysmapexposerMouseBlockX() {
        return mouseBlockPosX;
    }

    @Override
    public int skysmapexposerMouseBlockZ() {
        return mouseBlockPosZ;
    }

    @Override
    public void skysmapexposerStopGlide() {
        cameraDestinationAnimX = null;
        cameraDestinationAnimZ = null;
    }

    /**
     * Xaero moves the camera when the map's dimension changes, by your own position times the change
     * in scale, so that you keep looking at the matching spot. It does that on the first frame it
     * draws with a scale different from the one it last used ({@code prevPlayerDimDiv}), which on a
     * big map can be well after the switch. A camera put on a spot asked for would then be carried
     * off with it: with you standing near that spot, to about twice its coordinates. So the scale it
     * last used is set to the one of the dimension now shown, and it has nothing to shift.
     */
    @Override
    public void skysmapexposerKeepCameraPut() {
        try {
            var registry = mapProcessor.getWorldDimensionTypeRegistry();
            var world = mapProcessor.getMapWorld();
            if (registry != null && world != null && world.getCurrentDimension() != null && player != null) {
                prevPlayerDimDiv = world.getCurrentDimension().calculateDimDiv(registry, player.level().dimensionType());
            }
        } catch (Throwable ignored) {
            // Without it the jump still lands; Xaero may just shift it once afterwards.
        }
    }
}
