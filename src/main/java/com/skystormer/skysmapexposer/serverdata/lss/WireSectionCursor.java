// From LOD Server Support (https://github.com/VoX/lod-server-support), Copyright (c) 2026 VoX, MIT License.
// Only the package and the comments were changed. See THIRD-PARTY-NOTICES.
package com.skystormer.skysmapexposer.serverdata.lss;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads and writes the sections of a chunk, in two layouts.
 *
 * <p><b>NATIVE</b> is Minecraft's own:
 * <pre>
 * VarInt sectionCount
 * repeat: byte sectionY; short nonEmptyBlockCount; short fluidCount;
 *         blocks container (4096 entries); biomes container (as {@link NativeSectionShape#NATIVE_BIOMES} says);
 *         bool hasBlockLight [+2048 bytes]; bool hasSkyLight [+2048 bytes]
 * container: byte bits;
 *   bits==0            -> VarInt, the only value there is, and no data
 *   0&lt;bits&lt;=threshold  -> VarInt paletteCount, that many VarInt values, then data
 *   bits&gt;threshold     -> no palette: the data has the game's own numbers
 * data: ceil(entries / (64/bits)) longs, with no length before them
 * thresholds: blocks 8, biomes 3
 * </pre>
 * Minecraft can't read a block container with 1 to 3 bits, so those are refused both when reading and when
 * writing.
 *
 * <p><b>V20</b> is what the server sends (version 20 of its messages). It begins with a list of names ({@link
 * IdentityCodec}), and the palettes point into that list:
 * <pre>
 * VarInt dictCount; repeat: VarInt length + UTF-8 name
 * VarInt sectionCount; sections as above, but there is always a palette when bits&gt;0
 * (blocks 0 or 4-12 bits, biomes 0-6)
 * </pre>
 *
 * <p>A server may send anything, so everything is checked as it is read, and what is wrong throws {@link
 * WireFormatException}. No room is made for a number of things only because the message claims that many. Whether
 * a name is one the game knows is not checked here: a newer server may have blocks we don't, and whoever uses the
 * names decides what to do then.
 *
 * <p>The arrays in the records are not copies, so don't change them.
 */
public final class WireSectionCursor {
    private WireSectionCursor() {}

    public enum Layout { NATIVE, V20 }

    static final int BLOCK_ENTRIES = 4096;
    /**
     * The server always sends one biome for each 4x4x4 blocks. How many Minecraft itself has differs by version
     * ({@link NativeSectionShape#NATIVE_BIOMES}).
     */
    static final int V20_BIOME_ENTRIES = 64;
    static final int NATIVE_BLOCK_PALETTE_MAX_BITS = 8;
    /**
     * Minecraft has no block containers with 1 to 3 bits and can't read them. The same goes for what the server
     * sends.
     */
    static final int BLOCK_MIN_INDEXED_BITS = 4;
    /**
     * The most bits the server may use. Checked when reading, so a bad message can't claim a huge size, and when
     * writing.
     */
    static final int V20_BLOCK_MAX_BITS = 12;
    static final int V20_BIOME_MAX_BITS = 6;
    private static final int LIGHT_BYTES = 2048;
    /**
     * The longest name allowed. Real ones are about 20 to 40 bytes, so this leaves plenty of room for odd ones of
     * mods.
     */
    static final int MAX_IDENTITY_BYTES = 4096;

    /**
     * The blocks or biomes of a section. {@code palette == null} means there is none, and the data has the game's
     * own numbers at {@code bits} each (NATIVE only). With {@code bits == 0} it is all one value: one palette
     * entry and no data.
     */
    public record WireContainer(int bits, int[] palette, long[] data) {
        public boolean isDirect() {
            return palette == null;
        }
    }

    /** {@code blockLight}/{@code skyLight} are 2048 bytes when present, else null. */
    public record WireSection(int sectionY, int nonEmptyBlockCount, int fluidCount,
                              WireContainer blocks, WireContainer biomes,
                              byte[] blockLight, byte[] skyLight) {}

    /** {@code dictionary} is empty for the NATIVE layout. */
    public record WireColumn(List<String> dictionary, List<WireSection> sections) {}

    // ---- parse ----------------------------------------------------------------

    public static WireColumn parse(byte[] body, Layout layout) {
        return parse(body, layout, NativeSectionShape.NATIVE_BIOMES);
    }

    /**
     * {@link #parse(byte[], Layout)} for biomes stored as another version of Minecraft does. That only matters for
     * NATIVE.
     */
    public static WireColumn parse(byte[] body, Layout layout, BiomeShape nativeBiomes) {
        var in = new WireBytes.Reader(body);
        WireColumn column = readColumn(in, layout, nativeBiomes);
        if (in.remaining() != 0) {
            throw new WireFormatException(in.remaining() + " trailing bytes after section array");
        }
        return column;
    }

    /**
     * Reads past one chunk with all the same checks, but keeps nothing. Returns how many bytes it was. With {@code
     * limit}, the chunk ends there at the latest.
     */
    public static int scan(byte[] body, int offset, Layout layout) {
        return scan(body, offset, body.length, layout);
    }

    public static int scan(byte[] body, int offset, int limit, Layout layout) {
        var in = new WireBytes.Reader(body, offset, limit);
        readColumn(in, layout, NativeSectionShape.NATIVE_BIOMES);
        return in.position() - offset;
    }

    private static WireColumn readColumn(WireBytes.Reader in, Layout layout,
                                         BiomeShape nativeBiomes) {
        List<String> dictionary = List.of();
        if (layout == Layout.V20) {
            int dictCount = in.readVarIntCount("dictCount");
            if (dictCount > in.remaining()) {  // every entry is >= 1 byte
                throw new WireFormatException("dictCount " + dictCount + " exceeds remaining bytes");
            }
            // Grows as names come in: the count is only a claim, so no room is made for it.
            var dict = new ArrayList<String>();
            for (int i = 0; i < dictCount; i++) {
                dict.add(in.readUtf(MAX_IDENTITY_BYTES));
            }
            dictionary = dict;
        }
        int sectionCount = in.readVarIntCount("sectionCount");
        if (layout == Layout.V20 && (sectionCount == 0) != dictionary.isEmpty()) {
            throw new WireFormatException("clear-column invariant violated: dictCount="
                    + dictionary.size() + " sectionCount=" + sectionCount);
        }
        // The same goes for the sections.
        if (sectionCount > in.remaining()) {
            throw new WireFormatException("sectionCount " + sectionCount + " exceeds remaining bytes");
        }
        int dictSize = dictionary.size();
        var sections = new ArrayList<WireSection>();
        for (int i = 0; i < sectionCount; i++) {
            int sectionY = in.readByte();
            int nonEmpty = in.readShort();
            // Older versions of Minecraft have only one count. The server always sends both.
            int fluid = (layout == Layout.V20
                    || NativeSectionShape.NATIVE_COUNT_SHORTS == 2) ? in.readShort() : 0;
            WireContainer blocks = readContainer(in, layout, BLOCK_ENTRIES, true, dictSize,
                    NATIVE_BLOCK_PALETTE_MAX_BITS);
            WireContainer biomes = readContainer(in, layout,
                    layout == Layout.V20 ? V20_BIOME_ENTRIES : nativeBiomes.entries(),
                    false, dictSize, nativeBiomes.maxIndexedBits());
            byte[] blockLight = in.readByte() != 0 ? in.readBytes(LIGHT_BYTES) : null;
            byte[] skyLight = in.readByte() != 0 ? in.readBytes(LIGHT_BYTES) : null;
            sections.add(new WireSection(sectionY, nonEmpty, fluid, blocks, biomes,
                    blockLight, skyLight));
        }
        return new WireColumn(dictionary, sections);
    }

    private static WireContainer readContainer(WireBytes.Reader in, Layout layout,
                                               int entries, boolean isBlocks, int dictSize,
                                               int paletteThreshold) {
        int bits = in.readUnsignedByte();
        checkWidth(bits, layout, isBlocks);
        if (bits == 0) {
            var single = new WireContainer(0,
                    new int[] { readPaletteValue(in, layout, isBlocks, dictSize) }, EMPTY_DATA);
            if (layout == Layout.NATIVE && NativeSectionShape.NATIVE_LONG_ARRAY_PREFIXED) {
                // Where Minecraft writes the length of the data (1.21.1), it also does if there is none.
                int len = in.readVarIntCount("longCount");
                if (len != 0) {
                    throw new WireFormatException("single-value container longCount " + len);
                }
            }
            return single;
        }
        int[] palette = null;
        if (layout == Layout.V20 || bits <= paletteThreshold) {
            int count = in.readVarIntCount("paletteCount");
            if (count == 0 || count > entries) {
                throw new WireFormatException("palette count " + count + " outside [1, " + entries + "]");
            }
            palette = new int[count];
            for (int i = 0; i < count; i++) {
                palette[i] = readPaletteValue(in, layout, isBlocks, dictSize);
            }
        }
        int valuesPerLong = 64 / bits;
        int longCount = (entries + valuesPerLong - 1) / valuesPerLong;
        if (layout == Layout.NATIVE && NativeSectionShape.NATIVE_LONG_ARRAY_PREFIXED) {
            // Where Minecraft writes the length of the data, it has to be right.
            int claimed = in.readVarIntCount("longCount");
            if (claimed != longCount) {
                throw new WireFormatException("container longCount " + claimed
                        + ", layout implies " + longCount);
            }
        }
        long[] data = new long[longCount];
        for (int i = 0; i < longCount; i++) {
            data[i] = in.readLong();
        }
        return new WireContainer(bits, palette, data);
    }

    /**
     * A value of a palette: one of the game's own numbers, or in V20 a place in the list of names, which has to be
     * there.
     */
    private static int readPaletteValue(WireBytes.Reader in, Layout layout,
                                        boolean isBlocks, int dictSize) {
        int v = in.readVarIntCount((isBlocks ? "block" : "biome") + " palette value");
        if (layout == Layout.V20 && v >= dictSize) {
            throw new WireFormatException("palette index " + v + " outside dictionary of " + dictSize);
        }
        return v;
    }

    /** Whether a container may have this many bits, for reading and for writing (see above). */
    private static void checkWidth(int bits, Layout layout, boolean isBlocks) {
        int maxBits = layout == Layout.V20
                ? (isBlocks ? V20_BLOCK_MAX_BITS : V20_BIOME_MAX_BITS)
                : 31;  // how many Minecraft uses depends on how many blocks there are
        if (bits > maxBits) {
            throw new WireFormatException((isBlocks ? "block" : "biome")
                    + " container width " + bits + " exceeds " + layout + " max " + maxBits);
        }
        if (isBlocks && bits >= 1 && bits < BLOCK_MIN_INDEXED_BITS) {
            throw new WireFormatException("block container width " + bits
                    + " has no vanilla shape (indexed blocks are 4-8"
                    + (layout == Layout.V20 ? "; v20 floor is 4" : "") + ")");
        }
    }

    private static final long[] EMPTY_DATA = new long[0];

    // ---- emit -----------------------------------------------------------------

    public static byte[] emit(WireColumn column, Layout layout) {
        return emit(column, layout, NativeSectionShape.NATIVE_BIOMES);
    }

    /** {@link #emit(WireColumn, Layout)} for biomes stored as another version of Minecraft does. */
    public static byte[] emit(WireColumn column, Layout layout, BiomeShape nativeBiomes) {
        var out = new WireBytes.Writer(estimateSize(column));
        int dictSize = column.dictionary().size();
        if (layout == Layout.V20) {
            if (column.sections().isEmpty() != column.dictionary().isEmpty()) {
                throw new WireFormatException("refusing to emit a clear-column-invariant violation: dict="
                        + dictSize + " sections=" + column.sections().size());
            }
            out.writeVarInt(dictSize);
            for (String identity : column.dictionary()) {
                if (identity.getBytes(StandardCharsets.UTF_8).length > MAX_IDENTITY_BYTES) {
                    throw new WireFormatException("dictionary entry exceeds " + MAX_IDENTITY_BYTES
                            + " UTF-8 bytes — our own parse would reject it");
                }
                out.writeUtf(identity);
            }
        } else if (dictSize != 0) {
            throw new WireFormatException("NATIVE layout has no dictionary");
        }
        out.writeVarInt(column.sections().size());
        for (WireSection s : column.sections()) {
            if (s.sectionY() < Byte.MIN_VALUE || s.sectionY() > Byte.MAX_VALUE) {
                throw new WireFormatException("sectionY " + s.sectionY() + " outside byte range");
            }
            checkShortRange(s.nonEmptyBlockCount(), "nonEmptyBlockCount");
            checkShortRange(s.fluidCount(), "fluidCount");
            out.writeByte(s.sectionY());
            if (layout == Layout.V20 || NativeSectionShape.NATIVE_COUNT_SHORTS == 2) {
                out.writeShort(s.nonEmptyBlockCount());
                out.writeShort(s.fluidCount());
            } else {
                // Older versions of Minecraft have one count for both.
                int folded = NativeSectionShape.foldedCountForNativeHeader(
                        s.nonEmptyBlockCount(), s.fluidCount());
                checkShortRange(folded, "foldedCount");
                out.writeShort(folded);
            }
            writeContainer(out, s.blocks(), layout, BLOCK_ENTRIES, true, dictSize,
                    NATIVE_BLOCK_PALETTE_MAX_BITS);
            writeContainer(out, s.biomes(), layout,
                    layout == Layout.V20 ? V20_BIOME_ENTRIES : nativeBiomes.entries(),
                    false, dictSize, nativeBiomes.maxIndexedBits());
            writeLight(out, s.blockLight());
            writeLight(out, s.skyLight());
        }
        return out.toByteArray();
    }

    private static void checkShortRange(int v, String what) {
        if (v < Short.MIN_VALUE || v > Short.MAX_VALUE) {
            throw new WireFormatException(what + " " + v + " outside short range");
        }
    }

    private static void writeContainer(WireBytes.Writer out, WireContainer c, Layout layout,
                                       int entries, boolean isBlocks, int dictSize,
                                       int paletteThreshold) {
        int bits = c.bits();
        if (layout == Layout.V20 && c.isDirect()) {
            throw new WireFormatException("v20 has no DIRECT mode");
        }
        checkWidth(bits, layout, isBlocks);
        out.writeByte(bits);
        if (bits == 0) {
            if (c.isDirect() || c.palette().length != 1 || c.data().length != 0) {
                throw new WireFormatException("malformed single-value container");
            }
            out.writeVarInt(checkPaletteValue(c.palette()[0], layout, isBlocks, dictSize));
            if (layout == Layout.NATIVE && NativeSectionShape.NATIVE_LONG_ARRAY_PREFIXED) {
                out.writeVarInt(0); // the length of no data, where Minecraft writes it
            }
            return;
        }
        if (!c.isDirect()) {
            if (layout == Layout.NATIVE && bits > paletteThreshold) {
                // With this many bits it would be read as one without a palette.
                throw new WireFormatException("indexed " + (isBlocks ? "block" : "biome")
                        + " container at DIRECT width " + bits);
            }
            out.writeVarInt(c.palette().length);
            for (int v : c.palette()) {
                out.writeVarInt(checkPaletteValue(v, layout, isBlocks, dictSize));
            }
        }
        int valuesPerLong = 64 / bits;
        int expected = (entries + valuesPerLong - 1) / valuesPerLong;
        if (c.data().length != expected) {
            throw new WireFormatException("container data has " + c.data().length
                    + " longs, layout implies " + expected);
        }
        if (layout == Layout.NATIVE && NativeSectionShape.NATIVE_LONG_ARRAY_PREFIXED) {
            out.writeVarInt(expected); // the length of the data, where Minecraft writes it
        }
        for (long l : c.data()) {
            out.writeLong(l);
        }
    }

    private static int checkPaletteValue(int v, Layout layout, boolean isBlocks, int dictSize) {
        if (v < 0 || (layout == Layout.V20 && v >= dictSize)) {
            throw new WireFormatException((isBlocks ? "block" : "biome") + " palette value " + v
                    + (layout == Layout.V20 ? " outside dictionary of " + dictSize : " is negative"));
        }
        return v;
    }

    private static void writeLight(WireBytes.Writer out, byte[] light) {
        if (light == null) {
            out.writeByte(0);
            return;
        }
        if (light.length != LIGHT_BYTES) {
            throw new WireFormatException("light layer of " + light.length + " bytes");
        }
        out.writeByte(1);
        out.writeBytes(light);
    }

    /** About how big it will be, so that the writer seldom has to grow. */
    private static int estimateSize(WireColumn column) {
        int size = 16;
        for (String identity : column.dictionary()) {
            size += 5 + identity.length() * 2;
        }
        for (WireSection s : column.sections()) {
            size += 7 + 2 * (1 + LIGHT_BYTES)
                    + containerEstimate(s.blocks()) + containerEstimate(s.biomes());
        }
        return size;
    }

    private static int containerEstimate(WireContainer c) {
        return 1 + 5 + (c.isDirect() ? 0 : c.palette().length * 3) + c.data().length * 8;
    }

    // ---- packed values --------------------------------------------------------

    /**
     * Takes {@code entries} values of {@code bits} bits each out of the longs. The first is in the lowest bits,
     * and none is split over two longs, as in Minecraft's {@code SimpleBitStorage}.
     */
    public static int[] unpack(long[] data, int bits, int entries) {
        if (bits <= 0 || bits > 32) {
            throw new WireFormatException("unpack width " + bits);
        }
        int valuesPerLong = 64 / bits;
        int expected = (entries + valuesPerLong - 1) / valuesPerLong;
        if (data.length != expected) {
            throw new WireFormatException("unpack over " + data.length + " longs, expected " + expected);
        }
        long mask = (1L << bits) - 1;
        int[] out = new int[entries];
        for (int i = 0; i < entries; i++) {
            out[i] = (int) ((data[i / valuesPerLong] >>> ((i % valuesPerLong) * bits)) & mask);
        }
        return out;
    }

    /** The other way around from {@link #unpack}. Each value has to fit in {@code bits}. */
    public static long[] pack(int[] values, int bits) {
        if (bits <= 0 || bits > 32) {
            throw new WireFormatException("pack width " + bits);
        }
        int valuesPerLong = 64 / bits;
        long[] out = new long[(values.length + valuesPerLong - 1) / valuesPerLong];
        for (int i = 0; i < values.length; i++) {
            int v = values[i];
            if (v < 0 || (bits < 32 && v >= (1 << bits))) {
                throw new WireFormatException("value " + v + " does not fit " + bits + " bits");
            }
            out[i / valuesPerLong] |= ((long) v) << ((i % valuesPerLong) * bits);
        }
        return out;
    }
}
