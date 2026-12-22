package com.skystormer.skysmapexposer.tiles

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.BitSet
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * A tile ready to draw, kept on disk (`x_z.smet`): the shaded picture at every zoom factor the
 * maps ask for, and where BlueMap has anything, each compressed on its own so that loading one is
 * a read and an inflate, with no PNG decode, shading or shrinking.
 *
 * Layout: magic, version, the hash of the BlueMap picture it was made from, the hashes of the
 * pictures north, west and north-west of it its edges were lit with ([Header.lit]), tile and image
 * size, then a table of sections (factor, offset, length), then the sections. Section 0 is the
 * presence mask, `imageSize` square, one bit a pixel; section -1 what lighting its edges again
 * takes ([TilePixels.Edges]); the others are pixels, three bytes each, 0 for nothing.
 *
 * Measured on 60 tiles of a real server (2026-10-20, Deflater level 6): all sizes together take
 * 1.45× the PNG, the 1:1 picture alone 0.78×; loading takes 1.4 ms at 1:1 and 0.15 ms at 1:20,
 * against 11 ms for reading, decoding, shading and shrinking the PNG (8× to 74× faster), and holds
 * about a third of the memory while it does. PNG-style row filters made it bigger, not smaller:
 * shaded pixels are too noisy for them.
 */
object TileFile {

    const val MAGIC = 0x534D4554 // "SMET"
    /**
     * 2: shaded the way Xaero shades its map ([TilePixels.xaeroLight]). 3: edges lit with the
     * neighbouring tiles' ground. 4: records the [TilePixels.Shading] mode used. Older files are
     * fetched again ([OutOfDate]).
     */
    const val VERSION = 4

    /** The presence mask's section. */
    private const val PRESENCE = 0

    /** The section of what lighting the edges again takes. */
    private const val EDGES = -1

    /** [Header.lit] for a tile lit with no neighbour. */
    val NO_NEIGHBOURS = listOf("", "", "")

    /** @property lit the hashes of the pictures north, west and north-west its edges were lit with, "" for none. */
    class Header(
        val hash: String,
        val lit: List<String>,
        val tileSize: Int,
        val imageSize: Int,
        val sections: Map<Int, LongArray>,
        val shading: Byte = TilePixels.Shading.XAERO.id,
    ) {
        val factors: Set<Int> get() = sections.keys - PRESENCE - EDGES

        /** Whether the file keeps what lighting its edges again takes ([edges]). */
        val hasEdges: Boolean get() = EDGES in sections
    }

    /** A file made by an earlier version of this mod, not one that went wrong: fetched again without a fuss. */
    class OutOfDate(version: Int) : IOException("tile file version $version")

    /**
     * The file's bytes for [colours] (BlueMap's shaded picture, `imageSize` square, its edges lit
     * with the pictures [lit] names), shrunk to each of [factors], with [edges] to light its edges
     * again by. [level] and [pack] are only changed to measure (`CacheFormatBench`).
     */
    fun encode(
        hash: String, colours: IntArray, imageSize: Int, tileSize: Int, factors: List<Int>,
        lit: List<String> = NO_NEIGHBOURS, edges: TilePixels.Edges? = null,
        shading: TilePixels.Shading = TilePixels.Shading.XAERO,
        level: Int = Deflater.DEFAULT_COMPRESSION, pack: (IntArray, Int) -> ByteArray = ::pack,
    ): ByteArray {
        val deflater = Deflater(level)
        try {
            val sections = ArrayList<Pair<Int, ByteArray>>()
            sections.add(PRESENCE to compress(deflater, TilePixels.presence(colours).toByteArray()))
            if (edges != null) sections.add(EDGES to compress(deflater, edgeBytes(edges)))
            for (factor in factors) {
                val side = tileSize / factor
                sections.add(factor to compress(deflater, pack(TilePixels.shrink(colours, imageSize, tileSize, factor), side)))
            }
            val head = ByteArrayOutputStream()
            DataOutputStream(head).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeByte(shading.id.toInt())
                out.writeUTF(hash)
                lit.forEach(out::writeUTF)
                out.writeInt(tileSize)
                out.writeInt(imageSize)
                out.writeInt(sections.size)
            }
            val tableSize = sections.size * 12
            var offset = head.size() + tableSize
            val table = ByteArrayOutputStream()
            DataOutputStream(table).use { out ->
                for ((factor, bytes) in sections) {
                    out.writeInt(factor)
                    out.writeInt(offset)
                    out.writeInt(bytes.size)
                    offset += bytes.size
                }
            }
            val file = ByteArrayOutputStream(offset)
            head.writeTo(file)
            table.writeTo(file)
            for ((_, bytes) in sections) file.write(bytes)
            return file.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /** The header and section table, or an [IOException] if this is not a file this version reads. */
    @Throws(IOException::class)
    fun header(file: Path): Header = FileChannel.open(file, StandardOpenOption.READ).use(::header)

    /** Where BlueMap has anything, `imageSize` square. */
    @Throws(IOException::class)
    fun presence(file: Path): Pair<Header, BitSet> = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        val header = header(channel)
        header to BitSet.valueOf(section(channel, header, PRESENCE, (header.imageSize.toLong() * header.imageSize + 7) / 8))
    }

    /** The picture at [factor], `tileSize / factor` square, ready to upload; null if the file has no such size. */
    @Throws(IOException::class)
    fun pixels(file: Path, factor: Int, unpack: (ByteArray, Int) -> IntArray = ::unpack): IntArray? = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        val header = header(channel)
        if (factor !in header.sections) return null
        val side = header.tileSize / factor
        unpack(section(channel, header, factor, side.toLong() * side * 3), side)
    }

    /** What lighting the tile's edges again takes; null if the file does not keep it. */
    @Throws(IOException::class)
    fun edges(file: Path): Pair<Header, TilePixels.Edges?> = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        val header = header(channel)
        if (EDGES !in header.sections) return header to null
        val input = DataInputStream(section(channel, header, EDGES, 4L + EDGE_ARRAYS * header.imageSize * 4L).inputStream())
        val blocksPerPixel = input.readInt()
        header to TilePixels.Edges.of(blocksPerPixel, List(EDGE_ARRAYS) { IntArray(header.imageSize) { input.readInt() } })
    }

    private fun edgeBytes(edges: TilePixels.Edges): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(edges.blocksPerPixel)
            for (array in edges.all) array.forEach(out::writeInt)
        }
        return bytes.toByteArray()
    }

    private const val EDGE_ARRAYS = 6

    private fun header(channel: FileChannel): Header {
        val fixed = read(channel, 0, minOf(channel.size(), 4096L).toInt())
        val input = DataInputStream(fixed.inputStream())
        if (input.readInt() != MAGIC) throw IOException("not a tile file")
        val version = input.readInt()
        if (version != VERSION) throw OutOfDate(version)
        val shading = input.readByte()
        val hash = input.readUTF()
        val lit = List(3) { input.readUTF() }
        val tileSize = input.readInt()
        val imageSize = input.readInt()
        val count = input.readInt()
        if (tileSize !in 1..4096 || imageSize != tileSize + 1 || count !in 1..64) throw IOException("damaged tile file")
        val sections = HashMap<Int, LongArray>()
        repeat(count) {
            val factor = input.readInt()
            val offset = input.readInt().toLong()
            val length = input.readInt().toLong()
            if (offset < 0 || length < 0 || offset + length > channel.size()) throw IOException("damaged tile file")
            sections[factor] = longArrayOf(offset, length)
        }
        if (PRESENCE !in sections) throw IOException("damaged tile file")
        return Header(hash, lit, tileSize, imageSize, sections, shading)
    }

    private fun section(channel: FileChannel, header: Header, id: Int, expected: Long): ByteArray {
        val (offset, length) = header.sections.getValue(id)
        val packed = read(channel, offset, length.toInt())
        val inflater = Inflater()
        try {
            inflater.setInput(packed)
            val out = ByteArray(expected.toInt())
            var at = 0
            while (at < out.size && !inflater.finished()) {
                val n = inflater.inflate(out, at, out.size - at)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                at += n
            }
            // A presence mask may end early: BitSet drops trailing empty bytes.
            if (id != PRESENCE && at != out.size) throw IOException("damaged tile file")
            if (!inflater.finished()) throw IOException("damaged tile file")
            return if (at == out.size) out else out.copyOf(at)
        } catch (e: DataFormatException) {
            throw IOException("damaged tile file", e)
        } finally {
            inflater.end()
        }
    }

    private fun read(channel: FileChannel, offset: Long, length: Int): ByteArray {
        val buffer = ByteBuffer.allocate(length)
        var at = offset
        while (buffer.hasRemaining()) {
            val n = channel.read(buffer, at)
            if (n < 0) break
            at += n
        }
        return buffer.array().copyOf(buffer.position())
    }

    private fun compress(deflater: Deflater, bytes: ByteArray): ByteArray {
        deflater.reset()
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream(bytes.size / 4 + 64)
        val buffer = ByteArray(64 * 1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** 0 stays "nothing", so a pixel that really is black is stored a shade off it. */
    internal fun rgb(pixel: Int): Int = if (pixel == 0) 0 else (pixel and 0xFFFFFF).let { if (it == 0) 1 else it }

    /** A pixel back from [rgb]'s three bytes. */
    internal fun pixel(r: Int, g: Int, b: Int): Int {
        val c = ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
        return if (c == 0) 0 else TilePixels.OPAQUE or c
    }

    /** Three bytes a pixel, as [rgb] gives them; [side] only for the measured alternatives' sake. */
    @Suppress("UNUSED_PARAMETER")
    private fun pack(pixels: IntArray, side: Int): ByteArray {
        val out = ByteArray(pixels.size * 3)
        for (i in pixels.indices) {
            val c = rgb(pixels[i])
            out[i * 3] = (c shr 16).toByte(); out[i * 3 + 1] = (c shr 8).toByte(); out[i * 3 + 2] = c.toByte()
        }
        return out
    }

    private fun unpack(bytes: ByteArray, side: Int): IntArray =
        IntArray(side * side) { i -> pixel(bytes[i * 3].toInt(), bytes[i * 3 + 1].toInt(), bytes[i * 3 + 2].toInt()) }
}
