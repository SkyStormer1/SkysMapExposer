package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.biomes.BiomeGuide
import com.skystormer.skysmapexposer.bluemap.BlueMapPicture
import com.skystormer.skysmapexposer.multiplyColour
import com.skystormer.skysmapexposer.terrain.DetailedBlueMap
import net.minecraft.client.Minecraft
import net.minecraft.client.color.block.BlockTintSources
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState

/**
 * Decides what a download writes for each of BlueMap's pixels: water or land, the biome, and the
 * block the map would draw closest to BlueMap's colour. Shared by both maps, each colouring blocks
 * its own way ([baseColour]): Xaero's from its texture colours, JourneyMap's from its own.
 *
 * A map colours a block from its texture, tinted by the biome for grass, leaves and water, so the
 * same green is a different block in a jungle than on a plain. Each biome therefore gets its own
 * palette: [BlockPalette.CANDIDATES], coloured the way the map colours them (its texture colours,
 * times the biome's tint). Answers are remembered per biome, since BlueMap's colours repeat a lot.
 *
 * One guesser per thread: it remembers answers without locks.
 */
open class BlockGuesser(
    private val registries: RegistryAccess,
    dimensionId: String,
    /** The colour the map draws [BlockState] with before any biome tint, 0xRRGGBB. */
    private val baseColourOf: (BlockState) -> Int,
) {

    /** What a download writes for one of BlueMap's pixels; see [decide]. */
    class Pixel {
        var water = false
        lateinit var biome: ResourceKey<Biome>
        /** The block, or under water the bed. */
        lateinit var state: BlockState
        /** Under water, how deep the water is taken to be. */
        var depth = 0
        /** The top: the water's surface, or the block's top on land. */
        var height = 0
        var light: Byte = 0

        /**
         * Where the block is: under water the bed, that many blocks below the surface, so the map
         * shades the sea floor's shape; on land, the top.
         */
        val ground: Int get() = if (water) height - depth else height

        /** The water layer's opacity over the bed: its depth, up to 15. */
        val waterOpacity: Int get() = depth.coerceAtMost(15)

        /** Whether the block gives light; a bed under water does not show it. */
        val glowing: Boolean get() = !water && state.lightEmission > 0
    }

    private class Candidate(val state: BlockState, val base: Int, val tint: Tint)

    /** How a block's texture is tinted: by a fixed colour, or by one of the biome's colours. */
    protected sealed interface Tint {
        class Fixed(val rgb: Int) : Tint
        data object Grass : Tint
        data object Foliage : Tint
        data object DryFoliage : Tint
        data object Water : Tint
    }

    /** What a pixel may become in one biome: blocks, and the colour each is matched by. */
    private class Choices(val states: List<BlockState>, val labs: List<BlockPalette.Lab>) {
        val answers = HashMap<Int, BlockState>()
    }

    private val hasSea = dimensionId == Config.OVERWORLD
    private val placeholder = placeholderFor(dimensionId, water = false)
    private val waterPlaceholder = placeholderFor(dimensionId, water = true)

    // The blocks a pixel may become, each coloured as the map draws it: some tens of milliseconds
    // in all where the map has to work out each block's colour from its texture, so [prepare] can
    // make them a few at a time; otherwise they are all made when first needed.
    private val madeCandidates = ArrayList<Candidate>()
    private val madeLocals = ArrayList<Pair<BlockPalette.Local, Candidate>>()
    private var made = 0

    private val candidates: List<Candidate> get() = madeCandidates.also { prepare(Long.MAX_VALUE) }
    private val locals: List<Pair<BlockPalette.Local, Candidate>> get() = madeLocals.also { prepare(Long.MAX_VALUE) }

    /**
     * Colours the blocks a pixel may become, one at a time until [deadline] ([System.nanoTime]) has
     * passed; true once all are, and [decide] then has nothing of that left to do. On the thread
     * that uses this guesser.
     */
    fun prepare(deadline: Long): Boolean {
        val ids = BlockPalette.CANDIDATES
        val locals = BlockPalette.LOCALS
        while (made < ids.size + locals.size) {
            if (made < ids.size) {
                candidate(ids[made])?.let(madeCandidates::add)
            } else {
                val local = locals[made - ids.size]
                candidate(local.id)?.let { madeLocals.add(local to it) }
            }
            made++
            if (System.nanoTime() > deadline) break
        }
        return made >= ids.size + locals.size
    }

    private val lookalikes: List<Pair<BlockPalette.Lookalike, BlockState>> by lazy {
        BlockPalette.LOOKALIKES.mapNotNull { look ->
            val block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(look.id))
            if (block == Blocks.AIR) null else look to block.defaultBlockState()
        }
    }

    private val choices = HashMap<ResourceKey<Biome>, Choices>()
    private val stateColours = HashMap<BlockState, Pair<Int, Tint>>()
    private val keys = HashMap<String, ResourceKey<Biome>?>()
    private val biomes = HashMap<ResourceKey<Biome>, Biome?>()

    /** Optional server/resource-pack colour alignment learned from explored overlap pixels. */
    var calibration: ColorCalibration.Transform = ColorCalibration.Transform.IDENTITY
        set(value) {
            if (field == value) return
            field = value
            choices.values.forEach { it.answers.clear() }
        }

    /** Block [id] coloured as the map colours it, or null if this game has no such block. */
    private fun candidate(id: String): Candidate? {
        val block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(id))
        return if (block == Blocks.AIR) null else block.defaultBlockState().let { Candidate(it, baseColour(it), tintOf(it)) }
    }

    /**
     * Pixel ([px], [pz]) of BlueMap's [picture], as a download writes it on either map: by
     * [detail]'s model of the ground where it has that column, else by the colour alone; in the
     * [known] biome, else the guessed one. Fills [into], its height and light too, so Xaero's map
     * and JourneyMap's build their blocks the same way. Returns the model, or null for the colour.
     */
    internal fun decide(
        picture: BlueMapPicture.RegionPicture, detail: DetailedBlueMap.Region?, px: Int, pz: Int, known: ResourceKey<Biome>?, into: Pixel,
    ): DetailedBlueMap.Region? {
        val i = pz * BlueMapPicture.REGION + px
        val colour = picture.colour[i]
        val model = detail?.takeIf { it.hasColumn(i) }
        val height = (model?.columns?.height?.get(i) ?: picture.height[i]).toInt()
        val biome = known ?: picture.guess?.at(px, pz)?.let(::biomeKey)
        if (model == null) decide(colour, height, biome, into) else model.decide(i, colour, biome, this, into)
        into.height = height
        into.light = model?.columns?.light?.get(i) ?: picture.light[i]
        return model
    }

    /**
     * What a download writes for BlueMap's [colour] at [height], into [into]: water or land, the
     * biome, and the block, or the bed and depth under water. [known] is the biome your map
     * recorded there or the guide's guess, if any.
     */
    fun decide(colour: Int, height: Int, known: ResourceKey<Biome>?, into: Pixel, water: Boolean = isWater(colour, height)) {
        // Dark greenish water is swamp water only where the biome is known to be a swamp: deep
        // ocean and warm oceans are that colour too, and they are not two blocks deep over mud.
        val murky = water && isMurky(colour, height) && isSwampy(known)
        into.water = water
        into.biome = known ?: if (murky) Biomes.SWAMP else if (water) waterPlaceholder else placeholder
        if (!water) {
            into.depth = 0
            into.state = pick(colour, into.biome)
        } else if (murky) {
            into.depth = SWAMP_DEPTH
            into.state = Blocks.MUD.defaultBlockState()
        } else {
            // BlueMap gives only the surface, so the depth is read off how dark its water is:
            // sand in the shallows, gravel further out, relative to the biome's own water brightness.
            into.depth = waterDepth(colour, into.biome)
            into.state = (if (into.depth <= SHALLOW) Blocks.SAND else Blocks.GRAVEL).defaultBlockState()
        }
    }

    /**
     * The block for BlueMap's [colour] (0xRRGGBB, top byte ignored) in [biome]: the candidate the map
     * would draw nearest to it, or a [BlockPalette.Lookalike] of the biome that BlueMap draws so.
     */
    fun pick(colour: Int, biome: ResourceKey<Biome>): BlockState {
        val rgb = colour and 0xFFFFFF
        val here = choices.getOrPut(biome) {
            val id = biome.identifier().toString()
            val looks = lookalikes.filter { id in it.first.biomes }
            val here = candidates + locals.filter { id in it.first.biomes }.map { it.second }
            Choices(
                here.map { it.state } + looks.map { it.second },
                here.map { BlockPalette.toLab(tinted(it.base, it.tint, biome)) } + looks.map { BlockPalette.toLab(it.first.blueMapColour) },
            )
        }
        here.answers[rgb]?.let { return it }
        val target = calibration.applyLab(BlockPalette.toLab(rgb))
        val index = BlockPalette.nearestLab(target, here.labs)
        val state = if (index >= 0) here.states[index] else Blocks.STONE.defaultBlockState()
        if (here.answers.size > MAX_ANSWERS) here.answers.clear()
        here.answers[rgb] = state
        return state
    }

    /**
     * Whether BlueMap's [colour] is water. BlueMap marks water no other way: its lowres tiles are a
     * colour and the height of the surface. Water is the one common thing on a map that is clearly
     * blue without being bright, which in Oklab is b below [BlockPalette.WATER_BLUE] and lightness below
     * [BlockPalette.WATER_LIGHT]; ice, packed ice and snow are lighter than that. Checked against a real
     * server's tiles: it finds oceans, rivers and ponds, and misses nothing but a few blue blocks
     * on buildings.
     *
     * Warm and lukewarm oceans are the exception: their water is tinted teal, and over sand BlueMap
     * draws it a light blue-green that is barely blue at all. So at the sea's surface ([height] at
     * most [BlockPalette.SEA_TOP], and only in a dimension with a sea) anything greenish-blue counts too: a below
     * [BlockPalette.SEA_GREEN] and b below [BlockPalette.SEA_BLUE]. Land at sea level is sand, gravel or stone, which are not
     * green, or grass and leaves, which are yellower than that.
     */
    fun isWater(colour: Int, height: Int): Boolean {
        val lab = BlockPalette.toLab(colour and 0xFFFFFF)
        return BlockPalette.isWater(lab.l, lab.a, lab.b, height, hasSea)
    }

    /**
     * Whether BlueMap's [colour] is swamp water: at the sea's surface, dark, faintly green and
     * greyish but not blue, from swamp water's olive tint over a mud bed. Swamp grass and the
     * leaves over it are yellower (b above [BlockPalette.MURK_BLUE]); mud and stone are not green at all.
     */
    private fun isMurky(colour: Int, height: Int): Boolean {
        val lab = BlockPalette.toLab(colour and 0xFFFFFF)
        return BlockPalette.isMurky(lab.l, lab.a, lab.b, height, hasSea)
    }

    /**
     * Whether water in [biome] is swamp water, drawn shallow over mud. Not where the biome is
     * unknown: far out at sea the guide often has no guess, and deep ocean is as dark and faintly
     * green as swamp water.
     */
    private fun isSwampy(biome: ResourceKey<Biome>?): Boolean = biome == Biomes.SWAMP || biome == Biomes.MANGROVE_SWAMP

    /**
     * How deep BlueMap's water [colour] looks, 1 to 15 blocks, scaled against [biome]'s water tint
     * so bright warm oceans and dark cold oceans both get sensible shallow-to-deep gradients.
     */
    private fun waterDepth(colour: Int, biome: ResourceKey<Biome>): Int {
        val waterTint = biome(biome)?.waterColor ?: DEFAULT_WATER_TINT
        val waterLab = BlockPalette.toLab(waterTint and 0xFFFFFF)
        val shoreLight = (waterLab.l * 0.65f + 0.24f).coerceIn(0.44f, 0.72f)
        val pixelLight = calibration.applyLab(BlockPalette.toLab(colour and 0xFFFFFF)).l
        return ((shoreLight - pixelLight) / LIGHT_PER_BLOCK).toInt().coerceIn(1, 15)
    }

    /** [state]'s colour as the map draws it in [biome], tint included. */
    fun drawnColorOf(state: BlockState, biome: ResourceKey<Biome>): Int = drawnColour(state, biome)

    /** The biome named [id], if this server has it; remembered, as the same few names repeat. */
    fun biomeKey(id: String): ResourceKey<Biome>? = keys.getOrPut(id) {
        val key = try {
            ResourceKey.create(Registries.BIOME, Identifier.parse(id))
        } catch (e: Exception) {
            null
        }
        key?.takeIf { biome(it) != null }
    }

    /** [state]'s colour as the map draws it in [biome], tint included. */
    protected fun drawnColour(state: BlockState, biome: ResourceKey<Biome>): Int {
        val (base, tint) = stateColours.getOrPut(state) { baseColour(state) to tintOf(state) }
        return tinted(base, tint, biome)
    }

    private fun baseColour(state: BlockState): Int = try {
        baseColourOf(state).and(0xFFFFFF).takeIf { it != 0 } ?: state.block.defaultMapColor().col
    } catch (e: Throwable) {
        state.block.defaultMapColor().col
    }

    /**
     * How the game tints [state], read from its own block colour table, which is what the maps draw
     * with: no tint, a fixed colour (spruce and birch leaves, lily pads), or the biome's grass,
     * foliage, dry foliage or water colour. Guessing from the model is not enough: cherry and pale
     * oak leaves have tinted models but no tint, so they would be counted green and drawn pink and
     * grey.
     */
    private fun tintOf(state: BlockState): Tint {
        val source = try {
            Minecraft.getInstance().blockColors.getTintSource(state, 0)
        } catch (e: Throwable) {
            null
        } ?: return NO_TINT
        return when (source.javaClass) {
            in GRASS_SOURCES -> Tint.Grass
            FOLIAGE_SOURCE -> Tint.Foliage
            DRY_FOLIAGE_SOURCE -> Tint.DryFoliage
            WATER_SOURCE -> Tint.Water
            else -> Tint.Fixed(source.color(state) and 0xFFFFFF)
        }
    }

    /** [base] times the biome's tint, channel by channel, as the maps do it. */
    private fun tinted(base: Int, tint: Tint, key: ResourceKey<Biome>): Int {
        val by = when (tint) {
            is Tint.Fixed -> if (tint === NO_TINT) return base else tint.rgb
            Tint.Grass -> biome(key)?.getGrassColor(0.0, 0.0)
            Tint.Foliage -> biome(key)?.foliageColor
            Tint.DryFoliage -> biome(key)?.dryFoliageColor
            Tint.Water -> biome(key)?.waterColor
        } ?: return base
        return multiplyColour(base, by and 0xFFFFFF)
    }

    private fun biome(key: ResourceKey<Biome>): Biome? = biomes.getOrPut(key) {
        try {
            registries.lookupOrThrow(Registries.BIOME).getValue(key)
        } catch (e: Throwable) {
            null
        }
    }

    companion object {
        private val NO_TINT = Tint.Fixed(0xFFFFFF)

        // The game makes a new tint source per call, so they are told apart by class.
        private val GRASS_SOURCES = listOf(BlockTintSources.grass(), BlockTintSources.grassBlock(), BlockTintSources.doubleTallGrass()).map { it.javaClass }
        private val FOLIAGE_SOURCE = BlockTintSources.foliage().javaClass
        private val DRY_FOLIAGE_SOURCE = BlockTintSources.dryFoliage().javaClass
        private val WATER_SOURCE = BlockTintSources.water().javaClass

        /**
         * The biome written where your map never recorded one and [BiomeGuide] has no guess (the
         * nether and the end, for now). BlueMap publishes no biomes, so this is the last resort: the
         * plainest biome of each dimension, which tints grass and leaves the way most people picture
         * them, and ocean for overworld water.
         */
        private fun placeholderFor(dimensionId: String, water: Boolean): ResourceKey<Biome> = when (dimensionId) {
            Config.NETHER -> Biomes.NETHER_WASTES
            Config.END -> Biomes.THE_END
            else -> if (water) Biomes.OCEAN else Biomes.PLAINS
        }

        /** Colours remembered per biome before the memory is cleared and starts again. */
        private const val MAX_ANSWERS = 65_536

        private const val SWAMP_DEPTH = 2
        /** Water this deep or shallower is written over sand, deeper over gravel. */
        private const val SHALLOW = 3
        private const val DEFAULT_WATER_TINT = 0x3F76E4
        private const val LIGHT_PER_BLOCK = 0.012f
    }
}
