// From LOD Server Support (https://github.com/VoX/lod-server-support), Copyright (c) 2026 VoX, MIT License.
// Only the package and the comments were changed. See THIRD-PARTY-NOTICES.
package com.skystormer.skysmapexposer.serverdata.lss;

/**
 * How the biomes of one section are stored: how many there are, and up to how many bits each may take while they
 * still point into a short list (a palette). Above that, the game's own numbers for the biomes are stored
 * directly.
 *
 * <p>Minecraft has had two ways, and only those are taken here: {@link #PER_CELL} up to 26.3, which is also how
 * the server always sends them, and {@link #PER_BLOCK} from 26.4.
 */
public record BiomeShape(int entries, int maxIndexedBits) {

    /** One biome per 4x4x4 cell: 64 entries, indexed up to 3 bits. */
    public static final BiomeShape PER_CELL = new BiomeShape(64, 3);

    /** One biome per block: 4096 entries, indexed up to 8 bits. */
    public static final BiomeShape PER_BLOCK = new BiomeShape(4096, 8);

    public BiomeShape {
        if (!(entries == 64 && maxIndexedBits == 3) && !(entries == 4096 && maxIndexedBits == 8)) {
            throw new IllegalArgumentException("no biome container has " + entries
                    + " entries with palettes up to " + maxIndexedBits
                    + " bits (known: 64 with 3, 4096 with 8)");
        }
    }

    /** Whether there is a biome for every block, and not one for each 4x4x4 blocks. */
    public boolean perBlock() {
        return this.entries == 4096;
    }
}
