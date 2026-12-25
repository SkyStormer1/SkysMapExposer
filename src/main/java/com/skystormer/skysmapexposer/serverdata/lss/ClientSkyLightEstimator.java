// From LOD Server Support (https://github.com/VoX/lod-server-support), Copyright (c) 2026 VoX, MIT License.
// Changed: the package, the comments, public access, and this mod's own Section and empty sections. See THIRD-PARTY-NOTICES.
package com.skystormer.skysmapexposer.serverdata.lss;

import com.skystormer.skysmapexposer.serverdata.Section;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Arrays;

/**
 * Works out the sky light of a chunk the server sent without any. That happens with chunks it has saved without
 * light, for example after the world was updated. How light spreads is in {@link SkyLightEstimate}; this is the
 * part that knows Minecraft: which sections take part, how a block lets light through, and where the result goes.
 *
 * <p>Each kind of block is asked once per chunk how it lets light through. That is not kept for longer, as it can
 * change when the game reloads its data. A block of a mod's that throws an error when asked counts as letting none
 * through.
 *
 * <p>It keeps its working memory, so each thread needs one of its own.
 */
public final class ClientSkyLightEstimator implements SkyLightEstimate.Column {
    /**
     * What {@link #estimate} made of a chunk. {@code sections} is what to use from now on, {@code work} is how
     * much work it was, and {@code capped} means it was too much to finish, so some of it may be too dark.
     */
    public record Result(Section[] sections, int litSections, int addedSections,
                  int work, boolean capped) {}

    /** What vanilla's light engine reads from a block state. */
    interface StateLight {
        /** How much light the block takes away, 0 to 15. */
        int dampening(BlockState state);

        /** Whether the block's shape stops light, as with slabs and stairs. */
        boolean occludesByShape(BlockState state);

        /** What the block covers of one of its sides. */
        VoxelShape faceShape(BlockState state, Direction direction);
    }

    /** As the game itself says it. */
    static final StateLight VANILLA = new StateLight() {
        @Override public int dampening(BlockState state) {
            return state.getLightDampening();
        }

        @Override public boolean occludesByShape(BlockState state) {
            return state.canOcclude() && state.useShapeForLightOcclusion();
        }

        @Override public VoxelShape faceShape(BlockState state, Direction direction) {
            return state.getFaceOcclusionShape(direction);
        }
    };

    private static final Direction[] DIRECTIONS = directionsByDataValue();
    private static final java.util.function.Predicate<BlockState> NOT_AIR = state -> !state.isAir();
    private static final byte[] DARK_LAYER = new byte[SkyLightEstimate.LAYER_BYTES];
    private static final int UNKNOWN = -1;

    private final StateLight stateLight;
    private final SkyLightEstimate estimate = new SkyLightEstimate();
    private final Reference2IntOpenHashMap<BlockState> descriptors = new Reference2IntOpenHashMap<>();
    /** The sections, the top one first. Null for one that is missing or only air. */
    private LevelChunkSection[] slots = new LevelChunkSection[32];
    private boolean[] present = new boolean[32];
    private BlockState lastState;
    private int lastDescriptor;

    public ClientSkyLightEstimator() {
        this(VANILLA);
    }

    /** For tests, which say themselves how blocks let light through. */
    ClientSkyLightEstimator(StateLight stateLight) {
        this.stateLight = stateLight;
        this.descriptors.defaultReturnValue(UNKNOWN);
    }

    /**
     * Whether a section really has nothing but air. The game goes by a count, which here comes from the server and
     * could be wrong. Then light would shine through a roof. So if the count says there are no blocks, the palette
     * is looked at too.
     */
    static boolean holdsOnlyAir(LevelChunkSection section) {
        return section.hasOnlyAir() && !section.getStates().maybeHas(NOT_AIR);
    }

    /**
     * Whether the chunk has blocks but no sky light anywhere. Light that is there but all zero counts as none. If
     * a chunk really is that dark, working it out again gives zero too.
     */
    public static boolean lacksSkyLight(Section[] sections) {
        boolean content = false;
        for (var s : sections) {
            var sky = s.getSkyLight();
            if (sky != null && !Arrays.equals(sky.getData(), DARK_LAYER)) return false;
            content |= !holdsOnlyAir(s.getBlocks());
        }
        return content;
    }

    /**
     * Works out the sky light of a chunk that {@link #lacksSkyLight}. Sections that were sent get their light. A
     * section of air that was not sent is added if it is right above or below one with blocks, lies within the
     * world and got any light, as the game keeps those too.
     *
     * @return null if no light came in anywhere: then the chunk is used as it is
     */
    public Result estimate(Section[] sections, int levelSectionCount, int minSectionY,
                    PalettedContainerFactory factory) {
        int top = Integer.MIN_VALUE, bottom = Integer.MAX_VALUE;
        for (var s : sections) {
            int y = s.getY();
            boolean content = !holdsOnlyAir(s.getBlocks());
            // One section of air above and below the content takes part in the spread.
            top = Math.max(top, content ? y + 1 : y);
            bottom = Math.min(bottom, content ? y - 1 : y);
        }
        int count = top - bottom + 1;
        if (count <= 0 || count > SkyLightEstimate.MAX_SECTIONS) return null;
        if (this.slots.length < count) {
            this.slots = new LevelChunkSection[count];
            this.present = new boolean[count];
        }
        Arrays.fill(this.slots, 0, count, null);
        Arrays.fill(this.present, 0, count, false);
        for (var s : sections) {
            int slot = top - s.getY();
            this.present[slot] = true;
            if (!holdsOnlyAir(s.getBlocks())) this.slots[slot] = s.getBlocks();
        }
        this.descriptors.clear();
        this.lastState = null;
        try {
            if (!this.estimate.estimate(this, count)) return null;
            var out = new java.util.ArrayList<Section>(sections.length + 2);
            int lit = 0, added = 0;
            for (var s : sections) {
                byte[] layer = this.estimate.layer(top - s.getY());
                if (layer == null) {
                    out.add(s);
                } else {
                    out.add(new Section(s.getY(), s.getBlocks(), s.getBlockLight(), new DataLayer(layer)));
                    lit++;
                }
            }
            int levelTop = minSectionY + levelSectionCount - 1;
            for (int slot = 0; slot < count; slot++) {
                if (this.present[slot]) continue;
                int y = top - slot;
                if (y < minSectionY || y > levelTop) continue;
                byte[] layer = this.estimate.layer(slot);
                if (layer == null) continue;
                boolean besideContent = slot + 1 < count && this.slots[slot + 1] != null
                        || slot > 0 && this.slots[slot - 1] != null;
                if (!besideContent && isFullLight(layer)) continue;
                out.add(new Section(y, new LevelChunkSection(factory), null, new DataLayer(layer)));
                lit++;
                added++;
            }
            // Light only in air that is not sent (a column solid up to the level top): unchanged.
            if (lit == 0) return null;
            return new Result(out.toArray(new Section[0]), lit, added,
                    this.estimate.work(), this.estimate.exhausted());
        } finally {
            Arrays.fill(this.slots, 0, count, null);   // else the chunk would stay in memory
            this.lastState = null;
        }
    }

    private static boolean isFullLight(byte[] layer) {
        for (byte b : layer) {
            if (b != (byte) 0xFF) return false;
        }
        return true;
    }

    @Override
    public boolean allAir(int section) {
        return this.slots[section] == null;
    }

    @Override
    public int descriptor(int section, int cell) {
        BlockState state = this.slots[section].getBlockState(cell & 15, cell >> 8, cell >> 4 & 15);
        if (state == this.lastState) return this.lastDescriptor;
        int descriptor = this.descriptors.getInt(state);
        if (descriptor == UNKNOWN) {
            // Numbered in the order they are met, so that each two kinds of blocks are only compared once.
            descriptor = SkyLightEstimate.withIdentity(describe(state, this.stateLight), this.descriptors.size() + 1);
            this.descriptors.put(state, descriptor);
        }
        this.lastState = state;
        this.lastDescriptor = descriptor;
        return descriptor;
    }

    @Override
    public boolean partialFacesClose(int sectionA, int cellA, int sectionB, int cellB, int direction) {
        try {
            BlockState a = this.slots[sectionA].getBlockState(cellA & 15, cellA >> 8, cellA >> 4 & 15);
            BlockState b = this.slots[sectionB].getBlockState(cellB & 15, cellB >> 8, cellB >> 4 & 15);
            Direction towards = DIRECTIONS[direction];
            return Shapes.faceShapeOccludes(this.stateLight.faceShape(a, towards),
                    this.stateLight.faceShape(b, towards.getOpposite()));
        } catch (RuntimeException e) {
            return true;   // no light through it: too dark at worst
        }
    }

    /**
     * How a block lets light through, as the game's own light engine sees it: how much it takes away, and for
     * slabs, stairs, snow and the like which sides its shape covers, wholly or partly.
     */
    static int describe(BlockState state, StateLight stateLight) {
        try {
            int dampening = stateLight.dampening(state);
            int full = 0, partial = 0;
            if (stateLight.occludesByShape(state)) {
                for (int direction = 0; direction < 6; direction++) {
                    VoxelShape face = stateLight.faceShape(state, DIRECTIONS[direction]);
                    if (face.isEmpty()) continue;
                    // Next to a side that covers nothing, it only stops light if it covers all of its own.
                    if (Shapes.faceShapeOccludes(face, Shapes.empty())) full |= 1 << direction;
                    else partial |= 1 << direction;
                }
            }
            return SkyLightEstimate.descriptor(dampening, full, partial);
        } catch (RuntimeException e) {
            // A block of a mod's that can't be asked here. No light through it, which is too dark at worst.
            return SkyLightEstimate.OPAQUE;
        }
    }

    private static Direction[] directionsByDataValue() {
        var out = new Direction[6];
        for (Direction direction : Direction.values()) out[direction.get3DDataValue()] = direction;
        return out;
    }
}
