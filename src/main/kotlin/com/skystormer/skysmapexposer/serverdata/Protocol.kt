package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.zOf
import com.skystormer.skysmapexposer.xOf
import com.skystormer.skysmapexposer.serverdata.lss.FarPlayerWire
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier

/**
 * The messages of LOD Server Support (also called Voxy Server Side), protocol 20, as that mod
 * defines them (MIT, see THIRD-PARTY-NOTICES). Only the ones needed to be sent land.
 */
object Protocol {
    const val VERSION = 20

    /** "I can take chunks." */
    private const val CAN_TAKE_LAND = 1

    /** "If the server asks that its land stays off map mods, I do that." */
    private const val OBEYS_NO_MAPS = 8

    /** "I can take players' positions." None come until [FarPrefs] asks for them. */
    private const val CAN_TAKE_PLAYERS = 4

    /** Everything we tell the server we can do. */
    const val CAPABILITIES = CAN_TAKE_LAND or CAN_TAKE_PLAYERS or OBEYS_NO_MAPS

    /** The server asks that its land stays off map mods. */
    const val FLAG_NO_MAPS = 1
    const val FLAG_OFF_SERVER = 2
    const val FLAG_OFF_WORLD = 4
    const val FLAG_OFF_PERMISSION = 8

    const val UP_TO_DATE: Byte = 1
    const val NOT_GENERATED: Byte = 2

    /** The most chunks asked for at once, as that mod's own client asks. */
    const val MAX_ASKED = 800
    private const val MAX_ANSWERS = 4096
    private const val MAX_CHANGED = 10_240
    const val MAX_CHUNK_BYTES = 2_097_152

    private fun <T : CustomPacketPayload> type(name: String) = CustomPacketPayload.Type<T>(Identifier.parse("lss:$name"))

    /** The game's version, on its own channel: sent before [Hello]. */
    class GameVersion(val dataVersion: Int) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<GameVersion>("client_info")
            val CODEC: StreamCodec<FriendlyByteBuf, GameVersion> =
                StreamCodec.of({ buf, it -> buf.writeVarInt(it.dataVersion) }, { GameVersion(it.readVarInt()) })
        }
    }

    class Hello(val version: Int, val capabilities: Int) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<Hello>("handshake_c2s")
            val CODEC: StreamCodec<FriendlyByteBuf, Hello> = StreamCodec.of(
                { buf, it -> buf.writeVarInt(it.version).writeVarInt(it.capabilities) },
                { Hello(it.readVarInt(), it.readVarInt()) },
            )
        }
    }

    /**
     * Every chunk we still want, the nearest first. A chunk missing from the newest list is no longer wanted.
     * With each, the second our copy is from, or 0 if we have none.
     */
    class Ask(val chunks: LongArray, val times: LongArray) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<Ask>("batch_chunk_req")
            val CODEC: StreamCodec<FriendlyByteBuf, Ask> = StreamCodec.of(
                { buf, it ->
                    buf.writeVarInt(it.chunks.size)
                    for (i in it.chunks.indices) buf.writeLong(it.chunks[i]).writeLong(it.times[i])
                },
                { buf ->
                    val count = counted(buf.readVarInt(), 1024)
                    val chunks = LongArray(count)
                    val times = LongArray(count)
                    for (i in 0 until count) {
                        chunks[i] = buf.readLong()
                        times[i] = buf.readLong()
                    }
                    Ask(chunks, times)
                },
            )
        }
    }

    /** The server's answer to [Hello]. With another [version] than ours, the rest can't be read. */
    class Welcome(val version: Int, val enabled: Boolean, val distance: Int, val generates: Boolean, val flags: Int) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<Welcome>("session_config")
            val CODEC: StreamCodec<FriendlyByteBuf, Welcome> = StreamCodec.of(
                { buf, it ->
                    buf.writeVarInt(it.version).writeBoolean(it.enabled)
                    buf.writeVarInt(it.distance).writeBoolean(it.generates)
                    buf.writeVarInt(0).writeVarInt(it.flags)
                },
                { buf ->
                    val version = buf.readVarInt()
                    // It says nothing about maps then, so what the server said before still counts.
                    val welcome = if (version != VERSION) Welcome(version, false, 0, false, -1)
                    else {
                        val enabled = buf.readBoolean()
                        val distance = buf.readVarInt()
                        val generates = buf.readBoolean()
                        if (buf.isReadable) buf.readVarInt() // the server's game version
                        // Missing when they have not changed.
                        Welcome(version, enabled, distance, generates, if (buf.isReadable) buf.readVarInt() else -1)
                    }
                    buf.skipBytes(buf.readableBytes())
                    welcome
                },
            )
        }
    }

    /** A chunk as it was at [time] (seconds); [body] is read by [ChunkReader]. */
    class Chunk(val x: Int, val z: Int, val dimension: String, val time: Long, val source: Byte, val codec: Byte, val body: ByteArray) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<Chunk>("voxel_column")
            val CODEC: StreamCodec<FriendlyByteBuf, Chunk> = StreamCodec.of(
                { buf, it ->
                    buf.writeInt(it.x).writeInt(it.z)
                    buf.writeUtf(it.dimension, 256).writeLong(it.time).writeByte(it.source.toInt()).writeByte(it.codec.toInt())
                    buf.writeByteArray(it.body)
                },
                { Chunk(it.readInt(), it.readInt(), it.readUtf(256), it.readLong(), it.readByte(), it.readByte(), it.readByteArray(MAX_CHUNK_BYTES)) },
            )
        }
    }

    /** For chunks we asked for that need nothing sent: [UP_TO_DATE] or [NOT_GENERATED]. */
    class Answers(val kinds: ByteArray, val chunks: LongArray) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<Answers>("batch_response")
            val CODEC: StreamCodec<FriendlyByteBuf, Answers> = StreamCodec.of(
                { buf, it ->
                    buf.writeVarInt(it.chunks.size)
                    for (i in it.chunks.indices) buf.writeByte(it.kinds[i].toInt()).writeLong(it.chunks[i])
                },
                { buf ->
                    val count = counted(buf.readVarInt(), MAX_ANSWERS)
                    val kinds = ByteArray(count)
                    val chunks = LongArray(count)
                    for (i in 0 until count) {
                        kinds[i] = buf.readByte()
                        chunks[i] = buf.readLong()
                    }
                    Answers(kinds, chunks)
                },
            )
        }
    }

    /** Chunks that changed on the server since they were sent. */
    class Changed(val chunks: LongArray) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<Changed>("dirty_columns")
            val CODEC: StreamCodec<FriendlyByteBuf, Changed> = StreamCodec.of(
                { buf, it ->
                    buf.writeVarInt(it.chunks.size)
                    it.chunks.forEach(buf::writeLong)
                },
                { buf ->
                    val changed = Changed(LongArray(buf.readVarInt().coerceIn(0, MAX_CHANGED)) { buf.readLong() })
                    buf.skipBytes(buf.readableBytes())
                    changed
                },
            )
        }
    }

    /** Whether we want players' positions, and whether you share yours. Like the next two, read and written by [FarPlayerWire]. */
    class FarPrefs(val body: ByteArray) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<FarPrefs>("far_player_prefs")
            val CODEC = bytes({ it.body }, ::FarPrefs)
        }
    }

    /** Which players the server sends. */
    class FarRoster(val body: ByteArray) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<FarRoster>("far_player_roster")
            val CODEC = bytes({ it.body }, ::FarRoster)
        }
    }

    /** Where those of them are that moved. */
    class FarUpdates(val body: ByteArray) : CustomPacketPayload {
        override fun type() = TYPE

        companion object {
            val TYPE = type<FarUpdates>("far_player_updates")
            val CODEC = bytes({ it.body }, ::FarUpdates)
        }
    }

    /** Takes all the bytes as they are. Reading them here would disconnect you if something is wrong with them. */
    private fun <T : Any> bytes(body: (T) -> ByteArray, make: (ByteArray) -> T): StreamCodec<FriendlyByteBuf, T> = StreamCodec.of(
        { buf, it -> buf.writeBytes(body(it)) },
        { buf -> make(ByteArray(buf.readableBytes()).also { buf.readBytes(it) }) },
    )

    private fun counted(count: Int, max: Int): Int {
        require(count in 0..max) { "$count entries, at most $max expected" }
        return count
    }

    /** A chunk's position as these messages have it. The game itself packs them the other way round. */
    fun pack(x: Int, z: Int): Long = packXZ(x, z)
    fun x(packed: Long): Int = xOf(packed)
    fun z(packed: Long): Int = zOf(packed)
}
