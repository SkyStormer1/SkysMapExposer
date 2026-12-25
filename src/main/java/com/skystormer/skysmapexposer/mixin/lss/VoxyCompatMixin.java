package com.skystormer.skysmapexposer.mixin.lss;

import com.skystormer.skysmapexposer.terrain.ServerSideChunks;
import dev.vox.lss.api.VoxelColumnData;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Voxy Server Side (LOD Server Support) hands each chunk the server sent to Voxy here. The chunk is
 * changed first, so that ground you explored keeps what the server hides ({@link ServerSideChunks}).
 * Voxy itself is not hooked. Optional (require = 0): without it the chunks go in as sent.
 */
@Mixin(targets = "dev.vox.lss.compat.VoxyCompat", remap = false)
public abstract class VoxyCompatMixin {

    @ModifyVariable(method = "ingestColumn", at = @At("HEAD"), argsOnly = true, require = 0)
    private static VoxelColumnData skysmapexposer$keepExplored(VoxelColumnData column, AtomicBoolean dead, ClientLevel level,
            ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        if (dead.get()) return column;
        return ServerSideChunks.beforeVoxy(level, dimension.identifier().toString(), chunkX, chunkZ, column);
    }
}
