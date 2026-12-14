package com.skystormer.skysmapexposer.mixin.xaero;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import xaero.map.MapProcessor;
import xaero.map.file.MapSaveLoad;
import xaero.map.region.MapRegion;

/** Xaero's own saver, for {@link com.skystormer.skysmapexposer.xaero.AwayWriter}: the same file format, written the same way. */
@Mixin(value = MapSaveLoad.class, remap = false)
public interface MapSaveLoadAccess {
    @Accessor("mapProcessor")
    MapProcessor skysmapexposer$processor();

    @Invoker("saveRegion")
    boolean skysmapexposer$saveRegion(MapRegion region, boolean debug, int extraAttempts);
}
