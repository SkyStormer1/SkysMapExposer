package com.skystormer.skysmapexposer.mixin.journeymap;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.skystormer.skysmapexposer.pins.journeymap.JourneyMapPins;
import journeymap.client.render.draw.BaseOverlayDrawStep;
import journeymap.client.render.draw.DrawMarkerStep;
import journeymap.client.render.map.Renderer;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.awt.geom.Point2D;

/**
 * JourneyMap's API places a marker on a whole block, so a head moved a block at a time, and running
 * diagonally drew a staircase. For players' heads ({@link JourneyMapPins#exactPoint}) the marker is
 * placed at the exact position instead. JourneyMap then adds half a block to centre a marker on
 * its block, so the point asked for is half a block back. Optional (require = 0): without it heads
 * move a block at a time, as before.
 */
@Mixin(value = DrawMarkerStep.class, remap = false)
public abstract class HeadPointMixin {

    @WrapOperation(
        method = "updatePositions",
        at = @At(value = "INVOKE", target = "Ljourneymap/client/render/map/Renderer;getBlockPixelInGridExact(Lnet/minecraft/core/BlockPos;)Ljava/awt/geom/Point2D$Double;")
    )
    private Point2D.Double skysmapexposer$exactHead(Renderer renderer, BlockPos point, Operation<Point2D.Double> original) {
        double[] exact = JourneyMapPins.exactPoint(((BaseOverlayDrawStep<?>) (Object) this).getOverlay());
        if (exact == null) return original.call(renderer, point);
        return renderer.getBlockPixelInGridExact(exact[0] - 0.5, exact[2] - 0.5);
    }
}
