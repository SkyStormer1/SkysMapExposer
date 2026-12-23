package com.skystormer.skysmapexposer.mixin.minimap;

import com.skystormer.skysmapexposer.HookErrors;
import com.skystormer.skysmapexposer.waypoints.xaero.WaypointFilter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xaero.common.minimap.waypoints.Waypoint;
import xaero.hud.minimap.waypoint.render.WaypointMapRenderContext;

/**
 * Leaves the waypoints the marker filter does not let in ({@link WaypointFilter}) off Xaero's minimap,
 * not their beams in the world.
 * Optional (require = 0): without it they stay.
 */
@Mixin(value = xaero.hud.minimap.waypoint.render.WaypointMapRenderReader.class, remap = false)
public abstract class MinimapWaypointsMixin {

    @Inject(method = "isHidden(Lxaero/common/minimap/waypoints/Waypoint;Lxaero/hud/minimap/waypoint/render/WaypointMapRenderContext;)Z", at = @At("HEAD"), cancellable = true)
    private void skysmapexposer$filterWaypoints(Waypoint waypoint, WaypointMapRenderContext context, CallbackInfoReturnable<Boolean> info) {
        try {
            if (WaypointFilter.hidesOnMinimap(waypoint)) info.setReturnValue(true);
        } catch (Throwable e) {
            HookErrors.skipped("Xaero waypoint filter", e);
        }
    }
}
