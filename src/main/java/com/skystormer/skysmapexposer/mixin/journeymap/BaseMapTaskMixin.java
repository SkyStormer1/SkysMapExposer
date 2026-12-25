package com.skystormer.skysmapexposer.mixin.journeymap;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.skystormer.skysmapexposer.serverdata.MapSkip;
import journeymap.client.model.chunk.ChunkMD;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Where JourneyMap looks up each chunk it is about to draw, for all its maps, and to keep in its chunk
 * cache. Land from the server that Bobby shows is left out where it may not go on maps ({@link MapSkip}).
 * It can still be a neighbour of a chunk that is drawn, so the shading at the edge stays right. Optional
 * (require = 0): what happens without it is up to {@code ServerData.mapsCanSkip}.
 * It also tells which of the game's own chunks JourneyMap draws.
 */
@Mixin(targets = "journeymap.client.task.multi.BaseMapTask", remap = false)
public abstract class BaseMapTaskMixin {

    @ModifyReturnValue(method = "resolveChunk", at = @At("RETURN"), require = 0)
    private ChunkMD skysmapexposer$leaveServerLand(ChunkMD chunk) {
        if (chunk == null || !chunk.hasLevelChunk()) return chunk;
        if (MapSkip.skips(chunk.getChunk())) return null;
        MapSkip.drew(chunk.getChunk(), false);
        return chunk;
    }
}
