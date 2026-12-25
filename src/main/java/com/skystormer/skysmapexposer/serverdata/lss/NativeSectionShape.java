// From LOD Server Support (https://github.com/VoX/lod-server-support), Copyright (c) 2026 VoX, MIT License.
// Only the package and the comments were changed. See THIRD-PARTY-NOTICES.
package com.skystormer.skysmapexposer.serverdata.lss;

/**
 * How this version of Minecraft lays out a section (16x16x16 blocks) in its own messages and saves. It is all in
 * one file, so that another version only needs a change here.
 *
 * <p>This is only about the game's own layout. The layout the server sends is the same for every version, so
 * nothing about it may depend on what is here.
 */
public final class NativeSectionShape {
    private NativeSectionShape() {}

    /**
     * How many counts come after the height at the start of a section. Two in 26.x: the blocks, and the fluids
     * apart. Older versions had one.
     */
    public static final int NATIVE_COUNT_SHORTS = 2;

    /**
     * Whether the length comes before the data of a container, as in 1.21.1. Newer versions leave it out, as it
     * follows from the rest. What the server sends never has it.
     */
    public static final boolean NATIVE_LONG_ARRAY_PREFIXED = false;

    /**
     * The one count to write where a version has only one ({@link #NATIVE_COUNT_SHORTS}). Never called here, as
     * there are two.
     */
    public static int foldedCountForNativeHeader(int nonEmpty, int fluid) {
        throw new IllegalStateException(
                "no single-short fold on a " + NATIVE_COUNT_SHORTS + "-short line");
    }

    /** The same as Fabric servers count it. Never called here. */
    public static int foldedCountFabricFamily(int nonEmpty, int fluid) {
        throw new IllegalStateException(
                "no single-short fold on a " + NATIVE_COUNT_SHORTS + "-short line");
    }

    /** The same as Paper servers count it, which left out the fluids in 1.21.11. Never called here. */
    public static int foldedCountPaperFamily(int nonEmpty, int fluid) {
        throw new IllegalStateException(
                "no single-short fold on a " + NATIVE_COUNT_SHORTS + "-short line");
    }

    /** Whether Fabric and Paper servers write the same counts. They do where there are two. */
    public static boolean familiesFoldIdentically() {
        return NATIVE_COUNT_SHORTS == 2;
    }

    /**
     * How many biomes a section has: 64 up to 26.3, one for each 4x4x4 blocks, and 4096 from 26.4, one for each
     * block. Goes together with {@link #NATIVE_BIOME_PALETTE_MAX_BITS}: {@link BiomeShape} only takes pairs
     * Minecraft had.
     */
    public static final int NATIVE_BIOME_ENTRIES = 64;

    /**
     * Up to how many bits a biome points into a palette. Above that, the game's own numbers are stored directly. 3
     * up to 26.3, 8 from 26.4.
     */
    public static final int NATIVE_BIOME_PALETTE_MAX_BITS = 3;

    /** The two above as one, which is what the readers use when they are not told otherwise. */
    public static final BiomeShape NATIVE_BIOMES =
            new BiomeShape(NATIVE_BIOME_ENTRIES, NATIVE_BIOME_PALETTE_MAX_BITS);

    /**
     * The name a saved chunk has its status under. It is "Status" up to 26.3 and "status" from 26.4. This one is
     * looked for first, and {@link #CHUNK_STATUS_KEY_OTHER} only if it is not there: on a version that never
     * writes the other name, something else may be using it.
     */
    public static final String CHUNK_STATUS_KEY = "Status";

    /** The other of the two names. A world can have chunks saved by either version. */
    public static final String CHUNK_STATUS_KEY_OTHER = "status";
}
