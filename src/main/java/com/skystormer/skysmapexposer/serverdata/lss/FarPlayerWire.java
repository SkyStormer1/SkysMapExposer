// From LOD Server Support (https://github.com/VoX/lod-server-support), Copyright (c) 2026 VoX, MIT License.
// Changed: only what a client reads and sends is here. Armour, vehicles, poses and looks are read past, not kept.
// See THIRD-PARTY-NOTICES.
package com.skystormer.skysmapexposer.serverdata.lss;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The messages about far players.
 *
 * <pre>
 * prefs   := enabled:byte maxDist:varint minDist:varint shareSelf:byte shareDist:varint
 * roster  := epoch:varint full:byte addCount added* leaveCount leaveIndex:varint*
 * added   := index:varint uuidMsb:long uuidLsb:long name:utf
 * updates := epoch:varint dimension:utf cadenceTicks:varint dictCount dictEntry:utf*
 *            count entry*
 * entry   := index:varint presence:byte x:int y:int z:int yaw:byte headYaw:byte
 *            pitch:byte poseFlags:byte vx:short vy:short vz:short
 *            [equipment: 6 x (slot:varint(dictIdx+1, 0=empty) [count:varint])]
 *            [vehicle: typeDictIdx:varint uuidMsb:long uuidLsb:long
 *             x:int y:int z:int yaw:byte pitch:byte]
 * </pre>
 */
public final class FarPlayerWire {

    // Decode bounds: a hostile frame must cost bounded allocation, never OOM.
    public static final int MAX_ROSTER_ENTRIES = 1024;
    public static final int MAX_UPDATE_ENTRIES = 1024;
    public static final int MAX_DICT_ENTRIES = 512;
    public static final int MAX_IDENTITY_UTF_BYTES = 256;
    public static final int MAX_NAME_UTF_BYTES = 64;
    public static final int MAX_DIMENSION_UTF_BYTES = 256;

    private static final int EQUIPMENT_SLOTS = 6;
    private static final int PRESENCE_EQUIPMENT = 1;
    private static final int PRESENCE_VEHICLE = 2;
    /** yaw, headYaw, pitch, poseFlags, and three shorts of speed. */
    private static final int LOOK_AND_SPEED_BYTES = 4 + 6;
    /** The vehicle's uuid, position, yaw and pitch. */
    private static final int VEHICLE_BYTES = 16 + 12 + 2;

    private static final double POS_SCALE = 16.0;

    /** Distances are in blocks; 0 for no limit of your own. */
    public record Prefs(boolean enabled, int maxDistanceBlocks, int minDistanceBlocks,
                        boolean shareSelf, int shareDistanceBlocks) {}

    /** One roster binding: a compact per-epoch index for a (uuid, name) identity. */
    public record RosterEntry(int index, UUID uuid, String name) {}

    /** {@code full} replaces the whole roster. Otherwise joins are in {@code added} and
     *  leaves in {@code removedIndices}. An index only means something within an epoch. */
    public record Roster(int epoch, boolean full, List<RosterEntry> added, int[] removedIndices) {}

    /** Where one player is, in blocks. */
    public record UpdateEntry(int rosterIndex, double x, double y, double z) {}

    public record Updates(int epoch, String dimension, List<UpdateEntry> entries) {}

    public static byte[] encodePrefs(Prefs p) {
        var w = new WireBytes.Writer(16);
        w.writeByte(p.enabled() ? 1 : 0);
        w.writeVarInt(p.maxDistanceBlocks());
        w.writeVarInt(p.minDistanceBlocks());
        w.writeByte(p.shareSelf() ? 1 : 0);
        w.writeVarInt(p.shareDistanceBlocks());
        return w.toByteArray();
    }

    public static Roster decodeRoster(byte[] body) {
        var r = new WireBytes.Reader(body);
        int epoch = nonNegative(r.readVarInt(), "epoch");
        boolean full = r.readByte() != 0;
        int addCount = boundedCount(r.readVarInt(), MAX_ROSTER_ENTRIES, "roster adds");
        var added = new ArrayList<RosterEntry>(addCount);
        for (int i = 0; i < addCount; i++) {
            int index = nonNegative(r.readVarInt(), "roster index");
            var uuid = new UUID(r.readLong(), r.readLong());
            added.add(new RosterEntry(index, uuid, r.readUtf(MAX_NAME_UTF_BYTES)));
        }
        int removeCount = boundedCount(r.readVarInt(), MAX_ROSTER_ENTRIES, "roster removes");
        int[] removed = new int[removeCount];
        for (int i = 0; i < removeCount; i++) {
            removed[i] = nonNegative(r.readVarInt(), "removed index");
        }
        requireDrained(r, "roster");
        return new Roster(epoch, full, added, removed);
    }

    public static Updates decodeUpdates(byte[] body) {
        var r = new WireBytes.Reader(body);
        int epoch = nonNegative(r.readVarInt(), "epoch");
        String dimension = r.readUtf(MAX_DIMENSION_UTF_BYTES);
        nonNegative(r.readVarInt(), "cadence");
        int dictCount = boundedCount(r.readVarInt(), MAX_DICT_ENTRIES, "dictionary");
        for (int i = 0; i < dictCount; i++) {
            r.readUtf(MAX_IDENTITY_UTF_BYTES);
        }
        int count = boundedCount(r.readVarInt(), MAX_UPDATE_ENTRIES, "updates");
        var entries = new ArrayList<UpdateEntry>(count);
        for (int i = 0; i < count; i++) {
            int index = nonNegative(r.readVarInt(), "update index");
            int presence = r.readUnsignedByte();
            entries.add(new UpdateEntry(index, r.readInt() / POS_SCALE, r.readInt() / POS_SCALE, r.readInt() / POS_SCALE));
            r.skip(LOOK_AND_SPEED_BYTES, "look and speed");
            if ((presence & PRESENCE_EQUIPMENT) != 0) {
                for (int slot = 0; slot < EQUIPMENT_SLOTS; slot++) {
                    int idxPlus1 = nonNegative(r.readVarInt(), "equipment index");
                    if (idxPlus1 != 0) {
                        dictEntry(dictCount, idxPlus1 - 1, "equipment");
                        nonNegative(r.readVarInt(), "equipment count");
                    }
                }
            }
            if ((presence & PRESENCE_VEHICLE) != 0) {
                dictEntry(dictCount, nonNegative(r.readVarInt(), "vehicle type"), "vehicle");
                r.skip(VEHICLE_BYTES, "vehicle");
            }
        }
        requireDrained(r, "updates");
        return new Updates(epoch, dimension, entries);
    }

    public static double dequantizePos(int quant) {
        return quant / POS_SCALE;
    }

    private static void dictEntry(int size, int idx, String what) {
        if (idx >= size) {
            throw new WireFormatException(what + " dictionary index " + idx + " outside table of " + size);
        }
    }

    private static int nonNegative(int v, String what) {
        if (v < 0) throw new WireFormatException(what + " negative: " + v);
        return v;
    }

    private static int boundedCount(int v, int max, String what) {
        if (v < 0 || v > max) {
            throw new WireFormatException(what + " count " + v + " outside [0, " + max + "]");
        }
        return v;
    }

    private static void requireDrained(WireBytes.Reader r, String what) {
        if (r.remaining() != 0) {
            throw new WireFormatException(what + " frame has " + r.remaining() + " trailing bytes");
        }
    }

    private FarPlayerWire() {}
}
