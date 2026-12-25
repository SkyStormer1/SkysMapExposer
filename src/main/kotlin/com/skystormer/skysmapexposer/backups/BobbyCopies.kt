package com.skystormer.skysmapexposer.backups

import com.skystormer.skysmapexposer.crc
import com.skystormer.skysmapexposer.isSameFolder
import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapExposerClient
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.backups.Backups.Origin
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.serverdata.BobbyPutBack
import com.skystormer.skysmapexposer.terrain.BobbyTarget
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.client.Minecraft
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import net.minecraft.network.chat.Component
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The chunks you visited, as Bobby had them before the server's land first changed them. One folder for each dimension and
 * time you play ([LiveCopies.batchForBobby]) among the other copies, with one file ([FILE]) that chunks are added to: x, z, the length, a checksum, and the chunk
 * as Bobby saved it, compressed. A chunk cut short by a crash is left out when it is read.
 *
 * A server can have several worlds with the same dimensions. [store] is Bobby's own folder for the one you are in, so chunks
 * never go back into another. Null if that can't be told.
 *
 * Voxy and Distant Horizons have no copies: they keep land in a form of their own that nothing can be put back into.
 */
class BobbyCopies(
    private val dimension: String, private val server: String, private val store: Path?, private val take: (Long) -> Boolean, private val batch: () -> Path,
) {

    /**
     * Keeps chunk ([x], [z]) as it is in [saved]. False if there is no room for it under the limit: then it must stay as
     * it is in Bobby. Throws if it can't be written. Not on the client thread.
     */
    fun keep(x: Int, z: Int, saved: CompoundTag): Boolean {
        val chunk = ByteArrayOutputStream().also { NbtIo.writeCompressed(saved, it) }.toByteArray()
        if (!take(chunk.size + HEAD.toLong())) return false
        val entry = ByteArrayOutputStream()
        DataOutputStream(entry).use { out ->
            out.writeInt(x)
            out.writeInt(z)
            out.writeInt(chunk.size)
            out.writeInt(crc(chunk))
            out.write(chunk)
        }
        synchronized(LOCK) {
            val batch = batch()
            if (Files.notExists(batch.resolve(Backups.INFO))) {
                Files.createDirectories(batch)
                Origin(dimension, MapLayers.SURFACE, store ?: batch, server).write(batch)
            }
            val file = batch.resolve(FILE)
            truncateCorruptTail(file)
            Files.write(file, entry.toByteArray(), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
        BackupLimit.look()
        return true
    }

    companion object {
        const val FILE = "bobby-chunks.bin"

        /** What it is called in the list of copies. */
        const val KIND = "Bobby"
        private const val HEAD = 16

        /** More than any chunk takes: a length past this is damage. */
        private const val MOST = 16 shl 20
        private val LOCK = Any()

        /** Files already checked for a crash-truncated trailing record in this process. */
        private val checkedFiles = HashSet<Path>()

        /** Drops any incomplete or corrupted trailing record so later appends remain readable by [read]. */
        internal fun truncateCorruptTail(file: Path) {
            val key = file.toAbsolutePath().normalize()
            if (key in checkedFiles) return
            if (Files.isRegularFile(file)) {
                val size = Files.size(file)
                var valid = 0L
                DataInputStream(Files.newInputStream(file).buffered()).use { input ->
                    try {
                        while (true) {
                            input.readInt() // x
                            input.readInt() // z
                            val length = input.readInt()
                            val expectedCrc = input.readInt()
                            if (length !in 1..MOST) break
                            val bytes = input.readNBytes(length)
                            if (bytes.size != length || crc(bytes) != expectedCrc) break
                            valid += HEAD + length.toLong()
                        }
                    } catch (_: EOFException) {
                        // End of valid records.
                    }
                }
                if (valid < size) {
                    Log.warn("Truncating damaged trailing data in {} ({} -> {} bytes)", file.fileName, size, valid)
                    java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE).use { it.truncate(valid) }
                }
            }
            checkedFiles.add(key)
        }

        fun isOne(batch: Path): Boolean = Files.isRegularFile(batch.resolve(FILE))

        /** Each chunk in [batch], the one kept last where there are several: that is how you saw it last. Stops at the first damaged one. */
        fun read(batch: Path): Map<Pair<Int, Int>, ByteArray> {
            val chunks = LinkedHashMap<Pair<Int, Int>, ByteArray>()
            DataInputStream(Files.newInputStream(batch.resolve(FILE)).buffered()).use { input ->
                try {
                    while (true) {
                        val at = input.readInt() to input.readInt()
                        val length = input.readInt()
                        val crc = input.readInt()
                        if (length !in 1..MOST) break
                        val bytes = input.readNBytes(length)
                        if (bytes.size != length || crc(bytes) != crc) break
                        chunks[at] = bytes
                    }
                } catch (_: EOFException) {
                    // The end, or one cut short.
                }
            }
            return chunks
        }

        /** A chunk of [read] as Bobby saves it. */
        fun tagOf(bytes: ByteArray): CompoundTag = NbtIo.readCompressed(ByteArrayInputStream(bytes), NbtAccounter.defaultQuota())

        /** Whether the chunks of [origin], in [batch], are of the world Bobby keeps in [store]. Null if that can't be told. */
        internal fun isOfWorld(origin: Origin, batch: Path, store: Path?): Boolean? {
            // Only a batch has a name like that, whichever game folder it was made in.
            if (store == null || origin.folder.fileName == batch.fileName) return null
            // In a copied game folder: the server, the world and the dimension are what comes after Bobby's own folder.
            fun inBobby(path: String) = path.replace('\\', '/').substringAfterLast("/.bobby/", "")
            return isSameFolder(origin.folder, store) || inBobby(origin.written).let { it.isNotEmpty() && it == inBobby(store.toString()) }
        }

        /** `/mapexposer restore` of [batch]: says what it would do, with a button; [confirmed], does it. */
        fun command(context: CommandContext<FabricClientCommandSource>, batch: Path, confirmed: Boolean) {
            fun no(why: String) = context.source.sendError(Component.literal(why))
            val origin = Origin.read(batch) ?: return no(Ui.text("skysmapexposer.backup.could_not_read_copy", batch.fileName))
            if (origin.server != Backups.server()) return no(Ui.text("skysmapexposer.backup.that_copy_another_server", origin.server))
            if (!MapMods.bobby) return no(Ui.text("skysmapexposer.backup.bobby_missing"))
            val level = Minecraft.getInstance().level ?: return
            val name = Ui.nameOf(origin.dimensionId)
            if (MapExposerClient.dimensionOf(level) != origin.dimensionId) return no(Ui.text("skysmapexposer.backup.bobby_go_there", name))
            val ofWorld = isOfWorld(origin, batch, BobbyTarget.folderNow(level))
            if (ofWorld == false) return no(Ui.text("skysmapexposer.backup.bobby_other_world"))
            BackupLimit.hold(batch)
            background("SkysMapExposer Bobby copies") {
                try {
                    val chunks = read(batch)
                    if (!confirmed) {
                        Ui.tell(
                            Component.literal(Ui.plural("skysmapexposer.backup.bobby_ask", chunks.size, name) + if (ofWorld == null) Ui.text("skysmapexposer.backup.bobby_world_unknown") else "")
                                .append(ChatButton.of(Ui.text("skysmapexposer.backup.restore_button"), "/mapexposer restore \"${batch.fileName}\" confirm", Ui.text("skysmapexposer.backup.puts_back_now", batch.fileName))),
                        )
                    } else {
                        Ui.tell(Ui.plural("skysmapexposer.backup.bobby_done", BobbyPutBack.putBack(level, chunks)))
                    }
                } catch (e: Throwable) {
                    Log.error("Could not put Bobby's chunks in $batch back", e)
                    Ui.tell(Ui.text("skysmapexposer.edit.could_not_put_back", e.said))
                } finally {
                    BackupLimit.letGo(batch)
                }
            }
        }
    }
}
