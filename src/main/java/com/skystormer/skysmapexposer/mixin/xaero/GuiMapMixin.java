package com.skystormer.skysmapexposer.mixin.xaero;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.skystormer.skysmapexposer.Log;
import com.skystormer.skysmapexposer.xaero.XaeroAdapter;
import com.skystormer.skysmapexposer.biomes.xaero.XaeroBiomes;
import com.skystormer.skysmapexposer.HookErrors;
import com.skystormer.skysmapexposer.XaeroCamera;
import com.skystormer.skysmapexposer.MapExtras;
import com.skystormer.skysmapexposer.xaero.XaeroMapMenus;
import com.skystormer.skysmapexposer.xaero.XaeroDimension;
import com.skystormer.skysmapexposer.OtherDimensionCoords;
import com.skystormer.skysmapexposer.overlay.xaero.XaeroTerrain;
import com.skystormer.skysmapexposer.gui.MapPanels;
import com.skystormer.skysmapexposer.gui.XaeroPanelClicks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.skystormer.skysmapexposer.xaero.XaeroMenuLayout;
import xaero.map.MapProcessor;
import xaero.map.graphics.MapRenderHelper;
import xaero.map.graphics.renderer.multitexture.MultiTextureRenderTypeRendererProvider;
import xaero.map.gui.IRightClickableElement;
import xaero.map.gui.MapTileSelection;
import xaero.map.gui.dropdown.rightclick.RightClickOption;

import java.util.ArrayList;

/**
 * What this mod adds to Xaero's world map screen.
 *
 * <p>Drawing: the backfill goes into Xaero's map framebuffer straight after Xaero has drawn its own
 * terrain and before anything that sits on top of terrain (highlights, waypoints, the player
 * arrow). The anchor is the second flush of Xaero's terrain renderers: the first draws textures
 * with baked light, the second those without, and nothing else touches the terrain after that.
 * Xaero's map pipeline replaces colour rather than blending it, so whatever is drawn here wins over
 * the terrain beneath it — which is why {@link XaeroTerrain} only ever draws the exact areas it means
 * to.
 *
 * <p>Biome highlight: {@link XaeroBiomes} adds see-through rectangles to Xaero's colour-overlay
 * buffer straight after the <em>first</em> terrain flush. That buffer is drawn later, over all
 * terrain, in the order things were added to it, so the tint lands under the world border (added at
 * the second flush) and under any other mod's shapes added there.
 *
 * <p>Right-click menu: this mod's lines ("Copy coordinates", "Players…", "Download" and the rest) on
 * the menu Xaero shows when you right-click the map itself, laid out with everyone's by XaeroMenuLayout,
 * which also needs to know where a menu opens. {@code rightClickDim} is Xaero's own reading of which
 * dimension that click landed in, so the copied coordinates can say where they are.
 *
 * <p>Player arrow: left off while the map shows a dimension you are not in ({@link XaeroDimension}).
 *
 * <p>Other dimension: under Xaero's readout of the block under the mouse, the same block's
 * coordinates in the other dimension ({@link OtherDimensionCoords}).
 *
 * <p>Layers: the widgets, panels included, are drawn in a layer above everything Xaero drew on the
 * map, and the right-click menu in one above them, so a panel always covers the map's text.
 *
 * <p>Camera: {@link XaeroCamera}, so the player list can move the open map to someone. Clicks over
 * a panel go to it before Xaero's buttons ({@link XaeroPanelClicks}). And the
 * mouse wheel goes to the {@link MapPanels} first when it is over one, as Xaero would otherwise zoom.
 *
 * <p>The locals are taken by name, which Xaero's jar keeps. If a future Xaero renames one, MixinExtras
 * (0.5) drops that spot from the injection, and with {@code require = 0} the injection then simply
 * does not apply: the game starts, and the feature is missing. {@code /mapexposer} does not notice
 * that case: it looks for the methods this mixin adds, which Mixin puts in the class whether or not
 * their injections found a spot, so it notices only this whole mixin being left out. The same goes
 * for a moved flush. An error while drawing switches that one feature off until you rejoin
 * ({@link HookErrors}) instead of crashing the game. The mouse wheel and clicks go to this mod's
 * code first; an error there is caught ({@link HookErrors#skipped}) and that one event goes to
 * Xaero as if this mod were not there.
 */
@Mixin(targets = "xaero.map.gui.GuiMap", remap = false)
public abstract class GuiMapMixin implements XaeroCamera {

    // Xaero's own fields. A Xaero that renames or retypes one of these leaves this whole mixin out
    // (the config is not required, so the game still starts; Mixin logs it and /mapexposer says the
    // Xaero is unsupported), which costs everything above. So only those most of it needs are here;
    // the few only smaller parts need are in GuiMapExtrasMixin (MapExtras), which is left out alone.
    @Shadow private double cameraX;
    @Shadow private double cameraZ;
    @Shadow private MapProcessor mapProcessor;
    @Shadow private int rightClickX;
    @Shadow private int rightClickY;
    @Shadow private int rightClickZ;
    @Shadow private ResourceKey<Level> rightClickDim;
    @Shadow private MapTileSelection mapTileSelection;
    @Shadow private int[] cameraDestination;
    @Shadow private boolean shouldResetCameraPos;
    @Shadow private static boolean attachedCamera;
    @Shadow private static double destScale;

    /** {@code GuiMapExtrasMixin}'s part of this screen, or null if it was left out (said once at start, by XaeroAdapter). */
    @Unique
    private MapExtras skysmapexposer$extras() {
        return (Object) this instanceof MapExtras extras ? extras : null;
    }

    /**
     * Moves the camera the way Xaero's own "hop to coordinates" does: detached from the player
     * (while attached, Xaero puts it back on the player every frame), then gliding there. A map
     * that has not been drawn yet would put its camera on the player on its first frame, so that
     * one starts on the spot instead.
     */
    @Override
    public void skysmapexposerCentreOn(int x, int z) {
        attachedCamera = false;
        if (shouldResetCameraPos) {
            shouldResetCameraPos = false;
            cameraX = x + 0.5;
            cameraZ = z + 0.5;
            cameraDestination = null;
        } else {
            cameraDestination = new int[]{x, z};
        }
    }

    /**
     * Straight there, cancelling any glide already under way. Xaero puts the camera back on the
     * player every frame while it is attached, so that has to come off first. And Xaero is told the
     * camera is already in the dimension shown, so it does not shift it there afterwards
     * ({@link MapExtras#skysmapexposerKeepCameraPut}). Without {@code GuiMapExtrasMixin} those two are
     * left out: the jump still lands, and a glide under way or that shift may carry it on a little.
     */
    @Override
    public void skysmapexposerJumpTo(int x, int z) {
        attachedCamera = false;
        shouldResetCameraPos = false;
        cameraX = x + 0.5;
        cameraZ = z + 0.5;
        cameraDestination = null;
        MapExtras extras = skysmapexposer$extras();
        if (extras != null) {
            extras.skysmapexposerStopGlide();
            extras.skysmapexposerKeepCameraPut();
        }
    }

    /**
     * Xaero eases its zoom toward {@code destScale} every frame, and clamps it to its own limits, so
     * setting that is the same smooth zoom the mouse wheel gives.
     */
    @Override
    public void skysmapexposerZoomIn(double scale) {
        if (destScale < scale) destScale = scale;
    }

    @Override
    public void skysmapexposerSetZoom(double scale) {
        destScale = scale;
    }

    /**
     * Hands the camera back to Xaero, which puts it on the player on its next frame. Used when the
     * map returns to the dimension you are standing in: Xaero's own reset takes priority over the
     * shift it applies when the dimension scale changes, so this lands on you rather than at the
     * shifted position. Unlike a jump it leaves {@code attachedCamera} alone, so a camera that was
     * following you still is.
     */
    @Override
    public void skysmapexposerFollowPlayer() {
        shouldResetCameraPos = true;
        cameraDestination = null;
        MapExtras extras = skysmapexposer$extras();
        if (extras != null) extras.skysmapexposerStopGlide();
    }

    @Inject(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRendererProvider;draw(Lxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRenderer;)V",
                    ordinal = 1,
                    shift = At.Shift.AFTER
            ),
            require = 0
    )
    private void skysmapexposer$drawBackfill(
            //? if >=26.4 {
            /*GuiGraphicsExtractor graphics, CallbackInfo ci,
            *///?} else {
            GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick, CallbackInfo ci,
            //?}
            @Local(name = "matrix") Matrix4f matrix,
            @Local(name = "flooredCameraX") int flooredCameraX,
            @Local(name = "flooredCameraZ") int flooredCameraZ,
            @Local(name = "rendererProvider") MultiTextureRenderTypeRendererProvider rendererProvider
    ) {
        XaeroTerrain.draw(mapProcessor, matrix, flooredCameraX, flooredCameraZ,
                cameraX, cameraZ, rendererProvider);
    }

    @Inject(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRendererProvider;draw(Lxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRenderer;)V",
                    ordinal = 0,
                    shift = At.Shift.AFTER
            ),
            require = 0
    )
    private void skysmapexposer$drawBiomeHighlight(
            //? if >=26.4 {
            /*GuiGraphicsExtractor graphics, CallbackInfo ci,
            *///?} else {
            GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick, CallbackInfo ci,
            //?}
            @Local(name = "matrix") Matrix4f matrix,
            @Local(name = "flooredCameraX") int flooredCameraX,
            @Local(name = "flooredCameraZ") int flooredCameraZ
    ) {
        XaeroBiomes.draw(mapProcessor, matrix, flooredCameraX, flooredCameraZ,
                cameraX, cameraZ);
    }

    @Inject(method = "mouseScrolled", at = @At("HEAD"), cancellable = true, require = 0)
    private void skysmapexposer$scrollBar(double mouseX, double mouseY, double scrollX, double scrollY, CallbackInfoReturnable<Boolean> cir) {
        try {
            if (MapPanels.scrolled(mouseX, mouseY, scrollY)) cir.setReturnValue(true);
        } catch (Throwable e) {
            HookErrors.skipped("mouse wheel hook on Xaero's map", e);
        }
    }

    /** Panels before Xaero's buttons ({@link XaeroPanelClicks}): a click over one is its alone. */
    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true, require = 0)
    private void skysmapexposer$panelsFirst(MouseButtonEvent event, boolean doubleClick, CallbackInfoReturnable<Boolean> cir) {
        try {
            if (XaeroPanelClicks.clicked((Screen) (Object) this, event, doubleClick)) cir.setReturnValue(true);
        } catch (Throwable e) {
            HookErrors.skipped("click hook on Xaero's map", e);
        }
    }

    @Inject(method = "mouseReleased", at = @At("HEAD"), cancellable = true, require = 0)
    private void skysmapexposer$panelsLetGo(MouseButtonEvent event, CallbackInfoReturnable<Boolean> cir) {
        try {
            if (XaeroPanelClicks.released((Screen) (Object) this, event)) cir.setReturnValue(true);
        } catch (Throwable e) {
            HookErrors.skipped("mouse release hook on Xaero's map", e);
        }
    }

    /**
     * Hides the player arrow while the map is showing a dimension you are not in.
     *
     * Xaero draws it at your own position converted into the viewed dimension, so from the nether
     * it sits eight times further out, marking somewhere you are not. Its own "Render Player Arrow"
     * setting is all or nothing, so this takes the boolean Xaero just read out of that setting and
     * turns it off for this case only.
     *
     * The slice starts at Xaero's single read of the ARROW option and {@code ordinal = 0} takes the
     * first {@code booleanValue} after it, which is that option's. <b>Both are needed.</b> A slice
     * only says where to start looking: without the ordinal this matches every {@code booleanValue}
     * from there to the end of a method thousands of instructions long, which switched off much of
     * the rest of the map — the coordinate readout along with it.
     */
    @ModifyExpressionValue(
            method = "extractRenderState",
            at = @At(value = "INVOKE", target = "Ljava/lang/Boolean;booleanValue()Z", ordinal = 0),
            slice = @Slice(
                    from = @At(
                            value = "FIELD",
                            target = "Lxaero/map/common/config/option/WorldMapProfiledConfigOptions;ARROW:Lxaero/lib/common/config/option/BooleanConfigOption;"
                    )
            ),
            require = 0
    )
    private boolean skysmapexposer$hideArrowInOtherDimension(boolean original) {
        return original && !XaeroDimension.hideArrow();
    }

    /** Where the last of Xaero's lines at the top of the map went this frame, or -1 for none. */
    @Unique private int skysmapexposer$topLineY = -1;

    /** Whether Xaero named the biome under the mouse this frame. */
    @Unique private boolean skysmapexposer$biomeNamed;

    @Inject(method = "extractRenderState", at = @At("HEAD"), require = 0)
    //? if >=26.4 {
    /*private void skysmapexposer$resetTopLines(GuiGraphicsExtractor graphics, CallbackInfo ci) {
    *///?} else {
    private void skysmapexposer$resetTopLines(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
    //?}
        skysmapexposer$topLineY = -1;
        skysmapexposer$biomeNamed = false;
    }

    /**
     * Notes where Xaero puts its first two lines at the top of the map: the block under the mouse,
     * then its biome. Either can be switched off in Xaero, so the other dimension's coordinates go
     * under whichever was drawn last.
     */
    @ModifyArg(
            method = "extractRenderState",
            at = @At(value = "INVOKE", target = "Lxaero/map/graphics/MapRenderHelper;drawCenteredStringWithBackground(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/gui/Font;Ljava/lang/String;IIIFFFF)V", ordinal = 0),
            index = 4,
            require = 0
    )
    private int skysmapexposer$coordinatesLine(int y) {
        skysmapexposer$topLineY = Math.max(skysmapexposer$topLineY, y);
        return y;
    }

    @ModifyArg(
            method = "extractRenderState",
            at = @At(value = "INVOKE", target = "Lxaero/map/graphics/MapRenderHelper;drawCenteredStringWithBackground(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/gui/Font;Ljava/lang/String;IIIFFFF)V", ordinal = 1),
            index = 4,
            require = 0
    )
    private int skysmapexposer$biomeLine(int y) {
        skysmapexposer$topLineY = Math.max(skysmapexposer$topLineY, y);
        skysmapexposer$biomeNamed = true;
        return y;
    }

    /**
     * Xaero's own biome line, marked "(guessed)" where its biome is one a download of BlueMap wrote
     * into the map ({@link XaeroBiomes#ownLine}). Its text is Xaero's; only the mark is added.
     */
    @ModifyArg(
            method = "extractRenderState",
            at = @At(value = "INVOKE", target = "Lxaero/map/graphics/MapRenderHelper;drawCenteredStringWithBackground(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/gui/Font;Ljava/lang/String;IIIFFFF)V", ordinal = 1),
            index = 2,
            require = 0
    )
    private String skysmapexposer$biomeText(String text) {
        MapExtras extras = skysmapexposer$extras();
        if (extras == null || text == null) return text;
        try {
            return XaeroBiomes.ownLine(text, extras.skysmapexposerMouseBlockX(), extras.skysmapexposerMouseBlockZ());
        } catch (Throwable e) {
            return text;
        }
    }

    /**
     * Just before the screen draws its widgets: the other dimension's coordinates for the block under
     * the mouse, one line under Xaero's own, in its style (Xaero puts its lines 10 apart), only while
     * Xaero shows the mouse's coordinates; then a new layer, so the widgets (the panels among them)
     * cover everything Xaero drew on the map. Within one layer the game draws all text after all
     * shapes, so Xaero's readout and this line used to show through a panel over them.
     */
    @Inject(
            method = "extractRenderState",
            //? if >=26.4 {
            /*at = @At(value = "INVOKE", target = "Lxaero/lib/client/gui/ScreenBase;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V"),
            *///?} else {
            at = @At(value = "INVOKE", target = "Lxaero/lib/client/gui/ScreenBase;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V"),
            //?}
            require = 0
    )
    //? if >=26.4 {
    /*private void skysmapexposer$beforeWidgets(GuiGraphicsExtractor graphics, CallbackInfo ci) {
    *///?} else {
    private void skysmapexposer$beforeWidgets(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
    //?}
        // Both lines under Xaero's need the block under the mouse, which only GuiMapExtrasMixin reads.
        MapExtras extras = skysmapexposer$extras();
        // Where Xaero names no biome under the mouse (never explored): the overlay's guess, where its
        // own line would be, marked as a guess.
        if (extras != null && skysmapexposer$topLineY >= 0 && !skysmapexposer$biomeNamed) {
            try {
                String guess = XaeroBiomes.hoverLine(extras.skysmapexposerMouseBlockX(), extras.skysmapexposerMouseBlockZ());
                if (guess != null) {
                    Screen screen = (Screen) (Object) this;
                    skysmapexposer$topLineY += 10;
                    MapRenderHelper.drawCenteredStringWithBackground(graphics, Minecraft.getInstance().font, guess,
                            screen.width / 2, skysmapexposer$topLineY, -1, 0f, 0f, 0f, 0.4f);
                }
            } catch (Throwable e) {
                Log.INSTANCE.warn("Could not name the guessed biome on Xaero's map: {}", e.toString());
            }
        }
        if (extras != null && skysmapexposer$topLineY >= 0 && !HookErrors.isOff(HookErrors.OTHER_DIMENSION)) {
            try {
                Screen screen = (Screen) (Object) this;
                int y = skysmapexposer$topLineY + 10;
                String line = OtherDimensionCoords.forWorldMap(extras.skysmapexposerMouseBlockX(), extras.skysmapexposerMouseBlockZ());
                if (line != null) {
                    MapRenderHelper.drawCenteredStringWithBackground(graphics, Minecraft.getInstance().font, line,
                            screen.width / 2, y, -1, 0f, 0f, 0f, 0.4f);
                }
            } catch (Throwable e) {
                HookErrors.failed(HookErrors.OTHER_DIMENSION, e);
            }
        }
        try {
            XaeroAdapter.drawStatusLine((Screen) (Object) this, graphics);
        } catch (Throwable e) {
            Log.INSTANCE.warn("Could not draw the status line on Xaero's map: {}", e.toString());
        }
        graphics.nextStratum();
    }

    /** Xaero's right-click menu in a layer of its own, over the panels, as it opens over everything else. */
    @Inject(
            method = "extractRenderState",
            //? if >=26.4 {
            /*at = @At(value = "INVOKE", target = "Lxaero/map/gui/dropdown/rightclick/GuiRightClickMenu;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V"),
            *///?} else {
            at = @At(value = "INVOKE", target = "Lxaero/map/gui/dropdown/rightclick/GuiRightClickMenu;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V"),
            //?}
            require = 0
    )
    //? if >=26.4 {
    /*private void skysmapexposer$beforeMenu(GuiGraphicsExtractor graphics, CallbackInfo ci) {
    *///?} else {
    private void skysmapexposer$beforeMenu(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
    //?}
        graphics.nextStratum();
    }

    /** Where a right-click menu opens, so a group of it can open in its place (XaeroMenuLayout). */
    @Inject(method = "handleRightClick", at = @At("HEAD"), require = 0)
    private void skysmapexposer$menuOpened(IRightClickableElement element, int x, int y, CallbackInfo ci) {
        XaeroMenuLayout.opened(element, x, y);
    }

    @Inject(method = "getRightClickOptions", at = @At("RETURN"), require = 0)
    private void skysmapexposer$addMenuOptions(CallbackInfoReturnable<ArrayList<RightClickOption>> cir) {
        XaeroMapMenus.addMapOptions(cir.getReturnValue(), (IRightClickableElement) this,
                rightClickX, rightClickZ, rightClickY, rightClickDim, mapTileSelection);
    }
}
