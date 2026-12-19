package com.skystormer.skysmapexposer.download

import kotlin.math.cbrt
import kotlin.math.pow

/**
 * Choosing a block to stand for a colour.
 *
 * Xaero stores a block state and a biome for every pixel of its map and works out the colour when
 * it draws, from the block's texture, the biome tint, the light and the slope. BlueMap hands over
 * the opposite: a finished colour, with no idea which block made it. So writing BlueMap's picture
 * into Xaero's own map means picking, for each pixel, the block whose colour comes closest — and
 * then Xaero draws it natively, with its own shading, at every zoom, without this mod present.
 *
 * The same palette chooses the blocks a download puts in JourneyMap's chunk cache, matched to
 * JourneyMap's colours of them instead ([BlockGuesser] is given each map's colours), so terrain
 * files saved from either map hold the same kind of blocks. Its Oklab tests for water also serve
 * the biome guesses and the sea floor overlay.
 *
 * The block identities are invented. That is the honest cost of the trade, and the reason a
 * download only ever runs when asked for: what you gain is terrain that persists and renders like
 * the rest of your map, and what you lose is any truth about what is actually there.
 *
 * Matching is done in Oklab rather than on the raw bytes. Plain RGB distance thinks a dark blue and
 * a dark brown are neighbours and that two greens a shade apart are miles away, which turns
 * coastlines to mud; Oklab is built so that equal distances look equally different.
 */
object BlockPalette {

    /**
     * The blocks a land pixel may be matched to, as identifiers, resolved at run time. Water is
     * not among them: it is recognised first and written as a layer over a bed.
     *
     * Deliberately a short list of the things terrain is actually made of rather than the whole
     * block registry. Matching against everything finds absurdly better colour matches — a field of
     * TNT for red sand, wool for anything — which read as nonsense the moment you hover a pixel or
     * open cave mode. A small honest palette beats an accurate mad one.
     */
    val CANDIDATES: List<String> = listOf(
        "minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt",
        "minecraft:dirt_path", "minecraft:farmland", "minecraft:podzol", "minecraft:mycelium",
        "minecraft:stone", "minecraft:smooth_stone", "minecraft:stone_bricks", "minecraft:andesite",
        "minecraft:diorite", "minecraft:granite", "minecraft:tuff", "minecraft:calcite", "minecraft:dripstone_block",
        "minecraft:deepslate", "minecraft:cobbled_deepslate", "minecraft:deepslate_bricks", "minecraft:cobblestone",
        "minecraft:gravel", "minecraft:sand", "minecraft:red_sand", "minecraft:sandstone", "minecraft:red_sandstone",
        "minecraft:terracotta", "minecraft:white_terracotta", "minecraft:orange_terracotta",
        "minecraft:yellow_terracotta", "minecraft:red_terracotta", "minecraft:brown_terracotta",
        "minecraft:light_gray_terracotta", "minecraft:gray_terracotta", "minecraft:cyan_terracotta",
        "minecraft:blue_terracotta", "minecraft:green_terracotta", "minecraft:black_terracotta",
        "minecraft:snow_block", "minecraft:ice", "minecraft:packed_ice", "minecraft:blue_ice",
        "minecraft:clay", "minecraft:mud", "minecraft:packed_mud", "minecraft:mud_bricks", "minecraft:moss_block",
        "minecraft:oak_leaves", "minecraft:spruce_leaves", "minecraft:birch_leaves", "minecraft:dark_oak_leaves",
        "minecraft:jungle_leaves", "minecraft:acacia_leaves", "minecraft:mangrove_leaves",
        "minecraft:azalea_leaves", "minecraft:cherry_leaves",
        "minecraft:oak_log", "minecraft:spruce_log", "minecraft:birch_log", "minecraft:dark_oak_log",
        "minecraft:jungle_log", "minecraft:acacia_log", "minecraft:mangrove_log", "minecraft:cherry_log",
        "minecraft:oak_planks", "minecraft:spruce_planks", "minecraft:birch_planks", "minecraft:dark_oak_planks",
        "minecraft:bricks", "minecraft:oxidized_copper", "minecraft:weathered_copper",
        "minecraft:prismarine", "minecraft:dark_prismarine",
        "minecraft:netherrack", "minecraft:warped_nylium", "minecraft:crimson_nylium",
        "minecraft:crimson_wart_block", "minecraft:warped_wart_block", "minecraft:magma_block",
        "minecraft:soul_sand", "minecraft:soul_soil", "minecraft:basalt", "minecraft:blackstone", "minecraft:lava",
        "minecraft:end_stone", "minecraft:obsidian", "minecraft:bedrock",
    )

    /**
     * A block that is a candidate only in [biomes], matched like the rest by Xaero's colour of it.
     */
    class Local(val id: String, val biomes: Set<String>)

    /**
     * Poplar leaves, 26.3's orange, red and yellow canopy of the dappled forest. Anywhere else those
     * colours are terracotta or red sand, and a badlands of leaves would read as nonsense. They are
     * allowed in the other forests too, for a dappled forest your map has not recorded and the
     * biome guide has taken for its neighbour.
     */
    val LOCALS: List<Local> = listOf("orange", "red", "yellow").map {
        Local("minecraft:${it}_poplar_leaves", setOf(
            "minecraft:dappled_forest", "minecraft:forest", "minecraft:flower_forest", "minecraft:birch_forest",
            "minecraft:old_growth_birch_forest", "minecraft:dark_forest",
        ))
    } + listOf(
        Local("minecraft:pale_oak_leaves", setOf("minecraft:pale_garden")),
        Local("minecraft:pale_oak_log", setOf("minecraft:pale_garden")),
    )

    /**
     * A block BlueMap draws quite unlike Xaero, so matching Xaero's colour of it to BlueMap's
     * picture would never find it: it is matched by [blueMapColour], BlueMap's colour of it, and
     * only in [biomes], where it grows.
     */
    class Lookalike(val id: String, val blueMapColour: Int, val biomes: Set<String>)

    /**
     * Pink petals are thin, and BlueMap's lowres picture blends them with the grass under them into
     * a tan (measured over a real cherry grove: 161, 147, 120 on average, against 103, 124, 56 for
     * its grass and 223, 169, 188 for its leaves), which is closest to grey stone; Xaero draws the
     * same petals pink.
     */
    val LOOKALIKES: List<Lookalike> = listOf(
        Lookalike("minecraft:pink_petals", 0xA19378, setOf("minecraft:cherry_grove")),
    )

    /** A colour in Oklab: lightness, then the two opponent axes. */
    class Lab(val l: Float, val a: Float, val b: Float)

    /**
     * Which entry of [palette] looks closest to [colour], or -1 if the palette is empty. Both are
     * packed 0xRRGGBB; any alpha is ignored, since the map has no transparency to speak of.
     */
    fun nearest(colour: Int, palette: List<Lab>): Int = nearestLab(toLab(colour), palette)

    /** Which entry of [palette] looks closest to [wanted] in Oklab, or -1 if [palette] is empty. */
    fun nearestLab(wanted: Lab, palette: List<Lab>): Int {
        if (palette.isEmpty()) return -1
        var best = 0
        var bestDistance = Float.MAX_VALUE
        for (index in palette.indices) {
            val distance = distance(wanted, palette[index])
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return best
    }

    /** Squared Oklab distance. Squared because only the ordering matters and a root costs time. */
    fun distance(one: Lab, two: Lab): Float {
        val dl = one.l - two.l
        val da = one.a - two.a
        val db = one.b - two.b
        return dl * dl + da * da + db * db
    }

    /** 0xRRGGBB to Oklab, through linear sRGB as the colour space is defined. */
    fun toLab(colour: Int): Lab {
        val r = linear(((colour shr 16) and 0xFF) / 255f)
        val g = linear(((colour shr 8) and 0xFF) / 255f)
        val b = linear((colour and 0xFF) / 255f)

        val long = 0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b
        val medium = 0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b
        val short = 0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b

        val l = cbrt(long)
        val m = cbrt(medium)
        val s = cbrt(short)

        return Lab(
            0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s,
            1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s,
            0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s,
        )
    }

    /** Oklab back to 0xRRGGBB, clamped into sRGB gamut. */
    fun fromLab(lab: Lab): Int {
        val lPrime = lab.l + 0.3963377774f * lab.a + 0.2158037573f * lab.b
        val mPrime = lab.l - 0.1055613458f * lab.a - 0.0638541728f * lab.b
        val sPrime = lab.l - 0.0894841775f * lab.a - 1.2914855480f * lab.b

        val long = lPrime * lPrime * lPrime
        val medium = mPrime * mPrime * mPrime
        val short = sPrime * sPrime * sPrime

        val r = srgb(+4.0767416621f * long - 3.3077115913f * medium + 0.2309699292f * short)
        val g = srgb(-1.2684380046f * long + 2.6097574011f * medium - 0.3413193965f * short)
        val b = srgb(-0.0041960863f * long - 0.7034186147f * medium + 1.7076147010f * short)
        return (r shl 16) or (g shl 8) or b
    }

    /** sRGB's transfer curve undone, so the mixing above happens on light rather than on bytes. */
    private fun linear(channel: Float): Float =
        if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)

    private fun srgb(linear: Float): Int {
        val c = linear.coerceIn(0f, 1f)
        val encoded = if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f
        return (encoded * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    /** Whether a colour already in Oklab, at [height], is water (see [BlockGuesser.isWater]); no game classes, so usable off the client thread and by any map. */
    fun isWater(l: Float, a: Float, b: Float, height: Int, hasSea: Boolean): Boolean {
        if (l >= WATER_LIGHT) return false
        if (b < WATER_BLUE) return true
        return hasSea && height <= SEA_TOP && a < SEA_GREEN && b < SEA_BLUE || isMurky(l, a, b, height, hasSea)
    }

    /**
     * Whether a colour already in Oklab is swamp water (see `BlockGuesser.isMurky`). Clearly blue water is never murky: dark ocean
     * is as dark and as faintly green as swamp water, and only swamp water is not blue.
     */
    fun isMurky(l: Float, a: Float, b: Float, height: Int, hasSea: Boolean): Boolean =
        hasSea && height <= SEA_TOP && l < MURK_LIGHT && a < MURK_GREEN && b >= WATER_BLUE && b < MURK_BLUE

    const val WATER_BLUE = -0.035f
    const val WATER_LIGHT = 0.74f
    /** The overworld's water surface block, one below sea level 63. */
    const val SEA_TOP = 62
    const val SEA_GREEN = -0.015f
    const val SEA_BLUE = 0.03f
    const val MURK_LIGHT = 0.6f
    const val MURK_GREEN = -0.003f
    const val MURK_BLUE = 0.045f
}
