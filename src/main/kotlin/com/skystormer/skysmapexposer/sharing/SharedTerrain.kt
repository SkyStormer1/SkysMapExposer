package com.skystormer.skysmapexposer.sharing

import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapAdapter
import com.skystormer.skysmapexposer.SafeFiles
import com.skystormer.skysmapexposer.Squares
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.background
import com.skystormer.skysmapexposer.backups.BackUpChoice
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.download.DownloadCheck
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.UnreadableRegion
import com.skystormer.skysmapexposer.packXZ
import com.skystormer.skysmapexposer.trimTo
import com.skystormer.skysmapexposer.sharing.ShareFormat.unzigzag
import com.skystormer.skysmapexposer.sharing.ShareFormat.varint
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.commands.arguments.blocks.BlockStateParser
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.RandomAccessFile
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.BitSet
import java.util.concurrent.ThreadLocalRandom

/**
 * Terrain shared by file (`.smemap`, in the game folder's `shared maps` folder), for either map:
 * opening one dropped onto the game ([dropped], [open]), and reading it back a region at a time
 * ([region]), and the format they are written in ([startFile], [Writer]), for either map's saving;
 * adding one goes to the map in use ([MapAdapter.addSharedTerrain]).
 *
 * The file: [MAGIC], [VERSION], who saved it, the dimension, Xaero's cave layer it was read from
 * (version 2 on; version 1 files are the surface), the area and when; then one entry per region —
 * its position, chunk count and byte length, then the batch itself ([ShareFormat], checksummed).
 * A batch ends with a mark for each chunk, whether whoever saved it was there or had it from BlueMap, the server or another
 * friend ([MARKS]). It says nothing about when. Versions from before the marks stop reading at the last chunk and never
 * see them, so [VERSION] is still the same.
 *
 * Someone else's file is checked before anything of it is offered ([read]).
 */
object SharedTerrain {

    const val EXTENSION = ".smemap"
    val MAGIC = "SMEMAP".toByteArray(Charsets.US_ASCII)
    const val VERSION = 2
    private const val MAX_ENTRY = 64 shl 20
    /** Bytes before each region's batch: its position, chunk count and length ([writeRegion]). */
    private const val ENTRY_HEAD = 16
    /**
     * The most regions a file may hold: some 268 million chunks, far more than any map saved, so a
     * file made of millions of tiny entries is refused rather than filling the memory.
     */
    private const val MAX_ENTRIES = 1 shl 18
    /** The longest "who it is from" kept from a file: a player's name is at most 16 letters. */
    private const val MAX_FROM = 32

    /**
     * The most a region may unpack to: far more than a full region of the busiest terrain needs, so
     * a file made to unpack into gigabytes is refused rather than freezing the game.
     */
    private const val MAX_UNPACKED = 64 shl 20
    /** The widest a terrain file may be, in chunks: the whole world, border to border ([WORLD]). */
    private const val MAX_FILE_SIDE = 3_750_000
    /** The chunks inside the world border at its widest, 30 million blocks out each way. */
    private val WORLD = ShareFormat.Area(-MAX_FILE_SIDE / 2, -MAX_FILE_SIDE / 2, MAX_FILE_SIDE / 2 - 1, MAX_FILE_SIDE / 2 - 1)
    /** Saving more chunks a side than this asks first ([bigWarning]). */
    const val WARN_SIDE = ShareFormat.MAX_SIDE
    /** Layers kept on one block at most: any more are left out when it is written ([Writer]), and a file with more is damaged. */
    private const val MAX_OVERLAYS = 16
    private const val KEEP_OPENED = 5
    private val FILE_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss")

    val folder: Path get() = FabricLoader.getInstance().gameDir.resolve("shared maps")

    class Entry(val regionX: Int, val regionZ: Int, val chunks: Int, val offset: Long, val length: Int)

    /** A file opened ([read]); [cutShort] if it ended part way through a region, which is left out with the rest. */
    class Opened(
        val path: Path, val from: String, val dimensionId: String, val layer: Int, val area: ShareFormat.Area, val entries: List<Entry>,
        val cutShort: Boolean = false,
    ) {
        val chunks get() = entries.sumOf { it.chunks }

        /** What is backed up before it is added, by the buttons under it; null for what the settings say. Client thread. */
        var backUp: Config.BackUp? = null
    }

    class SharedOverlay(val state: BlockState, val light: Byte, val glowing: Boolean, val opacity: Int)

    /** A chunk of shared terrain: each of its 256 columns as Xaero keeps it, index `x * 16 + z`. */
    class SharedChunk {
        val state = arrayOfNulls<BlockState>(256)
        val height = ShortArray(256)
        val top = ShortArray(256)
        val biome = arrayOfNulls<ResourceKey<Biome>>(256)
        val light = ByteArray(256)
        val glowing = BooleanArray(256)
        val overlays = arrayOfNulls<List<SharedOverlay>>(256)
        /** What [state] stands on where it can be seen through (a sea plant, a carpet, glass), for a download into JourneyMap; not kept in files. */
        val bed = arrayOfNulls<BlockState>(256)
        /** How many blocks under [height] the [bed] is; read only where there is one. */
        val bedBelow = ShortArray(256) { 1 }
    }

    /** A region of shared terrain: its chunks, index `z * 32 + x` within it, null where the file has none. */
    class Region(val regionX: Int, val regionZ: Int) {
        val chunks = arrayOfNulls<SharedChunk>(32 * 32)

        /** The chunks the sender said they were in themselves. None in a file from an older version, which does not say. */
        val explored = BitSet(32 * 32)
    }

    // ---- writing ----

    /**
     * A new file in the shared maps folder for terrain of [dimensionId] near [area], named for where
     * and when, and the `.part` file it is written to first and moved over it once whole. A `.part`
     * file left by a save the game was killed during is cleared away first.
     */
    fun newFile(dimensionId: String, area: ShareFormat.Area): Pair<Path, Path> {
        val name = Ui.dimensionName(dimensionId) ?: dimensionId.substringAfter(':')
        val base = SafeFiles.readableName("$name near ${area.x} ${area.z} ${LocalDateTime.now().format(FILE_STAMP)}")
        Files.createDirectories(folder)
        SafeFiles.clearLeftovers(folder, "*$EXTENSION$PART")
        return folder.resolve(base + EXTENSION) to folder.resolve("$base$EXTENSION$PART")
    }

    private const val PART = ".part"

    /**
     * The chat line for a saved [file] of [chunks] chunks and [size] bytes, with how many old-season
     * chunks were left out, anything else to say ([extra]), and a button that opens the folder.
     */
    fun savedMessage(chunks: Int, file: Path, size: Long, oldLeftOut: Int, extra: String = ""): Component {
        val note = extra + if (oldLeftOut > 0) Ui.plural("skysmapexposer.shared.chunks_from_before_season", oldLeftOut) else ""
        return Component.literal(Ui.plural("skysmapexposer.shared.saved_terrain", chunks, file.fileName, SharedTerrain.size(size), note))
            .append(Component.translatable("skysmapexposer.shared.open_folder").withStyle { style ->
                style.withColor(ChatFormatting.GREEN)
                    .withClickEvent(ClickEvent.OpenFile(folder))
                    .withHoverEvent(HoverEvent.ShowText(Component.translatable("skysmapexposer.shared.opens_shared_maps_folder")))
            })
    }

    /** What asking for a save came to, on either map: what to tell the player, or a warning to [confirm] first. */
    class Answer(val text: String, val confirm: Boolean = false)

    /** Starts a save through [save] (given whether it was confirmed); a big one asks first, then comes back to [parent]. Each answer is told ([TerrainSave.tell]). */
    fun confirmSave(parent: Screen, save: (confirmed: Boolean) -> Answer) {
        val answer = save(false)
        if (!answer.confirm) return TerrainSave.tell(answer.text)
        Ui.open(ConfirmScreen(
            { yes ->
                asking = null
                Ui.open(parent)
                TerrainSave.tell(if (yes) save(true).text else Ui.text("skysmapexposer.menu.not_saved"))
            },
            Component.translatable("skysmapexposer.menu.save_this_much"),
            Component.literal(answer.text),
            Component.translatable("skysmapexposer.menu.save_item"),
            CommonComponents.GUI_CANCEL,
        ).also { asking = it })
    }

    /** The question [confirmSave] has open, over the map it asks about. Client thread. */
    var asking: Screen? = null
        private set

    /**
     * Answers a `terrain save` command with [answer]; a warning comes with a button that runs the
     * same command with `confirm` on the end.
     */
    fun reply(context: CommandContext<FabricClientCommandSource>, answer: Answer): Int {
        if (!answer.confirm) return Ui.reply(context, answer.text)
        val command = context.input.removePrefix("/").trim() + " confirm"
        context.source.sendFeedback(Component.literal(answer.text + "  ").append(ChatButton.of(Ui.text("skysmapexposer.shared.save_anyway"), "/$command", Ui.text("skysmapexposer.shared.starts_saving"))))
        return 1
    }

    /**
     * `terrain save <x1> <z1> <x2> <z2> [confirm]`, `terrain save all [confirm]` and `terrain cancel`,
     * for either map: [save] is given the chunks between the two block positions, inclusive (null
     * for the whole map shown) and whether it was confirmed; cancel is the same on every map ([TerrainSave.cancel]).
     */
    fun command(save: (ShareFormat.Area?, Boolean) -> Answer): LiteralArgumentBuilder<FabricClientCommandSource> {
        fun run(context: CommandContext<FabricClientCommandSource>, whole: Boolean, confirmed: Boolean) =
            reply(context, save(if (whole) null else areaOf(context), confirmed))
        return ClientCommands.literal("terrain")
            .then(ClientCommands.literal("save")
                .then(ClientCommands.argument("x1", IntegerArgumentType.integer())
                    .then(ClientCommands.argument("z1", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("x2", IntegerArgumentType.integer())
                            .then(ClientCommands.argument("z2", IntegerArgumentType.integer())
                                .executes { run(it, whole = false, confirmed = false) }
                                .then(ClientCommands.literal("confirm").executes { run(it, whole = false, confirmed = true) })))))
                .then(ClientCommands.literal("all")
                    .executes { run(it, whole = true, confirmed = false) }
                    .then(ClientCommands.literal("confirm").executes { run(it, whole = true, confirmed = true) })))
            .then(ClientCommands.literal("cancel").executes { Ui.reply(it, TerrainSave.cancel()) })
    }

    /** The chunks between block positions x1, z1 and x2, z2 of a command, inclusive. */
    fun areaOf(context: CommandContext<FabricClientCommandSource>): ShareFormat.Area {
        fun chunk(name: String) = Math.floorDiv(IntegerArgumentType.getInteger(context, name), 16)
        return ShareFormat.Area(minOf(chunk("x1"), chunk("x2")), minOf(chunk("z1"), chunk("z2")), maxOf(chunk("x1"), chunk("x2")), maxOf(chunk("z1"), chunk("z2")))
    }

    /**
     * The regions of [wanted] (all of [mapped] when null) out of [mapped], every region the map has
     * anything of, row by row: by going through whichever is fewer, the area or the regions, so a
     * huge area typed in costs no more than the map there is.
     */
    fun regionsIn(wanted: ShareFormat.Area?, mapped: Set<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (wanted == null) return mapped.sortedWith(compareBy({ it.second }, { it.first }))
        val area = regionsOf(wanted)
        if (area.count > mapped.size + 4096L) return mapped.filter { (x, z) -> area.contains(x, z) }.sortedWith(compareBy({ it.second }, { it.first }))
        return buildList { for (z in area.top..area.bottom) for (x in area.left..area.right) if ((x to z) in mapped) add(x to z) }
    }

    /** The regions [area] reaches into. */
    private fun regionsOf(area: ShareFormat.Area) = Squares(area.left, area.top, area.right, area.bottom, 32)

    /**
     * The area a file of [regions] (from [regionsIn]) covers: [wanted] (all of the regions when
     * null), but no further than the regions reach nor past the world border, so a box typed far
     * bigger than the map, or past the border, still makes a file that opens ([read]). Null if
     * nothing of the regions is inside the border.
     */
    fun fileArea(wanted: ShareFormat.Area?, regions: Collection<Pair<Int, Int>>): ShareFormat.Area? {
        val span = spanning(regions)?.within(WORLD) ?: return null
        return if (wanted == null) span else wanted.within(span)
    }

    /** The chunks spanning [regions]; null if there are none. */
    fun spanning(regions: Collection<Pair<Int, Int>>): ShareFormat.Area? {
        if (regions.isEmpty()) return null
        return ShareFormat.Area(
            regions.minOf { it.first } * 32, regions.minOf { it.second } * 32,
            regions.maxOf { it.first } * 32 + 31, regions.maxOf { it.second } * 32 + 31,
        )
    }

    /** The regions [folder] has a file of, by [pattern] (region x and z as its two groups); none if it cannot be read. */
    fun regionFiles(folder: Path, pattern: Regex): Set<Pair<Int, Int>> = try {
        Backups.regionFilesIn(folder, pattern).mapTo(HashSet()) { it.first }
    } catch (e: Exception) {
        emptySet()
    }

    /**
     * Before a save of [regions] regions: why it cannot go ahead, if the
     * drive the shared maps folder is on has too little room for it, by the same rule as a download
     * ([DownloadCheck.noRoom]: [DownloadCheck.ROOM_SPARE] kept free besides).
     */
    fun noRoom(regions: Int): String? {
        val free = freeSpace() ?: return null
        val needed = estimate(regions)
        if (!DownloadCheck.noRoom(needed, free)) return null
        return Ui.text("skysmapexposer.shared.not_enough_room_on", size(needed), size(free))
    }

    /**
     * The warning before saving more than [WARN_SIDE] chunks a side: how much, how long, and the
     * room it may take. Null for a smaller area, which saves without asking.
     */
    fun bigWarning(width: Int, height: Int, regions: Int): String? {
        if (width <= WARN_SIDE && height <= WARN_SIDE) return null
        val free = freeSpace()?.let { Ui.text("skysmapexposer.shared.free", size(it)) } ?: ""
        return Ui.text("skysmapexposer.shared.that_chunks_regions_your", width, height, regions, size(estimate(regions)), free)
    }

    /** True once the drive is so full that a save going on should stop rather than fill it. */
    fun nearlyFull(): Boolean = (freeSpace() ?: Long.MAX_VALUE) < DownloadCheck.ROOM_SPARE

    /** The room on the shared maps folder's drive, asked as a download asks ([DownloadCheck.room]). */
    private fun freeSpace(): Long? = DownloadCheck.room(folder).first

    /** About how big a file of [regions] full regions comes out (saves so far: 200 to 330 bytes a chunk). */
    private fun estimate(regions: Int): Long = regions * 1024L * 330

    /** [bytes] as KB, MB or GB. */
    fun size(bytes: Long): String = when {
        bytes < 1 shl 20 -> "${(bytes + 1023) / 1024} KB"
        bytes < 1L shl 30 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        else -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
    }

    /**
     * What to say when a save found nothing: all [oldLeftOut] chunks there were old-season; or the
     * [notLoaded] regions Xaero did not load were all there was; else that nothing there is mapped.
     */
    fun nothingSaved(oldLeftOut: Int, notLoaded: Int): String = when {
        oldLeftOut > 0 -> Ui.plural("skysmapexposer.shared.nothing_your_map_there", oldLeftOut) + notLoadedNote(notLoaded)
        notLoaded > 0 -> Ui.plural("skysmapexposer.edit.nothing_saved_not_loaded", notLoaded)
        else -> Ui.text("skysmapexposer.edit.nothing_your_map_there")
    }

    /** The note on a save's line for [notLoaded] regions Xaero did not load, which were left out; none for none. */
    fun notLoadedNote(notLoaded: Int): String = if (notLoaded > 0) Ui.plural("skysmapexposer.edit.regions_xaero_did_not", notLoaded) else ""

    /** Starts a terrain file: everything before the regions. */
    fun startFile(out: DataOutputStream, from: String, dimensionId: String, layer: Int, area: ShareFormat.Area) {
        out.write(MAGIC)
        out.writeInt(VERSION)
        out.writeUTF(from)
        out.writeUTF(dimensionId)
        out.writeInt(layer)
        ShareFormat.writeArea(out, area)
        out.writeLong(System.currentTimeMillis())
    }

    /** One region of a terrain file: where it is, its chunk count, then its batch. */
    fun writeRegion(out: DataOutputStream, regionX: Int, regionZ: Int, chunks: Int, batch: ByteArray) {
        out.writeInt(regionX)
        out.writeInt(regionZ)
        out.writeInt(chunks)
        out.writeInt(batch.size)
        out.write(batch)
    }

    /**
     * Packs chunks into one [ShareFormat.TERRAIN] batch: the blocks and biomes used, then per chunk
     * its position and its 256 columns (`x * 16 + z`). The one writer of the format, for either map.
     */
    class Writer {
        var chunks = 0
            private set
        private val states = LinkedHashMap<BlockState, Int>()
        private val biomes = LinkedHashMap<ResourceKey<Biome>, Int>()
        private val body = ByteArrayOutputStream()
        private val data = DataOutputStream(body)
        private val explored = BitSet()

        /** Adds chunk ([cx], [cz]); [explored]: you were there yourself. */
        fun chunk(cx: Int, cz: Int, chunk: SharedChunk, explored: Boolean) {
            this.explored.set(chunks, explored)
            data.writeInt(cx)
            data.writeInt(cz)
            for (i in 0 until 256) {
                varint(data, stateIndex(chunk.state[i]))
                data.writeShort(chunk.height[i].toInt())
                varint(data, ShareFormat.zigzag(chunk.top[i] - chunk.height[i]))
                varint(data, chunk.biome[i]?.let { biomes.getOrPut(it) { biomes.size } + 1 } ?: 0)
                data.writeByte(lightAndGlow(chunk.light[i], chunk.glowing[i]))
                // The one place the layers are capped, for either map.
                val overlays = chunk.overlays[i].orEmpty().take(MAX_OVERLAYS)
                varint(data, overlays.size)
                for (overlay in overlays) {
                    varint(data, stateIndex(overlay.state))
                    data.writeByte(lightAndGlow(overlay.light, overlay.glowing))
                    data.writeByte(overlay.opacity)
                }
            }
            chunks++
        }

        fun pack(header: ShareFormat.Header): ByteArray = ShareFormat.pack(ShareFormat.TERRAIN, header, chunks) { out ->
            varint(out, states.size)
            for (state in states.keys) out.writeUTF(BlockStateParser.serialize(state))
            varint(out, biomes.size)
            for (biome in biomes.keys) out.writeUTF(biome.identifier().toString())
            body.writeTo(out)
            out.writeByte(MARKS)
            val marks = explored.toByteArray().copyOf(markBytes(chunks))
            varint(out, marks.size)
            out.write(marks)
        }

        private fun stateIndex(state: BlockState?): Int = states.getOrPut(state ?: Blocks.AIR.defaultBlockState()) { states.size }

        /** A block's light and glow packed as the file keeps them, one byte: the light below, glowing above it. */
        private fun lightAndGlow(light: Byte, glowing: Boolean): Int = (light.toInt() and 15) or (if (glowing) GLOWING else 0)
    }

    private const val GLOWING = 16

    /** Before the marks at the end of a batch: their length, then a bit for each chunk in the order they are in the batch. */
    private const val MARKS = 1

    private fun markBytes(chunks: Int) = (chunks + 7) / 8

    /**
     * The marks after the last of [count] chunks. None if there are none, or they are not as long as they have to be: the
     * land is still good, and then counts as not explored.
     */
    private fun readMarks(input: DataInputStream, count: Int): BitSet = try {
        val length = markBytes(count)
        if (input.read() != MARKS || varint(input) != length) BitSet()
        else BitSet.valueOf(ByteArray(length).also(input::readFully))
    } catch (e: Exception) {
        Log.warn("Could not read which chunks of a map file were explored: {}", e.toString())
        BitSet()
    }

    private fun lightOf(bits: Int): Byte = (bits and 15).toByte()

    private fun glowingOf(bits: Int): Boolean = bits and GLOWING != 0

    // ---- opening ----

    private val opened = LinkedHashMap<Int, Opened>()

    /** File [id] opened lately, or null once it has been let go of. */
    fun opened(id: Int): Opened? = opened[id]

    /** The id of the map file opened last, if any is still open. */
    fun lastOpened(): Int? = opened.keys.lastOrNull()

    /**
     * Files dropped onto the game window: opens every `.smemap` one, and nothing else (a drive or
     * folder has no file name, and is not one). True if all of [paths] were, so nothing else needs
     * to see the drop; false with none, so the game handles it as without this mod. A null is one
     * that is not a path ([droppedText]).
     */
    fun dropped(paths: List<Path?>): Boolean {
        val ours = paths.filterNotNull().filter { it.fileName?.toString()?.lowercase()?.endsWith(EXTENSION) == true }
        if (ours.isEmpty()) return false
        ours.forEach(::open)
        return ours.size == paths.size
    }

    /** [dropped] for paths handed over as text, as 26.3 does: one that is not a path is not this mod's, and left to the game. */
    fun droppedText(paths: List<String>): Boolean = dropped(
        paths.map {
            try {
                Path.of(it)
            } catch (e: InvalidPathException) {
                null
            }
        },
    )

    /** Opens a terrain file, and offers to add it in chat. */
    fun open(path: Path) {
        val player = Minecraft.getInstance().player
        if (player == null) {
            Log.info("A map file was dropped outside a world: {}", path)
            return
        }
        // The file's list of regions is read on a thread of its own (a big file on a slow disk
        // would otherwise hold up a frame), then the offer is made back on the client thread.
        background("SkysMapExposer map file") {
            val file = try {
                read(path)
            } catch (e: Exception) {
                Log.error("Could not open the map file $path", e)
                Minecraft.getInstance().execute { Ui.tell(Component.translatable("skysmapexposer.shared.could_not_open", path.fileName, whyUnreadable(e))) }
                return@background
            }
            Minecraft.getInstance().execute { offer(path, file) }
        }
    }

    /** Keeps opened [file] and offers to add it in chat. Client thread. */
    private fun offer(path: Path, file: Opened) {
        val player = Minecraft.getInstance().player ?: return
        val id = ThreadLocalRandom.current().nextInt(1 shl 30)
        opened[id] = file
        opened.trimTo(KEEP_OPENED, emptyList())
        val name = Ui.dimensionName(file.dimensionId) ?: file.dimensionId
        Log.info("Opened {} as {}: {} chunks of the {} (cave layer {}) from {}", path, id, file.chunks, file.dimensionId, file.layer, file.from)
        val layer = if (file.layer == MapLayers.SURFACE) "" else " (${layerName(file.layer)})"
        val line = Component.literal(Ui.plural("skysmapexposer.shared.someones_terrain", file.chunks, file.from, name, layer, file.area.x, file.area.z))
        if (file.cutShort) line.append(Component.literal(Ui.plural("skysmapexposer.shared.cut_short_kept", file.entries.size)))
        ask(id, file, line)
    }

    /** The buttons under map file [id] were pressed for another backup, for this file only: asked again with that. Client thread. */
    fun backUp(id: Int, what: Config.BackUp): Boolean {
        val file = opened[id] ?: return false
        file.backUp = what
        val name = Ui.dimensionName(file.dimensionId) ?: file.dimensionId
        ask(id, file, Component.literal(Ui.text("skysmapexposer.backup.file_again", file.from, name)))
        return true
    }

    /** Offers to add [file], with what is backed up first, after [line]. Client thread. */
    private fun ask(id: Int, file: Opened, line: MutableComponent) = BackUpChoice.measure(file.dimensionId, file.layer, file.entries.map { it.regionX to it.regionZ }, null) { sizes ->
        Ui.tell(
            line
                .append("\n").append(BackUpChoice.line(file.backUp ?: Config.backUpBefore, sizes) { "/mapexposer shared $id with ${it.word}" }).append("\n")
                .append(ChatButton.of(Ui.text("skysmapexposer.shared.add_unexplored_only"), "/mapexposer shared $id blank", Ui.text("skysmapexposer.shared.only_fills_chunks_you")))
                .append(Component.literal(" "))
                .append(ChatButton.of(Ui.text("skysmapexposer.shared.add_all"), "/mapexposer shared $id all", Ui.text("skysmapexposer.shared.also_replaces_your_own")))
        )
    }

    fun layerName(layer: Int) = if (layer == MapLayers.SURFACE) Ui.text("skysmapexposer.shared.surface") else Ui.text("skysmapexposer.shared.cave_layer", layer)

    /** The files in the shared maps folder, newest first, by name. */
    fun list(): List<String> = try {
        Files.list(folder).use { files ->
            files.filter { it.fileName.toString().lowercase().endsWith(EXTENSION) }
                .sorted(compareByDescending<Path> { Files.getLastModifiedTime(it) })
                .map { it.fileName.toString() }
                .toList()
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** Why a file could not be opened ([read]), in a few words: in the player's language, the full error in the log. */
    private class Unreadable(why: String) : Exception(why)

    /** What to tell the player of [e], from opening a file: what [read] said, else as near as can be said. */
    private fun whyUnreadable(e: Exception): String = when (e) {
        is Unreadable -> e.message!!
        is EOFException -> Ui.text("skysmapexposer.shared.cut_short")
        is FileSystemException -> Ui.text("skysmapexposer.shared.could_not_read")
        else -> Ui.text("skysmapexposer.shared.damaged")
    }

    /**
     * The list of regions of terrain file [path], checked, as it may be anyone's: who it is from
     * made plain and short ([MAX_FROM]), a real dimension, a layer Xaero can have, every region in
     * the file's area, none twice and at most [MAX_ENTRIES] of them. Each region's place in the file
     * is counted as it is read past. A file cut short (a download that stopped) keeps the regions
     * before the cut ([Opened.cutShort]). Throws if it cannot be opened ([whyUnreadable]).
     */
    internal fun read(path: Path): Opened {
        val size = Files.size(path)
        val counted = ShareFormat.Counted(Files.newInputStream(path).buffered())
        DataInputStream(counted).use { input ->
            fun damaged(): Nothing = throw Unreadable(Ui.text("skysmapexposer.shared.damaged"))
            fun notOurs(): Nothing = throw Unreadable(Ui.text("skysmapexposer.shared.not_skys_map_exposer"))
            if (size < MAGIC.size) notOurs()
            if (!ByteArray(MAGIC.size).also { input.readFully(it) }.contentEquals(MAGIC)) notOurs()
            val version = input.readInt()
            if (version !in 1..VERSION) throw Unreadable(Ui.text("skysmapexposer.shared.was_made_by_different"))
            val from = ShareFormat.clean(input.readUTF()).take(MAX_FROM).ifEmpty { "?" }
            val dimensionId = input.readUTF()
            if (!ShareFormat.validDimension(dimensionId)) damaged()
            val layer = if (version >= 2) input.readInt() else MapLayers.SURFACE
            if (!MapLayers.validLayer(layer)) damaged()
            val area = ShareFormat.readArea(input, MAX_FILE_SIDE)
            input.readLong()
            val regions = regionsOf(area)
            val seen = LongOpenHashSet()
            val entries = ArrayList<Entry>()
            var cutShort = false
            while (counted.count < size) {
                if (size - counted.count < ENTRY_HEAD) {
                    cutShort = true
                    break
                }
                val rx = input.readInt()
                val rz = input.readInt()
                val chunks = input.readInt()
                val length = input.readInt()
                if (chunks !in 1..32 * 32 || length !in ShareFormat.MIN_PACKED..MAX_ENTRY) damaged()
                if (!regions.contains(rx, rz) || !seen.add(packXZ(rx, rz)) || entries.size >= MAX_ENTRIES) damaged()
                val offset = counted.count
                if (offset + length > size) {
                    cutShort = true
                    break
                }
                entries.add(Entry(rx, rz, chunks, offset, length))
                input.skipNBytes(length.toLong())
            }
            if (entries.isEmpty()) throw Unreadable(Ui.text(if (cutShort) "skysmapexposer.shared.cut_short" else "skysmapexposer.shared.holds_no_terrain"))
            if (cutShort) Log.warn("The map file {} was cut short after {} whole regions; the rest is left out", path, entries.size)
            return Opened(path, from, dimensionId, layer, area, entries, cutShort)
        }
    }

    /**
     * One region of [file], read from disk when it is about to be written; [UnreadableRegion] (and
     * the log says why) if it cannot be read, which every map skips and names at the end. Any thread.
     */
    fun region(file: Opened, entry: Entry): Region = try {
        val bytes = ByteArray(entry.length)
        RandomAccessFile(file.path.toFile(), "r").use { input ->
            input.seek(entry.offset)
            input.readFully(bytes)
        }
        regionOf(bytes, entry.regionX, entry.regionZ)
    } catch (e: Exception) {
        Log.error("Could not read region ${entry.regionX}_${entry.regionZ} of ${file.path}; left it out", e)
        throw UnreadableRegion(e)
    }

    /**
     * Region ([regionX], [regionZ]) of one packed batch, as a shared map file's entry holds it; any
     * chunk outside that region is left out. Throws if it cannot be read. Any thread.
     */
    fun regionOf(bytes: ByteArray, regionX: Int, regionZ: Int): Region {
        val regions = HashMap<Pair<Int, Int>, Region>()
        ShareFormat.open(bytes, MAX_UNPACKED, MAX_FILE_SIDE) { batch ->
            if (batch.format != ShareFormat.TERRAIN) error("not terrain")
            readBatch(batch.input, batch.count, regions)
        }
        return regions[regionX to regionZ] ?: Region(regionX, regionZ)
    }

    /** Reads an opened [ShareFormat.TERRAIN] batch into [into], by region. */
    fun readBatch(input: DataInputStream, count: Int, into: MutableMap<Pair<Int, Int>, Region>) {
        if (count !in 1..32 * 32) error("$count chunks")
        val stateCount = varint(input)
        if (stateCount > 65536) error("$stateCount blocks")
        val states = List(stateCount) { parseState(input.readUTF()) }
        val biomeCount = varint(input)
        if (biomeCount > 65536) error("$biomeCount biomes")
        val biomes = List(biomeCount) { ResourceKey.create(Registries.BIOME, Identifier.parse(input.readUTF())) }
        val read = ArrayList<Pair<Int, Int>>(count)
        repeat(count) {
            val cx = input.readInt()
            val cz = input.readInt()
            val chunk = SharedChunk()
            for (i in 0 until 256) {
                chunk.state[i] = states.entry(varint(input), "block")
                val height = input.readShort()
                chunk.height[i] = height
                chunk.top[i] = (height + unzigzag(varint(input))).toShort()
                chunk.biome[i] = varint(input).let { if (it == 0) null else biomes.entry(it - 1, "biome") }
                val lightAndGlow = input.readUnsignedByte()
                chunk.light[i] = lightOf(lightAndGlow)
                chunk.glowing[i] = glowingOf(lightAndGlow)
                val overlays = varint(input)
                if (overlays > MAX_OVERLAYS) error("$overlays layers on one block")
                if (overlays > 0) {
                    chunk.overlays[i] = List(overlays) {
                        val state = states.entry(varint(input), "block")
                        val bits = input.readUnsignedByte()
                        SharedOverlay(state, lightOf(bits), glowingOf(bits), input.readUnsignedByte())
                    }
                }
            }
            val region = into.getOrPut((cx shr 5) to (cz shr 5)) { Region(cx shr 5, cz shr 5) }
            region.chunks[(cz and 31) * 32 + (cx and 31)] = chunk
            read += cx to cz
        }
        val marks = readMarks(input, count)
        read.forEachIndexed { i, (cx, cz) -> into.getValue((cx shr 5) to (cz shr 5)).explored.set((cz and 31) * 32 + (cx and 31), marks[i]) }
    }

    /** Entry [index] of a list read from the file, or "the file is damaged" if there is no such entry. */
    private fun <T> List<T>.entry(index: Int, what: String): T =
        getOrNull(index) ?: error("the file is damaged ($what $index of $size)")

    /** A block by its name and properties; one this game does not know becomes air. */
    private fun parseState(text: String): BlockState = try {
        BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, text, false).blockState()
    } catch (e: Exception) {
        Blocks.AIR.defaultBlockState()
    }

    /** Leaving the server: files opened there were for its map. */
    fun forget() {
        opened.clear()
        asking = null
    }
}
