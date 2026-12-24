package com.skystormer.skysmapexposer.mixin.xaero;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.skystormer.skysmapexposer.serverdata.MapSkip;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The one place where Xaero's World Map takes a chunk from the game to draw it. Land from the server
 * that Bobby shows is left out where it may not go on maps ({@link MapSkip}): Xaero is told there is no
 * chunk, and looks again on its next round. Optional (require = 0): what happens without it is up to
 * {@code ServerData.mapsCanSkip}. It also tells which of the game's own chunks Xaero draws.
 */
@Mixin(targets = "xaero.map.MapWriter", remap = false)
public abstract class MapWriterMixin {

    @WrapOperation(
        method = "writeChunk",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"),
        require = 0
    )
    private ChunkAccess skysmapexposer$leaveServerLand(Level level, int x, int z, ChunkStatus status, boolean load, Operation<ChunkAccess> original) {
        ChunkAccess chunk = original.call(level, x, z, status, load);
        if (MapSkip.skips(chunk)) return null;
        MapSkip.drew(chunk, true);
        return chunk;
    }
}
