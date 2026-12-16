package com.skystormer.skysmapexposer.mixin.xaero;

import com.skystormer.skysmapexposer.xaero.AwayWriter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xaero.map.biome.BiomeGetter;
import xaero.map.file.MapSaveLoad;

/**
 * One region of a dimension Xaero is not showing, written or read on Xaero's own load-and-save thread
 * ({@link AwayWriter}), where its reader and saver (and the buffers they share) belong.
 */
@Mixin(value = MapSaveLoad.class, remap = false)
public class MapSaveLoadMixin {
    @Inject(method = "run", at = @At("HEAD"))
    private void skysmapexposer$writeAway(HolderLookup<Block> blockLookup, Registry<Block> blocks, Registry<Fluid> fluids,
                                          BiomeGetter biomeGetter, Registry<Biome> biomes, CallbackInfo ci) {
        // Never into Xaero's thread: whatever goes wrong here stays here.
        try {
            AwayWriter.onSaveThread((MapSaveLoad) (Object) this, blockLookup, blocks, fluids, biomeGetter);
        } catch (Throwable ignored) {
        }
    }
}
