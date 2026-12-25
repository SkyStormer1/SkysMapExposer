package com.skystormer.skysmapexposer.mixin.journeymap;

import journeymap.client.texture.RegionTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * When JourneyMap last sent a region's picture to the graphics card; 0 has it send all of it the next time it draws the
 * region. Else, with chunks of its own waiting, it sends only those, and the rest of a new picture never shows
 * ({@link com.skystormer.skysmapexposer.journeymap.JourneyMapFiles#replaceHeld}). Optional.
 */
@Mixin(value = RegionTexture.class, remap = false)
public interface RegionTextureAccessor {

    @Accessor("lastBound")
    void skysmapexposer$setLastBound(long time);
}
