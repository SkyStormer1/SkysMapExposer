package com.skystormer.skysmapexposer.mixin.journeymap;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.skystormer.skysmapexposer.HookErrors;
import com.skystormer.skysmapexposer.journeymap.JourneyMapAdapter;
import com.skystormer.skysmapexposer.journeymap.JourneyMapDimension;
import com.skystormer.skysmapexposer.waypoints.journeymap.JourneyMapWaypointFilter;
import journeymap.client.model.entity.EntityDTO;
import journeymap.client.properties.InGameMapProperties;
import journeymap.client.render.draw.DrawStep;
import journeymap.client.render.draw.DrawWayPointStep;
import journeymap.client.render.draw.RadarDrawStepFactory;
import journeymap.client.render.draw.WaypointDrawStepFactory;
import journeymap.client.render.map.Renderer;
import journeymap.client.ui.fullscreen.Fullscreen;
import journeymap.client.waypoint.ClientWaypointImpl;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Keeps JourneyMap's full-screen map on the dimension picked with this mod's toggle
 * ({@link JourneyMapDimension}). Each refresh JourneyMap compares the map's dimension with the one
 * you are in and, if they differ, switches back to yours; for the full-screen map's own state, and
 * only while a dimension is picked, this hands it the picked one instead. The minimap's state is
 * left alone. Optional (require = 0): a JourneyMap that has moved this costs the toggle, not the game.
 *
 * And while that map shows another dimension than yours, its radar (the animals, mobs, villagers and
 * players around you) is left off it, as on Xaero's map: they are not in the dimension shown. An
 * error in this mod's part of that is caught ({@link HookErrors#skipped}): JourneyMap gets its radar
 * as it was for that refresh, and the next one tries again.
 */
@Mixin(targets = "journeymap.client.model.map.MapState", remap = false)
public abstract class MapStateMixin {

    @WrapOperation(
        method = "refresh",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;dimension()Lnet/minecraft/resources/ResourceKey;")
    )
    private ResourceKey<Level> skysmapexposer$keepDimension(Level level, Operation<ResourceKey<Level>> original) {
        ResourceKey<Level> actual = original.call(level);
        return (Object) this == Fullscreen.state() ? JourneyMapDimension.keep(actual) : actual;
    }

    /**
     * The full-screen map's markers are rebuilt here, also while you drag the map (outside its
     * drawing): that rebuild too takes the waypoints of the dimension shown
     * ({@link JourneyMapDimension#enterShown}), or they vanished from another dimension's map
     * until the drag stopped.
     */
    @WrapMethod(method = "generateDrawSteps")
    private void skysmapexposer$waypointsOfShown(
        Minecraft minecraft, Renderer renderer, WaypointDrawStepFactory waypoints, RadarDrawStepFactory radar,
        InGameMapProperties properties, boolean checkWaypointDistance, Operation<Void> original
    ) {
        boolean fullscreen = (Object) this == Fullscreen.state();
        if (fullscreen) JourneyMapDimension.enterShown();
        try {
            original.call(minecraft, renderer, waypoints, radar, properties, checkWaypointDistance);
        } finally {
            if (fullscreen) JourneyMapDimension.leaveShown();
        }
    }

    /** The waypoints the marker filter leaves out are not drawn, on either map ({@link JourneyMapWaypointFilter}). */
    @WrapOperation(
        method = "generateDrawSteps",
        at = @At(value = "INVOKE", target = "Ljourneymap/client/render/draw/WaypointDrawStepFactory;prepareSteps(Ljava/util/Collection;Ljourneymap/client/render/map/Renderer;ZZ)Ljava/util/List;")
    )
    private List<DrawWayPointStep> skysmapexposer$filterWaypoints(
        WaypointDrawStepFactory factory, Collection<ClientWaypointImpl> waypoints, Renderer renderer,
        boolean checkDistance, boolean showLabel, Operation<List<DrawWayPointStep>> original
    ) {
        Collection<ClientWaypointImpl> shown = waypoints;
        try {
            shown = JourneyMapWaypointFilter.shown(waypoints, (Object) this != Fullscreen.state());
        } catch (Throwable e) {
            HookErrors.skipped("JourneyMap waypoint filter", e);
        }
        return original.call(factory, shown, renderer, checkDistance, showLabel);
    }

    @WrapOperation(
        method = "generateDrawSteps",
        at = @At(value = "INVOKE", target = "Ljourneymap/client/render/draw/RadarDrawStepFactory;prepareSteps(Ljava/util/List;Ljourneymap/client/render/map/Renderer;Ljourneymap/client/properties/InGameMapProperties;)Ljava/util/List;")
    )
    private List<DrawStep> skysmapexposer$radarOnlyAtHome(
        RadarDrawStepFactory factory, List<EntityDTO> entities, Renderer renderer,
        InGameMapProperties properties, Operation<List<DrawStep>> original
    ) {
        List<EntityDTO> remaining = null;
        try {
            boolean fullscreen = (Object) this == Fullscreen.state();
            if (fullscreen && JourneyMapDimension.showingOther()) return new ArrayList<>();
            Minecraft client = Minecraft.getInstance();
            // One icon per player: those this mod draws a head for are left off JourneyMap's radar.
            for (int i = 0; i < entities.size(); i++) {
                var entity = entities.get(i).getEntityRef().get();
                boolean drawn = entity instanceof Player && entity != client.player
                    && JourneyMapAdapter.drawsPlayer(client, !fullscreen, entity.getUUID());
                if (drawn && remaining == null) remaining = new ArrayList<>(entities.subList(0, i));
                else if (!drawn && remaining != null) remaining.add(entities.get(i));
            }
        } catch (Throwable e) {
            HookErrors.skipped("JourneyMap radar hook", e);
            remaining = null;
        }
        // Outside the catch: an error of JourneyMap's own is JourneyMap's, as without this mod.
        return original.call(factory, remaining != null ? remaining : entities, renderer, properties);
    }
}
