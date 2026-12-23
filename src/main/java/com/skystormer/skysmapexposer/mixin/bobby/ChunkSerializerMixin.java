package com.skystormer.skysmapexposer.mixin.bobby;

import com.skystormer.skysmapexposer.serverdata.MapSkip;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.commons.lang3.tuple.Pair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Supplier;

/**
 * Every chunk Bobby shows from its files is made here, from its saved tag. The tag says whether the
 * server sent that land, which {@link MapSkip} has to know later, when all that is left is the chunk.
 * Optional (require = 0): without it, maps that must leave server land alone skip all of Bobby's chunks.
 */
@Mixin(targets = "de.johni0702.minecraft.bobby.ChunkSerializer", remap = false)
public abstract class ChunkSerializerMixin {

    @Inject(method = "deserialize", at = @At("RETURN"), require = 0)
    private static void skysmapexposer$noteServerLand(ChunkPos pos, CompoundTag tag, Level level,
            CallbackInfoReturnable<Pair<LevelChunk, Supplier<LevelChunk>>> made) {
        Pair<LevelChunk, Supplier<LevelChunk>> chunk = made.getReturnValue();
        if (chunk != null) MapSkip.made(chunk.getLeft(), tag);
    }
}
