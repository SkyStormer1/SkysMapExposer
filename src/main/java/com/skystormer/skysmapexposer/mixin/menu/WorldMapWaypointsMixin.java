package com.skystormer.skysmapexposer.mixin.menu;

import com.skystormer.skysmapexposer.HookErrors;
import com.skystormer.skysmapexposer.waypoints.xaero.XaeroWaypointFilter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xaero.map.mods.gui.Waypoint;
import xaero.map.mods.gui.WaypointRenderContext;

/**
 * Leaves the waypoints the marker filter does not let in ({@link XaeroWaypointFilter}) off Xaero's world map.
 * Optional (require = 0): without it they stay.
 */
@Mixin(value = xaero.map.mods.gui.WaypointReader.class, remap = false)
public abstract class WorldMapWaypointsMixin {

    @Inject(method = "isHidden(Lxaero/map/mods/gui/Waypoint;Lxaero/map/mods/gui/WaypointRenderContext;)Z", at = @At("HEAD"), cancellable = true)
    private void skysmapexposer$filterWaypoints(Waypoint waypoint, WaypointRenderContext context, CallbackInfoReturnable<Boolean> info) {
        try {
            if (XaeroWaypointFilter.hidesOnMap(waypoint)) info.setReturnValue(true);
        } catch (Throwable e) {
            HookErrors.skipped("Xaero waypoint filter", e);
        }
    }
}
