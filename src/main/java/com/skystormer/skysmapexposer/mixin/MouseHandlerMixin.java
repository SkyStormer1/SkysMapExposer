package com.skystormer.skysmapexposer.mixin;

import com.skystormer.skysmapexposer.HookErrors;
import com.skystormer.skysmapexposer.MapMods;
import com.skystormer.skysmapexposer.sharing.SharedTerrain;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Path;
import java.util.List;

/**
 * Map files dropped onto the game window open wherever you are, with a screen up or not
 * ({@link SharedTerrain#dropped}). Only {@code .smemap} files are this mod's: a drop of nothing but
 * those goes no further, and any other drop (or anything in it that is not a path) reaches the game
 * as before. An error in this mod's part is caught ({@link HookErrors#skipped}) and the drop goes to
 * the game, as if this mod were not there.
 */
@Mixin(MouseHandler.class)
public class MouseHandlerMixin {

    // 26.4 hands the dropped files over as path strings alone, which the game itself makes paths of,
    // skipping any that are not one; 26.3 with the window too; 26.2 as paths already, with a count of
    // the ones it could not read.
    // Optional, like the hooks into Xaero: a game version that changes onDrop loses dropping files
    // (/mapexposer says so, and /mapexposer terrain open still works), not the game.
    @Inject(method = "onDrop", at = @At("HEAD"), cancellable = true, require = 0)
    //? if >=26.4 {
    /*private void skysmapexposer$onDrop(List<String> paths, CallbackInfo ci) {
        try {
            if (MapMods.INSTANCE.getAny() && SharedTerrain.INSTANCE.droppedText(paths)) ci.cancel();
        } catch (Throwable e) {
            HookErrors.skipped("hook for files dropped on the window", e);
        }
    }
    *///?} else if >=26.3 {
    private void skysmapexposer$onDrop(long window, List<String> paths, CallbackInfo ci) {
        try {
            if (MapMods.INSTANCE.getAny() && SharedTerrain.INSTANCE.droppedText(paths)) ci.cancel();
        } catch (Throwable e) {
            HookErrors.skipped("hook for files dropped on the window", e);
        }
    }
    //?} else {
    /*private void skysmapexposer$onDrop(long window, List<Path> paths, int failed, CallbackInfo ci) {
        try {
            if (MapMods.INSTANCE.getAny() && SharedTerrain.INSTANCE.dropped(paths)) ci.cancel();
        } catch (Throwable e) {
            HookErrors.skipped("hook for files dropped on the window", e);
        }
    }
    *///?}
}
